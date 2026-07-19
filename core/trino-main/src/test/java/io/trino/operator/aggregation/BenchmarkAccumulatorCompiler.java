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
import io.trino.spi.block.Block;
import io.trino.spi.function.WindowAccumulator;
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

import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.aggregation;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.block;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.eightArgumentAggregation;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.mixedEightArgumentPage;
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
    @Param({"1", "2", "4", "5"})
    private int arguments;

    private AccumulatorCompilerTestUtils.TestAggregation aggregation;
    private AccumulatorFactory specializedFactory;
    private AccumulatorFactory genericFactory;
    private Accumulator specializedAccumulator;
    private Accumulator genericAccumulator;
    private Accumulator wideAccumulator;
    private GroupedAccumulator groupedAccumulator;
    private WindowAccumulator windowAccumulator;
    private Page page;
    private Page widePage;
    private Page wideValuePage;
    private AggregationMask mask;
    private int[] groupIds;
    private AccumulatorCompilerTestUtils.TestWindowIndex windowIndex;

    @Setup(Level.Trial)
    public void setup()
    {
        aggregation = aggregation(arguments);
        specializedFactory = aggregation.compile(true);
        genericFactory = aggregation.compile(false);
        specializedAccumulator = specializedFactory.createAccumulator(ImmutableList.of());
        genericAccumulator = genericFactory.createAccumulator(ImmutableList.of());
        wideAccumulator = eightArgumentAggregation().compile(true).createAccumulator(ImmutableList.of());
        groupedAccumulator = specializedFactory.createGroupedAccumulator(ImmutableList.of());
        groupedAccumulator.setGroupCount(4);
        windowAccumulator = aggregation.compileWindow().apply(ImmutableList.of());

        long[] values = LongStream.range(0, 128).toArray();
        page = page(arguments, values);
        widePage = mixedEightArgumentPage(values.length);
        wideValuePage = page(8, values);
        mask = AggregationMask.createSelectAll(values.length);
        groupIds = new int[values.length];
        for (int position = 0; position < groupIds.length; position++) {
            groupIds[position] = position % 4;
        }
        Block block = block(values);
        windowIndex = new AccumulatorCompilerTestUtils.TestWindowIndex(block);
    }

    @Benchmark
    public AccumulatorFactory generateFactory()
    {
        return aggregation.compile(true);
    }

    @Benchmark
    public Accumulator construct()
    {
        return specializedFactory.createAccumulator(ImmutableList.of());
    }

    @Benchmark
    public Accumulator copy()
    {
        return specializedAccumulator.copy();
    }

    @Benchmark
    public Accumulator addInputConfigured()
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
    public Accumulator addInputWideMixed()
    {
        wideAccumulator.addInput(widePage, mask);
        return wideAccumulator;
    }

    @Benchmark
    public Accumulator addInputWideValue()
    {
        wideAccumulator.addInput(wideValuePage, mask);
        return wideAccumulator;
    }

    @Benchmark
    public GroupedAccumulator addInputGrouped()
    {
        groupedAccumulator.addInput(groupIds, page, mask);
        return groupedAccumulator;
    }

    @Benchmark
    public WindowAccumulator addInputWindow()
    {
        windowAccumulator.addInput(windowIndex, 0, 127);
        return windowAccumulator;
    }

    public static void main(String[] args)
            throws Exception
    {
        Benchmarks.benchmark(BenchmarkAccumulatorCompiler.class).run();
    }
}
