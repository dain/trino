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

import com.google.common.collect.ImmutableList;
import io.trino.jmh.Benchmarks;
import io.trino.spi.Page;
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

import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.consumingAggregation;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.encodedPage;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.encodingShapes;
import static io.trino.operator.aggregation.BenchmarkAggregationLoopRealFunctions.aggregator;
import static io.trino.operator.aggregation.BenchmarkAggregationLoopRealFunctions.encodedBlock;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(NANOSECONDS)
@Fork(3)
@Warmup(iterations = 8)
@Measurement(iterations = 8)
public class BenchmarkAggregationLoopPolymorphism
{
    @State(Scope.Thread)
    public static class Synthetic
    {
        @Param({"1", "2", "3", "4"})
        private int arguments;

        @Param({"false", "true"})
        private boolean specialized;

        @Param("1024")
        private int positions;

        private Accumulator accumulator;
        private AggregationMask mask;
        private Page[] pages;
        private int pageIndex;

        @Setup(Level.Trial)
        public void setup()
        {
            accumulator = consumingAggregation(arguments).compile(specialized).createAccumulator(ImmutableList.of());
            mask = AggregationMask.createSelectAll(positions);
            String[] shapes = encodingShapes(arguments);
            pages = new Page[shapes.length];
            for (int index = 0; index < shapes.length; index++) {
                pages[index] = encodedPage(shapes[index], positions);
            }
        }

        private Page nextPage()
        {
            Page page = pages[pageIndex++];
            if (pageIndex == pages.length) {
                pageIndex = 0;
            }
            return page;
        }
    }

    @State(Scope.Thread)
    public static class RealSingleInput
    {
        @Param({"sum", "avg"})
        private String function;

        @Param({"false", "true"})
        private boolean specialized;

        @Param("1024")
        private int positions;

        private Aggregator aggregator;
        private Page[] pages;
        private int pageIndex;

        @Setup(Level.Trial)
        public void setup()
        {
            aggregator = aggregator(function, new Type[] {BIGINT}, specialized);
            pages = new Page[] {
                    new Page(encodedBlock(BIGINT, 'V', positions, 0)),
                    new Page(encodedBlock(BIGINT, 'D', positions, 0)),
                    new Page(encodedBlock(BIGINT, 'R', positions, 0)),
            };
        }

        private Page nextPage()
        {
            Page page = pages[pageIndex++];
            if (pageIndex == pages.length) {
                pageIndex = 0;
            }
            return page;
        }
    }

    @State(Scope.Thread)
    public static class RealTwoInput
    {
        @Param({"false", "true"})
        private boolean specialized;

        @Param("1024")
        private int positions;

        private Aggregator aggregator;
        private Page[] pages;
        private int pageIndex;

        @Setup(Level.Trial)
        public void setup()
        {
            aggregator = aggregator("corr", new Type[] {DOUBLE, DOUBLE}, specialized);
            String[] shapes = encodingShapes(2);
            pages = new Page[shapes.length];
            for (int index = 0; index < shapes.length; index++) {
                String shape = shapes[index];
                pages[index] = new Page(
                        encodedBlock(DOUBLE, shape.charAt(0), positions, 0),
                        encodedBlock(DOUBLE, shape.charAt(1), positions, 1));
            }
        }

        private Page nextPage()
        {
            Page page = pages[pageIndex++];
            if (pageIndex == pages.length) {
                pageIndex = 0;
            }
            return page;
        }
    }

    @Benchmark
    public Accumulator synthetic(Synthetic state)
    {
        state.accumulator.addInput(state.nextPage(), state.mask);
        return state.accumulator;
    }

    @Benchmark
    public Aggregator realSingleInput(RealSingleInput state)
    {
        state.aggregator.processPage(state.nextPage());
        return state.aggregator;
    }

    @Benchmark
    public Aggregator realTwoInput(RealTwoInput state)
    {
        state.aggregator.processPage(state.nextPage());
        return state.aggregator;
    }

    public static void main(String[] args)
            throws Exception
    {
        Benchmarks.benchmark(BenchmarkAggregationLoopPolymorphism.class).run();
    }
}
