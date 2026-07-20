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

import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.block;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.consumingAggregation;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(NANOSECONDS)
@Fork(1)
@Warmup(iterations = 5)
@Measurement(iterations = 10)
public class BenchmarkAccumulatorCompilerWindow
{
    @Param({"1", "2", "3", "4"})
    private int arguments;

    private WindowAccumulator windowAccumulator;
    private AccumulatorCompilerTestUtils.TestWindowIndex windowIndex;

    @Setup(Level.Trial)
    public void setup()
    {
        windowAccumulator = consumingAggregation(arguments).compileWindow().apply(ImmutableList.of());
        Block block = block(LongStream.range(0, 128).toArray());
        windowIndex = new AccumulatorCompilerTestUtils.TestWindowIndex(block);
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
        Benchmarks.benchmark(BenchmarkAccumulatorCompilerWindow.class).run();
    }
}
