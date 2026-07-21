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
package io.trino.sql.routine;

import io.airlift.bytecode.DynamicClassLoader;
import io.airlift.units.Duration;
import io.trino.spi.TrinoException;
import io.trino.spi.block.Block;
import io.trino.sql.routine.ir.IrRoutine;
import io.trino.util.Reflection;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import static com.google.common.collect.MoreCollectors.onlyElement;
import static io.trino.spi.StandardErrorCode.NOT_SUPPORTED;
import static io.trino.sql.routine.SqlRoutineCompilerTestUtils.SESSION;
import static io.trino.sql.routine.SqlRoutineCompilerTestUtils.capturedLambdaRoutine;
import static io.trino.sql.routine.SqlRoutineCompilerTestUtils.compiler;
import static io.trino.sql.routine.SqlRoutineCompilerTestUtils.incrementRoutine;
import static io.trino.sql.routine.SqlRoutineCompilerTestUtils.lambdaCachedRoutine;
import static io.trino.testing.assertions.Assert.assertEventually;
import static io.trino.util.Reflection.constructorMethodHandle;
import static java.lang.reflect.Modifier.isFinal;
import static java.lang.reflect.Modifier.isPrivate;
import static java.lang.reflect.Modifier.isPublic;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestSqlRoutineGeneration
{
    @Test
    void testGeneratedTopologyAndLifecycle()
            throws Throwable
    {
        IrRoutine routine = lambdaCachedRoutine();
        Class<?> first = atStage("GENERATE_DEFINE", () -> compiler().compileClass(routine));
        Class<?> second = atStage("GENERATE_DEFINE", () -> compiler().compileClass(routine));

        assertThat(first).isNotEqualTo(second);
        assertThat(first.isHidden()).isFalse();
        assertThat(first.getName()).startsWith("io.trino.$gen.SqlRoutine_");
        assertThat(first.getClassLoader()).isInstanceOf(DynamicClassLoader.class);
        assertThat(first.getClassLoader().getParent()).isInstanceOf(DynamicClassLoader.class);
        assertThat(first.getClassLoader().getParent().getParent()).isSameAs(SqlRoutineCompiler.class.getClassLoader());
        assertThat(first.getSuperclass()).isEqualTo(Object.class);

        Constructor<?> constructor = first.getConstructor();
        assertThat(isPublic(constructor.getModifiers())).isTrue();
        Method run = Arrays.stream(first.getMethods())
                .filter(method -> method.getName().equals("run"))
                .collect(onlyElement());
        assertThat(isPublic(run.getModifiers())).isTrue();
        assertThat(run.getParameterTypes()[0]).isEqualTo(io.trino.spi.connector.ConnectorSession.class);
        assertThat(Arrays.stream(first.getDeclaredFields()))
                .allSatisfy(field -> {
                    assertThat(isPrivate(field.getModifiers())).isTrue();
                    assertThat(isFinal(field.getModifiers())).isTrue();
                })
                .isNotEmpty();

        Object instance = atStage("CONSTRUCT", () -> constructorMethodHandle(first).invoke());
        MethodHandle handle = Reflection.methodHandle(run)
                .bindTo(instance)
                .bindTo(SESSION.toConnectorSession());
        assertThat(atStage("FIRST_EXECUTION", () -> handle.invoke(7L))).isEqualTo(14L);
    }

    @Test
    void testPostLinkCollectability()
    {
        CollectableRoutine references = compileAndLinkCollectableRoutine(incrementRoutine(1));
        assertEventually(new Duration(10, TimeUnit.SECONDS), () -> {
            System.gc();
            assertThat(references.generatedClass().get()).isNull();
            assertThat(references.generatedLoader().get()).isNull();
        });
    }

    @Test
    void testExceptionRetainsGeneratedRunFrame()
            throws Throwable
    {
        IrRoutine routine = SqlRoutineCompilerTestUtils.plan(
                """
                FUNCTION fail_in_routine(p BIGINT)
                RETURNS BIGINT
                RETURN 10 / p
                """);
        Class<?> generatedClass = compiler().compileClass(routine);
        Method run = Arrays.stream(generatedClass.getMethods())
                .filter(method -> method.getName().equals("run"))
                .collect(onlyElement());
        MethodHandle handle = Reflection.methodHandle(run)
                .bindTo(constructorMethodHandle(generatedClass).invoke())
                .bindTo(SESSION.toConnectorSession());

        assertThatThrownBy(() -> handle.invoke(0L))
                .satisfies(failure -> assertThat(failure.getStackTrace())
                        .anySatisfy(frame -> {
                            assertThat(frame.getClassName()).isEqualTo(generatedClass.getName());
                            assertThat(frame.getMethodName()).isEqualTo("run");
                        }));
    }

    @Test
    void testGeometricScalingFloor()
            throws Throwable
    {
        for (int statements : new int[] {1, 8, 64, 256, 512}) {
            assertThat(runIncrementRoutine(statements)).as("statements=%s", statements).isEqualTo((long) statements);
        }
    }

    @Test
    void testLambdaCaptureBoundary()
            throws Throwable
    {
        MethodHandle lastSupported = compile(capturedLambdaRoutine(251));
        Block result = (Block) atStage("FIRST_EXECUTION captures=251", lastSupported::invoke);
        assertThat(io.trino.spi.type.BigintType.BIGINT.getLong(result, 0)).isEqualTo(37L);

        MethodHandle firstLinkageFailure = compile(capturedLambdaRoutine(252));
        assertThatThrownBy(() -> atStage("FIRST_EXECUTION captures=252", firstLinkageFailure::invoke))
                .hasCauseInstanceOf(BootstrapMethodError.class)
                .rootCause()
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("bad parameter count 256");

        assertThatThrownBy(() -> compiler().compileClass(capturedLambdaRoutine(253)))
                .isInstanceOf(TrinoException.class)
                .satisfies(failure -> assertThat(((TrinoException) failure).getErrorCode()).isEqualTo(NOT_SUPPORTED.toErrorCode()))
                .hasMessageContaining("Too many arguments for lambda expression");
    }

    private static long runIncrementRoutine(int statements)
            throws Throwable
    {
        Class<?> generatedClass = atStage("GENERATE_DEFINE statements=" + statements, () -> compiler().compileClass(incrementRoutine(statements)));
        Constructor<?> constructor = generatedClass.getConstructor();
        Object instance = atStage("CONSTRUCT statements=" + statements, constructor::newInstance);
        MethodHandle handle = Reflection.methodHandle(Arrays.stream(generatedClass.getMethods())
                        .filter(method -> method.getName().equals("run"))
                        .collect(onlyElement()))
                .bindTo(instance)
                .bindTo(SESSION.toConnectorSession());
        return (long) atStage("FIRST_EXECUTION statements=" + statements, handle::invoke);
    }

    private static MethodHandle compile(IrRoutine routine)
            throws Throwable
    {
        Class<?> generatedClass = atStage("GENERATE_DEFINE", () -> compiler().compileClass(routine));
        Object instance = atStage("CONSTRUCT", () -> constructorMethodHandle(generatedClass).invoke());
        return Reflection.methodHandle(Arrays.stream(generatedClass.getMethods())
                        .filter(method -> method.getName().equals("run"))
                        .collect(onlyElement()))
                .bindTo(instance)
                .bindTo(SESSION.toConnectorSession());
    }

    private static CollectableRoutine compileAndLinkCollectableRoutine(IrRoutine routine)
    {
        try {
            Class<?> generatedClass = compiler().compileClass(routine);
            ClassLoader generatedLoader = generatedClass.getClassLoader();
            Method run = Arrays.stream(generatedClass.getMethods())
                    .filter(method -> method.getName().equals("run"))
                    .collect(onlyElement());
            MethodHandle handle = Reflection.methodHandle(run)
                    .bindTo(constructorMethodHandle(generatedClass).invoke())
                    .bindTo(SESSION.toConnectorSession());
            assertThat(handle.invoke()).isEqualTo(1L);
            return new CollectableRoutine(new WeakReference<>(generatedClass), new WeakReference<>(generatedLoader));
        }
        catch (Throwable throwable) {
            throw new RuntimeException(throwable);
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

    private record CollectableRoutine(WeakReference<Class<?>> generatedClass, WeakReference<ClassLoader> generatedLoader) {}

    @FunctionalInterface
    private interface ThrowingSupplier<T>
    {
        T get()
                throws Throwable;
    }
}
