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
package io.trino.type;

import io.airlift.units.Duration;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ByteVector;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.LongFunction;
import java.util.function.LongUnaryOperator;

import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.testing.assertions.Assert.assertEventually;
import static io.trino.util.SingleAccessMethodCompiler.compileSingleAccessMethod;
import static java.lang.classfile.ClassFile.ACC_ABSTRACT;
import static java.lang.classfile.ClassFile.ACC_INTERFACE;
import static java.lang.classfile.ClassFile.ACC_PUBLIC;
import static java.lang.constant.ConstantDescs.CD_Object;
import static java.lang.constant.ConstantDescs.CD_long;
import static java.lang.invoke.MethodHandles.lookup;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestSingleAccessMethodCompiler
{
    private static long acceptedValue;

    @Test
    public void testGeneratedShapeAndFirstExecution()
            throws ReflectiveOperationException
    {
        LongUnaryOperator addOne = atStage("GENERATE_DEFINE_CONSTRUCT", () -> compileSingleAccessMethod(
                "AddOne",
                LongUnaryOperator.class,
                lookup().findStatic(TestSingleAccessMethodCompiler.class, "increment", MethodType.methodType(long.class, long.class))));

        Class<?> generatedClass = addOne.getClass();
        assertThat(generatedClass.isHidden()).isTrue();
        assertThat(generatedClass.getPackageName()).isEqualTo(io.trino.util.SingleAccessMethodCompiler.class.getPackageName());
        assertThat(generatedClass.getSimpleName()).startsWith("SingleAccessMethod$AddOne/");
        assertThat(generatedClass.getClassLoader()).isSameAs(io.trino.util.SingleAccessMethodCompiler.class.getClassLoader());
        assertThat(Modifier.isPublic(generatedClass.getModifiers())).isTrue();
        assertThat(Modifier.isFinal(generatedClass.getModifiers())).isTrue();
        assertThat(generatedClass.isSynthetic()).isTrue();
        assertThat(generatedClass.getInterfaces()).containsExactly(LongUnaryOperator.class);
        assertThat(generatedClass.getDeclaredConstructors()).singleElement().satisfies(constructor -> {
            assertThat(Modifier.isPublic(constructor.getModifiers())).isTrue();
            assertThat(constructor.getParameterCount()).isZero();
        });
        assertThat(generatedClass.getDeclaredMethods()).singleElement().satisfies(method -> {
            assertThat(method.getName()).isEqualTo("applyAsLong");
            assertThat(method.getReturnType()).isEqualTo(long.class);
            assertThat(method.getParameterTypes()).containsExactly(long.class);
        });

        assertThat(atStage("FIRST_EXECUTION", () -> addOne.applyAsLong(1))).isEqualTo(2L);
    }

    @Test
    public void testBasicWithClassNameTooLong()
            throws ReflectiveOperationException
    {
        int symbolTableSizeLimit = 65535;
        int overflowingNameLength = 65550;
        StringBuilder builder = new StringBuilder(overflowingNameLength);
        for (int i = 0; i < 1150; i++) {
            builder.append("NameThatIsLongerThanTheAllowedSymbolTableUTF8ConstantSize");
        }
        String suggestedName = builder.toString();
        assertThat(suggestedName.length()).isEqualTo(overflowingNameLength);

        assertThatThrownBy(() -> new ByteVector().putUTF8(suggestedName))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("UTF8 string too large");

        LongUnaryOperator addOne = compileSingleAccessMethod(
                suggestedName,
                LongUnaryOperator.class,
                lookup().findStatic(TestSingleAccessMethodCompiler.class, "increment", MethodType.methodType(long.class, long.class)));
        assertThat(addOne.applyAsLong(1)).isEqualTo(2L);
        assertThat(addOne.getClass().getName().length()).isLessThan(symbolTableSizeLimit);
    }

    @Test
    public void testSuggestedNameIsSanitized()
            throws ReflectiveOperationException
    {
        LongUnaryOperator addOne = compileSingleAccessMethod(
                "1 bad/name.type",
                LongUnaryOperator.class,
                lookup().findStatic(TestSingleAccessMethodCompiler.class, "increment", MethodType.methodType(long.class, long.class)));
        assertThat(addOne.getClass().getSimpleName()).startsWith("SingleAccessMethod$1_bad_name_type/");
        assertThat(addOne.applyAsLong(1)).isEqualTo(2);
    }

    @Test
    public void testInheritedMethodAndIgnoredMethods()
            throws ReflectiveOperationException
    {
        InheritedAccess access = compileSingleAccessMethod(
                "Inherited",
                InheritedAccess.class,
                lookup().findStatic(TestSingleAccessMethodCompiler.class, "increment", MethodType.methodType(long.class, long.class)));

        assertThat(access.access(11)).isEqualTo(12);
        assertThat(access.defaultValue()).isEqualTo(7);
        assertThat(InheritedAccess.staticValue()).isEqualTo(9);
    }

    @Test
    public void testGenericErasureAndAdaptation()
            throws ReflectiveOperationException
    {
        @SuppressWarnings("unchecked")
        GenericAccess<String> print = (GenericAccess<String>) compileSingleAccessMethod(
                "GenericPrint",
                GenericAccess.class,
                lookup().findStatic(TestSingleAccessMethodCompiler.class, "appendMarker", MethodType.methodType(String.class, String.class)));
        assertThat(print.access("value")).isEqualTo("value!");

        @SuppressWarnings("unchecked")
        LongFunction<String> incrementAndPrint = (LongFunction<String>) compileSingleAccessMethod(
                "Print",
                LongFunction.class,
                lookup().findStatic(TestSingleAccessMethodCompiler.class, "incrementAndPrint", MethodType.methodType(String.class, long.class)));
        assertThat(incrementAndPrint.apply(1)).isEqualTo("2");
    }

    @Test
    public void testMethodSelectionRejections()
    {
        MethodHandle identity = MethodHandlesForTests.identity();
        assertRejected(NoAccessMethod.class, identity);
        assertRejected(ObjectMethodsOnly.class, identity);
        assertRejected(MultipleAccessMethods.class, identity);
        assertRejected(OverloadedAccessMethods.class, identity);
        assertRejected(DuplicateInheritedAccess.class, identity);
    }

    @Test
    public void testCovariantReturnLegacyBridgeBehavior()
    {
        CovariantAccess access = compileSingleAccessMethod(
                "Covariant",
                CovariantAccess.class,
                java.lang.invoke.MethodHandles.constant(String.class, "value"));
        assertThat(access.access()).isEqualTo("value");
        CovariantParent parent = access;
        assertThat(parent.access()).isEqualTo("value");
        assertThat(Arrays.stream(CovariantAccess.class.getMethods())
                .filter(Method::isBridge)
                .filter(Method::isDefault))
                .hasSize(1);
    }

    @Test
    public void testExceptionIdentityAndInvocationOrder()
            throws ReflectiveOperationException
    {
        ThrowingAccess throwing = compileSingleAccessMethod(
                "Throwing",
                ThrowingAccess.class,
                lookup().findStatic(TestSingleAccessMethodCompiler.class, "fail", MethodType.methodType(long.class, long.class)));

        assertThatThrownBy(() -> throwing.access(33))
                .isInstanceOf(TestFailure.class)
                .hasMessage("value 33");
    }

    @Test
    public void testVoidReturnAndExceptionIdentity()
            throws ReflectiveOperationException
    {
        VoidAccess access = compileSingleAccessMethod(
                "VoidAccess",
                VoidAccess.class,
                lookup().findStatic(TestSingleAccessMethodCompiler.class, "accept", MethodType.methodType(void.class, long.class)));
        acceptedValue = -1;
        access.accept(91);
        assertThat(acceptedValue).isEqualTo(91);

        VoidAccess throwing = compileSingleAccessMethod(
                "ThrowingVoidAccess",
                VoidAccess.class,
                lookup().findStatic(TestSingleAccessMethodCompiler.class, "failVoid", MethodType.methodType(void.class, long.class)));
        assertThatThrownBy(() -> throwing.accept(92))
                .isInstanceOf(TestFailure.class)
                .hasMessage("void value 92");
    }

    @Test
    public void testPackagePrivateAndChildLoaderInterfacesAreRejected()
            throws Exception
    {
        MethodHandle increment = lookup().findStatic(TestSingleAccessMethodCompiler.class, "increment", MethodType.methodType(long.class, long.class));
        assertThatThrownBy(() -> compileSingleAccessMethod("PackagePrivate", PackagePrivateAccess.class, increment))
                .describedAs("DEFINE package-private interface")
                .isInstanceOfAny(IllegalAccessError.class, RuntimeException.class);

        Class<?> childInterface = new CopyingClassLoader(TestSingleAccessMethodCompiler.class.getClassLoader()).copy(ChildLoaderAccess.class);
        assertThat(childInterface).isNotSameAs(ChildLoaderAccess.class);
        assertThatThrownBy(() -> compileUnchecked("ChildLoader", childInterface, increment))
                .describedAs("DEFINE child-loader interface")
                .isInstanceOfAny(ClassCastException.class, LinkageError.class, RuntimeException.class);
    }

    @Test
    public void testProductionBlockOperatorCacheAndDefaultMethod()
    {
        BlockTypeOperators operators = new BlockTypeOperators();
        BlockTypeOperators.BlockPositionHashCode first = operators.getHashCodeOperator(BIGINT);
        BlockTypeOperators.BlockPositionHashCode second = operators.getHashCodeOperator(BIGINT);
        assertThat(second).isSameAs(first);

        BlockBuilder blockBuilder = BIGINT.createFixedSizeBlockBuilder(2);
        BIGINT.writeLong(blockBuilder, 11);
        blockBuilder.appendNull();
        Block block = blockBuilder.build();
        assertThat(first.hashCode(block, 0)).isEqualTo(second.hashCode(block, 0));
        assertThat(first.hashCodeNullSafe(block, 1)).isEqualTo(TypeUtils.NULL_HASH_CODE);
    }

    @Test
    public void testExactJvmParameterSlotBoundary()
            throws Throwable
    {
        MethodHandle oneSlotTarget = java.lang.invoke.MethodHandles.dropArguments(
                java.lang.invoke.MethodHandles.constant(long.class, 42L),
                0,
                Collections.nCopies(254, Object.class));
        SingleAccessMethodCompilerScaleInterfaces.OneSlot254 oneSlot = atStage(
                "GENERATE_DEFINE_CONSTRUCT one-slot=254",
                () -> compileSingleAccessMethod(
                        "OneSlot254",
                        SingleAccessMethodCompilerScaleInterfaces.OneSlot254.class,
                        oneSlotTarget));
        assertThat(atStage(
                "FIRST_EXECUTION one-slot=254",
                () -> oneSlot.getClass().getMethod("access", Collections.nCopies(254, Object.class).toArray(Class<?>[]::new))
                        .invoke(oneSlot, new Object[254])))
                .isEqualTo(42L);

        MethodHandle twoSlotTarget = java.lang.invoke.MethodHandles.dropArguments(
                java.lang.invoke.MethodHandles.constant(long.class, 43L),
                0,
                Collections.nCopies(127, long.class));
        SingleAccessMethodCompilerScaleInterfaces.TwoSlot127 twoSlot = atStage(
                "GENERATE_DEFINE_CONSTRUCT two-slot=127",
                () -> compileSingleAccessMethod(
                        "TwoSlot127",
                        SingleAccessMethodCompilerScaleInterfaces.TwoSlot127.class,
                        twoSlotTarget));
        Object[] longArguments = new Object[127];
        Arrays.fill(longArguments, 0L);
        assertThat(atStage(
                "FIRST_EXECUTION two-slot=127",
                () -> twoSlot.getClass().getMethod("access", Collections.nCopies(127, long.class).toArray(Class<?>[]::new))
                        .invoke(twoSlot, longArguments)))
                .isEqualTo(43L);

        assertThatThrownBy(() -> defineInterfaceShape("OneSlot255", Collections.nCopies(255, CD_Object)))
                .describedAs("BUILD_SHAPE/DEFINE_INTERFACE one-slot=255")
                .isInstanceOf(ClassFormatError.class)
                .hasMessageContaining("Too many arguments");
        assertThatThrownBy(() -> defineInterfaceShape("TwoSlot128", Collections.nCopies(128, CD_long)))
                .describedAs("BUILD_SHAPE/DEFINE_INTERFACE two-slot=128")
                .isInstanceOf(ClassFormatError.class)
                .hasMessageContaining("Too many arguments");
    }

    @Test
    public void testGeneratedClassAndLoaderAreCollectableAfterExecution()
    {
        GeneratedReferences references = compileAndExecuteCollectable();
        assertEventually(new Duration(10, SECONDS), () -> {
            System.gc();
            assertThat(references.generatedClass().get()).isNull();
        });
        assertThat(references.classLoader().get()).isSameAs(io.trino.util.SingleAccessMethodCompiler.class.getClassLoader());
    }

    private static GeneratedReferences compileAndExecuteCollectable()
    {
        try {
            LongUnaryOperator generated = compileSingleAccessMethod(
                    "Collectable",
                    LongUnaryOperator.class,
                    lookup().findStatic(TestSingleAccessMethodCompiler.class, "increment", MethodType.methodType(long.class, long.class)));
            assertThat(generated.applyAsLong(41)).isEqualTo(42);
            return new GeneratedReferences(new WeakReference<>(generated.getClass()), new WeakReference<>(generated.getClass().getClassLoader()));
        }
        catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void assertRejected(Class<?> interfaceType, MethodHandle methodHandle)
    {
        assertThatThrownBy(() -> compileUnchecked("Rejected", interfaceType, methodHandle))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not have a single abstract method");
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Object compileUnchecked(String name, Class<?> interfaceType, MethodHandle methodHandle)
    {
        return compileSingleAccessMethod(name, (Class) interfaceType, methodHandle);
    }

    private static long increment(long x)
    {
        return x + 1;
    }

    private static String incrementAndPrint(long x)
    {
        return String.valueOf(x + 1);
    }

    private static String appendMarker(String value)
    {
        return value + "!";
    }

    private static long fail(long value)
    {
        throw new TestFailure("value " + value);
    }

    private static void accept(long value)
    {
        acceptedValue = value;
    }

    private static void failVoid(long value)
    {
        throw new TestFailure("void value " + value);
    }

    private static Class<?> defineInterfaceShape(String simpleName, List<ClassDesc> parameterTypes)
    {
        String className = TestSingleAccessMethodCompiler.class.getPackageName() + "." + simpleName;
        byte[] bytes = ClassFile.of().build(ClassDesc.of(className), builder -> builder
                .withFlags(ACC_PUBLIC | ACC_INTERFACE | ACC_ABSTRACT)
                .withMethod("access", MethodTypeDesc.of(CD_long, parameterTypes), ACC_PUBLIC | ACC_ABSTRACT, _ -> {}));
        return new ShapeClassLoader(TestSingleAccessMethodCompiler.class.getClassLoader()).define(className, bytes);
    }

    private static <T> T atStage(String stage, ThrowingSupplier<T> supplier)
    {
        try {
            return supplier.get();
        }
        catch (Throwable throwable) {
            throw new AssertionError("stage=" + stage, throwable);
        }
    }

    private interface ThrowingSupplier<T>
    {
        T get()
                throws Throwable;
    }

    public interface ParentAccess
    {
        long access(long value);
    }

    public interface InheritedAccess
            extends ParentAccess
    {
        default long defaultValue()
        {
            return 7;
        }

        static long staticValue()
        {
            return 9;
        }

        private static long privateValue()
        {
            return 10;
        }
    }

    public interface GenericAccess<T>
    {
        T access(T value);
    }

    public interface NoAccessMethod
    {
        default long value()
        {
            return 1;
        }
    }

    public interface ObjectMethodsOnly
    {
        boolean equals(Object other);

        int hashCode();

        String toString();
    }

    public interface MultipleAccessMethods
    {
        long first(long value);

        long second(long value);
    }

    public interface OverloadedAccessMethods
    {
        long access(long value);

        long access(long left, long right);
    }

    public interface DuplicateLeftAccess
    {
        long access(long value);
    }

    public interface DuplicateRightAccess
    {
        long access(long value);
    }

    public interface DuplicateInheritedAccess
            extends DuplicateLeftAccess, DuplicateRightAccess {}

    public interface CovariantParent
    {
        Object access();
    }

    public interface CovariantAccess
            extends CovariantParent
    {
        @Override
        String access();
    }

    public interface ThrowingAccess
    {
        long access(long value)
                throws IOException;
    }

    public interface VoidAccess
    {
        void accept(long value);
    }

    interface PackagePrivateAccess
    {
        long access(long value);
    }

    public interface ChildLoaderAccess
    {
        long access(long value);
    }

    private static final class TestFailure
            extends RuntimeException
    {
        private TestFailure(String message)
        {
            super(message);
        }
    }

    private record GeneratedReferences(WeakReference<Class<?>> generatedClass, WeakReference<ClassLoader> classLoader) {}

    private static final class MethodHandlesForTests
    {
        private MethodHandlesForTests() {}

        private static MethodHandle identity()
        {
            return java.lang.invoke.MethodHandles.identity(Object.class);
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

    @SuppressWarnings("BanClassLoader")
    private static final class ShapeClassLoader
            extends ClassLoader
    {
        private ShapeClassLoader(ClassLoader parent)
        {
            super(parent);
        }

        private Class<?> define(String name, byte[] bytes)
        {
            return defineClass(name, bytes, 0, bytes.length);
        }
    }
}
