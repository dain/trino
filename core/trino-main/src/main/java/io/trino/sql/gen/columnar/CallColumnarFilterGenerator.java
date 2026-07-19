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
package io.trino.sql.gen.columnar;

import com.google.common.collect.ImmutableList;
import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.FieldDefinition;
import io.airlift.classfile.ForLoop;
import io.airlift.classfile.IfStatement;
import io.airlift.classfile.MethodDefinition;
import io.airlift.classfile.Parameter;
import io.airlift.classfile.Variable;
import io.trino.metadata.FunctionManager;
import io.trino.metadata.ResolvedFunction;
import io.trino.operator.project.InputChannels;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.connector.SourcePage;
import io.trino.spi.function.FunctionNullability;
import io.trino.spi.function.InvocationConvention;
import io.trino.spi.function.ScalarFunctionImplementation;
import io.trino.spi.type.FunctionType;
import io.trino.sql.gen.ClassfileClassTemplateCache;
import io.trino.sql.ir.Constant;
import io.trino.sql.ir.Expression;
import io.trino.sql.ir.Reference;
import io.trino.sql.planner.Symbol;

import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.google.common.base.Preconditions.checkState;
import static io.airlift.classfile.BytecodeExpressions.boundConstant;
import static io.airlift.classfile.BytecodeExpressions.boundMethodHandle;
import static io.airlift.classfile.BytecodeExpressions.constantBoolean;
import static io.airlift.classfile.BytecodeExpressions.constantDouble;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantLong;
import static io.airlift.classfile.BytecodeExpressions.constantString;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.Parameter.arg;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.BLOCK_POSITION;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.NEVER_NULL;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.DEFAULT_ON_NULL;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.FAIL_ON_NULL;
import static io.trino.sql.gen.columnar.ColumnarFilterCompiler.createClassInstance;
import static io.trino.sql.gen.columnar.ColumnarFilterCompiler.declareBlockVariables;
import static io.trino.sql.gen.columnar.ColumnarFilterCompiler.generateBlockMayHaveNull;
import static io.trino.sql.gen.columnar.ColumnarFilterCompiler.generateBlockPositionNotNull;
import static io.trino.sql.gen.columnar.ColumnarFilterCompiler.generateGetInputChannels;
import static io.trino.sql.gen.columnar.ColumnarFilterCompiler.updateOutputPositions;
import static java.lang.String.format;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.util.Objects.requireNonNull;

public class CallColumnarFilterGenerator
{
    private final ResolvedFunction function;
    private final List<Expression> arguments;
    private final Map<Symbol, Integer> layout;
    private final FunctionManager functionManager;

    public CallColumnarFilterGenerator(ResolvedFunction function, List<Expression> arguments, Map<Symbol, Integer> layout, FunctionManager functionManager)
    {
        arguments.forEach(expression -> {
            if (!(expression instanceof Reference) && !(expression instanceof Constant)) {
                throw new UnsupportedOperationException("Call expression with unsupported argument: " + expression);
            }
            if (expression instanceof Constant constant && constant.value() == null) {
                throw new UnsupportedOperationException("Call expressions with null constant are not supported");
            }
        });
        function.signature().getArgumentTypes().forEach(argumentType -> {
            if (argumentType instanceof FunctionType) {
                throw new UnsupportedOperationException("Functions with lambda arguments are not supported");
            }
        });
        this.function = requireNonNull(function, "function is null");
        this.arguments = ImmutableList.copyOf(requireNonNull(arguments, "arguments is null"));
        this.layout = requireNonNull(layout, "layout is null");
        this.functionManager = requireNonNull(functionManager, "functionManager is null");
    }

    public Class<? extends ColumnarFilter> generateColumnarFilter(ClassfileClassTemplateCache<ColumnarFilter> templates, Expression filter)
    {
        return createClassInstance(templates, filter, this::defineFilterClass);
    }

    private ClassDefinition defineFilterClass(ClassfileClassTemplateCache.Bindings bindings)
    {
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(ColumnarFilterCompiler.class.getPackageName() + ".GeneratedColumnarFilterCall"))
                .access(PUBLIC, FINAL)
                .addInterface(ColumnarFilter.class);
        CachedInstanceBinder cachedInstanceBinder = new CachedInstanceBinder(definition);
        FieldDefinition inputChannelsField = generateGetInputChannels(definition);

        generateFilterRangeMethod(definition, cachedInstanceBinder, bindings);
        generateFilterListMethod(definition, cachedInstanceBinder, bindings);
        generateConstructor(definition, cachedInstanceBinder, inputChannelsField);
        return definition;
    }

    private void generateFilterRangeMethod(ClassDefinition definition, CachedInstanceBinder cachedInstanceBinder, ClassfileClassTemplateCache.Bindings bindings)
    {
        Parameter session = arg("session", ConnectorSession.class);
        Parameter outputPositions = arg("outputPositions", int[].class);
        Parameter offset = arg("offset", int.class);
        Parameter size = arg("size", int.class);
        Parameter page = arg("page", SourcePage.class);
        MethodDefinition method = definition.method("filterPositionsRange", int.class, session, outputPositions, offset, size, page).access(PUBLIC);
        CodeBlock.Builder body = method.body();

        Map<Integer, Variable> blocks = declareBlockVariables(arguments, layout, page, body);
        Variable outputPositionsCount = body.declare("outputPositionsCount", constantInt(0));
        Variable position = body.declare(int.class, "position");
        Variable result = body.declare(boolean.class, "result");
        FunctionNullability nullability = function.functionNullability();

        CodeBlock invoke = block(
                result.set(generateFullInvocation(method.thisVariable(), session, blocks, position, cachedInstanceBinder, bindings)),
                updateOutputPositions(result, position, outputPositions, outputPositionsCount));
        CodeBlock nullableInvoke = block(IfStatement.builder()
                .condition(generateBlockPositionNotNull(arguments, layout, nullability.getArgumentNullable(), blocks, position))
                .then(invoke)
                .build());
        body.append(IfStatement.builder()
                .condition(generateBlockMayHaveNull(arguments, layout, nullability.getArgumentNullable(), blocks))
                .then(rangeLoop(position, offset, size, nullableInvoke))
                .otherwise(rangeLoop(position, offset, size, invoke))
                .build());
        body.ret(outputPositionsCount);
    }

    private void generateFilterListMethod(ClassDefinition definition, CachedInstanceBinder cachedInstanceBinder, ClassfileClassTemplateCache.Bindings bindings)
    {
        Parameter session = arg("session", ConnectorSession.class);
        Parameter outputPositions = arg("outputPositions", int[].class);
        Parameter activePositions = arg("activePositions", int[].class);
        Parameter offset = arg("offset", int.class);
        Parameter size = arg("size", int.class);
        Parameter page = arg("page", SourcePage.class);
        MethodDefinition method = definition.method("filterPositionsList", int.class, session, outputPositions, activePositions, offset, size, page).access(PUBLIC);
        CodeBlock.Builder body = method.body();

        Map<Integer, Variable> blocks = declareBlockVariables(arguments, layout, page, body);
        Variable outputPositionsCount = body.declare("outputPositionsCount", constantInt(0));
        Variable index = body.declare(int.class, "index");
        Variable position = body.declare(int.class, "position");
        Variable result = body.declare(boolean.class, "result");
        FunctionNullability nullability = function.functionNullability();

        CodeBlock invoke = block(
                result.set(generateFullInvocation(method.thisVariable(), session, blocks, position, cachedInstanceBinder, bindings)),
                updateOutputPositions(result, position, outputPositions, outputPositionsCount));
        CodeBlock nullableInvoke = block(
                position.set(activePositions.getElement(index)),
                IfStatement.builder()
                        .condition(generateBlockPositionNotNull(arguments, layout, nullability.getArgumentNullable(), blocks, position))
                        .then(invoke)
                        .build());
        CodeBlock nonNullableInvoke = block(position.set(activePositions.getElement(index)), invoke);
        body.append(IfStatement.builder()
                .condition(generateBlockMayHaveNull(arguments, layout, nullability.getArgumentNullable(), blocks))
                .then(rangeLoop(index, offset, size, nullableInvoke))
                .otherwise(rangeLoop(index, offset, size, nonNullableInvoke))
                .build());
        body.ret(outputPositionsCount);
    }

    static BytecodeExpression generateInvocation(
            FunctionManager functionManager,
            ResolvedFunction function,
            List<Expression> arguments,
            Map<Symbol, Integer> layout,
            Parameter session,
            Map<Integer, Variable> blocks,
            BytecodeExpression position)
    {
        return generateFullInvocation(functionManager, function, arguments, layout, session, blocks, position, _ -> {
            throw new IllegalArgumentException("Simple method invocation can not be used with functions that require an instance factory");
        }, Optional.empty());
    }

    private BytecodeExpression generateFullInvocation(
            Variable thisVariable,
            Parameter session,
            Map<Integer, Variable> blocks,
            BytecodeExpression position,
            CachedInstanceBinder cachedInstanceBinder,
            ClassfileClassTemplateCache.Bindings bindings)
    {
        return generateFullInvocation(
                functionManager,
                function,
                arguments,
                layout,
                session,
                blocks,
                position,
                instanceFactory -> thisVariable.getField(cachedInstanceBinder.getCachedInstance(instanceFactory)),
                Optional.of(bindings));
    }

    private static BytecodeExpression generateFullInvocation(
            FunctionManager functionManager,
            ResolvedFunction function,
            List<Expression> arguments,
            Map<Symbol, Integer> layout,
            Parameter session,
            Map<Integer, Variable> blocks,
            BytecodeExpression position,
            java.util.function.Function<MethodHandle, BytecodeExpression> instanceFactory,
            Optional<ClassfileClassTemplateCache.Bindings> bindings)
    {
        ScalarFunctionImplementation implementation = getScalarFunctionImplementation(functionManager, function, arguments);
        Optional<BytecodeExpression> instance = implementation.getInstanceFactory().map(instanceFactory);
        List<BytecodeExpression> invocationArguments = new ArrayList<>();

        MethodType methodType = implementation.getMethodHandle().type();
        int currentParameterIndex = 0;
        boolean instanceIsBound = false;
        while (currentParameterIndex < methodType.parameterCount()) {
            Class<?> type = methodType.parameterType(currentParameterIndex);
            if (instance.isPresent() && !instanceIsBound) {
                invocationArguments.add(instance.orElseThrow());
                instanceIsBound = true;
            }
            else if (type == ConnectorSession.class) {
                invocationArguments.add(session);
            }
            currentParameterIndex++;
        }
        for (Expression argument : arguments) {
            if (argument instanceof Reference reference) {
                Integer channel = layout.get(Symbol.from(reference));
                checkState(channel != null, "Reference not in layout: %s", reference.name());
                invocationArguments.add(blocks.get(channel));
                invocationArguments.add(position);
            }
            else if (argument instanceof Constant constant) {
                invocationArguments.add(bindings
                        .map(value -> value.constant(constant))
                        .orElseGet(() -> generateConstant(constant)));
            }
            else {
                throw new UnsupportedOperationException(format("Unsupported argument expression: %s", argument));
            }
        }
        return boundMethodHandle(implementation.getMethodHandle()).invoke(invocationArguments.toArray(BytecodeExpression[]::new));
    }

    private static ScalarFunctionImplementation getScalarFunctionImplementation(FunctionManager functionManager, ResolvedFunction resolvedFunction, List<Expression> arguments)
    {
        ImmutableList.Builder<InvocationConvention.InvocationArgumentConvention> builder = ImmutableList.builderWithExpectedSize(arguments.size());
        for (Expression argument : arguments) {
            if (argument instanceof Reference) {
                builder.add(BLOCK_POSITION);
            }
            else if (argument instanceof Constant) {
                builder.add(NEVER_NULL);
            }
            else {
                throw new UnsupportedOperationException(format("Unsupported argument expression: %s", argument));
            }
        }
        InvocationConvention convention = new InvocationConvention(
                builder.build(),
                resolvedFunction.functionNullability().isReturnNullable() ? DEFAULT_ON_NULL : FAIL_ON_NULL,
                true,
                true);
        return functionManager.getScalarFunctionImplementation(resolvedFunction, convention);
    }

    private static BytecodeExpression generateConstant(Constant constant)
    {
        Object value = constant.value();
        Class<?> javaType = constant.type().getJavaType();
        if (javaType == boolean.class) {
            return constantBoolean((Boolean) value);
        }
        if (javaType == long.class) {
            return constantLong((Long) value);
        }
        if (javaType == double.class) {
            return constantDouble((Double) value);
        }
        if (javaType == String.class) {
            return constantString((String) value);
        }
        return boundConstant(value, javaType);
    }

    private static void generateConstructor(ClassDefinition definition, CachedInstanceBinder cachedInstanceBinder, FieldDefinition inputChannelsField)
    {
        Parameter inputChannels = arg("inputChannels", InputChannels.class);
        MethodDefinition constructor = definition.constructor(inputChannels).access(PUBLIC);
        CodeBlock.Builder body = constructor.body();
        body.invokeSuperConstructor();
        body.append(constructor.thisVariable().setField(inputChannelsField, inputChannels));
        cachedInstanceBinder.generateInitialization(constructor.thisVariable(), body);
        body.ret();
    }

    private static ForLoop rangeLoop(Variable variable, BytecodeExpression offset, BytecodeExpression size, CodeBlock body)
    {
        return ForLoop.builder()
                .initialize(variable.set(offset))
                .condition(variable.lessThan(offset.add(size)))
                .update(variable.increment())
                .body(body)
                .build();
    }

    private static final class CachedInstanceBinder
    {
        private final ClassDefinition definition;
        private Optional<FieldDefinition> field = Optional.empty();
        private Optional<MethodHandle> factory = Optional.empty();

        private CachedInstanceBinder(ClassDefinition definition)
        {
            this.definition = requireNonNull(definition, "definition is null");
        }

        public FieldDefinition getCachedInstance(MethodHandle factory)
        {
            if (field.isEmpty()) {
                field = Optional.of(definition.field("__cachedInstance", Object.class).access(PRIVATE, FINAL).build());
                this.factory = Optional.of(factory);
            }
            return field.orElseThrow();
        }

        public void generateInitialization(Variable thisVariable, CodeBlock.Builder body)
        {
            field.ifPresent(cachedInstance -> body.append(thisVariable.setField(cachedInstance, boundMethodHandle(factory.orElseThrow()).invoke())));
        }
    }
}
