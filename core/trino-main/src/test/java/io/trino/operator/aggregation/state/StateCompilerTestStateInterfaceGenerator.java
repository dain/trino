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
package io.trino.operator.aggregation.state;

import io.trino.server.PluginClassLoader;
import io.trino.spi.function.AccumulatorState;

import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandles;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static java.lang.classfile.ClassFile.ACC_ABSTRACT;
import static java.lang.classfile.ClassFile.ACC_FINAL;
import static java.lang.classfile.ClassFile.ACC_INTERFACE;
import static java.lang.classfile.ClassFile.ACC_PUBLIC;
import static java.lang.classfile.ClassFile.ACC_STATIC;
import static java.lang.constant.ConstantDescs.CD_long;

final class StateCompilerTestStateInterfaceGenerator
{
    private static final AtomicLong NEXT_CLASS_ID = new AtomicLong();

    private StateCompilerTestStateInterfaceGenerator() {}

    public static Class<? extends AccumulatorState> generateLongStateInterface(int fieldCount)
    {
        return generateLongStateInterface(new GeneratedInterfaceClassLoader(StateCompilerTestStateInterfaceGenerator.class.getClassLoader()), fieldCount);
    }

    public static Class<? extends AccumulatorState> generateLongStateInterface(ClassLoader classLoader, int fieldCount)
    {
        String className = StateCompilerTestStateInterfaceGenerator.class.getPackageName() + ".GeneratedLongState" + NEXT_CLASS_ID.incrementAndGet();
        byte[] classFile = ClassFile.of().build(ClassDesc.of(className), classBuilder -> {
            classBuilder.withFlags(ACC_PUBLIC | ACC_INTERFACE | ACC_ABSTRACT)
                    .withInterfaceSymbols(ClassDesc.of(AccumulatorState.class.getName()));

            for (int field = 0; field < fieldCount; field++) {
                String fieldName = "Field%05d".formatted(field);
                classBuilder.withMethod("get" + fieldName, MethodTypeDesc.of(CD_long), ACC_PUBLIC | ACC_ABSTRACT, _ -> {});
                classBuilder.withMethod("set" + fieldName, MethodTypeDesc.of(ConstantDescs.CD_void, CD_long), ACC_PUBLIC | ACC_ABSTRACT, _ -> {});
            }
        });

        return ((GeneratedInterfaceClassLoader) classLoader).define(className, classFile)
                .asSubclass(AccumulatorState.class);
    }

    public static MethodHandles.Lookup generatePluginLookup(ClassLoader classLoader)
    {
        GeneratedInterfaceClassLoader pluginClassLoader = (GeneratedInterfaceClassLoader) classLoader;
        String className = StateCompilerTestStateInterfaceGenerator.class.getPackageName() + ".GeneratedLookupProvider" + NEXT_CLASS_ID.incrementAndGet();
        ClassDesc methodHandles = ClassDesc.of(MethodHandles.class.getName());
        ClassDesc lookup = ClassDesc.of(MethodHandles.Lookup.class.getName());
        MethodTypeDesc lookupMethodType = MethodTypeDesc.of(lookup);
        byte[] classFile = ClassFile.of().build(ClassDesc.of(className), classBuilder -> classBuilder
                .withFlags(ACC_PUBLIC | ACC_FINAL)
                .withMethodBody("lookup", lookupMethodType, ACC_PUBLIC | ACC_STATIC, code -> code
                        .invokestatic(methodHandles, "lookup", lookupMethodType)
                        .areturn()));

        try {
            return (MethodHandles.Lookup) pluginClassLoader.define(className, classFile).getMethod("lookup").invoke(null);
        }
        catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    @SuppressWarnings("BanClassLoader")
    private static final class GeneratedInterfaceClassLoader
            extends PluginClassLoader
    {
        private GeneratedInterfaceClassLoader(ClassLoader spiClassLoader)
        {
            super("state-compiler-test", List.of(), spiClassLoader, List.of("io.trino.spi."), List.of());
        }

        public Class<?> define(String className, byte[] classFile)
        {
            return defineClass(className, classFile, 0, classFile.length);
        }
    }
}
