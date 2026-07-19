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

import io.airlift.classfile.ClassCompiler;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.HiddenClassDefiner;
import io.airlift.classfile.IfStatement;
import io.airlift.classfile.MethodDefinition;
import io.airlift.classfile.Parameter;
import io.airlift.classfile.Variable;
import io.trino.metadata.SqlScalarFunction;
import io.trino.spi.function.BoundSignature;
import io.trino.spi.function.FunctionDependencies;
import io.trino.spi.function.FunctionDependencyDeclaration;
import io.trino.spi.function.FunctionMetadata;
import io.trino.spi.function.Signature;
import io.trino.spi.type.Type;

import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.List;
import java.util.stream.IntStream;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.primitives.Primitives.wrap;
import static io.airlift.classfile.BytecodeExpressions.boundMethodHandle;
import static io.airlift.classfile.BytecodeExpressions.constantNull;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.CodeBlock.blockBuilder;
import static io.airlift.classfile.Parameter.arg;
import static io.trino.spi.StandardErrorCode.NOT_SUPPORTED;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.BOXED_NULLABLE;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.NEVER_NULL;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.FAIL_ON_NULL;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.NULLABLE_RETURN;
import static io.trino.spi.function.InvocationConvention.simpleConvention;
import static io.trino.spi.type.TypeTemplates.typeVariable;
import static io.trino.sql.gen.ClassfileExpressionUtils.accessibleType;
import static io.trino.util.Failures.checkCondition;
import static io.trino.util.MinMaxCompare.getMinMaxCompare;
import static io.trino.util.MinMaxCompare.getMinMaxCompareFunctionDependencies;
import static io.trino.util.Reflection.methodHandle;
import static java.lang.invoke.MethodType.methodType;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.lang.reflect.AccessFlag.STATIC;
import static java.util.Collections.nCopies;
import static java.util.stream.Collectors.joining;

public abstract class AbstractGreatestLeast
        extends SqlScalarFunction
{
    private static final HiddenClassDefiner HIDDEN_CLASS_DEFINER = HiddenClassDefiner.builder(MethodHandles.lookup()).build();

    private final boolean min;

    protected AbstractGreatestLeast(boolean min, String description)
    {
        super(FunctionMetadata.scalarBuilder(min ? "least" : "greatest")
                .signature(Signature.builder()
                        .orderableTypeParameter("E")
                        .returnType(typeVariable("E"))
                        .argumentType(typeVariable("E"))
                        .variableArity()
                        .build())
                .nullable()
                .neverFails()
                .argumentNullability(true)
                .description(description)
                .build());
        this.min = min;
    }

    @Override
    public FunctionDependencyDeclaration getFunctionDependencies()
    {
        return getMinMaxCompareFunctionDependencies(typeVariable("E"), min);
    }

    @Override
    public SpecializedSqlScalarFunction specialize(BoundSignature boundSignature, FunctionDependencies functionDependencies)
    {
        Type type = boundSignature.getReturnType();
        checkArgument(type.isOrderable(), "Type must be orderable");

        MethodHandle compareMethod = getMinMaxCompare(functionDependencies, type, simpleConvention(FAIL_ON_NULL, NEVER_NULL, NEVER_NULL), min);

        List<Class<?>> javaTypes = IntStream.range(0, boundSignature.getArity())
                .mapToObj(_ -> wrap(type.getJavaType()))
                .collect(toImmutableList());

        MethodHandle methodHandle = generate(boundSignature.getName().functionName(), javaTypes, compareMethod);

        return new ChoicesSpecializedSqlScalarFunction(
                boundSignature,
                NULLABLE_RETURN,
                nCopies(javaTypes.size(), BOXED_NULLABLE),
                methodHandle);
    }

    private MethodHandle generate(String functionName, List<Class<?>> javaTypes, MethodHandle compareMethod)
    {
        checkCondition(javaTypes.size() <= 127, NOT_SUPPORTED, "Too many arguments for function call %s()", functionName);
        List<Class<?>> accessibleTypes = javaTypes.stream()
                .map(io.trino.sql.gen.ClassfileExpressionUtils::accessibleType)
                .toList();
        String javaTypeName = accessibleTypes.stream()
                .map(Class::getSimpleName)
                .collect(joining());

        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(AbstractGreatestLeast.class.getPackageName() + "." + javaTypeName + "$" + functionName))
                .access(PUBLIC, FINAL);
        definition.defaultConstructor().access(PRIVATE);

        List<Parameter> parameters = IntStream.range(0, accessibleTypes.size())
                .mapToObj(i -> arg("arg" + i, accessibleTypes.get(i)))
                .collect(toImmutableList());

        Class<?> returnType = accessibleType(wrap(javaTypes.get(0)));
        MethodDefinition method = definition.method(functionName, returnType, parameters.toArray(Parameter[]::new))
                .access(PUBLIC, STATIC);
        CodeBlock.Builder body = method.body();
        Variable value = body.declare("value", constantNull(returnType));

        compareMethod = compareMethod.asType(methodType(boolean.class, compareMethod.type().wrap().parameterList()));
        var comparison = boundMethodHandle(compareMethod);
        for (Parameter parameter : parameters) {
            CodeBlock.Builder argument = blockBuilder();
            argument.append(IfStatement.builder()
                    .condition(parameter.isNull())
                    .then(block(constantNull(returnType).ret()))
                    .build());
            argument.append(IfStatement.builder()
                    .condition(value.isNull().or(comparison.invoke(parameter, value)))
                    .then(block(value.set(parameter)))
                    .build());
            body.append(argument.build());
        }
        body.ret(value);

        Class<?> generatedClass = HIDDEN_CLASS_DEFINER.defineUnit(ClassCompiler.forTarget(HIDDEN_CLASS_DEFINER.compilationTarget()).compileUnit(definition.build()))
                .primaryClass();
        MethodHandle generatedMethod = methodHandle(generatedClass, method.name(), accessibleTypes.toArray(Class<?>[]::new));
        if (!accessibleTypes.equals(javaTypes)) {
            generatedMethod = generatedMethod.asType(methodType(wrap(javaTypes.get(0)), javaTypes));
        }
        return generatedMethod;
    }
}
