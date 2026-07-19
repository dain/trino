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
package io.trino.operator.aggregation;

import io.trino.jmh.Benchmarks;
import io.trino.metadata.TestingFunctionResolution;
import io.trino.operator.AggregationMetrics;
import io.trino.spi.Page;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.block.DictionaryBlock;
import io.trino.spi.block.RunLengthEncodedBlock;
import io.trino.spi.block.ValueBlock;
import io.trino.spi.type.Type;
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

import java.util.OptionalInt;
import java.util.stream.IntStream;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.sql.analyzer.TypeDescriptorProvider.fromTypes;
import static io.trino.sql.planner.plan.AggregationNode.Step.SINGLE;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(NANOSECONDS)
@Fork(3)
@Warmup(iterations = 8)
@Measurement(iterations = 8)
public class BenchmarkAggregationLoopRealFunctions
{
    private static final TestingFunctionResolution FUNCTION_RESOLUTION = new TestingFunctionResolution();

    @State(Scope.Thread)
    public static class SingleInput
    {
        @Param({"sum", "avg"})
        private String function;

        @Param({"V", "D", "R"})
        private String shape;

        @Param({"false", "true"})
        private boolean specialized;

        @Param("1024")
        private int positions;

        private Aggregator aggregator;
        private Page page;

        @Setup(Level.Trial)
        public void setup()
        {
            aggregator = aggregator(function, new Type[] {BIGINT}, specialized);
            page = new Page(encodedBlock(BIGINT, shape.charAt(0), positions, 0));
        }
    }

    @State(Scope.Thread)
    public static class TwoInput
    {
        @Param({"VV", "VD", "VR", "DV", "DD", "DR", "RV", "RD", "RR"})
        private String shape;

        @Param({"false", "true"})
        private boolean specialized;

        @Param("1024")
        private int positions;

        private Aggregator aggregator;
        private Page page;

        @Setup(Level.Trial)
        public void setup()
        {
            aggregator = aggregator("corr", new Type[] {DOUBLE, DOUBLE}, specialized);
            page = new Page(
                    encodedBlock(DOUBLE, shape.charAt(0), positions, 0),
                    encodedBlock(DOUBLE, shape.charAt(1), positions, 1));
        }
    }

    @Benchmark
    public Aggregator singleInput(SingleInput state)
    {
        state.aggregator.processPage(state.page);
        return state.aggregator;
    }

    @Benchmark
    public Aggregator twoInput(TwoInput state)
    {
        state.aggregator.processPage(state.page);
        return state.aggregator;
    }

    static Aggregator aggregator(String name, Type[] types, boolean specialized)
    {
        TestingAggregationFunction function = FUNCTION_RESOLUTION.getAggregateFunction(name, fromTypes(types), specialized);
        return function.createAggregatorFactory(
                        SINGLE,
                        IntStream.range(0, types.length).boxed().collect(toImmutableList()),
                        OptionalInt.empty())
                .createAggregator(new AggregationMetrics());
    }

    static Block encodedBlock(Type type, char encoding, int positions, int channel)
    {
        BlockBuilder builder = type.equals(BIGINT)
                ? BIGINT.createFixedSizeBlockBuilder(positions)
                : DOUBLE.createFixedSizeBlockBuilder(positions);
        for (int position = 0; position < positions; position++) {
            long value = ((channel + 1) * 1_000L) + position + 1;
            if (type.equals(BIGINT)) {
                BIGINT.writeLong(builder, value);
            }
            else {
                DOUBLE.writeDouble(builder, value * 0.5);
            }
        }
        ValueBlock values = builder.build().getUnderlyingValueBlock();
        return switch (encoding) {
            case 'V' -> values;
            case 'D' -> DictionaryBlock.create(positions, values, IntStream.range(0, positions).map(position -> positions - position - 1).toArray());
            case 'R' -> RunLengthEncodedBlock.create(values.getSingleValueBlock(positions / 2), positions);
            default -> throw new IllegalArgumentException("Unsupported block encoding: " + encoding);
        };
    }

    public static void main(String[] args)
            throws Exception
    {
        Benchmarks.benchmark(BenchmarkAggregationLoopRealFunctions.class).run();
    }
}
