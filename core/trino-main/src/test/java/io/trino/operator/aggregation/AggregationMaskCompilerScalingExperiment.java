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

import io.trino.spi.Page;
import io.trino.spi.block.Block;
import io.trino.spi.block.ShortArrayBlock;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import static io.trino.operator.aggregation.AggregationMaskCompiler.generateAggregationMaskBuilder;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.assertj.core.api.Assertions.assertThat;

public final class AggregationMaskCompilerScalingExperiment
{
    private AggregationMaskCompilerScalingExperiment() {}

    public static void main(String[] args)
    {
        if (args.length > 0) {
            Arrays.stream(args)
                    .mapToInt(Integer::parseInt)
                    .forEach(AggregationMaskCompilerScalingExperiment::verifyMaskBuilder);
            return;
        }

        verifyMaskBuilder(0);
        for (int channelCount = 1; channelCount <= 2048; channelCount *= 2) {
            verifyMaskBuilder(channelCount);
        }
    }

    private static void verifyMaskBuilder(int channelCount)
    {
        List<Measurement> measurements = new ArrayList<>();
        int[] channels = IntStream.range(0, channelCount).toArray();
        Constructor<? extends AggregationMaskBuilder> constructor = measure(
                Stage.GENERATE,
                channelCount,
                measurements,
                () -> generateAggregationMaskBuilder(channels));
        AggregationMaskBuilder maskBuilder = measure(Stage.INSTANTIATE, channelCount, measurements, constructor::newInstance);

        Block valueBlock = new ShortArrayBlock(1, Optional.empty(), new short[1]);
        Block[] blocks = new Block[channelCount];
        Arrays.fill(blocks, valueBlock);
        measure(Stage.FIRST_ACCESS, channelCount, measurements, () -> {
            AggregationMask mask = maskBuilder.buildAggregationMask(new Page(1, blocks), Optional.empty());
            assertThat(mask.isSelectAll()).isTrue();
            assertThat(mask.getSelectedPositionCount()).isEqualTo(1);
            return mask;
        });

        System.out.printf("PASS channelCount=%s %s%n", channelCount, measurements);
    }

    private static <T> T measure(Stage stage, int channelCount, List<Measurement> measurements, CheckedSupplier<T> supplier)
    {
        long start = System.nanoTime();
        try {
            T result = supplier.get();
            measurements.add(new Measurement(stage, NANOSECONDS.toMicros(System.nanoTime() - start)));
            return result;
        }
        catch (Throwable failure) {
            long elapsedMicros = NANOSECONDS.toMicros(System.nanoTime() - start);
            throw new AssertionError("FAIL stage=%s channelCount=%s elapsedMicros=%s failure=%s message=%s"
                    .formatted(stage, channelCount, elapsedMicros, failure.getClass().getName(), failure.getMessage()), failure);
        }
    }

    private record Measurement(Stage stage, long elapsedMicros) {}

    private enum Stage
    {
        GENERATE,
        INSTANTIATE,
        FIRST_ACCESS,
    }

    @FunctionalInterface
    private interface CheckedSupplier<T>
    {
        T get()
                throws Throwable;
    }
}
