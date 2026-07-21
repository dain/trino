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
package io.trino.operator.aggregation.state;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import io.trino.FeaturesConfig;
import io.trino.jmh.Benchmarks;
import io.trino.metadata.InternalFunctionDependencies;
import io.trino.metadata.SystemFunctionBundle;
import io.trino.operator.aggregation.CentralMomentsAggregation;
import io.trino.operator.aggregation.CountAggregation;
import io.trino.operator.aggregation.ParametricAggregation;
import io.trino.operator.aggregation.VarianceAggregation;
import io.trino.spi.NodeVersion;
import io.trino.spi.function.AccumulatorState;
import io.trino.spi.function.AccumulatorStateFactory;
import io.trino.spi.function.BoundSignature;
import io.trino.spi.function.FunctionDependencies;
import io.trino.spi.function.GroupedAccumulatorState;
import io.trino.spi.type.TypeOperators;
import io.trino.type.BlockTypeOperators;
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

import java.util.concurrent.TimeUnit;

import static com.google.common.collect.Iterables.getOnlyElement;
import static io.trino.metadata.GlobalFunctionCatalog.builtinFunctionName;
import static io.trino.operator.aggregation.AggregationFromAnnotationsParser.parseFunctionDefinitions;
import static io.trino.spi.type.BigintType.BIGINT;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class BenchmarkStateCompiler
{
    private static final FunctionDependencies NO_FUNCTION_DEPENDENCIES = new InternalFunctionDependencies(
            (_, _) -> { throw new UnsupportedOperationException(); },
            ImmutableMap.of(),
            ImmutableSet.of());
    private static final BoundSignature COUNT_SIGNATURE = new BoundSignature(builtinFunctionName("count"), BIGINT, ImmutableList.of());

    @Benchmark
    public Object generateFactory(GenerationData data)
    {
        return StateCompiler.generateStateFactory(data.stateInterface);
    }

    @Benchmark
    public Object generateSerializer(GenerationData data)
    {
        return StateCompiler.generateStateSerializer(data.stateInterface);
    }

    @Benchmark
    public long singleStateAccess(AccessData data)
    {
        data.singleState.setValue(data.singleState.getValue() + 1);
        return data.singleState.getValue();
    }

    @Benchmark
    public long groupedStateAccess(AccessData data)
    {
        data.groupId = (data.groupId + 1) & 1023;
        data.groupedAccumulatorState.setGroupId(data.groupId);
        data.groupedState.setValue(data.groupedState.getValue() + 1);
        return data.groupedState.getValue();
    }

    @Benchmark
    public Object createSingleState(AccessData data)
    {
        return data.factory.createSingleState();
    }

    @Benchmark
    public Object createGroupedState(AccessData data)
    {
        return data.factory.createGroupedState();
    }

    @Benchmark
    public Object parseCountAggregationWarmed()
    {
        return parseFunctionDefinitions(CountAggregation.class);
    }

    @Benchmark
    public Object parseVarianceAggregationWarmed()
    {
        return parseFunctionDefinitions(VarianceAggregation.class);
    }

    @Benchmark
    public Object parseCentralMomentsAggregationWarmed()
    {
        return parseFunctionDefinitions(CentralMomentsAggregation.class);
    }

    @Benchmark
    public Object parseAndSpecializeCountAggregationWarmed()
    {
        ParametricAggregation aggregation = getOnlyElement(parseFunctionDefinitions(CountAggregation.class));
        return aggregation.specialize(COUNT_SIGNATURE, NO_FUNCTION_DEPENDENCIES);
    }

    @Benchmark
    public Object specializeCountAggregationWarmed(AggregationLifecycleData data)
    {
        return data.countAggregation.specialize(COUNT_SIGNATURE, NO_FUNCTION_DEPENDENCIES);
    }

    @Benchmark
    @BenchmarkMode(Mode.SingleShotTime)
    @Warmup(iterations = 0)
    @Measurement(iterations = 1)
    @Fork(5)
    public Object parseCountAggregationCold()
    {
        return parseFunctionDefinitions(CountAggregation.class);
    }

    @Benchmark
    @BenchmarkMode(Mode.SingleShotTime)
    @Warmup(iterations = 0)
    @Measurement(iterations = 1)
    @Fork(5)
    public Object parseVarianceAggregationCold()
    {
        return parseFunctionDefinitions(VarianceAggregation.class);
    }

    @Benchmark
    @BenchmarkMode(Mode.SingleShotTime)
    @Warmup(iterations = 0)
    @Measurement(iterations = 1)
    @Fork(5)
    public Object parseCentralMomentsAggregationCold()
    {
        return parseFunctionDefinitions(CentralMomentsAggregation.class);
    }

    @Benchmark
    @BenchmarkMode(Mode.SingleShotTime)
    @Warmup(iterations = 3)
    @Measurement(iterations = 5)
    @Fork(1)
    public Object createSystemFunctionBundleWarmed()
    {
        return createSystemFunctionBundle();
    }

    @Benchmark
    @BenchmarkMode(Mode.SingleShotTime)
    @Warmup(iterations = 0)
    @Measurement(iterations = 1)
    @Fork(5)
    public Object createSystemFunctionBundleCold()
    {
        return createSystemFunctionBundle();
    }

    private static Object createSystemFunctionBundle()
    {
        TypeOperators typeOperators = new TypeOperators();
        return SystemFunctionBundle.create(new FeaturesConfig(), typeOperators, new BlockTypeOperators(typeOperators), NodeVersion.UNKNOWN);
    }

    public static void main(String[] args)
            throws Exception
    {
        Benchmarks.benchmark(BenchmarkStateCompiler.class).run();
    }

    @State(Scope.Thread)
    public static class GenerationData
    {
        @Param({"1", "3", "5", "8", "11", "64", "256", "512"})
        public int fieldCount;

        private Class<? extends AccumulatorState> stateInterface;

        @Setup(Level.Trial)
        public void setup()
        {
            stateInterface = StateCompilerTestStateInterfaceGenerator.generateLongStateInterface(fieldCount);
        }
    }

    @State(Scope.Thread)
    public static class AggregationLifecycleData
    {
        private ParametricAggregation countAggregation;

        @Setup(Level.Trial)
        public void setup()
        {
            countAggregation = getOnlyElement(parseFunctionDefinitions(CountAggregation.class));
        }
    }

    @State(Scope.Thread)
    public static class AccessData
    {
        private AccumulatorStateFactory<AccessState> factory;
        private AccessState singleState;
        private AccessState groupedState;
        private GroupedAccumulatorState groupedAccumulatorState;
        private int groupId;

        @Setup(Level.Trial)
        public void setup()
        {
            factory = StateCompiler.generateStateFactory(AccessState.class);
            singleState = factory.createSingleState();
            groupedState = factory.createGroupedState();
            groupedAccumulatorState = (GroupedAccumulatorState) groupedState;
            groupedAccumulatorState.ensureCapacity(1024);
        }
    }

    public interface AccessState
            extends AccumulatorState
    {
        long getValue();

        void setValue(long value);
    }
}
