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

import java.util.Arrays;

import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.consumingAggregation;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.encodedPage;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(NANOSECONDS)
@Fork(3)
@Warmup(iterations = 8)
@Measurement(iterations = 8)
public class BenchmarkAggregationLoopSpecialization
{
    @Param({"V", "D", "R", "VV", "VD", "VR", "DV", "DD", "DR", "RV", "RD", "RR"})
    private String shape;

    @Param({"false", "true"})
    private boolean specialized;

    @Param("1024")
    private int positions;

    @Param({"ALL", "SELECTED", "GROUPED"})
    private String path;

    private Accumulator accumulator;
    private GroupedAccumulator groupedAccumulator;
    private Page page;
    private AggregationMask mask;
    private int[] groupIds;

    @Setup(Level.Trial)
    public void setup()
    {
        AccumulatorFactory factory = consumingAggregation(shape.length()).compile(specialized);
        accumulator = factory.createAccumulator(ImmutableList.of());
        groupedAccumulator = factory.createGroupedAccumulator(ImmutableList.of());
        groupedAccumulator.setGroupCount(16);
        page = encodedPage(shape, positions);
        mask = switch (path) {
            case "ALL", "GROUPED" -> AggregationMask.createSelectAll(positions);
            case "SELECTED" -> AggregationMask.createSelectedPositions(
                    positions,
                    java.util.stream.IntStream.range(0, positions).filter(position -> position % 8 == 0).toArray(),
                    (positions + 7) / 8);
            default -> throw new IllegalArgumentException(path);
        };
        groupIds = new int[positions];
        Arrays.setAll(groupIds, position -> position % 16);
    }

    @Benchmark
    public Object addInput()
    {
        if (path.equals("GROUPED")) {
            groupedAccumulator.addInput(groupIds, page, mask);
            return groupedAccumulator;
        }
        accumulator.addInput(page, mask);
        return accumulator;
    }

    public static void main(String[] args)
            throws Exception
    {
        Benchmarks.benchmark(BenchmarkAggregationLoopSpecialization.class).run();
    }
}
