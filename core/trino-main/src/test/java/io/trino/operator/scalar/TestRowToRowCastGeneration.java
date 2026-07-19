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
package io.trino.operator.scalar;

import io.airlift.units.Duration;
import io.trino.metadata.TestingFunctionResolution;
import io.trino.operator.scalar.RowToRowCastTestSupport.GeneratedCast;
import io.trino.spi.block.SqlRow;
import io.trino.spi.type.RowType;
import io.trino.sql.query.QueryAssertions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.lang.ref.WeakReference;
import java.lang.reflect.Executable;
import java.util.Arrays;
import java.util.stream.Stream;

import static io.trino.operator.scalar.RowToRowCastTestSupport.anonymousRowType;
import static io.trino.operator.scalar.RowToRowCastTestSupport.bigintRow;
import static io.trino.operator.scalar.RowToRowCastTestSupport.generate;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.testing.assertions.Assert.assertEventually;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TestRowToRowCastGeneration
{
    private QueryAssertions assertions;

    @BeforeAll
    void setUp()
    {
        assertions = new QueryAssertions();
    }

    @AfterAll
    void tearDown()
    {
        assertions.close();
        assertions = null;
    }

    @Test
    void testGeneratedTopologyAndLifecycle()
            throws Throwable
    {
        GeneratedCast generated = atStage("GENERATE_DEFINE", () -> generate(3));
        assertThat(generated.generatedClass().isHidden()).isTrue();
        assertThat(generated.generatedClass().getPackageName()).isEqualTo(RowToRowCast.class.getPackageName());
        assertThat(generated.generatedClass().getName()).startsWith(RowToRowCast.class.getPackageName() + ".RowCast$");
        assertThat(Stream.concat(
                        Arrays.stream(generated.generatedClass().getDeclaredConstructors()),
                        Arrays.stream(generated.generatedClass().getDeclaredMethods()))
                .map(Executable::getParameterTypes)
                .flatMap(Arrays::stream)
                .anyMatch(generated.generatedClass()::equals))
                .isFalse();
        assertThat(Arrays.stream(generated.generatedClass().getDeclaredMethods())
                .map(method -> method.getReturnType())
                .anyMatch(generated.generatedClass()::equals))
                .isFalse();

        SqlRow input = atStage("CONSTRUCT", () -> bigintRow(3, 11));
        SqlRow output = atStage("FIRST_EXECUTION", () -> generated.execute(input));
        assertThat(DOUBLE.getDouble(output.getRawFieldBlock(0), output.getRawIndex())).isEqualTo(11.0);
        assertThat(DOUBLE.getDouble(output.getRawFieldBlock(1), output.getRawIndex())).isEqualTo(12.0);
        assertThat(DOUBLE.getDouble(output.getRawFieldBlock(2), output.getRawIndex())).isEqualTo(13.0);
    }

    @Test
    void testNullRowAndFailureOrder()
    {
        assertThat(assertions.expression("CAST(a AS ROW(BIGINT))")
                .binding("a", "CAST(NULL AS ROW(INTEGER))"))
                .isNull(RowType.anonymous(java.util.List.of(BIGINT)));

        assertThatThrownBy(() -> assertions.expression("CAST(a AS ROW(BIGINT, BIGINT))")
                .binding("a", "ROW('first', 'second')")
                .evaluate())
                .hasMessageContaining("first")
                .hasMessageNotContaining("second");

        assertThatThrownBy(() -> assertions.expression("CAST(a AS ROW(BIGINT, BIGINT))")
                .binding("a", "ROW(CAST(NULL AS VARCHAR), 'second')")
                .evaluate())
                .hasMessageContaining("second");
    }

    @Test
    void testSpecializationCacheIdentity()
    {
        TestingFunctionResolution functions = new TestingFunctionResolution();
        RowType fromType = anonymousRowType(8, BIGINT);
        RowType toType = anonymousRowType(8, DOUBLE);
        GeneratedCast first = generate(functions, fromType, toType);
        GeneratedCast second = generate(functions, fromType, toType);

        assertThat(second.implementation()).isSameAs(first.implementation());
        assertThat(second.generatedClass()).isSameAs(first.generatedClass());
    }

    @Test
    void testGeometricScalingFloor()
            throws Throwable
    {
        for (int fieldCount : new int[] {1, 8, 64, 256, 512}) {
            GeneratedCast generated = atStage("GENERATE_DEFINE fields=" + fieldCount, () -> generate(fieldCount));
            SqlRow input = atStage("CONSTRUCT fields=" + fieldCount, () -> bigintRow(fieldCount, 7));
            SqlRow output = atStage("FIRST_EXECUTION fields=" + fieldCount, () -> generated.execute(input));
            assertThat(output.getFieldCount()).isEqualTo(fieldCount);
            assertThat(DOUBLE.getDouble(output.getRawFieldBlock(fieldCount - 1), output.getRawIndex())).isEqualTo(7.0 + fieldCount - 1);
        }
    }

    @Test
    void testGeneratedClassIsCollectableAfterExecution()
    {
        WeakReference<Class<?>> generatedClass = compileAndExecuteCollectable();
        assertEventually(new Duration(10, SECONDS), () -> {
            System.gc();
            assertThat(generatedClass.get()).isNull();
        });
    }

    private static WeakReference<Class<?>> compileAndExecuteCollectable()
    {
        try {
            GeneratedCast generated = generate(8);
            assertThat(generated.execute(bigintRow(8, 3)).getFieldCount()).isEqualTo(8);
            return new WeakReference<>(generated.generatedClass());
        }
        catch (Throwable throwable) {
            throw new AssertionError(throwable);
        }
    }

    private static <T> T atStage(String stage, ThrowingSupplier<T> action)
            throws Throwable
    {
        try {
            return action.get();
        }
        catch (Throwable throwable) {
            throw new AssertionError("stage=" + stage, throwable);
        }
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T>
    {
        T get()
                throws Throwable;
    }
}
