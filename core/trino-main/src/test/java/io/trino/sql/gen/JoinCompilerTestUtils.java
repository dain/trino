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
import io.trino.operator.PagesHashStrategy;
import io.trino.spi.Page;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.type.Type;
import io.trino.sql.gen.JoinCompiler.LookupSourceSupplierFactory;
import io.trino.sql.gen.JoinCompiler.PagesHashStrategyFactory;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.List;
import java.util.stream.IntStream;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static io.trino.spi.type.BigintType.BIGINT;

final class JoinCompilerTestUtils
{
    private JoinCompilerTestUtils() {}

    static List<Type> bigintTypes(int channels)
    {
        return IntStream.range(0, channels)
                .mapToObj(_ -> (Type) BIGINT)
                .collect(toImmutableList());
    }

    static List<Integer> channelIndexes(int channels)
    {
        return IntStream.range(0, channels)
                .boxed()
                .collect(toImmutableList());
    }

    static List<ObjectArrayList<Block>> channels(int channelCount, int positions)
    {
        ImmutableList.Builder<ObjectArrayList<Block>> channels = ImmutableList.builder();
        for (int channel = 0; channel < channelCount; channel++) {
            ObjectArrayList<Block> blocks = new ObjectArrayList<>();
            blocks.add(block(positions, channel * 1_000L));
            channels.add(blocks);
        }
        return channels.build();
    }

    static Page page(int channelCount, int positions)
    {
        Block[] blocks = new Block[channelCount];
        for (int channel = 0; channel < channelCount; channel++) {
            blocks[channel] = block(positions, channel * 1_000L);
        }
        return new Page(positions, blocks);
    }

    static Block block(int positions, long offset)
    {
        BlockBuilder builder = BIGINT.createFixedSizeBlockBuilder(positions);
        for (int position = 0; position < positions; position++) {
            BIGINT.writeLong(builder, offset + position);
        }
        return builder.build();
    }

    static PagesHashStrategy createStrategy(JoinCompiler.PagesHashStrategyFactory factory, int channels, int positions)
    {
        return factory.createPagesHashStrategy(channels(channels, positions));
    }

    static Class<?> generatedClass(Object factory)
    {
        try {
            Field field = factory.getClass().getDeclaredField("constructor");
            field.setAccessible(true);
            return ((Constructor<?>) field.get(factory)).getDeclaringClass();
        }
        catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    static PagesHashStrategyFactory pagesHashStrategyFactory(LookupSourceSupplierFactory factory)
    {
        try {
            Field field = factory.getClass().getDeclaredField("pagesHashStrategyFactory");
            field.setAccessible(true);
            return (PagesHashStrategyFactory) field.get(factory);
        }
        catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }
}
