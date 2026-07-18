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
import io.trino.spi.Page;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.connector.SortOrder;
import io.trino.spi.type.TypeOperators;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static io.trino.spi.connector.SortOrder.ASC_NULLS_FIRST;
import static io.trino.spi.connector.SortOrder.ASC_NULLS_LAST;
import static io.trino.spi.connector.SortOrder.DESC_NULLS_FIRST;
import static io.trino.spi.type.BigintType.BIGINT;
import static org.assertj.core.api.Assertions.assertThat;

class TestOrderingCompiler
{
    private static final TypeOperators TYPE_OPERATORS = new TypeOperators();

    @Test
    void testSingleKeySortOrdersAndNulls()
    {
        Page page = new Page(longBlock(null, 1L, 2L));
        for (SortOrder sortOrder : SortOrder.values()) {
            OrderingCompiler compiler = new OrderingCompiler(TYPE_OPERATORS);
            PageWithPositionComparator pageComparator = compiler.compilePageWithPositionComparator(
                    List.of(BIGINT),
                    List.of(0),
                    List.of(sortOrder));
            PagesIndexComparator pagesIndexComparator = compiler.internalCompilePagesIndexOrdering(
                            List.of(BIGINT),
                            List.of(0),
                            List.of(sortOrder))
                    .getComparator();
            PagesIndex pagesIndex = pagesIndex(page);

            int expectedNullToValue = sortOrder.isNullsFirst() ? -1 : 1;
            int expectedOneToTwo = sortOrder.isAscending() ? -1 : 1;
            assertComparison(pageComparator.compareTo(page, 0, page, 1), expectedNullToValue);
            assertComparison(pageComparator.compareTo(page, 1, page, 2), expectedOneToTwo);
            assertComparison(pageComparator.compareTo(page, 1, page, 1), 0);
            assertComparison(pagesIndexComparator.compareTo(pagesIndex, 0, 1), expectedNullToValue);
            assertComparison(pagesIndexComparator.compareTo(pagesIndex, 1, 2), expectedOneToTwo);
            assertComparison(pagesIndexComparator.compareTo(pagesIndex, 1, 1), 0);
        }
    }

    @Test
    void testMultipleKeysAndChannelOrder()
    {
        Page page = new Page(
                longBlock(10L, 20L, 10L),
                longBlock(7L, 7L, 8L));
        OrderingCompiler compiler = new OrderingCompiler(TYPE_OPERATORS);
        List<Integer> sortChannels = List.of(1, 0);
        List<SortOrder> sortOrders = List.of(ASC_NULLS_LAST, DESC_NULLS_FIRST);
        PageWithPositionComparator pageComparator = compiler.compilePageWithPositionComparator(
                List.of(BIGINT, BIGINT),
                sortChannels,
                sortOrders);
        PagesIndexComparator pagesIndexComparator = compiler.internalCompilePagesIndexOrdering(
                        List.of(BIGINT, BIGINT),
                        sortChannels,
                        sortOrders)
                .getComparator();
        PagesIndex pagesIndex = pagesIndex(page);

        assertComparison(pageComparator.compareTo(page, 0, page, 1), 1);
        assertComparison(pageComparator.compareTo(page, 1, page, 2), -1);
        assertComparison(pagesIndexComparator.compareTo(pagesIndex, 0, 1), 1);
        assertComparison(pagesIndexComparator.compareTo(pagesIndex, 1, 2), -1);
    }

    @Test
    void testEmptyOrdering()
    {
        OrderingCompiler compiler = new OrderingCompiler(TYPE_OPERATORS);
        Page page = new Page(1);

        assertThat(compiler.compilePageWithPositionComparator(List.of(), List.of(), List.of())
                .compareTo(page, 0, page, 0)).isZero();
        assertThat(compiler.internalCompilePagesIndexOrdering(List.of(), List.of(), List.of())
                .getComparator()
                .compareTo(pagesIndex(page), 0, 0)).isZero();
    }

    @Test
    void testGeneratedComparatorsAreHidden()
    {
        OrderingCompiler compiler = new OrderingCompiler(TYPE_OPERATORS);
        PageWithPositionComparator pageComparator = compiler.compilePageWithPositionComparator(
                List.of(BIGINT),
                List.of(0),
                List.of(ASC_NULLS_FIRST));
        PagesIndexComparator pagesIndexComparator = compiler.internalCompilePagesIndexOrdering(
                        List.of(BIGINT),
                        List.of(0),
                        List.of(ASC_NULLS_FIRST))
                .getComparator();

        assertThat(pageComparator.getClass().isHidden()).isTrue();
        assertThat(pageComparator.getClass().getPackageName()).isEqualTo(OrderingCompiler.class.getPackageName());
        assertThat(pagesIndexComparator.getClass().isHidden()).isTrue();
        assertThat(pagesIndexComparator.getClass().getPackageName()).isEqualTo(OrderingCompiler.class.getPackageName());
    }

    @Test
    void testCachesOwnKeysAndReuseGeneratedInstances()
    {
        OrderingCompiler compiler = new OrderingCompiler(TYPE_OPERATORS);
        List<io.trino.spi.type.Type> types = new ArrayList<>(List.of(BIGINT));
        List<Integer> channels = new ArrayList<>(List.of(0));
        List<SortOrder> orders = new ArrayList<>(List.of(ASC_NULLS_FIRST));

        Object ordering = compiler.compilePagesIndexOrdering(types, channels, orders);
        Object pageComparator = compiler.compilePageWithPositionComparator(types, channels, orders);
        types.clear();
        channels.clear();
        orders.clear();

        assertThat(compiler.compilePagesIndexOrdering(List.of(BIGINT), List.of(0), List.of(ASC_NULLS_FIRST)))
                .isSameAs(ordering);
        assertThat(compiler.compilePageWithPositionComparator(List.of(BIGINT), List.of(0), List.of(ASC_NULLS_FIRST)))
                .isSameAs(pageComparator);
        assertThat(compiler.getPagesIndexOrderingsStats().getRequestCount()).isEqualTo(2);
        assertThat(compiler.getPagesIndexOrderingsStats().getLoadCount()).isEqualTo(1);
        assertThat(compiler.getPageWithPositionsComparatorsStats().getRequestCount()).isEqualTo(2);
        assertThat(compiler.getPageWithPositionsComparatorsStats().getLoadCount()).isEqualTo(1);
    }

    private static PagesIndex pagesIndex(Page page)
    {
        PagesIndex pagesIndex = new PagesIndex.TestingFactory(true).newPagesIndex(
                java.util.Collections.nCopies(page.getChannelCount(), BIGINT),
                page.getPositionCount());
        pagesIndex.addPage(page);
        return pagesIndex;
    }

    private static Block longBlock(Long... values)
    {
        BlockBuilder builder = BIGINT.createFixedSizeBlockBuilder(values.length);
        for (Long value : values) {
            if (value == null) {
                builder.appendNull();
            }
            else {
                BIGINT.writeLong(builder, value);
            }
        }
        return builder.build();
    }

    private static void assertComparison(int actual, int expected)
    {
        assertThat(Integer.signum(actual)).isEqualTo(Integer.signum(expected));
    }
}
