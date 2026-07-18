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
package io.trino.sql.gen;

import io.trino.operator.PageWithPositionComparator;
import io.trino.operator.PagesIndex;
import io.trino.operator.PagesIndexComparator;
import io.trino.operator.SimplePageWithPositionComparator;
import io.trino.operator.SimplePagesIndexComparator;
import io.trino.spi.Page;
import io.trino.spi.block.Block;
import io.trino.spi.block.LongArrayBlock;
import io.trino.spi.connector.SortOrder;
import io.trino.spi.type.Type;
import io.trino.spi.type.TypeOperators;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import static io.trino.spi.connector.SortOrder.ASC_NULLS_FIRST;
import static io.trino.spi.type.BigintType.BIGINT;
import static org.assertj.core.api.Assertions.assertThat;

public class TestOrderingCompilerScaling
{
    private static final int[] SORT_KEY_COUNTS = {0, 1, 8, 32, 64, 128, 256, 257, 512, 1024};

    @Test
    public void testGeometricScalingFloor()
    {
        for (int sortKeyCount : SORT_KEY_COUNTS) {
            verifyComparators(sortKeyCount);
        }
    }

    static void verifyComparators(int sortKeyCount)
    {
        OrderingCompiler compiler = new OrderingCompiler(new TypeOperators());
        List<Type> types = java.util.Collections.nCopies(sortKeyCount, BIGINT);
        List<Integer> channels = IntStream.range(0, sortKeyCount).boxed().toList();
        List<SortOrder> orders = java.util.Collections.nCopies(sortKeyCount, ASC_NULLS_FIRST);

        PagesIndexComparator pagesIndexComparator = runStage(Stage.GENERATE_PAGES_INDEX, sortKeyCount, () -> {
            PagesIndexComparator comparator = compiler.internalCompilePagesIndexOrdering(types, channels, orders).getComparator();
            assertThat(comparator).isNotInstanceOf(SimplePagesIndexComparator.class);
            return comparator;
        });
        PageWithPositionComparator pageComparator = runStage(Stage.GENERATE_PAGE, sortKeyCount, () -> {
            PageWithPositionComparator comparator = compiler.compilePageWithPositionComparator(types, channels, orders);
            assertThat(comparator).isNotInstanceOf(SimplePageWithPositionComparator.class);
            return comparator;
        });
        assertThat(pagesIndexComparator.getClass().isHidden()).isTrue();
        assertThat(pageComparator.getClass().isHidden()).isTrue();

        Block equalBlock = new LongArrayBlock(2, Optional.empty(), new long[] {1, 1});
        Block[] blocks = new Block[sortKeyCount];
        Arrays.fill(blocks, equalBlock);
        if (sortKeyCount > 0) {
            blocks[sortKeyCount - 1] = new LongArrayBlock(2, Optional.empty(), new long[] {1, 2});
        }
        Page page = new Page(2, blocks);
        PagesIndex pagesIndex = new PagesIndex.TestingFactory(true).newPagesIndex(types, 2);
        pagesIndex.addPage(page);

        int expectedComparison = sortKeyCount == 0 ? 0 : -1;
        assertThat(runStage(Stage.FIRST_PAGES_INDEX_ACCESS, sortKeyCount, () -> pagesIndexComparator.compareTo(pagesIndex, 0, 1)))
                .isEqualTo(expectedComparison);
        assertThat(runStage(Stage.FIRST_PAGE_ACCESS, sortKeyCount, () -> pageComparator.compareTo(page, 0, page, 1)))
                .isEqualTo(expectedComparison);
    }

    private static <T> T runStage(Stage stage, int sortKeyCount, CheckedSupplier<T> supplier)
    {
        try {
            return supplier.get();
        }
        catch (Throwable failure) {
            throw new AssertionError("OrderingCompiler scaling failure: stage=%s, sortKeyCount=%s, failure=%s, message=%s"
                    .formatted(stage, sortKeyCount, failure.getClass().getName(), failure.getMessage()), failure);
        }
    }

    private enum Stage
    {
        GENERATE_PAGES_INDEX,
        GENERATE_PAGE,
        FIRST_PAGES_INDEX_ACCESS,
        FIRST_PAGE_ACCESS,
    }

    @FunctionalInterface
    private interface CheckedSupplier<T>
    {
        T get()
                throws Throwable;
    }
}
