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

import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.MethodDefinition;

import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.DynamicCallSiteDesc;
import java.lang.constant.MethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.LambdaMetafactory;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static io.airlift.classfile.BytecodeExpressions.invokeDynamic;
import static io.airlift.classfile.DescriptorUtils.classDesc;
import static io.airlift.classfile.DescriptorUtils.methodType;
import static java.lang.constant.ConstantDescs.CD_CallSite;
import static java.lang.constant.ConstantDescs.CD_MethodHandle;
import static java.lang.constant.ConstantDescs.CD_MethodHandles_Lookup;
import static java.lang.constant.ConstantDescs.CD_MethodType;
import static java.lang.constant.ConstantDescs.CD_String;

public final class LambdaMetafactoryGenerator
{
    private LambdaMetafactoryGenerator() {}

    public static <T> BytecodeExpression generateMetafactory(Class<T> interfaceType, MethodDefinition targetMethod, List<BytecodeExpression> additionalArguments)
    {
        Method interfaceMethod = getSingleAbstractMethod(interfaceType);

        List<java.lang.constant.ClassDesc> expectedTypes = new ArrayList<>();
        if (targetMethod.isStatic()) {
            additionalArguments.forEach(argument -> expectedTypes.add(argument.type()));
        }
        else {
            checkArgument(!additionalArguments.isEmpty() && additionalArguments.getFirst().type().equals(targetMethod.declaringType()),
                    "Expected first additional argument to be 'this' for non-static method");
            additionalArguments.subList(1, additionalArguments.size()).forEach(argument -> expectedTypes.add(argument.type()));
        }
        Arrays.stream(interfaceMethod.getParameterTypes()).map(io.airlift.classfile.DescriptorUtils::classDesc).forEach(expectedTypes::add);
        checkArgument(expectedTypes.equals(targetMethod.methodType().parameterList()),
                "Expected target method to have parameter types %s, but has %s",
                expectedTypes,
                targetMethod.methodType().parameterList());

        MethodTypeDesc interfaceMethodType = methodType(interfaceMethod);
        MethodHandleDesc targetHandle = MethodHandleDesc.ofMethod(
                targetMethod.isStatic() ? DirectMethodHandleDesc.Kind.STATIC : DirectMethodHandleDesc.Kind.VIRTUAL,
                targetMethod.declaringType(),
                targetMethod.name(),
                targetMethod.methodType());
        MethodTypeDesc bootstrapType = MethodTypeDesc.of(
                CD_CallSite,
                CD_MethodHandles_Lookup,
                CD_String,
                CD_MethodType,
                CD_MethodType,
                CD_MethodHandle,
                CD_MethodType);
        DirectMethodHandleDesc bootstrap = MethodHandleDesc.ofMethod(
                DirectMethodHandleDesc.Kind.STATIC,
                classDesc(LambdaMetafactory.class),
                "metafactory",
                bootstrapType);
        DynamicCallSiteDesc callSite = DynamicCallSiteDesc.of(
                bootstrap,
                "build",
                MethodTypeDesc.of(classDesc(interfaceType), additionalArguments.stream().map(BytecodeExpression::type).toList()),
                interfaceMethodType,
                targetHandle,
                interfaceMethodType);
        return invokeDynamic(callSite, additionalArguments.toArray(BytecodeExpression[]::new));
    }

    private static <T> Method getSingleAbstractMethod(Class<T> interfaceType)
    {
        List<Method> interfaceMethods = Arrays.stream(interfaceType.getMethods())
                .filter(method -> Modifier.isAbstract(method.getModifiers()))
                .filter(method -> Modifier.isPublic(method.getModifiers()))
                .filter(LambdaMetafactoryGenerator::notJavaObjectMethod)
                .collect(toImmutableList());
        if (interfaceMethods.size() != 1) {
            throw new IllegalArgumentException(interfaceType.getSimpleName() + " does not have a single abstract method");
        }
        return interfaceMethods.getFirst();
    }

    private static boolean notJavaObjectMethod(Method method)
    {
        return !methodMatches(method, "toString", String.class) &&
                !methodMatches(method, "hashCode", int.class) &&
                !methodMatches(method, "equals", boolean.class, Object.class);
    }

    private static boolean methodMatches(Method method, String name, Class<?> returnType, Class<?>... parameterTypes)
    {
        return method.getParameterCount() == parameterTypes.length &&
                method.getReturnType() == returnType &&
                name.equals(method.getName()) &&
                Arrays.equals(method.getParameterTypes(), parameterTypes);
    }
}
