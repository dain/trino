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

import java.util.stream.LongStream;

import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.consumingAggregation;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.mixedPage;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.page;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(NANOSECONDS)
@Fork(1)
@Warmup(iterations = 5)
@Measurement(iterations = 10)
public class BenchmarkAccumulatorCompiler
{
    @Param({"1", "2", "3", "4"})
    private int arguments;

    @Param({"value", "mixed"})
    private String encoding;

    private Accumulator specializedAccumulator;
    private Accumulator genericAccumulator;
    private Accumulator specializedSelectedAccumulator;
    private Accumulator genericSelectedAccumulator;
    private Accumulator specializedNoneAccumulator;
    private Accumulator genericNoneAccumulator;
    private GroupedAccumulator specializedGroupedAccumulator;
    private GroupedAccumulator genericGroupedAccumulator;
    private Page page;
    private AggregationMask mask;
    private AggregationMask selectedMask;
    private AggregationMask noneMask;
    private int[] groupIds;

    @Setup(Level.Trial)
    public void setup()
    {
        AccumulatorCompilerTestUtils.TestAggregation aggregation = consumingAggregation(arguments);
        AccumulatorFactory specializedFactory = aggregation.compile(true);
        AccumulatorFactory genericFactory = aggregation.compile(false);
        specializedAccumulator = specializedFactory.createAccumulator(ImmutableList.of());
        genericAccumulator = genericFactory.createAccumulator(ImmutableList.of());
        specializedSelectedAccumulator = specializedFactory.createAccumulator(ImmutableList.of());
        genericSelectedAccumulator = genericFactory.createAccumulator(ImmutableList.of());
        specializedNoneAccumulator = specializedFactory.createAccumulator(ImmutableList.of());
        genericNoneAccumulator = genericFactory.createAccumulator(ImmutableList.of());
        specializedGroupedAccumulator = specializedFactory.createGroupedAccumulator(ImmutableList.of());
        specializedGroupedAccumulator.setGroupCount(4);
        genericGroupedAccumulator = genericFactory.createGroupedAccumulator(ImmutableList.of());
        genericGroupedAccumulator.setGroupCount(4);

        long[] values = LongStream.range(0, 128).toArray();
        page = switch (encoding) {
            case "value" -> page(arguments, values);
            case "mixed" -> mixedPage(arguments, values.length);
            default -> throw new IllegalArgumentException(encoding);
        };
        mask = AggregationMask.createSelectAll(values.length);
        selectedMask = AggregationMask.createSelectedPositions(values.length, new int[] {1, 7, 31, 63, 95, 127}, 6);
        noneMask = AggregationMask.createSelectNone(values.length);
        groupIds = new int[values.length];
        for (int position = 0; position < groupIds.length; position++) {
            groupIds[position] = position % 4;
        }
    }

    @Benchmark
    public Accumulator addInputSpecialized()
    {
        specializedAccumulator.addInput(page, mask);
        return specializedAccumulator;
    }

    @Benchmark
    public Accumulator addInputGeneric()
    {
        genericAccumulator.addInput(page, mask);
        return genericAccumulator;
    }

    @Benchmark
    public Accumulator addInputSelectedSpecialized()
    {
        specializedSelectedAccumulator.addInput(page, selectedMask);
        return specializedSelectedAccumulator;
    }

    @Benchmark
    public Accumulator addInputSelectedGeneric()
    {
        genericSelectedAccumulator.addInput(page, selectedMask);
        return genericSelectedAccumulator;
    }

    @Benchmark
    public Accumulator addInputNoneSpecialized()
    {
        specializedNoneAccumulator.addInput(page, noneMask);
        return specializedNoneAccumulator;
    }

    @Benchmark
    public Accumulator addInputNoneGeneric()
    {
        genericNoneAccumulator.addInput(page, noneMask);
        return genericNoneAccumulator;
    }

    @Benchmark
    public GroupedAccumulator addInputGroupedSpecialized()
    {
        specializedGroupedAccumulator.addInput(groupIds, page, mask);
        return specializedGroupedAccumulator;
    }

    @Benchmark
    public GroupedAccumulator addInputGroupedGeneric()
    {
        genericGroupedAccumulator.addInput(groupIds, page, mask);
        return genericGroupedAccumulator;
    }

    public static void main(String[] args)
            throws Exception
    {
        Benchmarks.benchmark(BenchmarkAccumulatorCompiler.class).run();
    }
}
