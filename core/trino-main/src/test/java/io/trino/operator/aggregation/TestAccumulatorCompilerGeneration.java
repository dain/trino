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

import com.google.common.collect.ImmutableList;
import io.airlift.units.Duration;
import io.trino.operator.UpdateMemory;
import io.trino.spi.Page;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.function.WindowAccumulator;
import io.trino.spi.type.RowType;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongUnaryOperator;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.aggregation;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.aggregationWithLambda;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.block;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.consumingAggregation;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.eightArgumentAggregation;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.encodedPage;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.encodingShapes;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.evaluate;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.mixedEightArgumentPage;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.page;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.twoStateAggregation;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.wideStateAggregation;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.testing.assertions.Assert.assertEventually;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestAccumulatorCompilerGeneration
{
    @Test
    void testGeneratedFamiliesAndTopology()
            throws Throwable
    {
        AccumulatorCompilerTestUtils.TestAggregation aggregation = aggregation(1);
        AccumulatorFactory factory = atStage("GENERATE_DEFINE", () -> aggregation.compile(true));
        Accumulator accumulator = atStage("CONSTRUCT accumulator", () -> factory.createAccumulator(ImmutableList.of()));
        GroupedAccumulator grouped = atStage("CONSTRUCT grouped", () -> factory.createGroupedAccumulator(ImmutableList.of()));
        WindowAccumulator window = atStage("CONSTRUCT window", () -> aggregation.compileWindow().apply(ImmutableList.of()));

        assertGeneratedClass(accumulator.getClass(), Accumulator.class);
        assertGeneratedClass(grouped.getClass(), GroupedAccumulator.class);
        assertGeneratedClass(window.getClass(), WindowAccumulator.class);

        atStage("FIRST_EXECUTION accumulator", () -> {
            accumulator.addInput(page(1, 1, 2, 3), AggregationMask.createSelectAll(3));
            return evaluate(accumulator);
        });
        atStage("FIRST_EXECUTION grouped", () -> {
            grouped.setGroupCount(2);
            grouped.addInput(new int[] {0, 1}, page(1, 4, 5), AggregationMask.createSelectAll(2));
            return evaluate(grouped, 0);
        });
        atStage("FIRST_EXECUTION window", () -> {
            window.addInput(new AccumulatorCompilerTestUtils.TestWindowIndex(block(6, 7)), 0, 1);
            return evaluate(window);
        });
    }

    @Test
    void testUngroupedSemanticsCopyMaskAndExceptionOrder()
    {
        for (boolean specializedLoops : new boolean[] {false, true}) {
            AccumulatorFactory factory = aggregation(1).compile(specializedLoops);
            Accumulator accumulator = factory.createAccumulator(ImmutableList.of());
            accumulator.addInput(page(1, 1, 2, 3), AggregationMask.createSelectAll(3));
            assertThat(evaluate(accumulator)).isEqualTo(6);

            Accumulator copy = accumulator.copy();
            assertThat(fieldValue(copy, "state_0")).isNotSameAs(fieldValue(accumulator, "state_0"));
            assertThat(fieldValue(copy, "stateSerializer_0")).isSameAs(fieldValue(accumulator, "stateSerializer_0"));
            assertThat(fieldValue(copy, "stateFactory_0")).isSameAs(fieldValue(accumulator, "stateFactory_0"));
            accumulator.addInput(page(1, 4), AggregationMask.createSelectAll(1));
            assertThat(evaluate(accumulator)).isEqualTo(10);
            assertThat(evaluate(copy)).isEqualTo(6);

            Accumulator masked = factory.createAccumulator(ImmutableList.of());
            masked.addInput(page(1, 5, 7, 11), AggregationMask.createSelectedPositions(3, new int[] {0, 2}, 2));
            assertThat(evaluate(masked)).isEqualTo(16);

            Accumulator exceptional = factory.createAccumulator(ImmutableList.of());
            assertThatThrownBy(() -> exceptional.addInput(page(1, 2, -1, 5), AggregationMask.createSelectAll(3)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("negative input: -1");
            assertThat(evaluate(exceptional)).isEqualTo(2);
        }
    }

    @Test
    void testGroupedIsolationAndLambdaProvider()
    {
        AccumulatorFactory factory = aggregation(1).compile(true);
        GroupedAccumulator grouped = factory.createGroupedAccumulator(ImmutableList.of());
        grouped.setGroupCount(2);
        grouped.addInput(new int[] {0, 1, 0, 1}, page(1, 1, 10, 2, 20), AggregationMask.createSelectAll(4));
        assertThat(evaluate(grouped, 0)).isEqualTo(3);
        assertThat(evaluate(grouped, 1)).isEqualTo(30);
        grouped.prepareFinal(UpdateMemory.NOOP);
        assertThat(evaluate(grouped, 0)).isEqualTo(3);

        Accumulator lambdaAccumulator = aggregationWithLambda().compile(true)
                .createAccumulator(ImmutableList.of(() -> (java.util.function.LongUnaryOperator) value -> value * 3));
        lambdaAccumulator.addInput(page(1, 2, 4), AggregationMask.createSelectAll(2));
        assertThat(evaluate(lambdaAccumulator)).isEqualTo(18);
        Accumulator lambdaCopy = lambdaAccumulator.copy();
        assertThat(fieldValue(lambdaCopy, "lambdaProvider_0")).isSameAs(fieldValue(lambdaAccumulator, "lambdaProvider_0"));
        assertThat(fieldValue(lambdaCopy, "state_0")).isNotSameAs(fieldValue(lambdaAccumulator, "state_0"));
        lambdaAccumulator.addInput(page(1, 1), AggregationMask.createSelectAll(1));
        assertThat(evaluate(lambdaAccumulator)).isEqualTo(21);
        assertThat(evaluate(lambdaCopy)).isEqualTo(18);
    }

    @Test
    void testLambdaProviderEvaluationMatchesSpecializedLoop()
    {
        for (boolean specializedLoops : new boolean[] {false, true}) {
            AtomicInteger calls = new AtomicInteger();
            Supplier<Object> provider = () -> {
                calls.incrementAndGet();
                return (LongUnaryOperator) value -> value * 2;
            };
            AccumulatorFactory factory = aggregationWithLambda().compile(specializedLoops);
            Accumulator accumulator = factory.createAccumulator(ImmutableList.of(provider));

            accumulator.addInput(page(1, 1, 2, 3), AggregationMask.createSelectAll(3));
            assertThat(calls).hasValue(1);
            accumulator.addInput(page(1, 4, 5, 6), AggregationMask.createSelectedPositions(3, new int[] {1}, 1));
            assertThat(calls).hasValue(2);
            accumulator.addInput(page(1, 7, 8, 9), AggregationMask.createSelectNone(3));
            assertThat(calls).hasValue(3);
            assertThat(evaluate(accumulator)).isEqualTo(22);

            GroupedAccumulator grouped = factory.createGroupedAccumulator(ImmutableList.of(provider));
            grouped.setGroupCount(2);
            grouped.addInput(new int[] {0, 1, 0}, page(1, 10, 20, 30), AggregationMask.createSelectedPositions(3, new int[] {0, 2}, 2));
            assertThat(calls).hasValue(4);
            grouped.addInput(new int[] {0, 1, 0}, page(1, 10, 20, 30), AggregationMask.createSelectNone(3));
            assertThat(calls).hasValue(5);
            assertThat(evaluate(grouped, 0)).isEqualTo(80);

            Accumulator exceptional = factory.createAccumulator(ImmutableList.of((Supplier<Object>) () -> {
                throw new IllegalStateException("provider failure");
            }));
            assertThatThrownBy(() -> exceptional.addInput(page(1, -1), AggregationMask.createSelectNone(1)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("provider failure");
        }
    }

    @Test
    void testMultiStateIntermediateAndWindowCopy()
    {
        AccumulatorFactory factory = twoStateAggregation().compile(true);
        Accumulator accumulator = factory.createAccumulator(ImmutableList.of());
        accumulator.addInput(page(1, 1, 2), AggregationMask.createSelectAll(2));
        assertThat(evaluate(accumulator)).isEqualTo(9);

        RowType intermediateType = RowType.anonymous(ImmutableList.of(BIGINT, BIGINT));
        BlockBuilder intermediateBuilder = intermediateType.createBlockBuilder(null, 1);
        accumulator.evaluateIntermediate(intermediateBuilder);
        Block intermediate = intermediateBuilder.build();

        Accumulator combined = factory.createIntermediateAccumulator(ImmutableList.of());
        combined.addIntermediate(intermediate);
        assertThat(evaluate(combined)).isEqualTo(9);

        Accumulator accumulatorCopy = accumulator.copy();
        assertThat(fieldValue(accumulatorCopy, "state_0")).isNotSameAs(fieldValue(accumulator, "state_0"));
        assertThat(fieldValue(accumulatorCopy, "state_1")).isNotSameAs(fieldValue(accumulator, "state_1"));
        accumulator.addInput(page(1, 4), AggregationMask.createSelectAll(1));
        assertThat(evaluate(accumulator)).isEqualTo(21);
        assertThat(evaluate(accumulatorCopy)).isEqualTo(9);

        WindowAccumulator window = aggregation(1).compileWindow().apply(ImmutableList.of());
        window.addInput(new AccumulatorCompilerTestUtils.TestWindowIndex(block(1, 2, 3, 4)), 1, 3);
        assertThat(evaluate(window)).isEqualTo(9);
        WindowAccumulator windowCopy = window.copy();
        assertThat(fieldValue(windowCopy, "state_0")).isNotSameAs(fieldValue(window, "state_0"));
        assertThat(fieldValue(windowCopy, "stateSerializer_0")).isSameAs(fieldValue(window, "stateSerializer_0"));
        assertThat(fieldValue(windowCopy, "stateFactory_0")).isSameAs(fieldValue(window, "stateFactory_0"));
        window.addInput(new AccumulatorCompilerTestUtils.TestWindowIndex(block(5)), 0, 0);
        assertThat(evaluate(window)).isEqualTo(14);
        assertThat(evaluate(windowCopy)).isEqualTo(9);
    }

    @Test
    void testWideStateCopiesStayBelowJvmParameterLimit()
    {
        int stateCount = 85;
        AccumulatorCompilerTestUtils.TestAggregation aggregation = wideStateAggregation(stateCount);
        AccumulatorFactory factory = aggregation.compile(true);

        Accumulator accumulator = factory.createAccumulator(ImmutableList.of());
        GroupedAccumulator grouped = factory.createGroupedAccumulator(ImmutableList.of());
        WindowAccumulator window = aggregation.compileWindow().apply(ImmutableList.of());

        accumulator.addInput(page(1, 5), AggregationMask.createSelectAll(1));
        Accumulator accumulatorCopy = accumulator.copy();
        assertWideStateCopy(accumulator, accumulatorCopy, stateCount);
        accumulator.addInput(page(1, 7), AggregationMask.createSelectAll(1));
        assertThat(evaluate(accumulator)).isEqualTo(12);
        assertThat(evaluate(accumulatorCopy)).isEqualTo(5);

        grouped.setGroupCount(1);
        grouped.addInput(new int[] {0}, page(1, 11), AggregationMask.createSelectAll(1));
        assertThat(evaluate(grouped, 0)).isEqualTo(11);

        window.addInput(new AccumulatorCompilerTestUtils.TestWindowIndex(block(13)), 0, 0);
        WindowAccumulator windowCopy = window.copy();
        assertWideStateCopy(window, windowCopy, stateCount);
        window.addInput(new AccumulatorCompilerTestUtils.TestWindowIndex(block(17)), 0, 0);
        assertThat(evaluate(window)).isEqualTo(30);
        assertThat(evaluate(windowCopy)).isEqualTo(13);
    }

    private static void assertWideStateCopy(Object source, Object copy, int stateCount)
    {
        for (int index = 0; index < stateCount; index++) {
            assertThat(fieldValue(copy, "state_" + index)).isNotSameAs(fieldValue(source, "state_" + index));
            assertThat(fieldValue(copy, "stateSerializer_" + index)).isSameAs(fieldValue(source, "stateSerializer_" + index));
            assertThat(fieldValue(copy, "stateFactory_" + index)).isSameAs(fieldValue(source, "stateFactory_" + index));
        }
    }

    @Test
    void testWindowConstructorPreservesNullProviderBehavior()
    {
        WindowAccumulator window = aggregation(1).compileWindow().apply(null);
        window.addInput(new AccumulatorCompilerTestUtils.TestWindowIndex(block(1)), 0, 0);
        assertThat(evaluate(window)).isEqualTo(1);
    }

    @Test
    void testGeometricArgumentScalingFloor()
            throws Throwable
    {
        for (int arguments : new int[] {1, 2, 4, 8, 16, 32, 64}) {
            AccumulatorCompilerTestUtils.TestAggregation aggregation = atStage("BUILD_SHAPE arguments=" + arguments, () -> aggregation(arguments));
            AccumulatorFactory factory = atStage("GENERATE_DEFINE arguments=" + arguments, aggregation::compile);
            Accumulator accumulator = atStage("CONSTRUCT arguments=" + arguments, () -> factory.createAccumulator(ImmutableList.of()));
            long result = atStage("FIRST_EXECUTION arguments=" + arguments, () -> {
                accumulator.addInput(page(arguments, 11), AggregationMask.createSelectAll(1));
                return evaluate(accumulator);
            });
            assertThat(result).isEqualTo(11);
        }
    }

    @Test
    void testWideMixedEncodingConsumesEveryChannel()
    {
        Accumulator accumulator = eightArgumentAggregation().compile(true).createAccumulator(ImmutableList.of());
        accumulator.addInput(mixedEightArgumentPage(3), AggregationMask.createSelectAll(3));
        assertThat(evaluate(accumulator)).isEqualTo(84_018);
    }

    @Test
    void testBenchmarkAggregationsConsumeEveryChannel()
    {
        long[] expected = {3, 3_006, 9_006, 18_009};
        for (int arguments = 1; arguments <= 4; arguments++) {
            for (boolean specializedLoops : new boolean[] {false, true}) {
                Accumulator accumulator = consumingAggregation(arguments).compile(specializedLoops).createAccumulator(ImmutableList.of());
                accumulator.addInput(AccumulatorCompilerTestUtils.mixedPage(arguments, 3), AggregationMask.createSelectAll(3));
                assertThat(evaluate(accumulator)).isEqualTo(expected[arguments - 1]);
            }
        }
    }

    @Test
    void testSpecializedAndGenericEncodingShapesMatch()
    {
        int positions = 128;
        AggregationMask all = AggregationMask.createSelectAll(positions);
        int[] selectedPositions = IntStream.range(0, positions).filter(position -> position % 8 == 0).toArray();
        AggregationMask selected = AggregationMask.createSelectedPositions(positions, selectedPositions, selectedPositions.length);

        for (int arguments = 1; arguments <= 4; arguments++) {
            AccumulatorCompilerTestUtils.TestAggregation aggregation = consumingAggregation(arguments);
            AccumulatorFactory specializedFactory = aggregation.compile(true);
            AccumulatorFactory genericFactory = aggregation.compile(false);
            for (String shape : encodingShapes(arguments)) {
                Page page = encodedPage(shape, positions);
                for (AggregationMask mask : List.of(all, selected)) {
                    Accumulator specialized = specializedFactory.createAccumulator(ImmutableList.of());
                    Accumulator generic = genericFactory.createAccumulator(ImmutableList.of());
                    specialized.addInput(page, mask);
                    generic.addInput(page, mask);
                    assertThat(evaluate(specialized)).as("shape %s mask %s", shape, mask).isEqualTo(evaluate(generic));
                }
            }
        }
    }

    @Test
    void testGeneratedClassesAreCollectable()
    {
        List<WeakReference<Class<?>>> generatedClasses = compileCollectableClasses();
        assertEventually(new Duration(10, SECONDS), () -> {
            System.gc();
            assertThat(generatedClasses)
                    .extracting(WeakReference::get)
                    .containsOnlyNulls();
        });
    }

    private static List<WeakReference<Class<?>>> compileCollectableClasses()
    {
        AccumulatorCompilerTestUtils.TestAggregation aggregation = aggregation(1);
        AccumulatorFactory factory = aggregation.compile(true);
        Accumulator accumulator = factory.createAccumulator(ImmutableList.of());
        GroupedAccumulator grouped = factory.createGroupedAccumulator(ImmutableList.of());
        WindowAccumulator window = aggregation.compileWindow().apply(ImmutableList.of());
        accumulator.addInput(page(1, 1), AggregationMask.createSelectAll(1));
        grouped.setGroupCount(1);
        grouped.addInput(new int[] {0}, page(1, 1), AggregationMask.createSelectAll(1));
        window.addInput(new AccumulatorCompilerTestUtils.TestWindowIndex(block(1)), 0, 0);
        WeakReference<Class<?>> linkedMultiState = compileCollectableLinkedMultiStateAccumulator();
        return ImmutableList.of(
                new WeakReference<>(accumulator.getClass()),
                new WeakReference<>(grouped.getClass()),
                new WeakReference<>(window.getClass()),
                linkedMultiState);
    }

    private static WeakReference<Class<?>> compileCollectableLinkedMultiStateAccumulator()
    {
        Accumulator accumulator = twoStateAggregation().compile(true).createAccumulator(ImmutableList.of());
        accumulator.addInput(page(1, 1), AggregationMask.createSelectAll(1));
        BlockBuilder intermediateBuilder = RowType.anonymous(ImmutableList.of(BIGINT, BIGINT)).createBlockBuilder(null, 1);
        accumulator.evaluateIntermediate(intermediateBuilder);
        return new WeakReference<>(accumulator.getClass());
    }

    private static void assertGeneratedClass(Class<?> generatedClass, Class<?> generatedInterface)
    {
        assertThat(generatedClass.isHidden()).isTrue();
        assertThat(generatedClass).isAssignableTo(generatedInterface);
        assertThat(generatedClass.getPackageName()).isEqualTo(AccumulatorCompiler.class.getPackageName());
        assertThat(generatedClass.getClassLoader()).isSameAs(AccumulatorCompiler.class.getClassLoader());
        for (var constructor : generatedClass.getDeclaredConstructors()) {
            assertThat(constructor.getParameterTypes()).doesNotContain(generatedClass);
        }
        for (var method : generatedClass.getDeclaredMethods()) {
            assertThat(method.getReturnType()).isNotSameAs(generatedClass);
            assertThat(method.getParameterTypes()).doesNotContain(generatedClass);
        }
    }

    private static Object fieldValue(Object instance, String fieldName)
    {
        try {
            Field field = instance.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            return field.get(instance);
        }
        catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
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
