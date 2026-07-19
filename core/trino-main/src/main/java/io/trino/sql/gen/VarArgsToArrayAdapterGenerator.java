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

import com.google.common.collect.ImmutableList;
import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.HiddenClassDefiner;
import io.airlift.classfile.MethodDefinition;
import io.airlift.classfile.Parameter;
import io.trino.annotation.UsedByGeneratedCode;

import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Array;
import java.util.List;

import static com.google.common.base.Preconditions.checkArgument;
import static io.airlift.classfile.BytecodeExpressions.boundMethodHandle;
import static io.airlift.classfile.BytecodeExpressions.newArray;
import static io.airlift.classfile.BytecodeExpressions.newInstance;
import static io.airlift.classfile.Parameter.arg;
import static io.trino.spi.StandardErrorCode.NOT_SUPPORTED;
import static io.trino.util.Failures.checkCondition;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.lang.reflect.AccessFlag.STATIC;
import static java.util.Collections.nCopies;
import static java.util.Objects.requireNonNull;

public final class VarArgsToArrayAdapterGenerator
{
    private static final HiddenClassDefiner HIDDEN_CLASS_DEFINER = HiddenClassDefiner.builder(MethodHandles.lookup()).build();

    private VarArgsToArrayAdapterGenerator() {}

    public static class MethodHandleAndConstructor
    {
        private final MethodHandle methodHandle;
        private final MethodHandle constructor;

        private MethodHandleAndConstructor(MethodHandle methodHandle, MethodHandle constructor)
        {
            this.methodHandle = requireNonNull(methodHandle, "methodHandle is null");
            this.constructor = requireNonNull(constructor, "constructor is null");
        }

        public MethodHandle getMethodHandle()
        {
            return methodHandle;
        }

        public MethodHandle getConstructor()
        {
            return constructor;
        }
    }

    @UsedByGeneratedCode
    public static final class VarArgsToArrayAdapterState
    {
        /**
         * User state created by provided user state factory
         */
        public final Object userState;

        /**
         * Array of argument, such as long[], Block[]
         */
        public final Object args;

        public VarArgsToArrayAdapterState(Object userState, Object args)
        {
            this.userState = userState;
            this.args = requireNonNull(args, "args is null");
        }
    }

    public static MethodHandleAndConstructor generateVarArgsToArrayAdapter(
            Class<?> returnType,
            Class<?> javaType,
            int argsLength,
            MethodHandle function,
            MethodHandle userStateFactory)
    {
        requireNonNull(returnType, "returnType is null");
        requireNonNull(javaType, "javaType is null");
        requireNonNull(function, "function is null");
        requireNonNull(userStateFactory, "userStateFactory is null");

        checkCondition(argsLength <= 253, NOT_SUPPORTED, "Too many arguments for vararg function");

        MethodType methodType = function.type();
        Class<?> javaArrayType = toArrayClass(javaType);
        checkArgument(methodType.returnType() == returnType, "returnType does not match");
        checkArgument(methodType.parameterList().equals(ImmutableList.of(Object.class, javaArrayType)), "parameter types do not match");

        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(VarArgsToArrayAdapterGenerator.class.getPackageName() + ".VarArgsToArrayAdapter"))
                .access(PUBLIC, FINAL);
        definition.defaultConstructor().access(PRIVATE);

        // generate userState constructor
        MethodDefinition stateFactoryDefinition = definition.method("createState", VarArgsToArrayAdapterState.class)
                .access(PUBLIC, STATIC);

        stateFactoryDefinition.body()
                .comment("create userState for current instance")
                .ret(newInstance(
                        VarArgsToArrayAdapterState.class,
                        boundMethodHandle(userStateFactory).invoke(),
                        newArray(javaArrayType, argsLength).cast(Object.class)));

        // generate adapter method
        ImmutableList.Builder<Parameter> parameterListBuilder = ImmutableList.builder();
        parameterListBuilder.add(arg("userState", VarArgsToArrayAdapterState.class));
        for (int i = 0; i < argsLength; i++) {
            parameterListBuilder.add(arg("input_" + i, javaType));
        }
        List<Parameter> parameterList = parameterListBuilder.build();

        MethodDefinition methodDefinition = definition.method("varArgsToArray", returnType, parameterList.toArray(Parameter[]::new))
                .access(PUBLIC, STATIC);
        CodeBlock.Builder body = methodDefinition.body();

        BytecodeExpression userState = parameterList.get(0).getField("userState", Object.class);
        BytecodeExpression args = parameterList.get(0).getField("args", Object.class).cast(javaArrayType);
        for (int i = 0; i < argsLength; i++) {
            body.append(args.setElement(i, parameterList.get(i + 1)));
        }

        BytecodeExpression invocation = boundMethodHandle(function).invoke(userState, args);
        if (returnType == void.class) {
            body.append(invocation).ret();
        }
        else {
            body.ret(invocation);
        }

        // define class
        MethodHandles.Lookup generatedLookup = HIDDEN_CLASS_DEFINER.defineClass(definition.build());
        Class<?> generatedClass = generatedLookup.lookupClass();
        try {
            return new MethodHandleAndConstructor(
                    generatedLookup.findStatic(
                            generatedClass,
                            "varArgsToArray",
                            MethodType.methodType(
                                    returnType,
                                    ImmutableList.<Class<?>>builder()
                                            .add(VarArgsToArrayAdapterState.class)
                                            .addAll(nCopies(argsLength, javaType))
                                            .build())),
                    generatedLookup.findStatic(generatedClass, "createState", MethodType.methodType(VarArgsToArrayAdapterState.class)));
        }
        catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static Class<?> toArrayClass(Class<?> elementType)
    {
        return Array.newInstance(elementType, 0).getClass();
    }
}
