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

import io.airlift.units.Duration;
import io.trino.spi.TrinoException;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static io.trino.spi.StandardErrorCode.NOT_SUPPORTED;
import static io.trino.sql.gen.VarArgsToArrayAdapterGenerator.generateVarArgsToArrayAdapter;
import static io.trino.testing.assertions.Assert.assertEventually;
import static io.trino.util.Reflection.methodHandle;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestVarArgsToArrayAdapterGeneration
{
    private static final MethodHandle CREATE_STATE = methodHandle(TestVarArgsToArrayAdapterGeneration.class, "createState");
    private static final MethodHandle CAPTURE = methodHandle(TestVarArgsToArrayAdapterGeneration.class, "capture", Object.class, Object[].class);
    private static final MethodHandle CAPTURE_AND_MAYBE_FAIL = methodHandle(TestVarArgsToArrayAdapterGeneration.class, "captureAndMaybeFail", Object.class, Object[].class);
    private static final MethodHandle ARRAY_LENGTH = methodHandle(TestVarArgsToArrayAdapterGeneration.class, "arrayLength", Object.class, Object[].class);
    private static final MethodHandle SUM = methodHandle(TestVarArgsToArrayAdapterGeneration.class, "sum", Object.class, long[].class);

    private static final AtomicInteger STATE_IDS = new AtomicInteger();

    @Test
    public void testReferenceOrderingNullsAndArrayReuse()
            throws Throwable
    {
        VarArgsToArrayAdapterGenerator.MethodHandleAndConstructor generated = atStage(
                "GENERATE_DEFINE",
                () -> generateVarArgsToArrayAdapter(Object[].class, Object.class, 3, CAPTURE, CREATE_STATE));
        VarArgsToArrayAdapterGenerator.VarArgsToArrayAdapterState state = atStage(
                "CONSTRUCT",
                () -> (VarArgsToArrayAdapterGenerator.VarArgsToArrayAdapterState) generated.getConstructor().invokeWithArguments());

        assertThat(state.userState).isInstanceOf(TestState.class);
        assertThat((Object[]) state.args).containsExactly(null, null, null);

        Object[] first = atStage("FIRST_EXECUTION", () -> (Object[]) generated.getMethodHandle().invokeWithArguments(state, "first", null, "third"));
        assertThat(first).containsExactly("first", null, "third");

        Object[] second = atStage("SECOND_EXECUTION", () -> (Object[]) generated.getMethodHandle().invokeWithArguments(state, "next", "middle", "last"));
        assertThat(second).isSameAs(first);
        assertThat(first).containsExactly("next", "middle", "last");

        VarArgsToArrayAdapterGenerator.VarArgsToArrayAdapterState independent =
                (VarArgsToArrayAdapterGenerator.VarArgsToArrayAdapterState) generated.getConstructor().invokeWithArguments();
        assertThat(independent).isNotSameAs(state);
        assertThat(independent.userState).isNotSameAs(state.userState);
        assertThat(independent.args).isNotSameAs(state.args);
        assertThat(((TestState) independent.userState).id).isNotEqualTo(((TestState) state.userState).id);
    }

    @Test
    public void testExceptionLeavesFullyWrittenReusableArray()
            throws Throwable
    {
        VarArgsToArrayAdapterGenerator.MethodHandleAndConstructor generated = generateVarArgsToArrayAdapter(
                Object[].class,
                Object.class,
                3,
                CAPTURE_AND_MAYBE_FAIL,
                CREATE_STATE);
        VarArgsToArrayAdapterGenerator.VarArgsToArrayAdapterState state =
                (VarArgsToArrayAdapterGenerator.VarArgsToArrayAdapterState) generated.getConstructor().invokeWithArguments();
        TestState userState = (TestState) state.userState;
        userState.fail = true;

        assertThatThrownBy(() -> generated.getMethodHandle().invokeWithArguments(state, "one", "two", "three"))
                .describedAs("FIRST_EXECUTION")
                .isInstanceOf(TestFailure.class)
                .hasMessage("failure 1");
        assertThat(userState.lastArray).isSameAs(state.args);
        assertThat(userState.lastArray).containsExactly("one", "two", "three");

        userState.fail = false;
        Object[] result = (Object[]) generated.getMethodHandle().invokeWithArguments(state, "four", null, "six");
        assertThat(result).isSameAs(userState.lastArray);
        assertThat(result).containsExactly("four", null, "six");
        assertThat(userState.invocations).isEqualTo(2);
    }

    @Test
    public void testZeroOnePrimitiveAndUnboxing()
            throws Throwable
    {
        VarArgsToArrayAdapterGenerator.MethodHandleAndConstructor zero = generateVarArgsToArrayAdapter(
                int.class,
                Object.class,
                0,
                ARRAY_LENGTH,
                CREATE_STATE);
        Object zeroState = zero.getConstructor().invokeWithArguments();
        assertThat(zero.getMethodHandle().invokeWithArguments(zeroState)).isEqualTo(0);
        assertThat(zero.getMethodHandle().invokeWithArguments(zeroState)).isEqualTo(0);

        VarArgsToArrayAdapterGenerator.MethodHandleAndConstructor one = generateVarArgsToArrayAdapter(
                long.class,
                long.class,
                1,
                SUM,
                CREATE_STATE);
        VarArgsToArrayAdapterGenerator.VarArgsToArrayAdapterState oneState =
                (VarArgsToArrayAdapterGenerator.VarArgsToArrayAdapterState) one.getConstructor().invokeWithArguments();
        assertThat(one.getMethodHandle().type()).isEqualTo(MethodType.methodType(long.class, VarArgsToArrayAdapterGenerator.VarArgsToArrayAdapterState.class, long.class));
        assertThat(one.getMethodHandle().invokeWithArguments(oneState, Long.valueOf(41))).isEqualTo(41L);
        assertThatThrownBy(() -> one.getMethodHandle().invokeWithArguments(oneState, (Object) null))
                .isInstanceOf(NullPointerException.class);
        assertThat((long[]) oneState.args).containsExactly(41L);
    }

    @Test
    public void testHiddenGeneratedTopologyAndCollectability()
            throws Throwable
    {
        VarArgsToArrayAdapterGenerator.MethodHandleAndConstructor generated = generateVarArgsToArrayAdapter(
                long.class,
                long.class,
                1,
                SUM,
                CREATE_STATE);
        Class<?> adapterClass = MethodHandles.publicLookup().revealDirect(generated.getMethodHandle()).getDeclaringClass();
        Class<?> factoryClass = MethodHandles.publicLookup().revealDirect(generated.getConstructor()).getDeclaringClass();
        assertThat(adapterClass).isSameAs(factoryClass);
        assertThat(adapterClass.isHidden()).isTrue();
        assertThat(adapterClass.getName()).startsWith("io.trino.sql.gen.VarArgsToArrayAdapter/");
        assertThat(adapterClass.getClassLoader()).isSameAs(VarArgsToArrayAdapterGenerator.class.getClassLoader());

        GeneratedReferences references = generateExecuteAndRelease();
        assertEventually(new Duration(10, SECONDS), () -> {
            System.gc();
            assertThat(references.generatedClass().get()).isNull();
            assertThat(references.classLoader().get()).isSameAs(VarArgsToArrayAdapterGenerator.class.getClassLoader());
        });
    }

    @Test
    public void testChildLoaderElementTypeIsRejected()
            throws Exception
    {
        Class<?> childType = new CopyingClassLoader(getClass().getClassLoader()).copy(ChildValue.class);
        Class<?> childArrayType = childType.arrayType();
        MethodHandle target = CAPTURE.asType(MethodType.methodType(Object[].class, Object.class, childArrayType));
        assertThatThrownBy(() -> generateVarArgsToArrayAdapter(Object[].class, childType, 1, target, CREATE_STATE))
                .describedAs("DEFINE child-loader element type")
                .isInstanceOfAny(LinkageError.class, RuntimeException.class);
    }

    @Test
    public void testExactArgumentBoundaries()
            throws Throwable
    {
        VarArgsToArrayAdapterGenerator.MethodHandleAndConstructor oneSlot = atStage(
                "GENERATE_DEFINE one-slot=253",
                () -> generateVarArgsToArrayAdapter(int.class, Object.class, 253, ARRAY_LENGTH, CREATE_STATE));
        Object oneSlotState = atStage("CONSTRUCT one-slot=253", () -> oneSlot.getConstructor().invokeWithArguments());
        List<Object> oneSlotArguments = new ArrayList<>(254);
        oneSlotArguments.add(oneSlotState);
        for (int index = 0; index < 253; index++) {
            oneSlotArguments.add(index);
        }
        assertThat(atStage("FIRST_EXECUTION one-slot=253", () -> oneSlot.getMethodHandle().invokeWithArguments(oneSlotArguments))).isEqualTo(253);

        assertThatThrownBy(() -> generateVarArgsToArrayAdapter(int.class, Object.class, 254, ARRAY_LENGTH, CREATE_STATE))
                .describedAs("VALIDATE_ARITY one-slot=254")
                .isInstanceOf(TrinoException.class)
                .satisfies(failure -> assertThat(((TrinoException) failure).getErrorCode()).isEqualTo(NOT_SUPPORTED.toErrorCode()))
                .hasMessageContaining("Too many arguments for vararg function");

        VarArgsToArrayAdapterGenerator.MethodHandleAndConstructor twoSlot = atStage(
                "GENERATE_DEFINE two-slot=126",
                () -> generateVarArgsToArrayAdapter(long.class, long.class, 126, SUM, CREATE_STATE));
        Object twoSlotState = atStage("CONSTRUCT two-slot=126", () -> twoSlot.getConstructor().invokeWithArguments());
        List<Object> twoSlotArguments = new ArrayList<>(127);
        twoSlotArguments.add(twoSlotState);
        for (int index = 0; index < 126; index++) {
            twoSlotArguments.add((long) index);
        }
        assertThat(atStage("FIRST_EXECUTION two-slot=126", () -> twoSlot.getMethodHandle().invokeWithArguments(twoSlotArguments))).isEqualTo(7_875L);

        assertThatThrownBy(() -> generateVarArgsToArrayAdapter(long.class, long.class, 127, SUM, CREATE_STATE))
                .describedAs("LINK_METHOD_HANDLE two-slot=127")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("bad parameter count 256");
    }

    private static GeneratedReferences generateExecuteAndRelease()
            throws Throwable
    {
        VarArgsToArrayAdapterGenerator.MethodHandleAndConstructor generated = generateVarArgsToArrayAdapter(
                long.class,
                long.class,
                1,
                SUM,
                CREATE_STATE);
        Object state = generated.getConstructor().invokeWithArguments();
        assertThat(generated.getMethodHandle().invokeWithArguments(state, 7L)).isEqualTo(7L);
        Class<?> generatedClass = MethodHandles.publicLookup().revealDirect(generated.getMethodHandle()).getDeclaringClass();
        return new GeneratedReferences(new WeakReference<>(generatedClass), new WeakReference<>(generatedClass.getClassLoader()));
    }

    public static Object createState()
    {
        return new TestState(STATE_IDS.incrementAndGet());
    }

    public static Object[] capture(Object state, Object[] values)
    {
        TestState testState = (TestState) state;
        testState.invocations++;
        testState.lastArray = values;
        return values;
    }

    public static Object[] captureAndMaybeFail(Object state, Object[] values)
    {
        TestState testState = (TestState) state;
        testState.invocations++;
        testState.lastArray = values;
        if (testState.fail) {
            throw new TestFailure("failure " + testState.invocations);
        }
        return values;
    }

    public static int arrayLength(Object state, Object[] values)
    {
        return values.length;
    }

    public static long sum(Object state, long[] values)
    {
        return Arrays.stream(values).sum();
    }

    private static <T> T atStage(String stage, ThrowingSupplier<T> supplier)
            throws Throwable
    {
        try {
            return supplier.get();
        }
        catch (Throwable failure) {
            throw new AssertionError("stage=" + stage, failure);
        }
    }

    private interface ThrowingSupplier<T>
    {
        T get()
                throws Throwable;
    }

    private record GeneratedReferences(WeakReference<Class<?>> generatedClass, WeakReference<ClassLoader> classLoader) {}

    public static final class ChildValue {}

    private static final class TestState
    {
        private final int id;
        private int invocations;
        private Object[] lastArray;
        private boolean fail;

        private TestState(int id)
        {
            this.id = id;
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

    @SuppressWarnings("BanClassLoader")
    private static final class CopyingClassLoader
            extends ClassLoader
    {
        private CopyingClassLoader(ClassLoader parent)
        {
            super(parent);
        }

        private Class<?> copy(Class<?> source)
                throws IOException
        {
            String resource = source.getName().replace('.', '/') + ".class";
            try (InputStream input = source.getClassLoader().getResourceAsStream(resource)) {
                if (input == null) {
                    throw new IOException("Missing class resource " + resource);
                }
                byte[] bytes = input.readAllBytes();
                return defineClass(source.getName(), bytes, 0, bytes.length);
            }
        }
    }
}
