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

import io.airlift.classfile.CompiledUnit;
import io.airlift.units.Duration;
import io.trino.spi.TrinoException;
import io.trino.spi.block.Block;
import io.trino.spi.connector.ConnectorSession;
import io.trino.sql.routine.ir.IrRoutine;
import io.trino.testing.TestingConnectorSession;
import io.trino.util.Reflection;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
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
import static io.trino.type.CharVarcharCoercion.SQL_STANDARD;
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
        SqlRoutineCompiler compiler = compiler();
        CompiledUnit firstUnit = atStage("COMPILE", () -> compiler.compileUnit(SQL_STANDARD, routine));
        Class<?> first = atStage("DEFINE", () -> compiler.defineUnit(firstUnit).primaryClass());
        CompiledUnit secondUnit = atStage("COMPILE", () -> compiler.compileUnit(SQL_STANDARD, routine));
        Class<?> second = atStage("DEFINE", () -> compiler.defineUnit(secondUnit).primaryClass());

        assertThat(first).isNotEqualTo(second);
        assertThat(firstUnit.report().classes()).hasSameSizeAs(firstUnit.types());
        assertThat(firstUnit.report().classes()).isNotEmpty();
        assertThat(first.isHidden()).isTrue();
        assertThat(first.getName()).startsWith("io.trino.sql.routine.SqlRoutine/");
        assertThat(first.getPackageName()).isEqualTo(SqlRoutineCompiler.class.getPackageName());
        assertThat(first.getClassLoader()).isSameAs(SqlRoutineCompiler.class.getClassLoader());
        assertThat(first.getSuperclass()).isEqualTo(Object.class);

        Constructor<?> constructor = first.getConstructor();
        assertThat(isPublic(constructor.getModifiers())).isTrue();
        Method run = Arrays.stream(first.getMethods())
                .filter(method -> method.getName().equals("run"))
                .collect(onlyElement());
        assertThat(isPublic(run.getModifiers())).isTrue();
        assertThat(run.getParameterTypes()[0]).isEqualTo(io.trino.spi.connector.ConnectorSession.class);
        Field[] fields = first.getDeclaredFields();
        assertThat(fields)
                .allSatisfy(field -> {
                    assertThat(isPrivate(field.getModifiers())).isTrue();
                })
                .isNotEmpty();
        assertThat(fields)
                .filteredOn(field -> field.getName().startsWith("__cachedInstance"))
                .allSatisfy(field -> assertThat(isFinal(field.getModifiers())).isTrue())
                .isNotEmpty();
        assertThat(fields)
                .filteredOn(field -> field.getName().contains("_lambda"))
                .allSatisfy(field -> assertThat(isFinal(field.getModifiers())).isFalse())
                .hasSize(2);

        Object instance = atStage("CONSTRUCT", () -> constructorMethodHandle(first).invoke());
        Field lambdaInstance = Arrays.stream(fields)
                .filter(field -> field.getName().contains("_lambda") && field.getName().endsWith("_instance"))
                .collect(onlyElement());
        Field lambdaSession = Arrays.stream(fields)
                .filter(field -> field.getName().contains("_lambda") && field.getName().endsWith("_session"))
                .collect(onlyElement());
        lambdaInstance.setAccessible(true);
        lambdaSession.setAccessible(true);

        ConnectorSession session = SESSION.toConnectorSession();
        MethodHandle handle = Reflection.methodHandle(run)
                .bindTo(instance)
                .bindTo(session);
        assertThat(atStage("FIRST_EXECUTION", () -> handle.invoke(7L))).isEqualTo(14L);
        Object firstLambda = lambdaInstance.get(instance);
        assertThat(firstLambda).isNotNull();
        assertThat(lambdaSession.get(instance)).isSameAs(session);

        assertThat(atStage("SECOND_EXECUTION", () -> handle.invoke(7L))).isEqualTo(14L);
        assertThat(lambdaInstance.get(instance)).isSameAs(firstLambda);

        ConnectorSession otherSession = TestingConnectorSession.builder().build();
        MethodHandle otherSessionHandle = Reflection.methodHandle(run)
                .bindTo(instance)
                .bindTo(otherSession);
        assertThat(atStage("OTHER_SESSION_EXECUTION", () -> otherSessionHandle.invoke(7L))).isEqualTo(14L);
        assertThat(lambdaInstance.get(instance)).isNotSameAs(firstLambda);
        assertThat(lambdaSession.get(instance)).isSameAs(otherSession);
    }

    @Test
    void testPostLinkCollectability()
    {
        WeakReference<Class<?>> generatedClass = compileAndLinkCollectableRoutine(lambdaCachedRoutine(), 14L, 7L);
        assertEventually(new Duration(10, TimeUnit.SECONDS), () -> {
            System.gc();
            assertThat(generatedClass.get()).isNull();
        });
    }

    @Test
    void testExceptionDoesNotExposeHiddenRunFrame()
            throws Throwable
    {
        IrRoutine routine = SqlRoutineCompilerTestUtils.plan(
                """
                FUNCTION fail_in_routine(p BIGINT)
                RETURNS BIGINT
                RETURN 10 / p
                """);
        Class<?> generatedClass = compiler().compileClass(SQL_STANDARD, routine);
        Method run = Arrays.stream(generatedClass.getMethods())
                .filter(method -> method.getName().equals("run"))
                .collect(onlyElement());
        MethodHandle handle = Reflection.methodHandle(run)
                .bindTo(constructorMethodHandle(generatedClass).invoke())
                .bindTo(SESSION.toConnectorSession());

        assertThatThrownBy(() -> handle.invoke(0L))
                .satisfies(failure -> assertThat(failure.getStackTrace())
                        .noneSatisfy(frame -> assertThat(frame.getClassName()).isEqualTo(generatedClass.getName())));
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
        for (int captures : new int[] {250, 251}) {
            MethodHandle supported = compile(capturedLambdaRoutine(captures));
            Block result = (Block) atStage("FIRST_EXECUTION captures=" + captures, supported::invoke);
            assertThat(io.trino.spi.type.BigintType.BIGINT.getLong(result, 0)).isEqualTo(37L);
        }

        MethodHandle firstLinkageFailure = compile(capturedLambdaRoutine(252));
        assertThatThrownBy(() -> atStage("FIRST_EXECUTION captures=252", firstLinkageFailure::invoke))
                .hasCauseInstanceOf(BootstrapMethodError.class)
                .rootCause()
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("bad parameter count 256");

        assertThatThrownBy(() -> compiler().compileClass(SQL_STANDARD, capturedLambdaRoutine(253)))
                .isInstanceOf(TrinoException.class)
                .satisfies(failure -> assertThat(((TrinoException) failure).getErrorCode()).isEqualTo(NOT_SUPPORTED.toErrorCode()))
                .hasMessageContaining("Too many arguments for lambda expression");
    }

    private static long runIncrementRoutine(int statements)
            throws Throwable
    {
        SqlRoutineCompiler compiler = compiler();
        CompiledUnit unit = atStage("COMPILE statements=" + statements, () -> compiler.compileUnit(SQL_STANDARD, incrementRoutine(statements)));
        assertThat(unit.report().classes()).hasSameSizeAs(unit.types());
        Class<?> generatedClass = atStage("DEFINE statements=" + statements, () -> compiler.defineUnit(unit).primaryClass());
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
        SqlRoutineCompiler compiler = compiler();
        CompiledUnit unit = atStage("COMPILE", () -> compiler.compileUnit(SQL_STANDARD, routine));
        Class<?> generatedClass = atStage("DEFINE", () -> compiler.defineUnit(unit).primaryClass());
        Object instance = atStage("CONSTRUCT", () -> constructorMethodHandle(generatedClass).invoke());
        return Reflection.methodHandle(Arrays.stream(generatedClass.getMethods())
                        .filter(method -> method.getName().equals("run"))
                        .collect(onlyElement()))
                .bindTo(instance)
                .bindTo(SESSION.toConnectorSession());
    }

    private static WeakReference<Class<?>> compileAndLinkCollectableRoutine(IrRoutine routine, Object expected, Object... arguments)
    {
        try {
            Class<?> generatedClass = compiler().compileClass(SQL_STANDARD, routine);
            Method run = Arrays.stream(generatedClass.getMethods())
                    .filter(method -> method.getName().equals("run"))
                    .collect(onlyElement());
            MethodHandle handle = Reflection.methodHandle(run)
                    .bindTo(constructorMethodHandle(generatedClass).invoke())
                    .bindTo(SESSION.toConnectorSession());
            assertThat(handle.invokeWithArguments(arguments)).isEqualTo(expected);
            return new WeakReference<>(generatedClass);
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

    @FunctionalInterface
    private interface ThrowingSupplier<T>
    {
        T get()
                throws Throwable;
    }
}
