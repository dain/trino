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
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Optional;
import java.util.stream.IntStream;

import static io.trino.operator.aggregation.AggregationMaskCompiler.generateAggregationMaskBuilder;
import static org.assertj.core.api.Assertions.assertThat;

public class TestAggregationMaskCompilerScaling
{
    private static final int[] CHANNEL_COUNTS = {0, 1, 8, 32, 64, 65, 128, 256, 512};

    @Test
    public void testGeometricScalingFloor()
    {
        for (int channelCount : CHANNEL_COUNTS) {
            verifyMaskBuilder(channelCount);
        }
    }

    private static void verifyMaskBuilder(int channelCount)
    {
        int[] channels = IntStream.range(0, channelCount).toArray();
        var constructor = runStage(Stage.GENERATE, channelCount, () -> generateAggregationMaskBuilder(channels));
        AggregationMaskBuilder maskBuilder = runStage(Stage.INSTANTIATE, channelCount, constructor::newInstance);

        Block valueBlock = new ShortArrayBlock(1, Optional.empty(), new short[1]);
        Block[] blocks = new Block[channelCount];
        Arrays.fill(blocks, valueBlock);
        AggregationMask mask = runStage(Stage.FIRST_ACCESS, channelCount, () -> maskBuilder.buildAggregationMask(new Page(1, blocks), Optional.empty()));

        assertThat(mask.isSelectAll()).isTrue();
        assertThat(mask.getSelectedPositionCount()).isEqualTo(1);
    }

    private static <T> T runStage(Stage stage, int channelCount, CheckedSupplier<T> supplier)
    {
        try {
            return supplier.get();
        }
        catch (Throwable failure) {
            throw new AssertionError("AggregationMaskCompiler scaling failure: stage=%s, channelCount=%s, failure=%s, message=%s"
                    .formatted(stage, channelCount, failure.getClass().getName(), failure.getMessage()), failure);
        }
    }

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
