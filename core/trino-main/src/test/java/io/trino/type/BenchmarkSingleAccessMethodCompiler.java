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
package io.trino.type;

import com.google.common.collect.ImmutableSet;
import io.trino.jmh.Benchmarks;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.type.TypeOperators;
import it.unimi.dsi.fastutil.doubles.DoubleOpenCustomHashSet;
import org.junit.jupiter.api.Test;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongUnaryOperator;

import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.NEVER_NULL;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.FAIL_ON_NULL;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.NULLABLE_RETURN;
import static io.trino.spi.function.InvocationConvention.simpleConvention;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.util.FastutilSetHelper.toFastutilHashSet;
import static io.trino.util.SingleAccessMethodCompiler.compileSingleAccessMethod;
import static java.lang.invoke.MethodHandles.lookup;

@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(2)
@Warmup(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@BenchmarkMode(Mode.AverageTime)
public class BenchmarkSingleAccessMethodCompiler
{
    @Benchmark
    public LongUnaryOperator generateDefineConstruct(GenerationData data)
    {
        return compileSingleAccessMethod("BenchmarkAccess" + data.next++, LongUnaryOperator.class, data.target);
    }

    @Benchmark
    public long hotDirect(ExecutionData data)
    {
        return data.access.applyAsLong(data.next++);
    }

    @Benchmark
    public long hotBlockHash(ExecutionData data)
    {
        return data.blockHash.hashCode(data.block, data.next++ & 63);
    }

    @Benchmark
    public boolean hotFastutilContains(ExecutionData data)
    {
        return data.doubleSet.contains((data.next++ & 63) + 0.25);
    }

    @Benchmark
    public BlockTypeOperators.BlockPositionHashCode blockOperatorCacheFill()
    {
        return new BlockTypeOperators().getHashCodeOperator(BIGINT);
    }

    @State(Scope.Thread)
    public static class GenerationData
    {
        private MethodHandle target;
        private int next;

        @Setup
        public void setup()
                throws ReflectiveOperationException
        {
            target = lookup().findStatic(BenchmarkSingleAccessMethodCompiler.class, "mix", MethodType.methodType(long.class, long.class));
        }
    }

    @State(Scope.Thread)
    public static class ExecutionData
    {
        private LongUnaryOperator access;
        private BlockTypeOperators.BlockPositionHashCode blockHash;
        private DoubleOpenCustomHashSet doubleSet;
        private Block block;
        private int next;

        @Setup
        public void setup()
                throws ReflectiveOperationException
        {
            MethodHandle target = lookup().findStatic(BenchmarkSingleAccessMethodCompiler.class, "mix", MethodType.methodType(long.class, long.class));
            access = compileSingleAccessMethod("BenchmarkHotAccess", LongUnaryOperator.class, target);

            BlockTypeOperators blockTypeOperators = new BlockTypeOperators();
            blockHash = blockTypeOperators.getHashCodeOperator(BIGINT);
            BlockBuilder builder = BIGINT.createFixedSizeBlockBuilder(64);
            for (int position = 0; position < 64; position++) {
                BIGINT.writeLong(builder, position * 17L + 3);
            }
            block = builder.build();

            TypeOperators typeOperators = new TypeOperators();
            Set<Double> values = new java.util.HashSet<>();
            for (int value = 0; value < 64; value++) {
                values.add(value + 0.25);
            }
            doubleSet = (DoubleOpenCustomHashSet) toFastutilHashSet(
                    ImmutableSet.copyOf(values),
                    DOUBLE,
                    typeOperators.getHashCodeOperator(DOUBLE, simpleConvention(FAIL_ON_NULL, NEVER_NULL)),
                    typeOperators.getEqualOperator(DOUBLE, simpleConvention(NULLABLE_RETURN, NEVER_NULL, NEVER_NULL)));
        }
    }

    private static long mix(long value)
    {
        return Long.rotateLeft(value * 0x9E3779B97F4A7C15L, 17);
    }

    @Test
    void testBenchmark()
            throws ReflectiveOperationException
    {
        GenerationData generation = new GenerationData();
        generation.setup();
        generateDefineConstruct(generation);

        ExecutionData execution = new ExecutionData();
        execution.setup();
        hotDirect(execution);
        hotBlockHash(execution);
        hotFastutilContains(execution);
        blockOperatorCacheFill();
    }

    public static void main(String[] args)
            throws Exception
    {
        Benchmarks.benchmark(BenchmarkSingleAccessMethodCompiler.class)
                .withOptions(options -> options.addProfiler("gc"))
                .run();
    }
}
