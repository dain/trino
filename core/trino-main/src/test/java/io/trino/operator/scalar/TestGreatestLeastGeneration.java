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
import io.trino.metadata.ResolvedFunction;
import io.trino.metadata.TestingFunctionResolution;
import io.trino.operator.scalar.GreatestLeastTestSupport.GeneratedFunction;
import io.trino.spi.TrinoException;
import io.trino.spi.function.InvocationConvention;
import io.trino.spi.function.ScalarFunctionImplementation;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.ref.WeakReference;
import java.lang.reflect.Executable;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static io.trino.operator.scalar.GreatestLeastTestSupport.generate;
import static io.trino.operator.scalar.GreatestLeastTestSupport.generateMethodHandle;
import static io.trino.operator.scalar.GreatestLeastTestSupport.longComparison;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.BOXED_NULLABLE;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.NULLABLE_RETURN;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.sql.analyzer.TypeDescriptorProvider.fromTypes;
import static io.trino.testing.assertions.Assert.assertEventually;
import static java.lang.invoke.MethodType.methodType;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestGreatestLeastGeneration
{
    @Test
    void testGeneratedTopologyAndLifecycle()
            throws Throwable
    {
        GeneratedFunction generated = atStage("GENERATE_DEFINE", () -> generate(false, 3, Long.class, longComparison(false)));
        Class<?> generatedClass = generated.generatedClass();
        assertThat(generatedClass.isHidden()).isTrue();
        assertThat(generatedClass.getPackageName()).isEqualTo(AbstractGreatestLeast.class.getPackageName());
        assertThat(generatedClass.getSimpleName()).startsWith("LongLongLong$greatest/");
        assertThat(Arrays.stream(generatedClass.getDeclaredConstructors())
                .map(Executable::getParameterTypes)
                .flatMap(Arrays::stream)
                .anyMatch(generatedClass::equals))
                .isFalse();
        assertThat(Arrays.stream(generatedClass.getDeclaredMethods())
                .flatMap(method -> java.util.stream.Stream.concat(
                        Arrays.stream(method.getParameterTypes()),
                        java.util.stream.Stream.of(method.getReturnType())))
                .anyMatch(generatedClass::equals))
                .isFalse();

        assertThat(generatedClass.getDeclaredConstructors()).singleElement().satisfies(constructor -> {
            assertThat(Modifier.isPrivate(constructor.getModifiers())).isTrue();
            assertThat(constructor.getParameterCount()).isZero();
        });
        assertThat(Arrays.stream(generatedClass.getDeclaredMethods())
                .filter(method -> !method.isSynthetic()))
                .singleElement()
                .satisfies(method -> {
                    assertThat(method.getName()).isEqualTo("greatest");
                    assertThat(Modifier.isPublic(method.getModifiers())).isTrue();
                    assertThat(Modifier.isStatic(method.getModifiers())).isTrue();
                    assertThat(method.getReturnType()).isEqualTo(Long.class);
                    assertThat(method.getParameterTypes()).containsExactly(Long.class, Long.class, Long.class);
                });

        Object[] arguments = atStage("CONSTRUCT", () -> new Object[] {3L, 7L, 5L});
        assertThat(atStage("FIRST_EXECUTION", () -> generated.execute(arguments))).isEqualTo(7L);
    }

    @Test
    void testComparisonOrderTieIdentityAndNullShortCircuit()
            throws Throwable
    {
        ComparisonProbe probe = new ComparisonProbe(false);
        GeneratedFunction greatest = generate(false, 4, Box.class, probe.methodHandle());

        Box first = new Box(7, "first");
        Box equal = new Box(7, "equal");
        Box larger = new Box(9, "larger");
        Box last = new Box(8, "last");
        assertThat(greatest.execute(new Object[] {first, equal, larger, last})).isSameAs(larger);
        assertThat(probe.comparisons()).containsExactly("equal:first", "larger:first", "last:larger");

        probe.clear();
        assertThat(greatest.execute(new Object[] {first, null, larger, last})).isNull();
        assertThat(probe.comparisons()).isEmpty();
    }

    @Test
    void testLeastAndComparisonExceptionOrder()
            throws Throwable
    {
        ComparisonProbe probe = new ComparisonProbe(true);
        GeneratedFunction least = generate(true, 4, Box.class, probe.methodHandle());
        Box first = new Box(7, "first");
        Box smaller = new Box(3, "smaller");
        Box throwing = new Box(2, "throwing");
        Box skipped = new Box(1, "skipped");
        probe.throwOn("throwing");

        assertThatThrownBy(() -> least.execute(new Object[] {first, smaller, throwing, skipped}))
                .isInstanceOf(TestFailure.class)
                .hasMessage("throwing");
        assertThat(probe.comparisons()).containsExactly("smaller:first", "throwing:smaller");
    }

    @Test
    void testSpecializationCacheIdentity()
    {
        TestingFunctionResolution functions = new TestingFunctionResolution();
        ResolvedFunction resolved = functions.resolveFunction("greatest", fromTypes(Collections.nCopies(8, BIGINT)));
        InvocationConvention convention = new InvocationConvention(Collections.nCopies(8, BOXED_NULLABLE), NULLABLE_RETURN, false, false);

        ScalarFunctionImplementation first = functions.getPlannerContext().getFunctionManager().getScalarFunctionImplementation(resolved, convention);
        ScalarFunctionImplementation second = functions.getPlannerContext().getFunctionManager().getScalarFunctionImplementation(resolved, convention);
        assertThat(second).isSameAs(first);
        assertThat(second.getMethodHandle()).isSameAs(first.getMethodHandle());
    }

    @Test
    void testGeometricScalingAndExactArityBoundary()
            throws Throwable
    {
        for (boolean min : new boolean[] {false, true}) {
            for (Class<?> javaType : List.of(Long.class, Double.class)) {
                MethodHandle comparison = comparison(javaType, min);
                for (int arity : new int[] {1, 8, 32, 64, 127}) {
                    GeneratedFunction generated = atStage(
                            "GENERATE_DEFINE min=" + min + " type=" + javaType.getSimpleName() + " arity=" + arity,
                            () -> generate(min, arity, javaType, comparison));
                    Object[] arguments = atStage(
                            "PREPARE_ARGUMENTS min=" + min + " type=" + javaType.getSimpleName() + " arity=" + arity,
                            () -> arguments(javaType, arity));
                    Object result = atStage("FIRST_EXECUTION min=" + min + " type=" + javaType.getSimpleName() + " arity=" + arity,
                            () -> generated.execute(arguments));
                    assertThat(result).isEqualTo(min ? arguments[0] : arguments[arity - 1]);
                    assertThat(generated.method().type().parameterList())
                            .hasSize(arity)
                            .containsOnly(javaType);
                }

                assertThatThrownBy(() -> atStage(
                        "GENERATE_DEFINE min=" + min + " type=" + javaType.getSimpleName() + " arity=128",
                        () -> generate(min, 128, javaType, comparison)))
                        .isInstanceOf(AssertionError.class)
                        .hasCauseInstanceOf(TrinoException.class)
                        .hasRootCauseMessage("Too many arguments for function call %s()".formatted(min ? "least" : "greatest"));
            }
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

    @Test
    void testInaccessibleRepresentationLinkageAndLifetime()
    {
        InaccessibleReferences references = compileAndExecuteInaccessibleRepresentation();
        assertEventually(new Duration(10, SECONDS), () -> {
            System.gc();
            assertThat(references.representationClass().get()).isNull();
            assertThat(references.classLoader().get()).isNull();
        });
    }

    private static WeakReference<Class<?>> compileAndExecuteCollectable()
    {
        try {
            GeneratedFunction generated = generate(false, 8, Long.class, longComparison(false));
            assertThat(generated.execute(arguments(Long.class, 8))).isEqualTo(7L);
            return new WeakReference<>(generated.generatedClass());
        }
        catch (Throwable throwable) {
            throw new AssertionError(throwable);
        }
    }

    private static InaccessibleReferences compileAndExecuteInaccessibleRepresentation()
    {
        try (URLClassLoader pluginLoader = new URLClassLoader(new URL[0], TestGreatestLeastGeneration.class.getClassLoader())) {
            Object first = pluginValue(pluginLoader, 7);
            Class<?> pluginValueClass = first.getClass();
            Object equal = pluginValue(pluginLoader, 7);
            Object larger = pluginValue(pluginLoader, 9);
            Object last = pluginValue(pluginLoader, 8);

            MethodHandle generated = atStage(
                    "GENERATE_DEFINE inaccessible representation",
                    () -> generateMethodHandle(false, 4, pluginValueClass, pluginComparison()));
            assertThat(generated.type().parameterList()).containsOnly(pluginValueClass);
            assertThat(generated.type().returnType()).isEqualTo(pluginValueClass);
            MethodHandle spreader = generated.asSpreader(Object[].class, 4);

            assertThat(atStage("FIRST_EXECUTION inaccessible representation", () -> spreader.invoke(new Object[] {first, equal, larger, last})))
                    .isSameAs(larger);

            assertThat(atStage("FIRST_EXECUTION inaccessible null", () -> spreader.invoke(new Object[] {first, null, larger, last})))
                    .isNull();

            return new InaccessibleReferences(new WeakReference<>(pluginValueClass), new WeakReference<>(pluginLoader));
        }
        catch (Throwable throwable) {
            throw new AssertionError(throwable);
        }
    }

    private static MethodHandle pluginComparison()
    {
        try {
            return MethodHandles.lookup().findStatic(
                    TestGreatestLeastGeneration.class,
                    "greaterThanPluginValue",
                    methodType(boolean.class, PluginValue.class, PluginValue.class));
        }
        catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static boolean greaterThanPluginValue(PluginValue left, PluginValue right)
    {
        return left.value() > right.value();
    }

    private static Object pluginValue(ClassLoader classLoader, int value)
    {
        return Proxy.newProxyInstance(classLoader, new Class<?>[] {PluginValue.class}, (proxy, method, arguments) -> switch (method.getName()) {
            case "value" -> value;
            case "toString" -> Integer.toString(value);
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == arguments[0];
            default -> throw new UnsupportedOperationException(method.toString());
        });
    }

    private static MethodHandle comparison(Class<?> javaType, boolean min)
    {
        try {
            String name = javaType == Long.class ? (min ? "lessThanLong" : "greaterThanLong") : (min ? "lessThanDouble" : "greaterThanDouble");
            return MethodHandles.lookup().findStatic(TestGreatestLeastGeneration.class, name, methodType(boolean.class, javaType, javaType));
        }
        catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static boolean lessThanLong(Long left, Long right)
    {
        return left < right;
    }

    private static boolean greaterThanLong(Long left, Long right)
    {
        return left > right;
    }

    private static boolean lessThanDouble(Double left, Double right)
    {
        return left < right;
    }

    private static boolean greaterThanDouble(Double left, Double right)
    {
        return left > right;
    }

    private static Object[] arguments(Class<?> javaType, int arity)
    {
        Object[] arguments = new Object[arity];
        for (int index = 0; index < arity; index++) {
            if (javaType == Long.class) {
                arguments[index] = (long) index;
            }
            else {
                arguments[index] = (double) index;
            }
        }
        return arguments;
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

    public record Box(int value, String name) {}

    public interface PluginValue
    {
        int value();
    }

    private record InaccessibleReferences(WeakReference<Class<?>> representationClass, WeakReference<ClassLoader> classLoader) {}

    private static final class ComparisonProbe
    {
        private final List<String> comparisons = new ArrayList<>();
        private final boolean min;
        private String throwOn;

        private ComparisonProbe(boolean min)
        {
            this.min = min;
        }

        public MethodHandle methodHandle()
        {
            try {
                return MethodHandles.lookup()
                        .findVirtual(ComparisonProbe.class, "compare", methodType(boolean.class, Box.class, Box.class))
                        .bindTo(this);
            }
            catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        private boolean compare(Box left, Box right)
        {
            comparisons.add(left.name() + ":" + right.name());
            if (left.name().equals(throwOn)) {
                throw new TestFailure(left.name());
            }
            return min ? left.value() < right.value() : left.value() > right.value();
        }

        public List<String> comparisons()
        {
            return List.copyOf(comparisons);
        }

        public void clear()
        {
            comparisons.clear();
        }

        public void throwOn(String name)
        {
            throwOn = name;
        }
    }

    private static final class TestFailure
            extends RuntimeException
    {
        private TestFailure(String message)
        {
            super(message);
        }
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T>
    {
        T get()
                throws Throwable;
    }
}
