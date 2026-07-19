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
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.function.WindowAccumulator;
import io.trino.spi.type.RowType;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.util.List;

import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.aggregation;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.aggregationWithLambda;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.block;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.evaluate;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.page;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.twoStateAggregation;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.testing.assertions.Assert.assertEventually;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestAccumulatorCompilerGeneration
{
    @Test
    void testGeneratedFamiliesAndLegacyTopology()
            throws Throwable
    {
        AccumulatorCompilerTestUtils.TestAggregation aggregation = aggregation(1);
        AccumulatorFactory factory = atStage("GENERATE_DEFINE", () -> aggregation.compile(true));
        Accumulator accumulator = atStage("CONSTRUCT accumulator", () -> factory.createAccumulator(ImmutableList.of()));
        GroupedAccumulator grouped = atStage("CONSTRUCT grouped", () -> factory.createGroupedAccumulator(ImmutableList.of()));
        WindowAccumulator window = atStage("CONSTRUCT window", () -> aggregation.compileWindow().apply(ImmutableList.of()));

        assertLegacyGeneratedClass(accumulator.getClass(), Accumulator.class);
        assertLegacyGeneratedClass(grouped.getClass(), GroupedAccumulator.class);
        assertLegacyGeneratedClass(window.getClass(), WindowAccumulator.class);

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

        WindowAccumulator window = aggregation(1).compileWindow().apply(ImmutableList.of());
        window.addInput(new AccumulatorCompilerTestUtils.TestWindowIndex(block(1, 2, 3, 4)), 1, 3);
        assertThat(evaluate(window)).isEqualTo(9);
        WindowAccumulator copy = window.copy();
        window.addInput(new AccumulatorCompilerTestUtils.TestWindowIndex(block(5)), 0, 0);
        assertThat(evaluate(window)).isEqualTo(14);
        assertThat(evaluate(copy)).isEqualTo(9);
    }

    @Test
    void testGeometricArgumentScalingFloor()
            throws Throwable
    {
        for (int arguments : new int[] {1, 2, 4}) {
            AccumulatorCompilerTestUtils.TestAggregation aggregation = aggregation(arguments);
            AccumulatorFactory factory = atStage("GENERATE_DEFINE arguments=" + arguments, () -> aggregation.compile(true));
            Accumulator accumulator = atStage("CONSTRUCT arguments=" + arguments, () -> factory.createAccumulator(ImmutableList.of()));
            long result = atStage("FIRST_EXECUTION arguments=" + arguments, () -> {
                accumulator.addInput(page(arguments, 11), AggregationMask.createSelectAll(1));
                return evaluate(accumulator);
            });
            assertThat(result).isEqualTo(11);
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
        return ImmutableList.of(
                new WeakReference<>(accumulator.getClass()),
                new WeakReference<>(grouped.getClass()),
                new WeakReference<>(window.getClass()));
    }

    private static void assertLegacyGeneratedClass(Class<?> generatedClass, Class<?> generatedInterface)
    {
        assertThat(generatedClass.isHidden()).isFalse();
        assertThat(generatedClass).isAssignableTo(generatedInterface);
        assertThat(generatedClass.getClassLoader()).isNotSameAs(AccumulatorCompiler.class.getClassLoader());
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
