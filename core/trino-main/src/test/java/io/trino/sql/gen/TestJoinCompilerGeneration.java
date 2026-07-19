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
import io.airlift.bytecode.DynamicClassLoader;
import io.airlift.units.Duration;
import io.trino.block.BlockAssertions;
import io.trino.operator.PagesHashStrategy;
import io.trino.operator.join.JoinHashSupplier;
import io.trino.operator.join.LookupSource;
import io.trino.operator.join.LookupSourceSupplier;
import io.trino.spi.Page;
import io.trino.spi.TrinoException;
import io.trino.spi.block.Block;
import io.trino.spi.type.Type;
import io.trino.spi.type.TypeOperators;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

import static io.trino.operator.HashArraySizeSupplier.defaultHashArraySizeSupplier;
import static io.trino.operator.SyntheticAddress.encodeSyntheticAddress;
import static io.trino.spi.StandardErrorCode.QUERY_EXCEEDED_COMPILER_LIMIT;
import static io.trino.sql.gen.JoinCompilerTestUtils.bigintTypes;
import static io.trino.sql.gen.JoinCompilerTestUtils.block;
import static io.trino.sql.gen.JoinCompilerTestUtils.channelIndexes;
import static io.trino.sql.gen.JoinCompilerTestUtils.channels;
import static io.trino.sql.gen.JoinCompilerTestUtils.createStrategy;
import static io.trino.sql.gen.JoinCompilerTestUtils.generatedClass;
import static io.trino.sql.gen.JoinCompilerTestUtils.page;
import static io.trino.sql.gen.JoinCompilerTestUtils.pagesHashStrategyFactory;
import static io.trino.testing.TestingSession.testSession;
import static io.trino.testing.assertions.Assert.assertEventually;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestJoinCompilerGeneration
{
    @Test
    void testGeneratedTopologyAndCacheOwnership()
    {
        JoinCompiler compiler = new JoinCompiler(new TypeOperators());

        JoinCompiler.PagesHashStrategyFactory firstHashFactory = compiler.compilePagesHashStrategyFactory(bigintTypes(1), channelIndexes(1));
        JoinCompiler.PagesHashStrategyFactory secondHashFactory = compiler.compilePagesHashStrategyFactory(bigintTypes(1), channelIndexes(1));
        Class<?> hashStrategyClass = generatedClass(firstHashFactory);
        assertThat(generatedClass(secondHashFactory)).isSameAs(hashStrategyClass);
        assertThat(hashStrategyClass.isHidden()).isTrue();
        assertThat(hashStrategyClass).isAssignableTo(PagesHashStrategy.class);
        assertThat(hashStrategyClass.getPackageName()).isEqualTo(JoinCompiler.class.getPackageName());
        assertThat(hashStrategyClass.getClassLoader()).isSameAs(JoinCompiler.class.getClassLoader());

        JoinCompiler.LookupSourceSupplierFactory firstLookupFactory = compiler.compileLookupSourceFactory(bigintTypes(1), channelIndexes(1), java.util.OptionalInt.empty(), java.util.Optional.empty());
        JoinCompiler.LookupSourceSupplierFactory secondLookupFactory = compiler.compileLookupSourceFactory(bigintTypes(1), channelIndexes(1), java.util.OptionalInt.empty(), java.util.Optional.empty());
        Class<?> lookupSupplierClass = generatedClass(firstLookupFactory);
        assertThat(secondLookupFactory).isSameAs(firstLookupFactory);
        assertThat(lookupSupplierClass).isNotSameAs(JoinHashSupplier.class);
        assertThat(lookupSupplierClass.getName()).isEqualTo(JoinHashSupplier.class.getName());
        assertThat(lookupSupplierClass).isAssignableTo(LookupSourceSupplier.class);
        assertThat(lookupSupplierClass.getClassLoader()).isInstanceOf(DynamicClassLoader.class);
        assertThat(lookupSupplierClass.getClassLoader()).isNotSameAs(hashStrategyClass.getClassLoader());
    }

    @Test
    void testPluginOperatorVisibility()
            throws ReflectiveOperationException
    {
        DynamicClassLoader pluginLoader = new DynamicClassLoader(getClass().getClassLoader());
        Class<? extends Type> pluginTypeClass = IsolatedClass.isolateClass(pluginLoader, Type.class, TestingJoinCompilerPluginType.class);
        Type pluginType = pluginTypeClass.getConstructor().newInstance();

        JoinCompiler.PagesHashStrategyFactory factory = new JoinCompiler(new TypeOperators())
                .compilePagesHashStrategyFactory(ImmutableList.of(pluginType), ImmutableList.of(0));
        ObjectArrayList<Block> blocks = new ObjectArrayList<>();
        blocks.add(block(3, 10));
        PagesHashStrategy strategy = factory.createPagesHashStrategy(ImmutableList.of(blocks));
        Page page = new Page(blocks.get(0));

        assertThat(strategy.hashPosition(0, 1)).isEqualTo(341);
        assertThat(strategy.hashRow(1, page)).isEqualTo(341);
        assertThat(strategy.positionIdenticalToRow(0, 1, 1, page)).isTrue();
        assertThat(strategy.getClass().getClassLoader()).isNotSameAs(pluginLoader);
    }

    @Test
    void testAuxiliaryMethodsAndShortCircuit()
    {
        JoinCompiler compiler = new JoinCompiler(new TypeOperators());

        ObjectArrayList<Block> firstChannel = new ObjectArrayList<>();
        firstChannel.add(BlockAssertions.createLongsBlock(11, 12));
        ObjectArrayList<Block> secondChannel = new ObjectArrayList<>();
        secondChannel.add(BlockAssertions.createLongsBlock(21, 22));
        PagesHashStrategy mappedStrategy = compiler.compilePagesHashStrategyFactory(bigintTypes(2), channelIndexes(2))
                .createPagesHashStrategy(ImmutableList.of(firstChannel, secondChannel));
        Page swappedPage = new Page(secondChannel.get(0), firstChannel.get(0));
        assertThat(mappedStrategy.positionIdenticalToRow(0, 1, 1, swappedPage, new int[] {1, 0})).isTrue();
        assertThat(mappedStrategy.positionIdenticalToRow(0, 1, 1, swappedPage, new int[] {0, 1})).isFalse();

        ObjectArrayList<Block> nullableFirst = new ObjectArrayList<>();
        nullableFirst.add(BlockAssertions.createLongsBlock(new Long[] {null, 1L, 2L}));
        ObjectArrayList<Block> nullableSecond = new ObjectArrayList<>();
        nullableSecond.add(BlockAssertions.createLongsBlock(new Long[] {3L, null, 2L}));
        PagesHashStrategy nullableStrategy = compiler.compilePagesHashStrategyFactory(bigintTypes(2), channelIndexes(2))
                .createPagesHashStrategy(ImmutableList.of(nullableFirst, nullableSecond));
        assertThat(nullableStrategy.isPositionNull(0, 0)).isTrue();
        assertThat(nullableStrategy.isPositionNull(0, 1)).isTrue();
        assertThat(nullableStrategy.isPositionNull(0, 2)).isFalse();

        ObjectArrayList<Block> sortChannel = new ObjectArrayList<>();
        sortChannel.add(BlockAssertions.createLongsBlock(new Long[] {1L, 2L, 1L, null}));
        JoinCompiler.LookupSourceSupplierFactory sortedFactory = compiler.compileLookupSourceFactory(
                bigintTypes(1),
                channelIndexes(1),
                OptionalInt.of(0),
                Optional.empty());
        PagesHashStrategy sortedStrategy = pagesHashStrategyFactory(sortedFactory)
                .createPagesHashStrategy(ImmutableList.of(sortChannel));
        assertThat(sortedStrategy.compareSortChannelPositions(0, 0, 0, 1)).isNegative();
        assertThat(sortedStrategy.compareSortChannelPositions(0, 1, 0, 0)).isPositive();
        assertThat(sortedStrategy.compareSortChannelPositions(0, 0, 0, 2)).isZero();
        assertThat(sortedStrategy.isSortChannelPositionNull(0, 0)).isFalse();
        assertThat(sortedStrategy.isSortChannelPositionNull(0, 3)).isTrue();

        assertThatThrownBy(() -> mappedStrategy.compareSortChannelPositions(0, 0, 0, 0))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> mappedStrategy.isSortChannelPositionNull(0, 0))
                .isInstanceOf(UnsupportedOperationException.class);

        Type countingType = new TestingJoinCompilerPluginType();
        ObjectArrayList<Block> countingFirst = new ObjectArrayList<>();
        countingFirst.add(BlockAssertions.createLongsBlock(1));
        ObjectArrayList<Block> countingSecond = new ObjectArrayList<>();
        countingSecond.add(BlockAssertions.createLongsBlock(999));
        PagesHashStrategy countingStrategy = compiler.compilePagesHashStrategyFactory(
                        ImmutableList.of(countingType, countingType),
                        channelIndexes(2))
                .createPagesHashStrategy(ImmutableList.of(countingFirst, countingSecond));

        TestingJoinCompilerPluginType.resetEqualCalls();
        Page earlyMismatch = new Page(BlockAssertions.createLongsBlock(2), BlockAssertions.createLongsBlock(999));
        assertThat(countingStrategy.positionEqualsRowIgnoreNulls(0, 0, 0, earlyMismatch)).isFalse();
        assertThat(TestingJoinCompilerPluginType.getEqualCalls()).isEqualTo(1);

        Page lateThrow = new Page(BlockAssertions.createLongsBlock(1), BlockAssertions.createLongsBlock(999));
        assertThatThrownBy(() -> countingStrategy.positionEqualsRowIgnoreNulls(0, 0, 0, lateThrow))
                .isInstanceOf(AssertionError.class)
                .hasMessage("throwing equality value evaluated");
    }

    @Test
    void testGeometricScalingFloor()
            throws Throwable
    {
        for (int channels : new int[] {1, 8, 64, 512}) {
            JoinCompiler compiler = atStage("BUILD_SHAPE channels=" + channels, () -> new JoinCompiler(new TypeOperators()));
            JoinCompiler.PagesHashStrategyFactory factory = atStage("GENERATE_DEFINE channels=" + channels, () -> compiler.compilePagesHashStrategyFactory(bigintTypes(channels), channelIndexes(channels)));
            PagesHashStrategy strategy = atStage("CONSTRUCT channels=" + channels, () -> createStrategy(factory, channels, 1));
            atStage("FIRST_EXECUTION channels=" + channels, () -> {
                Page page = page(channels, 1);
                assertThat(strategy.hashPosition(0, 0)).isEqualTo(strategy.hashRow(0, page));
                assertThat(strategy.positionIdenticalToRow(0, 0, 0, page)).isTrue();
                assertThat(strategy.isPositionNull(0, 0)).isFalse();
                return null;
            });
        }
    }

    @Test
    void testScalingPastLegacyBoundary()
            throws Throwable
    {
        JoinCompiler compiler = new JoinCompiler(new TypeOperators());
        JoinCompiler.PagesHashStrategyFactory factory = atStage("GENERATE_DEFINE channels=524", () -> compiler.compilePagesHashStrategyFactory(bigintTypes(524), channelIndexes(524)));
        PagesHashStrategy strategy = atStage("CONSTRUCT channels=524", () -> createStrategy(factory, 524, 1));
        atStage("FIRST_EXECUTION channels=524", () -> {
            assertThat(strategy.hashPosition(0, 0)).isEqualTo(strategy.hashRow(0, page(524, 1)));
            return null;
        });
    }

    @Test
    void testConstructorSizeLimitIsReportedAsCompilerLimit()
    {
        JoinCompiler compiler = new JoinCompiler(new TypeOperators());

        assertThatThrownBy(() -> compiler.compilePagesHashStrategyFactory(bigintTypes(2_056), channelIndexes(2_056)))
                .isInstanceOf(TrinoException.class)
                .satisfies(failure -> assertThat(((TrinoException) failure).getErrorCode())
                        .isEqualTo(QUERY_EXCEEDED_COMPILER_LIMIT.toErrorCode()));
    }

    @Test
    void testGeneratedFamiliesAreCollectable()
    {
        List<WeakReference<?>> classes = compileAndExecuteCollectableFamilies();
        assertEventually(new Duration(10, SECONDS), () -> {
            System.gc();
            assertThat(classes)
                    .extracting(WeakReference::get)
                    .containsOnlyNulls();
        });
    }

    private static List<WeakReference<?>> compileAndExecuteCollectableFamilies()
    {
        JoinCompiler compiler = new JoinCompiler(new TypeOperators());
        JoinCompiler.PagesHashStrategyFactory hashFactory = compiler.compilePagesHashStrategyFactory(bigintTypes(1), channelIndexes(1));
        PagesHashStrategy strategy = createStrategy(hashFactory, 1, 1);
        strategy.hashPosition(0, 0);

        JoinCompiler.LookupSourceSupplierFactory lookupFactory = compiler.compileLookupSourceFactory(bigintTypes(1), channelIndexes(1), java.util.OptionalInt.empty(), java.util.Optional.empty());
        LongArrayList addresses = new LongArrayList();
        addresses.add(encodeSyntheticAddress(0, 0));
        LookupSourceSupplier supplier = lookupFactory.createLookupSourceSupplier(
                testSession(),
                addresses,
                channels(1, 1),
                java.util.Optional.empty(),
                java.util.OptionalInt.empty(),
                ImmutableList.of(),
                defaultHashArraySizeSupplier());
        LookupSource lookupSource = supplier.get();
        assertThat(lookupSource.getJoinPositionCount()).isEqualTo(1);
        lookupSource.close();
        return ImmutableList.of(
                new WeakReference<>(strategy.getClass()),
                new WeakReference<>(supplier.getClass()),
                new WeakReference<>(lookupSource.getClass()));
    }

    private static <T> T atStage(String stage, CheckedSupplier<T> supplier)
            throws Throwable
    {
        try {
            return supplier.get();
        }
        catch (Throwable throwable) {
            throw new AssertionError("stage=" + stage, throwable);
        }
    }

    @FunctionalInterface
    private interface CheckedSupplier<T>
    {
        T get()
                throws Throwable;
    }
}
