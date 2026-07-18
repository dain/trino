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
import io.trino.spi.block.BitArrayBlock;
import io.trino.spi.block.Bitmap;
import io.trino.spi.block.Block;
import io.trino.spi.block.DictionaryBlock;
import io.trino.spi.block.RunLengthEncodedBlock;
import io.trino.spi.block.ShortArrayBlock;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Optional;
import java.util.stream.IntStream;

import static io.trino.operator.aggregation.AggregationMaskCompiler.WideAggregationMaskState;
import static io.trino.operator.aggregation.AggregationMaskCompiler.generateAggregationMaskBuilder;
import static io.trino.spi.block.Bitmap.set;
import static io.trino.spi.block.Bitmap.wordsForBits;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestAggregationMaskCompilerWide
{
    private static final int CHANNEL_COUNT = 512;
    private static final int POSITION_COUNT = 5;

    @Test
    void testWideGeneratedClassIsHidden()
            throws ReflectiveOperationException
    {
        AggregationMaskBuilder maskBuilder = createMaskBuilder();

        assertThat(maskBuilder.getClass().isHidden()).isTrue();
        assertThat(maskBuilder.getClass().getPackageName()).isEqualTo(AggregationMaskCompiler.class.getPackageName());
    }

    @Test
    void testWideMaskSemanticsAndReuse()
            throws ReflectiveOperationException
    {
        AggregationMaskBuilder maskBuilder = createMaskBuilder();
        Block noNulls = new ShortArrayBlock(POSITION_COUNT, Optional.empty(), new short[POSITION_COUNT]);
        Block[] blocks = new Block[CHANNEL_COUNT];
        Arrays.fill(blocks, noNulls);

        blocks[257] = new ShortArrayBlock(POSITION_COUNT, Optional.of(validity(false, true, false, true, false)), new short[POSITION_COUNT]);
        Page page = new Page(POSITION_COUNT, blocks);
        assertSelectedPositions(maskBuilder.buildAggregationMask(page, Optional.empty()), 0, 2, 4);

        BitArrayBlock scalarMask = new BitArrayBlock(POSITION_COUNT, Optional.empty(), bits(true, true, true, false, false));
        assertSelectedPositions(maskBuilder.buildAggregationMask(page, Optional.of(scalarMask)), 0, 2);

        BitArrayBlock dictionaryValues = new BitArrayBlock(2, Optional.empty(), bits(true, false));
        Block dictionaryMask = DictionaryBlock.create(POSITION_COUNT, dictionaryValues, new int[] {0, 0, 1, 0, 1});
        assertSelectedPositions(maskBuilder.buildAggregationMask(page, Optional.of(dictionaryMask)), 0);

        Block nullableDictionary = DictionaryBlock.create(
                POSITION_COUNT,
                new ShortArrayBlock(2, Optional.of(validity(false, true)), new short[2]),
                new int[] {0, 1, 0, 1, 0});
        blocks[257] = nullableDictionary;
        assertSelectedPositions(maskBuilder.buildAggregationMask(new Page(POSITION_COUNT, blocks), Optional.empty()), 0, 2, 4);

        blocks[300] = RunLengthEncodedBlock.create(
                new ShortArrayBlock(1, Optional.of(validity(true)), new short[1]),
                POSITION_COUNT);
        assertThat(maskBuilder.buildAggregationMask(new Page(POSITION_COUNT, blocks), Optional.empty()).isSelectNone()).isTrue();

        Arrays.fill(blocks, noNulls);
        assertThat(maskBuilder.buildAggregationMask(new Page(POSITION_COUNT, blocks), Optional.empty()).isSelectAll()).isTrue();
    }

    @Test
    void testWideChannelsAreOwnedByGeneratedBuilder()
            throws ReflectiveOperationException
    {
        int[] channels = IntStream.range(0, CHANNEL_COUNT).toArray();
        var constructor = generateAggregationMaskBuilder(channels);
        Arrays.fill(channels, Integer.MAX_VALUE);

        Block noNulls = new ShortArrayBlock(POSITION_COUNT, Optional.empty(), new short[POSITION_COUNT]);
        Block[] blocks = new Block[CHANNEL_COUNT];
        Arrays.fill(blocks, noNulls);

        assertThat(constructor.newInstance().buildAggregationMask(new Page(POSITION_COUNT, blocks), Optional.empty()).isSelectAll()).isTrue();
    }

    @Test
    void testWideScratchClearedAfterEarlyReturnAndFailure()
            throws ReflectiveOperationException
    {
        WideAggregationMaskState state = new WideAggregationMaskState(new int[] {1});
        var validitiesField = Arrays.stream(WideAggregationMaskState.class.getDeclaredFields())
                .filter(field -> field.getType() == Bitmap[].class)
                .findFirst()
                .orElseThrow();
        assertThat(validitiesField.trySetAccessible()).isTrue();
        Bitmap[] validities = (Bitmap[]) validitiesField.get(state);

        validities[0] = new Bitmap(new long[] {1}, 0, 1);
        assertThat(state.buildAggregationMask(new Page(0), Optional.empty()).isSelectNone()).isTrue();
        assertThat(validities).containsOnlyNulls();

        validities[0] = new Bitmap(new long[] {1}, 0, 1);
        Page missingRequiredChannel = new Page(1, new ShortArrayBlock(1, Optional.empty(), new short[1]));
        assertThatThrownBy(() -> state.buildAggregationMask(missingRequiredChannel, Optional.empty()))
                .isInstanceOf(IndexOutOfBoundsException.class);
        assertThat(validities).containsOnlyNulls();
    }

    private static AggregationMaskBuilder createMaskBuilder()
            throws ReflectiveOperationException
    {
        return generateAggregationMaskBuilder(IntStream.range(0, CHANNEL_COUNT).toArray()).newInstance();
    }

    private static void assertSelectedPositions(AggregationMask mask, int... positions)
    {
        assertThat(mask.getSelectedPositionCount()).isEqualTo(positions.length);
        assertThat(mask.getSelectedPositions()).startsWith(positions);
    }

    private static long[] validity(boolean... nulls)
    {
        long[] validity = new long[wordsForBits(nulls.length)];
        for (int position = 0; position < nulls.length; position++) {
            if (!nulls[position]) {
                set(validity, 0, position);
            }
        }
        return validity;
    }

    private static long[] bits(boolean... values)
    {
        long[] bits = new long[wordsForBits(values.length)];
        for (int position = 0; position < values.length; position++) {
            if (values[position]) {
                set(bits, 0, position);
            }
        }
        return bits;
    }
}
