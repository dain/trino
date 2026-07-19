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
package io.trino.operator;

import io.trino.spi.block.DictionaryBlock;
import io.trino.spi.block.ValueBlock;
import io.trino.spi.type.TypeOperators;
import org.junit.jupiter.api.Test;

import static io.trino.block.BlockAssertions.createLongsBlock;
import static io.trino.operator.scalar.CombineHashFunction.getHash;
import static io.trino.spi.type.BigintType.BIGINT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestNullSafeHashCompiler
{
    private final TypeOperators typeOperators = new TypeOperators();

    @Test
    void testGeneratedClassShape()
    {
        NullSafeHash hash = NullSafeHashCompiler.compileNullSafeHash(BIGINT, typeOperators);

        assertThat(hash.getClass().getPackageName()).isEqualTo(NullSafeHashCompiler.class.getPackageName());
        assertThat(hash.getClass().isHidden()).isTrue();
        assertThat(hash).isInstanceOf(NullSafeHash.class);
    }

    @Test
    void testCompilerCacheOwnership()
    {
        NullSafeHashCompiler firstCompiler = new NullSafeHashCompiler(typeOperators);
        NullSafeHashCompiler secondCompiler = new NullSafeHashCompiler(typeOperators);

        assertThat(firstCompiler.compileHash(BIGINT)).isSameAs(firstCompiler.compileHash(BIGINT));
        assertThat(secondCompiler.compileHash(BIGINT)).isNotSameAs(firstCompiler.compileHash(BIGINT));
    }

    @Test
    void testScalarAndBatchedHashes()
    {
        NullSafeHash hash = NullSafeHashCompiler.compileNullSafeHash(BIGINT, typeOperators);
        ValueBlock block = createLongsBlock(11L, null, 33L, 44L);
        long[] expected = positions(hash, block, 0, 1, 2, 3);

        long[] hashes = new long[4];
        hash.hashBatched(block, hashes, 0, 4);
        assertThat(hashes).containsExactly(expected);

        long[] combined = {1, 2, 3, 4};
        hash.hashBatchedWithCombine(block, combined, 0, 4);
        assertThat(combined).containsExactly(
                getHash(1, expected[0]),
                getHash(2, expected[1]),
                getHash(3, expected[2]),
                getHash(4, expected[3]));

        long[] region = new long[2];
        hash.hashBatched(block, region, 1, 2);
        assertThat(region).containsExactly(expected[1], expected[2]);
    }

    @Test
    void testDictionaryHashesWithIdsOffset()
    {
        NullSafeHash hash = NullSafeHashCompiler.compileNullSafeHash(BIGINT, typeOperators);
        ValueBlock values = createLongsBlock(11L, null, 33L);
        DictionaryBlock dictionary = (DictionaryBlock) DictionaryBlock.create(6, values, new int[] {0, 2, 0, 1, 2, 1})
                .getRegion(1, 4);
        long[] expected = positions(hash, values, 2, 0, 1, 2);

        long[] hashes = new long[4];
        hash.hashBatchedDictionary(dictionary, hashes, 0, 4);
        assertThat(hashes).containsExactly(expected);

        long[] combined = {1, 2, 3, 4};
        hash.hashBatchedDictionaryWithCombine(dictionary, combined, 0, 4);
        assertThat(combined).containsExactly(
                getHash(1, expected[0]),
                getHash(2, expected[1]),
                getHash(3, expected[2]),
                getHash(4, expected[3]));
    }

    @Test
    void testBatchedBoundsChecksPrecedeAccess()
    {
        NullSafeHash hash = NullSafeHashCompiler.compileNullSafeHash(BIGINT, typeOperators);
        ValueBlock block = createLongsBlock(11L, 22L);

        assertThatThrownBy(() -> hash.hashBatched(block, new long[2], -1, 1))
                .isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> hash.hashBatched(block, new long[1], 0, 2))
                .isInstanceOf(IndexOutOfBoundsException.class);
    }

    private static long[] positions(NullSafeHash hash, ValueBlock block, int... positions)
    {
        long[] hashes = new long[positions.length];
        for (int index = 0; index < positions.length; index++) {
            hashes[index] = hash.hash(block, positions[index]);
        }
        return hashes;
    }
}
