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
import com.google.common.collect.ImmutableSet;
import com.google.common.primitives.Primitives;
import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.FieldDefinition;
import io.airlift.classfile.ForLoop;
import io.airlift.classfile.IfStatement;
import io.airlift.classfile.MethodDefinition;
import io.airlift.classfile.Parameter;
import io.airlift.classfile.SwitchStatement;
import io.airlift.classfile.Variable;
import io.airlift.slice.Slice;
import io.trino.metadata.FunctionManager;
import io.trino.metadata.Metadata;
import io.trino.metadata.ResolvedFunction;
import io.trino.operator.project.InputChannels;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.connector.SourcePage;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.MapType;
import io.trino.spi.type.RowType;
import io.trino.spi.type.Type;
import io.trino.sql.gen.ClassfileClassTemplateCache;
import io.trino.sql.gen.InCodeGenerator;
import io.trino.sql.ir.Constant;
import io.trino.sql.ir.Expression;
import io.trino.sql.ir.In;
import io.trino.sql.ir.Reference;
import io.trino.sql.planner.Symbol;
import io.trino.type.CharVarcharCoercion;
import io.trino.util.FastutilSetHelper;

import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandle;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.base.Throwables.throwIfUnchecked;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static io.airlift.classfile.BytecodeExpressions.boundConstant;
import static io.airlift.classfile.BytecodeExpressions.constantFalse;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantTrue;
import static io.airlift.classfile.BytecodeExpressions.invokeStatic;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.CodeBlock.blockBuilder;
import static io.airlift.classfile.Parameter.arg;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.NEVER_NULL;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.FAIL_ON_NULL;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.NULLABLE_RETURN;
import static io.trino.spi.function.InvocationConvention.simpleConvention;
import static io.trino.spi.function.OperatorType.EQUAL;
import static io.trino.spi.function.OperatorType.HASH_CODE;
import static io.trino.spi.function.OperatorType.INDETERMINATE;
import static io.trino.sql.gen.columnar.ColumnarFilterCompiler.createClassInstanceWithoutTemplate;
import static io.trino.sql.gen.columnar.ColumnarFilterCompiler.declareBlockVariables;
import static io.trino.sql.gen.columnar.ColumnarFilterCompiler.generateBlockMayHaveNull;
import static io.trino.sql.gen.columnar.ColumnarFilterCompiler.generateBlockPositionNotNull;
import static io.trino.sql.gen.columnar.ColumnarFilterCompiler.generateGetInputChannels;
import static io.trino.sql.gen.columnar.ColumnarFilterCompiler.updateOutputPositions;
import static io.trino.util.FastutilSetHelper.isDirectLongComparisonValidType;
import static io.trino.util.FastutilSetHelper.toFastutilHashSet;
import static java.lang.Math.toIntExact;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.util.Objects.requireNonNull;

public class InColumnarFilterGenerator
{
    private final Reference valueReference;
    private final Map<Symbol, Integer> layout;
    private final int valueChannel;
    private final boolean useSwitchCase;
    private final Set<Object> constantValues;

    private final MethodHandle equalsMethodHandle;
    private final MethodHandle hashCodeMethodHandle;

    public InColumnarFilterGenerator(In in, Map<Symbol, Integer> layout, Metadata metadata, CharVarcharCoercion charVarcharCoercion, FunctionManager functionManager)
    {
        checkArgument(!in.valueList().isEmpty(), "At least one value is required in IN list");
        if (!(in.value() instanceof Reference)) {
            throw new UnsupportedOperationException("IN clause columnar evaluation is supported only on input references");
        }
        valueReference = (Reference) in.value();
        this.layout = requireNonNull(layout, "layout is null");
        Integer channel = layout.get(Symbol.from(valueReference));
        checkState(channel != null, "Reference not in layout: %s", valueReference.name());
        valueChannel = channel;
        List<Expression> expressions = in.valueList();
        expressions.forEach(expression -> {
            if (!(expression instanceof Constant)) {
                throw new UnsupportedOperationException("IN clause columnar evaluation is supported only on input reference against constants");
            }
        });
        List<Constant> testExpressions = expressions.stream()
                .map(Constant.class::cast)
                .collect(toImmutableList());

        Type valueType = valueReference.type();
        ResolvedFunction resolvedEqualsFunction = metadata.resolveOperator(charVarcharCoercion, EQUAL, ImmutableList.of(valueType, valueType));
        ResolvedFunction resolvedHashCodeFunction = metadata.resolveOperator(charVarcharCoercion, HASH_CODE, ImmutableList.of(valueType));
        ResolvedFunction resolvedIsIndeterminate = metadata.resolveOperator(charVarcharCoercion, INDETERMINATE, ImmutableList.of(valueType));
        equalsMethodHandle = functionManager.getScalarFunctionImplementation(resolvedEqualsFunction, simpleConvention(NULLABLE_RETURN, NEVER_NULL, NEVER_NULL)).getMethodHandle();
        hashCodeMethodHandle = functionManager.getScalarFunctionImplementation(resolvedHashCodeFunction, simpleConvention(FAIL_ON_NULL, NEVER_NULL)).getMethodHandle();
        MethodHandle indeterminateMethodHandle = functionManager.getScalarFunctionImplementation(resolvedIsIndeterminate, simpleConvention(FAIL_ON_NULL, NEVER_NULL)).getMethodHandle();

        ImmutableSet.Builder<Object> constantValuesBuilder = ImmutableSet.builder();
        for (Constant testValue : testExpressions) {
            if (isDeterminateConstant(testValue, indeterminateMethodHandle)) {
                constantValuesBuilder.add(testValue.value());
            }
        }
        constantValues = constantValuesBuilder.build();
        useSwitchCase = useSwitchCaseGeneration(valueType, expressions);
    }

    public Class<? extends ColumnarFilter> generateColumnarFilter(ClassfileClassTemplateCache<ColumnarFilter> templates, Expression filter)
    {
        // The retained set and switch labels depend on the literal values, so this class cannot
        // reuse a structural template. Avoid the template-key traversal for large IN lists.
        return createClassInstanceWithoutTemplate(templates, filter, this::defineFilterClass);
    }

    private ClassDefinition defineFilterClass(ClassfileClassTemplateCache.Bindings bindings)
    {
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(ColumnarFilterCompiler.class.getPackageName() + ".GeneratedColumnarFilterIn"))
                .access(PUBLIC, FINAL)
                .addInterface(ColumnarFilter.class);

        FieldDefinition inputChannelsField = generateGetInputChannels(definition);
        generateConstructor(definition, inputChannelsField);

        Type valueType = valueReference.type();
        Set<?> constantValuesSet = toFastutilHashSet(constantValues, valueType, hashCodeMethodHandle, equalsMethodHandle);
        generateInFilterRangeMethod(definition, valueReference, layout, (_, blocks, position, result) -> generateSetContainsCall(blocks, constantValuesSet, position, result));
        generateInFilterListMethod(definition, valueReference, layout, (_, blocks, position, result) -> generateSetContainsCall(blocks, constantValuesSet, position, result));

        return definition;
    }

    private static void generateConstructor(ClassDefinition definition, FieldDefinition inputChannelsField)
    {
        Parameter inputChannels = arg("inputChannels", InputChannels.class);
        MethodDefinition constructor = definition.constructor(inputChannels).access(PUBLIC);
        constructor.body()
                .invokeSuperConstructor()
                .append(constructor.thisVariable().setField(inputChannelsField, inputChannels))
                .ret();
    }

    private CodeBlock generateSetContainsCall(Map<Integer, Variable> blocks, Set<?> constantValuesSet, BytecodeExpression position, Variable result)
    {
        Type valueType = valueReference.type();
        Class<?> javaType = valueType.getJavaType();
        Class<?> callType = javaType;
        if (!callType.isPrimitive() && callType != Slice.class) {
            callType = Object.class;
        }
        String methodName = "get" + Primitives.wrap(callType).getSimpleName();
        BytecodeExpression value = boundConstant(valueType, Type.class)
                .invoke(methodName, callType, blocks.get(valueChannel), position);
        if (callType != javaType) {
            value = value.cast(javaType);
        }

        if (useSwitchCase) {
            SwitchStatement.Builder switchBuilder = SwitchStatement.builder().expression(value.cast(int.class));
            for (Object constantValue : constantValues) {
                switchBuilder.caseValue(toIntExact((Long) constantValue), result.set(constantTrue()));
            }
            switchBuilder.defaultCase(result.set(constantFalse()));
            return blockBuilder()
                    .append(IfStatement.builder()
                            .condition(invokeStatic(InCodeGenerator.class, "isInteger", boolean.class, value))
                            .then(switchBuilder.build())
                            .otherwise(result.set(constantFalse()))
                            .build())
                    .build();
        }
        BytecodeExpression callValue = javaType.isPrimitive() ? value : value.cast(Object.class);
        return block(result.set(invokeStatic(
                FastutilSetHelper.class,
                "in",
                boolean.class,
                callValue,
                boundConstant(constantValuesSet, constantValuesSet.getClass()))));
    }

    private static boolean isDeterminateConstant(Expression expression, MethodHandle isIndeterminateFunction)
    {
        if (!(expression instanceof Constant constantExpression)) {
            return false;
        }
        Object value = constantExpression.value();
        if (value == null) {
            return false;
        }
        try {
            return !(boolean) isIndeterminateFunction.invoke(value);
        }
        catch (Throwable t) {
            throwIfUnchecked(t);
            throw new RuntimeException(t);
        }
    }

    static boolean useSwitchCaseGeneration(Type type, List<Expression> values)
    {
        if (type instanceof ArrayType || type instanceof MapType || type instanceof RowType) {
            throw new UnsupportedOperationException("Structural type not supported");
        }
        if (values.size() >= 8) {
            return false;
        }
        if (!isDirectLongComparisonValidType(type)) {
            return false;
        }
        for (Expression expression : values) {
            if (!(expression instanceof Constant constantExpression)) {
                throw new UnsupportedOperationException("IN clause columnar evaluation is supported only on input reference against constants");
            }
            Object constant = constantExpression.value();
            if (constant == null) {
                continue;
            }
            long longConstant = ((Number) constant).longValue();
            if (longConstant < Integer.MIN_VALUE || longConstant > Integer.MAX_VALUE) {
                return false;
            }
        }
        return true;
    }

    @FunctionalInterface
    interface ContainsCallGenerator
    {
        CodeBlock generate(Variable thisVariable, Map<Integer, Variable> blocks, BytecodeExpression position, Variable result);
    }

    static void generateInFilterRangeMethod(ClassDefinition definition, Reference valueReference, Map<Symbol, Integer> layout, ContainsCallGenerator containsCall)
    {
        Parameter session = arg("session", ConnectorSession.class);
        Parameter outputPositions = arg("outputPositions", int[].class);
        Parameter offset = arg("offset", int.class);
        Parameter size = arg("size", int.class);
        Parameter page = arg("page", SourcePage.class);
        MethodDefinition method = definition.method("filterPositionsRange", int.class, session, outputPositions, offset, size, page).access(PUBLIC);
        CodeBlock.Builder body = method.body();

        Map<Integer, Variable> blocks = declareBlockVariables(ImmutableList.of(valueReference), layout, page, body);
        Variable outputPositionsCount = body.declare("outputPositionsCount", constantInt(0));
        Variable position = body.declare(int.class, "position");
        Variable result = body.declare(boolean.class, "result");

        CodeBlock nullableBody = block(IfStatement.builder()
                .condition(generateBlockPositionNotNull(ImmutableList.of(valueReference), layout, blocks, position))
                .then(block(containsCall.generate(method.thisVariable(), blocks, position, result), updateOutputPositions(result, position, outputPositions, outputPositionsCount)))
                .build());
        CodeBlock nonNullableBody = block(containsCall.generate(method.thisVariable(), blocks, position, result), updateOutputPositions(result, position, outputPositions, outputPositionsCount));
        body.append(IfStatement.builder()
                .condition(generateBlockMayHaveNull(ImmutableList.of(valueReference), layout, blocks))
                .then(rangeLoop(position, offset, size, nullableBody))
                .otherwise(rangeLoop(position, offset, size, nonNullableBody))
                .build());
        body.ret(outputPositionsCount);
    }

    static void generateInFilterListMethod(ClassDefinition definition, Reference valueReference, Map<Symbol, Integer> layout, ContainsCallGenerator containsCall)
    {
        Parameter session = arg("session", ConnectorSession.class);
        Parameter outputPositions = arg("outputPositions", int[].class);
        Parameter activePositions = arg("activePositions", int[].class);
        Parameter offset = arg("offset", int.class);
        Parameter size = arg("size", int.class);
        Parameter page = arg("page", SourcePage.class);
        MethodDefinition method = definition.method("filterPositionsList", int.class, session, outputPositions, activePositions, offset, size, page).access(PUBLIC);
        CodeBlock.Builder body = method.body();

        Map<Integer, Variable> blocks = declareBlockVariables(ImmutableList.of(valueReference), layout, page, body);
        Variable outputPositionsCount = body.declare("outputPositionsCount", constantInt(0));
        Variable index = body.declare(int.class, "index");
        Variable position = body.declare(int.class, "position");
        Variable result = body.declare(boolean.class, "result");

        CodeBlock nullableBody = block(
                position.set(activePositions.getElement(index)),
                IfStatement.builder()
                        .condition(generateBlockPositionNotNull(ImmutableList.of(valueReference), layout, blocks, position))
                        .then(block(containsCall.generate(method.thisVariable(), blocks, position, result), updateOutputPositions(result, position, outputPositions, outputPositionsCount)))
                        .build());
        CodeBlock nonNullableBody = block(
                position.set(activePositions.getElement(index)),
                containsCall.generate(method.thisVariable(), blocks, position, result),
                updateOutputPositions(result, position, outputPositions, outputPositionsCount));
        body.append(IfStatement.builder()
                .condition(generateBlockMayHaveNull(ImmutableList.of(valueReference), layout, blocks))
                .then(rangeLoop(index, offset, size, nullableBody))
                .otherwise(rangeLoop(index, offset, size, nonNullableBody))
                .build());
        body.ret(outputPositionsCount);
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
}
