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
import io.trino.operator.scalar.CollectionLambdaTestSupport.Family;
import io.trino.operator.scalar.CollectionLambdaTestSupport.GeneratedFunction;
import io.trino.spi.block.Block;
import io.trino.spi.block.SqlMap;
import io.trino.sql.gen.lambda.BinaryFunctionInterface;
import io.trino.sql.gen.lambda.UnaryFunctionInterface;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

import static io.trino.operator.scalar.CollectionLambdaTestSupport.generate;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.testing.assertions.Assert.assertEventually;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestCollectionLambdaGeneration
{
    @Test
    void testGeneratedTopologyAndLifecycle()
            throws Throwable
    {
        for (Family family : Family.values()) {
            GeneratedFunction generated = atStage("GENERATE_DEFINE family=" + family, () -> generate(family, 8));
            assertThat(generated.generatedClass().isHidden()).as("generated identity for %s", family).isTrue();
            assertThat(generated.generatedClass().getPackageName()).isEqualTo(ArrayTransformFunction.class.getPackageName());

            Object state = atStage("CONSTRUCT family=" + family, generated::newState);
            Object result = atStage("FIRST_EXECUTION family=" + family, () -> generated.execute(state, generated.identityFunction()));
            assertThat(generated.resultSize(result)).isEqualTo(8);
        }
    }

    @Test
    void testEvaluationOrderAndNullBehavior()
            throws Throwable
    {
        GeneratedFunction array = generate(Family.ARRAY_TRANSFORM, 4);
        List<Long> arrayCalls = new ArrayList<>();
        Block arrayResult = (Block) array.execute(array.newState(), (UnaryFunctionInterface) value -> {
            arrayCalls.add((Long) value);
            return ((Long) value % 2 == 0) ? null : (Long) value + 10;
        });
        assertThat(arrayCalls).containsExactly(0L, 1L, 2L, 3L);
        assertThat(arrayResult.isNull(0)).isTrue();
        assertThat(BIGINT.getLong(arrayResult, 1)).isEqualTo(11);
        assertThat(arrayResult.isNull(2)).isTrue();
        assertThat(BIGINT.getLong(arrayResult, 3)).isEqualTo(13);

        for (Family family : List.of(Family.MAP_FILTER, Family.MAP_TRANSFORM_KEYS, Family.MAP_TRANSFORM_VALUES)) {
            GeneratedFunction generated = generate(family, 4);
            List<Long> calls = new ArrayList<>();
            BinaryFunctionInterface function = (key, value) -> {
                calls.add((Long) key);
                return switch (family) {
                    case MAP_FILTER -> (Long) key % 2 == 0 ? null : true;
                    case MAP_TRANSFORM_KEYS -> (Long) key + 10;
                    case MAP_TRANSFORM_VALUES -> (Long) key == 2 ? null : (Long) value + 1;
                    default -> throw new AssertionError();
                };
            };
            SqlMap result = (SqlMap) generated.execute(generated.newState(), function);
            assertThat(calls).containsExactly(0L, 1L, 2L, 3L);
            if (family == Family.MAP_FILTER) {
                assertThat(result.getSize()).isEqualTo(2);
                assertThat(BIGINT.getLong(result.getRawKeyBlock(), result.getRawOffset())).isEqualTo(1);
                assertThat(BIGINT.getLong(result.getRawKeyBlock(), result.getRawOffset() + 1)).isEqualTo(3);
            }
            if (family == Family.MAP_TRANSFORM_VALUES) {
                assertThat(result.getRawValueBlock().isNull(result.getRawOffset() + 2)).isTrue();
            }
        }
    }

    @Test
    void testExceptionalExitDoesNotCorruptState()
            throws Throwable
    {
        for (Family family : Family.values()) {
            GeneratedFunction generated = generate(family, 8);
            Object state = generated.newState();
            Object throwingFunction = switch (family) {
                case ARRAY_TRANSFORM -> (UnaryFunctionInterface) value -> {
                    if (value.equals(3L)) {
                        throw new TestException();
                    }
                    return value;
                };
                case MAP_FILTER, MAP_TRANSFORM_KEYS, MAP_TRANSFORM_VALUES -> (BinaryFunctionInterface) (key, value) -> {
                    if (key.equals(3L)) {
                        throw new TestException();
                    }
                    return switch (family) {
                        case MAP_FILTER -> true;
                        case MAP_TRANSFORM_KEYS -> key;
                        case MAP_TRANSFORM_VALUES -> value;
                        default -> throw new AssertionError();
                    };
                };
            };

            assertThatThrownBy(() -> generated.execute(state, throwingFunction))
                    .as("exception identity for %s", family)
                    .isInstanceOf(TestException.class);
            Object result = generated.execute(state, generated.identityFunction());
            assertThat(generated.resultSize(result)).isEqualTo(8);
        }
    }

    @Test
    void testDuplicateKeyFailureDoesNotCorruptState()
            throws Throwable
    {
        GeneratedFunction generated = generate(Family.MAP_TRANSFORM_KEYS, 8);
        Object state = generated.newState();
        assertThatThrownBy(() -> generated.execute(state, (BinaryFunctionInterface) (_, _) -> 0L))
                .hasMessageContaining("Duplicate map keys");
        SqlMap result = (SqlMap) generated.execute(state, generated.identityFunction());
        assertThat(result.getSize()).isEqualTo(8);
    }

    @Test
    void testGeometricFirstExecutionFloor()
            throws Throwable
    {
        for (Family family : Family.values()) {
            for (int size : new int[] {0, 1, 8, 64, 512}) {
                GeneratedFunction generated = atStage("GENERATE_DEFINE family=" + family + " size=" + size, () -> generate(family, size));
                Object state = atStage("CONSTRUCT family=" + family + " size=" + size, generated::newState);
                Object result = atStage("FIRST_EXECUTION family=" + family + " size=" + size, () -> generated.execute(state, generated.identityFunction()));
                assertThat(generated.resultSize(result)).isEqualTo(size);
            }
        }
    }

    @Test
    void testGeneratedClassesAreCollectableAfterLinkage()
    {
        List<WeakReference<Class<?>>> generatedClasses = new ArrayList<>();
        for (Family family : Family.values()) {
            generatedClasses.add(compileAndLinkCollectable(family));
        }

        assertEventually(new Duration(10, SECONDS), () -> {
            System.gc();
            assertThat(generatedClasses)
                    .extracting(WeakReference::get)
                    .containsOnlyNulls();
        });
    }

    private static WeakReference<Class<?>> compileAndLinkCollectable(Family family)
    {
        try {
            GeneratedFunction generated = generate(family, 8);
            Object result = generated.execute(generated.newState(), generated.identityFunction());
            assertThat(generated.resultSize(result)).isEqualTo(8);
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

    private static final class TestException
            extends RuntimeException {}
}
