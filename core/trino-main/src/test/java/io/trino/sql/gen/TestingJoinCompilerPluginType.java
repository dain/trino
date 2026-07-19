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

import io.trino.spi.block.Block;
import io.trino.spi.block.LongArrayBlock;
import io.trino.spi.function.BlockIndex;
import io.trino.spi.function.BlockPosition;
import io.trino.spi.function.ScalarOperator;
import io.trino.spi.type.AbstractLongType;
import io.trino.spi.type.TypeDescriptor;
import io.trino.spi.type.TypeOperatorDeclaration;
import io.trino.spi.type.TypeOperators;

import java.util.concurrent.atomic.AtomicInteger;

import static io.trino.spi.function.OperatorType.COMPARISON_UNORDERED_LAST;
import static io.trino.spi.function.OperatorType.EQUAL;
import static io.trino.spi.function.OperatorType.HASH_CODE;
import static io.trino.spi.function.OperatorType.READ_VALUE;
import static io.trino.spi.function.OperatorType.XX_HASH_64;
import static io.trino.spi.type.TypeOperatorDeclaration.extractOperatorDeclaration;
import static java.lang.invoke.MethodHandles.lookup;

public final class TestingJoinCompilerPluginType
        extends AbstractLongType
{
    private static final long THROWING_VALUE = 999;
    private static final TypeOperatorDeclaration TYPE_OPERATORS = extractOperatorDeclaration(TestingJoinCompilerPluginType.class, lookup(), long.class);
    private static final AtomicInteger EQUAL_CALLS = new AtomicInteger();

    public TestingJoinCompilerPluginType()
    {
        super(new TypeDescriptor("join_plugin_type"));
    }

    @Override
    public String getDisplayName()
    {
        return "join_plugin_type";
    }

    @Override
    public TypeOperatorDeclaration getTypeOperatorDeclaration(TypeOperators typeOperators)
    {
        return TYPE_OPERATORS;
    }

    @Override
    public Object getObjectValue(Block block, int position)
    {
        if (block.isNull(position)) {
            return null;
        }
        return getLong(block, position);
    }

    @ScalarOperator(READ_VALUE)
    private static long read(@BlockPosition LongArrayBlock block, @BlockIndex int position)
    {
        return block.getLong(position);
    }

    @ScalarOperator(EQUAL)
    private static boolean equal(long left, long right)
    {
        EQUAL_CALLS.incrementAndGet();
        if (left == THROWING_VALUE || right == THROWING_VALUE) {
            throw new AssertionError("throwing equality value evaluated");
        }
        return left == right;
    }

    static void resetEqualCalls()
    {
        EQUAL_CALLS.set(0);
    }

    static int getEqualCalls()
    {
        return EQUAL_CALLS.get();
    }

    @ScalarOperator(HASH_CODE)
    private static long hashCodeOperator(long value)
    {
        return value * 31;
    }

    @ScalarOperator(XX_HASH_64)
    private static long xxHash64(long value)
    {
        return value * 37;
    }

    @ScalarOperator(COMPARISON_UNORDERED_LAST)
    private static long compare(long left, long right)
    {
        return Long.compare(left, right);
    }
}
