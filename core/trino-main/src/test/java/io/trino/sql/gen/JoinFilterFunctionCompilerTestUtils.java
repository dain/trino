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

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import io.trino.spi.Page;
import io.trino.spi.block.BlockBuilder;
import io.trino.sql.ir.Constant;
import io.trino.sql.ir.Expression;
import io.trino.sql.ir.Logical;
import io.trino.sql.ir.Reference;
import io.trino.sql.planner.Symbol;
import it.unimi.dsi.fastutil.longs.LongArrayList;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.trino.operator.SyntheticAddress.encodeSyntheticAddress;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.sql.ir.ComparisonOperator.EQUAL;
import static io.trino.sql.ir.Logical.Operator.AND;
import static io.trino.sql.ir.Logical.Operator.OR;
import static io.trino.sql.ir.TestingIr.comparison;

final class JoinFilterFunctionCompilerTestUtils
{
    static final Symbol LEFT = new Symbol(BIGINT, "left_col");
    static final Symbol RIGHT = new Symbol(BIGINT, "right_col");
    static final Map<Symbol, Integer> LAYOUT = ImmutableMap.of(LEFT, 0, RIGHT, 1);

    private JoinFilterFunctionCompilerTestUtils() {}

    static Expression simpleFilter()
    {
        return comparison(EQUAL, new Reference(BIGINT, LEFT.name()), new Reference(BIGINT, RIGHT.name()));
    }

    static Expression wideFilter(int terms)
    {
        List<Expression> disjuncts = new ArrayList<>(terms);
        for (int value = 0; value < terms; value++) {
            disjuncts.add(new Logical(AND, ImmutableList.of(
                    comparison(EQUAL, new Reference(BIGINT, LEFT.name()), new Constant(BIGINT, (long) value)),
                    comparison(EQUAL, new Reference(BIGINT, RIGHT.name()), new Constant(BIGINT, (long) value)))));
        }
        if (disjuncts.size() == 1) {
            return disjuncts.getFirst();
        }
        return new Logical(OR, disjuncts);
    }

    static Page page(Long... values)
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
        return new Page(builder.build());
    }

    static LongArrayList addresses(int positions)
    {
        LongArrayList addresses = new LongArrayList(positions);
        for (int position = 0; position < positions; position++) {
            addresses.add(encodeSyntheticAddress(0, position));
        }
        return addresses;
    }
}
