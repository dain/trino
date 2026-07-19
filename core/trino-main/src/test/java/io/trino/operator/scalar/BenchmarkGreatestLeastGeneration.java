/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.trino.operator.scalar;

import com.google.common.cache.Cache;
import io.trino.jmh.Benchmarks;
import io.trino.metadata.FunctionManager;
import io.trino.metadata.ResolvedFunction;
import io.trino.metadata.TestingFunctionResolution;
import io.trino.operator.scalar.GreatestLeastTestSupport.GeneratedFunction;
import io.trino.spi.function.InvocationConvention;
import io.trino.spi.function.ScalarFunctionImplementation;
import org.junit.jupiter.api.Test;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.trino.operator.scalar.GreatestLeastTestSupport.generate;
import static io.trino.operator.scalar.GreatestLeastTestSupport.longComparison;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.BOXED_NULLABLE;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.NULLABLE_RETURN;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.sql.analyzer.TypeDescriptorProvider.fromTypes;

@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(2)
@Warmup(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@BenchmarkMode(Mode.AverageTime)
public class BenchmarkGreatestLeastGeneration
{
    @Benchmark
    public GeneratedFunction generateDefine(GenerationData data)
    {
        return generate(data.min, data.arity, Long.class, data.comparison);
    }

    @Benchmark
    public ScalarFunctionImplementation cachedSpecialization(CacheData data)
    {
        return data.functions.getPlannerContext().getFunctionManager().getScalarFunctionImplementation(data.resolved, data.convention);
    }

    @Benchmark
    public ScalarFunctionImplementation uncachedSpecialization(UncachedCacheData data)
    {
        return data.functionManager.getScalarFunctionImplementation(data.resolved, data.convention);
    }

    @Benchmark
    public Object hotFullComparison(ExecutionData data)
            throws Throwable
    {
        return data.generated.execute(data.fullInputs[data.next++ & 63]);
    }

    @Benchmark
    public Object hotNullEarlyReturn(ExecutionData data)
            throws Throwable
    {
        return data.generated.execute(data.nullInputs[data.next++ & 63]);
    }

    @Benchmark
    public Object hotProductionFullComparison(ExecutionData data)
            throws Throwable
    {
        return data.production.invoke(data.fullInputs[data.next++ & 63]);
    }

    @Benchmark
    public Object hotProductionNullEarlyReturn(ExecutionData data)
            throws Throwable
    {
        return data.production.invoke(data.nullInputs[data.next++ & 63]);
    }

    @State(Scope.Thread)
    public static class GenerationData
    {
        @Param({"false", "true"})
        public boolean min;

        @Param({"1", "8", "64", "127"})
        public int arity;

        private java.lang.invoke.MethodHandle comparison;

        @Setup
        public void setup()
        {
            comparison = longComparison(min);
        }
    }

    @State(Scope.Thread)
    public static class CacheData
    {
        @Param({"8", "64", "127"})
        public int arity;

        private TestingFunctionResolution functions;
        private ResolvedFunction resolved;
        private InvocationConvention convention;

        @Setup
        public void setup()
        {
            functions = new TestingFunctionResolution();
            resolved = functions.resolveFunction("greatest", fromTypes(Collections.nCopies(arity, BIGINT)));
            convention = new InvocationConvention(Collections.nCopies(arity, BOXED_NULLABLE), NULLABLE_RETURN, false, false);
            functions.getPlannerContext().getFunctionManager().getScalarFunctionImplementation(resolved, convention);
        }
    }

    @State(Scope.Thread)
    public static class UncachedCacheData
    {
        @Param({"8", "64", "127"})
        public int arity;

        private FunctionManager functionManager;
        private Cache<?, ?> functionManagerCache;
        private Cache<?, ?> functionBundleCache;
        private ResolvedFunction resolved;
        private InvocationConvention convention;

        @Setup
        public void setup()
        {
            TestingFunctionResolution functions = new TestingFunctionResolution();
            functionManager = functions.getPlannerContext().getFunctionManager();
            resolved = functions.resolveFunction("greatest", fromTypes(Collections.nCopies(arity, BIGINT)));
            convention = new InvocationConvention(Collections.nCopies(arity, BOXED_NULLABLE), NULLABLE_RETURN, false, false);
            functionManagerCache = cacheDelegate(field(functionManager, "specializedScalarCache"));
            Object globalFunctionCatalog = field(functionManager, "globalFunctionCatalog");
            Object functionMap = field(globalFunctionCatalog, "functions");
            Map<?, ?> functionBundles = (Map<?, ?>) field(functionMap, "functionBundlesById");
            functionBundleCache = cacheDelegate(field(functionBundles.get(resolved.functionId()), "specializedScalarCache"));
        }

        @Setup(Level.Invocation)
        public void invalidateCache()
        {
            functionManagerCache.invalidateAll();
            functionBundleCache.invalidateAll();
        }
    }

    @State(Scope.Thread)
    public static class ExecutionData
    {
        @Param({"2", "8", "64", "127"})
        public int arity;

        private GeneratedFunction generated;
        private MethodHandle production;
        private Object[][] fullInputs;
        private Object[][] nullInputs;
        private int next;

        @Setup
        public void setup()
                throws Throwable
        {
            generated = generate(false, arity, Long.class, longComparison(false));
            TestingFunctionResolution functions = new TestingFunctionResolution();
            ResolvedFunction resolved = functions.resolveFunction("greatest", fromTypes(Collections.nCopies(arity, BIGINT)));
            InvocationConvention convention = new InvocationConvention(Collections.nCopies(arity, BOXED_NULLABLE), NULLABLE_RETURN, false, false);
            production = functions.getPlannerContext().getFunctionManager().getScalarFunctionImplementation(resolved, convention)
                    .getMethodHandle()
                    .asSpreader(Object[].class, arity);
            fullInputs = new Object[64][arity];
            nullInputs = new Object[64][arity];
            for (int input = 0; input < fullInputs.length; input++) {
                for (int index = 0; index < arity; index++) {
                    fullInputs[input][index] = (long) (input * 1_000 + index);
                    nullInputs[input][index] = (long) (input * 1_000 + index);
                }
                nullInputs[input][1] = null;
            }
            generated.execute(fullInputs[0]);
            production.invoke(fullInputs[0]);
        }
    }

    @Test
    void testBenchmark()
            throws Throwable
    {
        GenerationData generation = new GenerationData();
        generation.min = false;
        generation.arity = 8;
        generation.setup();
        generateDefine(generation);

        CacheData cache = new CacheData();
        cache.arity = 8;
        cache.setup();
        cachedSpecialization(cache);

        UncachedCacheData uncached = new UncachedCacheData();
        uncached.arity = 8;
        uncached.setup();
        uncached.invalidateCache();
        uncachedSpecialization(uncached);

        ExecutionData execution = new ExecutionData();
        execution.arity = 8;
        execution.setup();
        hotFullComparison(execution);
        hotNullEarlyReturn(execution);
        hotProductionFullComparison(execution);
        hotProductionNullEarlyReturn(execution);
    }

    public static void main(String[] args)
            throws Exception
    {
        Benchmarks.benchmark(BenchmarkGreatestLeastGeneration.class).run();
    }

    private static Object field(Object instance, String name)
    {
        for (Class<?> type = instance.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(instance);
            }
            catch (NoSuchFieldException _) {
                // try the superclass
            }
            catch (IllegalAccessException e) {
                throw new AssertionError(e);
            }
        }
        throw new AssertionError("Field not found: " + name);
    }

    private static Cache<?, ?> cacheDelegate(Object cache)
    {
        return (Cache<?, ?>) field(cache, "delegate");
    }
}
