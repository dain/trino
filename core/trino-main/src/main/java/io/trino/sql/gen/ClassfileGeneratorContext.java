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
import com.google.common.collect.ImmutableMap;
import com.google.common.primitives.Primitives;
import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.IfStatement;
import io.airlift.classfile.Parameter;
import io.airlift.classfile.Variable;
import io.trino.metadata.FunctionManager;
import io.trino.metadata.Metadata;
import io.trino.metadata.ResolvedFunction;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.function.FunctionNullability;
import io.trino.spi.function.InOut;
import io.trino.spi.function.InvocationConvention;
import io.trino.spi.function.InvocationConvention.InvocationArgumentConvention;
import io.trino.spi.function.ScalarFunctionImplementation;
import io.trino.spi.type.FunctionType;
import io.trino.sql.gen.ClassfileExpressionCompiler.LetBinding;
import io.trino.sql.ir.Expression;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.base.Verify.verify;
import static io.airlift.classfile.BytecodeExpressions.boundMethodHandle;
import static io.airlift.classfile.BytecodeExpressions.constantFalse;
import static io.airlift.classfile.BytecodeExpressions.defaultValue;
import static io.airlift.classfile.CodeBlock.block;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.BLOCK_POSITION;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.BOXED_NULLABLE;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.FUNCTION;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.NEVER_NULL;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.NULL_FLAG;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.FAIL_ON_NULL;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.NULLABLE_RETURN;
import static java.util.Objects.requireNonNull;

final class ClassfileGeneratorContext
{
    private final ClassfileExpressionCompiler expressionCompiler;
    private final ClassfileCachedInstanceBinder cachedInstanceBinder;
    private final FunctionManager functionManager;
    private final Metadata metadata;
    private final Variable thisVariable;
    private final BytecodeExpression session;
    private final Variable wasNull;
    private final ClassDefinition classDefinition;
    private final List<Parameter> contextArguments;
    private final Map<String, LetBinding> lets;

    ClassfileGeneratorContext(
            ClassfileExpressionCompiler expressionCompiler,
            ClassfileCachedInstanceBinder cachedInstanceBinder,
            FunctionManager functionManager,
            Metadata metadata,
            Variable thisVariable,
            BytecodeExpression session,
            Variable wasNull,
            ClassDefinition classDefinition,
            List<Parameter> contextArguments,
            Map<String, LetBinding> lets)
    {
        this.expressionCompiler = requireNonNull(expressionCompiler, "expressionCompiler is null");
        this.cachedInstanceBinder = requireNonNull(cachedInstanceBinder, "cachedInstanceBinder is null");
        this.functionManager = requireNonNull(functionManager, "functionManager is null");
        this.metadata = requireNonNull(metadata, "metadata is null");
        this.thisVariable = requireNonNull(thisVariable, "thisVariable is null");
        this.session = requireNonNull(session, "session is null");
        this.wasNull = requireNonNull(wasNull, "wasNull is null");
        this.classDefinition = requireNonNull(classDefinition, "classDefinition is null");
        this.contextArguments = ImmutableList.copyOf(requireNonNull(contextArguments, "contextArguments is null"));
        this.lets = ImmutableMap.copyOf(requireNonNull(lets, "lets is null"));
    }

    BytecodeExpression generate(Expression expression)
    {
        return expressionCompiler.compile(expression, Optional.empty(), lets);
    }

    BytecodeExpression generateCall(ResolvedFunction function, List<BytecodeExpression> arguments)
    {
        return generateInvocation(
                function.signature().getName().functionName(),
                function.functionNullability(),
                Collections.nCopies(arguments.size(), false),
                convention -> functionManager.getScalarFunctionImplementation(function, convention),
                _ -> {
                    throw new IllegalArgumentException("Simple method invocation can not use an instance factory");
                },
                arguments.stream()
                        .map(argument -> (Function<Optional<Class<?>>, BytecodeExpression>) lambdaInterface -> {
                            checkArgument(lambdaInterface.isEmpty(), "Simple method invocation can not use lambda arguments");
                            return argument;
                        })
                        .toList());
    }

    BytecodeExpression generateFullCall(ResolvedFunction function, List<Expression> arguments)
    {
        List<Function<Optional<Class<?>>, BytecodeExpression>> argumentCompilers = arguments.stream()
                .map(argument -> (Function<Optional<Class<?>>, BytecodeExpression>) lambdaInterface -> expressionCompiler.compile(argument, lambdaInterface, lets))
                .toList();
        return generateInvocation(
                function.signature().getName().functionName(),
                function.functionNullability(),
                function.signature().getArgumentTypes().stream().map(FunctionType.class::isInstance).toList(),
                convention -> functionManager.getScalarFunctionImplementation(function, convention),
                factory -> thisVariable.getField(cachedInstanceBinder.getCachedInstance(factory)),
                argumentCompilers);
    }

    private BytecodeExpression generateInvocation(
            String functionName,
            FunctionNullability nullability,
            List<Boolean> argumentIsFunction,
            Function<InvocationConvention, ScalarFunctionImplementation> implementationProvider,
            Function<MethodHandle, BytecodeExpression> instanceFactory,
            List<Function<Optional<Class<?>>, BytecodeExpression>> argumentCompilers)
    {
        verify(argumentIsFunction.size() == argumentCompilers.size());

        List<InvocationArgumentConvention> argumentConventions = new ArrayList<>();
        List<BytecodeExpression> arguments = new ArrayList<>();
        for (int index = 0; index < argumentCompilers.size(); index++) {
            if (argumentIsFunction.get(index)) {
                argumentConventions.add(FUNCTION);
                arguments.add(null);
            }
            else {
                BytecodeExpression argument = argumentCompilers.get(index).apply(Optional.empty());
                argumentConventions.add(preferredConvention(argument, argumentCompilers.size(), nullability.isArgumentNullable(index)));
                arguments.add(argument);
            }
        }

        InvocationConvention convention = new InvocationConvention(
                argumentConventions,
                nullability.isReturnNullable() ? NULLABLE_RETURN : FAIL_ON_NULL,
                true,
                true);
        ScalarFunctionImplementation implementation = implementationProvider.apply(convention);
        MethodHandle implementationHandle = implementation.getMethodHandle();
        MethodType methodType = ClassfileExpressionUtils.accessibleType(implementationHandle.type());
        MethodHandle methodHandle = implementationHandle.type().equals(methodType) ? implementationHandle : implementationHandle.asType(methodType);
        Class<?> unboxedReturnType = Primitives.unwrap(methodType.returnType());
        Class<?> expressionType = ClassfileExpressionUtils.accessibleType(unboxedReturnType);
        Optional<BytecodeExpression> instance = implementation.getInstanceFactory().map(instanceFactory);

        CodeBlock.Builder setup = CodeBlock.blockBuilder().description("invoke " + ClassfileExpressionUtils.sanitizeName(functionName));
        Variable result = setup.declare(expressionType, "result");
        InvocationState state = new InvocationState(
                implementation,
                convention,
                nullability,
                methodHandle,
                methodType,
                instance,
                argumentCompilers,
                arguments,
                result,
                unboxedReturnType);
        setup.append(generateInvocationArguments(state, 0, 0, 0, false, new ArrayList<>()));
        io.airlift.classfile.ExpressionPlan plan = new io.airlift.classfile.ExpressionPlan(setup.build(), result);
        return ClassfileExpressionUtils.syntheticExpression(expressionType, _ -> plan);
    }

    private CodeBlock generateInvocationArguments(
            InvocationState state,
            int parameterIndex,
            int argumentIndex,
            int lambdaIndex,
            boolean instanceBound,
            List<BytecodeExpression> invocationArguments)
    {
        if (parameterIndex == state.methodType().parameterCount()) {
            BytecodeExpression invocation = boundMethodHandle(state.methodHandle())
                    .invoke(invocationArguments.toArray(BytecodeExpression[]::new));
            if (state.nullability().isReturnNullable()) {
                invocation = ClassfileExpressionUtils.unboxIfNecessary(invocation, state.methodType().returnType(), wasNull);
            }
            else if (!invocation.type().equals(state.result().type())) {
                invocation = invocation.cast(state.result().type());
            }
            return block(state.result().set(invocation));
        }

        Class<?> parameterType = state.methodType().parameterType(parameterIndex);
        List<BytecodeExpression> nextArguments = new ArrayList<>(invocationArguments);
        if (state.instance().isPresent() && !instanceBound) {
            MethodHandle factory = state.implementation().getInstanceFactory().orElseThrow();
            checkState(parameterType.equals(ClassfileExpressionUtils.accessibleType(factory.type().returnType())), "Mismatched instance parameter");
            nextArguments.add(state.instance().orElseThrow());
            return generateInvocationArguments(state, parameterIndex + 1, argumentIndex, lambdaIndex, true, nextArguments);
        }
        if (parameterType == ConnectorSession.class) {
            nextArguments.add(session);
            return generateInvocationArguments(state, parameterIndex + 1, argumentIndex, lambdaIndex, instanceBound, nextArguments);
        }

        InvocationArgumentConvention argumentConvention = state.convention().getArgumentConvention(argumentIndex);
        BytecodeExpression argument = state.arguments().get(argumentIndex);
        return switch (argumentConvention) {
            case NEVER_NULL -> {
                CodeBlock.Builder block = CodeBlock.blockBuilder();
                Variable value = block.declare("argument" + argumentIndex, argument);
                nextArguments.add(value);
                block.append(IfStatement.builder()
                        .condition(wasNull)
                        .then(io.airlift.classfile.CodeBlock.block(state.result().set(defaultValue(state.unboxedReturnType()))))
                        .otherwise(generateInvocationArguments(state, parameterIndex + 1, argumentIndex + 1, lambdaIndex, instanceBound, nextArguments))
                        .build());
                yield block.build();
            }
            case NULL_FLAG -> {
                CodeBlock.Builder block = CodeBlock.blockBuilder();
                Variable value = block.declare("argument" + argumentIndex, argument);
                Variable nullFlag = block.declare("argument" + argumentIndex + "WasNull", wasNull);
                block.append(wasNull.set(constantFalse()));
                nextArguments.add(value);
                nextArguments.add(nullFlag);
                block.append(generateInvocationArguments(state, parameterIndex + 2, argumentIndex + 1, lambdaIndex, instanceBound, nextArguments));
                yield block.build();
            }
            case BOXED_NULLABLE -> {
                CodeBlock.Builder block = CodeBlock.blockBuilder();
                Variable value = block.declare("argument" + argumentIndex, ClassfileExpressionUtils.boxIfNecessary(argument, parameterType, wasNull));
                block.append(wasNull.set(constantFalse()));
                nextArguments.add(value);
                block.append(generateInvocationArguments(state, parameterIndex + 1, argumentIndex + 1, lambdaIndex, instanceBound, nextArguments));
                yield block.build();
            }
            case BLOCK_POSITION -> {
                if (!(argument instanceof ClassfileInputReferenceExpression input)) {
                    throw new IllegalArgumentException("BLOCK_POSITION requires an input reference");
                }
                nextArguments.add(input.block());
                nextArguments.add(input.position());
                CodeBlock continuation = generateInvocationArguments(state, parameterIndex + 2, argumentIndex + 1, lambdaIndex, instanceBound, nextArguments);
                if (state.nullability().isArgumentNullable(argumentIndex)) {
                    yield continuation;
                }
                yield io.airlift.classfile.CodeBlock.block(IfStatement.builder()
                        .condition(input.blockIsNull())
                        .then(io.airlift.classfile.CodeBlock.block(wasNull.set(io.airlift.classfile.BytecodeExpressions.constantTrue()), state.result().set(defaultValue(state.unboxedReturnType()))))
                        .otherwise(continuation)
                        .build());
            }
            case IN_OUT -> {
                CodeBlock.Builder block = CodeBlock.blockBuilder();
                Variable value = block.declare("argument" + argumentIndex, argument);
                nextArguments.add(value);
                CodeBlock continuation = generateInvocationArguments(state, parameterIndex + 1, argumentIndex + 1, lambdaIndex, instanceBound, nextArguments);
                if (state.nullability().isArgumentNullable(argumentIndex)) {
                    block.append(continuation);
                }
                else {
                    block.append(IfStatement.builder()
                            .condition(value.cast(InOut.class).invoke("isNull", boolean.class))
                            .then(io.airlift.classfile.CodeBlock.block(wasNull.set(io.airlift.classfile.BytecodeExpressions.constantTrue()), state.result().set(defaultValue(state.unboxedReturnType()))))
                            .otherwise(continuation)
                            .build());
                }
                yield block.build();
            }
            case FUNCTION -> {
                Class<?> lambdaInterface = state.implementation().getLambdaInterfaces().get(lambdaIndex);
                nextArguments.add(state.argumentCompilers().get(argumentIndex).apply(Optional.of(lambdaInterface)));
                yield generateInvocationArguments(state, parameterIndex + 1, argumentIndex + 1, lambdaIndex + 1, instanceBound, nextArguments);
            }
            default -> throw new UnsupportedOperationException("Unsupported argument convention: " + argumentConvention);
        };
    }

    private static InvocationArgumentConvention preferredConvention(BytecodeExpression argument, int argumentCount, boolean nullable)
    {
        if (argumentCount <= 64) {
            if (argument instanceof ClassfileInputReferenceExpression) {
                return BLOCK_POSITION;
            }
            if (nullable) {
                return NULL_FLAG;
            }
        }
        return nullable ? BOXED_NULLABLE : NEVER_NULL;
    }

    Variable wasNull()
    {
        return wasNull;
    }

    Variable thisVariable()
    {
        return thisVariable;
    }

    BytecodeExpression session()
    {
        return session;
    }

    ClassDefinition classDefinition()
    {
        return classDefinition;
    }

    ClassfileCachedInstanceBinder.LambdaCacheFields getCaptureFreeLambdaFields(String methodName, Class<?> lambdaInterface)
    {
        return cachedInstanceBinder.getCaptureFreeLambdaFields(methodName, lambdaInterface);
    }

    ClassfileExpressionCompiler expressionCompiler()
    {
        return expressionCompiler;
    }

    ClassfileCachedInstanceBinder cachedInstanceBinder()
    {
        return cachedInstanceBinder;
    }

    FunctionManager functionManager()
    {
        return functionManager;
    }

    Metadata metadata()
    {
        return metadata;
    }

    List<Parameter> contextArguments()
    {
        return contextArguments;
    }

    Map<String, LetBinding> lets()
    {
        return lets;
    }

    private record InvocationState(
            ScalarFunctionImplementation implementation,
            InvocationConvention convention,
            FunctionNullability nullability,
            MethodHandle methodHandle,
            MethodType methodType,
            Optional<BytecodeExpression> instance,
            List<Function<Optional<Class<?>>, BytecodeExpression>> argumentCompilers,
            List<BytecodeExpression> arguments,
            Variable result,
            Class<?> unboxedReturnType) {}
}
