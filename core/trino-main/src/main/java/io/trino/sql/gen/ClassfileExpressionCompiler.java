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

import com.google.common.collect.ImmutableMap;
import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.ExpressionPlan;
import io.airlift.classfile.IfStatement;
import io.airlift.classfile.Parameter;
import io.airlift.classfile.SwitchStatement;
import io.airlift.classfile.Variable;
import io.trino.metadata.FunctionManager;
import io.trino.metadata.Metadata;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.block.BlockBuilderStatus;
import io.trino.spi.block.SqlRow;
import io.trino.spi.type.RowType;
import io.trino.spi.type.Type;
import io.trino.spi.type.TypeManager;
import io.trino.sql.gen.ClassfileLambdaGenerator.CompiledLambda;
import io.trino.sql.ir.Array;
import io.trino.sql.ir.Bind;
import io.trino.sql.ir.Call;
import io.trino.sql.ir.Case;
import io.trino.sql.ir.Cast;
import io.trino.sql.ir.Coalesce;
import io.trino.sql.ir.Constant;
import io.trino.sql.ir.Expression;
import io.trino.sql.ir.ExpressionRewriter;
import io.trino.sql.ir.ExpressionTreeRewriter;
import io.trino.sql.ir.FieldReference;
import io.trino.sql.ir.In;
import io.trino.sql.ir.IrVisitor;
import io.trino.sql.ir.IsNull;
import io.trino.sql.ir.Lambda;
import io.trino.sql.ir.Let;
import io.trino.sql.ir.Logical;
import io.trino.sql.ir.Match;
import io.trino.sql.ir.MatchClause;
import io.trino.sql.ir.Reference;
import io.trino.sql.ir.Row;
import io.trino.sql.ir.WhenClause;
import io.trino.sql.planner.Symbol;
import io.trino.type.CharVarcharCoercion;
import io.trino.util.FastutilSetHelper;
import jakarta.annotation.Nullable;

import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;

import static com.google.common.base.Throwables.throwIfUnchecked;
import static io.airlift.classfile.BytecodeExpressions.boundConstant;
import static io.airlift.classfile.BytecodeExpressions.constantFalse;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantNull;
import static io.airlift.classfile.BytecodeExpressions.constantTrue;
import static io.airlift.classfile.BytecodeExpressions.defaultValue;
import static io.airlift.classfile.BytecodeExpressions.invokeStatic;
import static io.airlift.classfile.BytecodeExpressions.newArray;
import static io.airlift.classfile.BytecodeExpressions.newInstance;
import static io.airlift.classfile.CodeBlock.block;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.NEVER_NULL;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.FAIL_ON_NULL;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.NULLABLE_RETURN;
import static io.trino.spi.function.InvocationConvention.simpleConvention;
import static io.trino.spi.function.OperatorType.EQUAL;
import static io.trino.spi.function.OperatorType.HASH_CODE;
import static io.trino.spi.function.OperatorType.INDETERMINATE;
import static io.trino.sql.ir.Cast.Kind.REINTERPRET;
import static io.trino.util.FastutilSetHelper.toFastutilHashSet;
import static java.lang.Math.toIntExact;
import static java.util.Objects.requireNonNull;

final class ClassfileExpressionCompiler
{
    private static final int LOGICAL_DEFAULT = 0;
    private static final int LOGICAL_NULL_SEEN = 1;
    private static final int LOGICAL_SHORT_CIRCUIT = 2;

    private final ClassDefinition classDefinition;
    private final ClassfileCachedInstanceBinder cachedInstanceBinder;
    private final BiFunction<Reference, Variable, BytecodeExpression> referenceCompiler;
    private final FunctionManager functionManager;
    private final Metadata metadata;
    private final TypeManager typeManager;
    private final CharVarcharCoercion charVarcharCoercion;
    @Nullable
    private final ClassfileClassTemplateCache.Bindings templateBindings;
    private final Map<Lambda, CompiledLambda> compiledLambdas;
    private final Variable thisVariable;
    private final BytecodeExpression session;
    private final Variable wasNull;
    private final List<Parameter> contextArguments;

    ClassfileExpressionCompiler(
            ClassDefinition classDefinition,
            ClassfileCachedInstanceBinder cachedInstanceBinder,
            BiFunction<Reference, Variable, BytecodeExpression> referenceCompiler,
            FunctionManager functionManager,
            Metadata metadata,
            TypeManager typeManager,
            CharVarcharCoercion charVarcharCoercion,
            @Nullable ClassfileClassTemplateCache.Bindings templateBindings,
            Map<Lambda, CompiledLambda> compiledLambdas,
            Variable thisVariable,
            BytecodeExpression session,
            Variable wasNull,
            List<Parameter> contextArguments)
    {
        this.classDefinition = requireNonNull(classDefinition, "classDefinition is null");
        this.cachedInstanceBinder = requireNonNull(cachedInstanceBinder, "cachedInstanceBinder is null");
        this.referenceCompiler = requireNonNull(referenceCompiler, "referenceCompiler is null");
        this.functionManager = requireNonNull(functionManager, "functionManager is null");
        this.metadata = requireNonNull(metadata, "metadata is null");
        this.typeManager = requireNonNull(typeManager, "typeManager is null");
        this.charVarcharCoercion = requireNonNull(charVarcharCoercion, "charVarcharCoercion is null");
        this.templateBindings = templateBindings;
        this.compiledLambdas = Map.copyOf(requireNonNull(compiledLambdas, "compiledLambdas is null"));
        this.thisVariable = requireNonNull(thisVariable, "thisVariable is null");
        this.session = requireNonNull(session, "session is null");
        this.wasNull = requireNonNull(wasNull, "wasNull is null");
        this.contextArguments = List.copyOf(requireNonNull(contextArguments, "contextArguments is null"));
    }

    BytecodeExpression compile(Expression expression)
    {
        return compile(expression, Optional.empty(), ImmutableMap.of());
    }

    BytecodeExpression compile(Expression expression, Optional<Class<?>> lambdaInterface, Map<String, LetBinding> lets)
    {
        return new Visitor().process(expression, new Context(lambdaInterface, lets));
    }

    private BytecodeExpression compile(Expression expression, Context context, Variable wasNull)
    {
        return new ClassfileExpressionCompiler(
                classDefinition,
                cachedInstanceBinder,
                referenceCompiler,
                functionManager,
                metadata,
                typeManager,
                charVarcharCoercion,
                templateBindings,
                compiledLambdas,
                thisVariable,
                session,
                wasNull,
                contextArguments)
                .compile(expression, context.lambdaInterface(), context.lets());
    }

    private ClassfileGeneratorContext generatorContext(Map<String, LetBinding> lets)
    {
        return new ClassfileGeneratorContext(
                this,
                cachedInstanceBinder,
                functionManager,
                metadata,
                thisVariable,
                session,
                wasNull,
                classDefinition,
                contextArguments,
                lets);
    }

    private final class Visitor
            extends IrVisitor<BytecodeExpression, Context>
    {
        @Override
        public BytecodeExpression process(Expression node)
        {
            throw new UnsupportedOperationException("Process without context should not be called");
        }

        @Override
        protected BytecodeExpression visitExpression(Expression node, Context context)
        {
            throw new UnsupportedOperationException("not yet implemented: Classfile expression compiler for " + node.getClass().getName());
        }

        @Override
        protected BytecodeExpression visitCall(Call node, Context context)
        {
            return generatorContext(context.lets()).generateFullCall(node.function(), node.arguments());
        }

        @Override
        protected BytecodeExpression visitConstant(Constant node, Context context)
        {
            if (templateBindings != null && node.value() != null) {
                return templateBindings.constant(node);
            }
            return ClassfileExpressionUtils.constant(node.value(), node.type().getJavaType(), wasNull);
        }

        @Override
        protected BytecodeExpression visitReference(Reference node, Context context)
        {
            LetBinding binding = context.lets().get(node.name());
            if (binding != null) {
                return ClassfileExpressionUtils.syntheticExpression(binding.value().type(), _ -> new io.airlift.classfile.ExpressionPlan(
                        io.airlift.classfile.CodeBlock.block(wasNull.set(binding.wasNull())),
                        binding.value()));
            }
            return referenceCompiler.apply(node, wasNull);
        }

        @Override
        protected BytecodeExpression visitLambda(Lambda node, Context context)
        {
            CompiledLambda compiledLambda = compiledLambdas.get(node);
            if (compiledLambda == null) {
                throw new IllegalStateException("lambda expressions map does not contain this lambda definition");
            }
            return ClassfileLambdaGenerator.generateLambda(
                    generatorContext(context.lets()),
                    List.of(),
                    compiledLambda,
                    context.lambdaInterface().orElseThrow());
        }

        @Override
        protected BytecodeExpression visitBind(Bind node, Context context)
        {
            return ClassfileLambdaGenerator.generateLambda(
                    generatorContext(context.lets()),
                    node.values(),
                    compiledLambdas.get(node.function()),
                    context.lambdaInterface().orElseThrow());
        }

        @Override
        protected BytecodeExpression visitCast(Cast node, Context context)
        {
            if (node.kind() == REINTERPRET) {
                return process(node.expression(), context);
            }
            return generatorContext(context.lets()).generateFullCall(
                    metadata.getCoercion(charVarcharCoercion, node.expression().type(), node.type()),
                    List.of(node.expression()));
        }

        @Override
        protected BytecodeExpression visitLogical(Logical node, Context context)
        {
            boolean shortCircuitValue = switch (node.operator()) {
                case AND -> false;
                case OR -> true;
            };
            return ClassfileExpressionUtils.syntheticExpression(boolean.class, _ -> {
                CodeBlock.Builder setup = CodeBlock.blockBuilder().description(node.operator().name());
                Variable state = setup.declare("logicalState", constantInt(LOGICAL_DEFAULT));
                for (Expression term : flattenLogicalTerms(node)) {
                    CodeBlock.Builder evaluate = CodeBlock.blockBuilder();
                    Variable termWasNull = evaluate.declare("logicalWasNull", constantFalse());
                    Variable termValue = evaluate.declare("logicalTerm", compile(term, context, termWasNull));
                    evaluate.append(IfStatement.builder()
                            .condition(termWasNull)
                            .then(block(state.set(constantInt(LOGICAL_NULL_SEEN))))
                            .otherwise(IfStatement.builder()
                                    .condition(termValue.equal(io.airlift.classfile.BytecodeExpressions.constantBoolean(shortCircuitValue)))
                                    .then(block(state.set(constantInt(LOGICAL_SHORT_CIRCUIT))))
                                    .build())
                            .build());
                    setup.append(block(IfStatement.builder()
                            .condition(state.notEqual(constantInt(LOGICAL_SHORT_CIRCUIT)))
                            .then(evaluate.build())
                            .build()));
                }
                setup.append(wasNull.set(state.equal(constantInt(LOGICAL_NULL_SEEN))));
                BytecodeExpression resultValue = state.equal(constantInt(LOGICAL_SHORT_CIRCUIT));
                if (!shortCircuitValue) {
                    resultValue = resultValue.not();
                }
                Variable result = setup.declare("logicalResult", resultValue);
                return new ExpressionPlan(setup.build(), result);
            });
        }

        private List<Expression> flattenLogicalTerms(Logical logical)
        {
            List<Expression> terms = new ArrayList<>();
            for (Expression term : logical.terms()) {
                if (term instanceof Logical nested && nested.operator() == logical.operator()) {
                    terms.addAll(flattenLogicalTerms(nested));
                }
                else {
                    terms.add(term);
                }
            }
            return terms;
        }

        @Override
        protected BytecodeExpression visitIsNull(IsNull node, Context context)
        {
            CodeBlock.Builder setup = CodeBlock.blockBuilder().description("IS NULL");
            setup.declare("ignored", process(node.value(), context));
            Variable result = setup.declare("isNull", wasNull);
            setup.append(wasNull.set(constantFalse()));
            ExpressionPlan plan = new ExpressionPlan(setup.build(), result);
            return ClassfileExpressionUtils.syntheticExpression(boolean.class, _ -> plan);
        }

        @Override
        protected BytecodeExpression visitIn(In node, Context context)
        {
            Class<?> valueType = ClassfileExpressionUtils.accessibleType(node.value().type().getJavaType());
            var equals = metadata.resolveOperator(charVarcharCoercion, EQUAL, List.of(node.value().type(), node.value().type()));
            var hashCode = metadata.resolveOperator(charVarcharCoercion, HASH_CODE, List.of(node.value().type()));
            var indeterminate = metadata.resolveOperator(charVarcharCoercion, INDETERMINATE, List.of(node.value().type()));
            MethodHandle equalsHandle = functionManager.getScalarFunctionImplementation(equals, simpleConvention(NULLABLE_RETURN, NEVER_NULL, NEVER_NULL)).getMethodHandle();
            MethodHandle hashCodeHandle = functionManager.getScalarFunctionImplementation(hashCode, simpleConvention(FAIL_ON_NULL, NEVER_NULL)).getMethodHandle();
            MethodHandle indeterminateHandle = functionManager.getScalarFunctionImplementation(indeterminate, simpleConvention(FAIL_ON_NULL, NEVER_NULL)).getMethodHandle();

            InCodeGenerator.SwitchGenerationCase generationCase = InCodeGenerator.checkSwitchGenerationCase(node.value().type(), node.valueList());
            boolean useSet = generationCase == InCodeGenerator.SwitchGenerationCase.SET_CONTAINS;
            boolean useDirectSwitch = generationCase == InCodeGenerator.SwitchGenerationCase.DIRECT_SWITCH;
            boolean useHashSwitch = generationCase == InCodeGenerator.SwitchGenerationCase.HASH_SWITCH;
            Set<?> constantSet = Set.of();
            Set<Object> constantValues = new LinkedHashSet<>();
            List<Expression> remaining = new ArrayList<>();
            for (Expression expression : node.valueList()) {
                if (isDeterminateConstant(expression, indeterminateHandle)) {
                    constantValues.add(((Constant) expression).value());
                }
                else {
                    remaining.add(expression);
                }
            }
            if (useSet) {
                constantSet = toFastutilHashSet(constantValues, node.value().type(), hashCodeHandle, equalsHandle);
            }
            Map<Integer, List<Object>> hashBuckets = new LinkedHashMap<>();
            if (useHashSwitch) {
                for (Object constant : constantValues) {
                    try {
                        int hash = Long.hashCode((long) hashCodeHandle.invoke(constant));
                        hashBuckets.computeIfAbsent(hash, _ -> new ArrayList<>()).add(constant);
                    }
                    catch (Throwable throwable) {
                        throw new IllegalArgumentException("Error processing IN statement: error calculating hash code for " + constant, throwable);
                    }
                }
            }
            Set<?> constants = constantSet;
            Set<Object> directConstants = Set.copyOf(constantValues);
            Map<Integer, List<Object>> hashedConstants = hashBuckets;
            List<Expression> tests = List.copyOf(remaining);

            ExpressionPlan plan;
            {
                CodeBlock.Builder setup = CodeBlock.blockBuilder().description("IN");
                Variable value = setup.declare(valueType, "inValue");
                setup.append(value.set(process(node.value(), context)));
                Variable valueWasNull = setup.declare("inValueWasNull", wasNull);
                setup.append(wasNull.set(constantFalse()));
                Variable result = setup.declare("inResult", constantFalse());
                Variable seenNull = setup.declare("inSeenNull", constantFalse());
                Variable complete = setup.declare("inComplete", valueWasNull);

                if (useSet && !constants.isEmpty()) {
                    Class<?> callType = node.value().type().getJavaType().isPrimitive() ? node.value().type().getJavaType() : Object.class;
                    BytecodeExpression callValue = callType == valueType ? value : value.cast(callType);
                    BytecodeExpression contains = invokeStatic(
                            FastutilSetHelper.class,
                            "in",
                            boolean.class,
                            callValue,
                            boundConstant(constants, constants.getClass()));
                    setup.append(IfStatement.builder()
                            .condition(complete.not())
                            .then(block(IfStatement.builder()
                                    .condition(contains)
                                    .then(block(result.set(constantTrue()), complete.set(constantTrue())))
                                    .build()))
                            .build());
                }
                if (useDirectSwitch && !directConstants.isEmpty()) {
                    SwitchStatement.Builder switchBuilder = SwitchStatement.builder().expression(value.cast(int.class));
                    for (Object constant : directConstants) {
                        switchBuilder.caseValue(toIntExact((Long) constant), block(result.set(constantTrue()), complete.set(constantTrue())));
                    }
                    switchBuilder.defaultCase(block());
                    setup.append(IfStatement.builder()
                            .condition(complete.not())
                            .then(block(IfStatement.builder()
                                    .condition(invokeStatic(InCodeGenerator.class, "isInteger", boolean.class, value))
                                    .then(switchBuilder.build())
                                    .build()))
                            .build());
                }
                if (useHashSwitch && !hashedConstants.isEmpty()) {
                    BytecodeExpression hash = invokeStatic(
                            Long.class,
                            "hashCode",
                            int.class,
                            generatorContext(context.lets()).generateCall(hashCode, List.of(value)));
                    SwitchStatement.Builder switchBuilder = SwitchStatement.builder().expression(hash);
                    hashedConstants.forEach((bucketHash, bucketConstants) -> {
                        CodeBlock.Builder bucket = CodeBlock.blockBuilder().description("IN hash bucket " + bucketHash);
                        for (int index = 0; index < bucketConstants.size(); index++) {
                            Object constant = bucketConstants.get(index);
                            CodeBlock.Builder compare = CodeBlock.blockBuilder();
                            BytecodeExpression testValue = ClassfileExpressionUtils.constant(constant, node.value().type().getJavaType(), wasNull);
                            Variable equal = compare.declare(
                                    "inHashEqual" + index,
                                    generatorContext(context.lets()).generateCall(equals, List.of(value, testValue)));
                            Variable equalWasNull = compare.declare("inHashEqualWasNull" + index, wasNull);
                            compare.append(wasNull.set(constantFalse()));
                            compare.append(IfStatement.builder()
                                    .condition(equalWasNull)
                                    .then(block(seenNull.set(constantTrue())))
                                    .otherwise(IfStatement.builder()
                                            .condition(equal)
                                            .then(block(result.set(constantTrue()), complete.set(constantTrue())))
                                            .build())
                                    .build());
                            bucket.append(IfStatement.builder()
                                    .condition(complete.not())
                                    .then(compare.build())
                                    .build());
                        }
                        switchBuilder.caseValue(bucketHash, bucket.build());
                    });
                    switchBuilder.defaultCase(block());
                    setup.append(IfStatement.builder()
                            .condition(complete.not())
                            .then(switchBuilder.build())
                            .build());
                }

                for (int index = 0; index < tests.size(); index++) {
                    CodeBlock.Builder test = CodeBlock.blockBuilder().description("IN value " + index);
                    Variable testValue = test.declare(valueType, "inTestValue" + index);
                    test.append(testValue.set(process(tests.get(index), context)));
                    Variable testWasNull = test.declare("inTestWasNull" + index, wasNull);
                    test.append(wasNull.set(constantFalse()));

                    CodeBlock.Builder compare = CodeBlock.blockBuilder();
                    Variable equal = compare.declare("inEqual" + index, generatorContext(context.lets()).generateCall(equals, List.of(value, testValue)));
                    Variable equalWasNull = compare.declare("inEqualWasNull" + index, wasNull);
                    compare.append(wasNull.set(constantFalse()));
                    compare.append(IfStatement.builder()
                            .condition(equalWasNull)
                            .then(block(seenNull.set(constantTrue())))
                            .otherwise(IfStatement.builder()
                                    .condition(equal)
                                    .then(block(result.set(constantTrue()), complete.set(constantTrue())))
                                    .build())
                            .build());

                    test.append(IfStatement.builder()
                            .condition(testWasNull)
                            .then(block(seenNull.set(constantTrue())))
                            .otherwise(compare.build())
                            .build());
                    setup.append(IfStatement.builder()
                            .condition(complete.not())
                            .then(test.build())
                            .build());
                }

                if ((useSet || useDirectSwitch || useHashSwitch) && tests.isEmpty()) {
                    CodeBlock.Builder checkIndeterminate = CodeBlock.blockBuilder();
                    Variable valueIsIndeterminate = checkIndeterminate.declare(
                            "inValueIsIndeterminate",
                            generatorContext(context.lets()).generateCall(indeterminate, List.of(value)));
                    checkIndeterminate.append(IfStatement.builder()
                            .condition(valueIsIndeterminate)
                            .then(block(seenNull.set(constantTrue())))
                            .build());
                    setup.append(IfStatement.builder()
                            .condition(complete.not())
                            .then(checkIndeterminate.build())
                            .build());
                }
                setup.append(wasNull.set(valueWasNull.or(seenNull.and(complete.not()))));
                plan = new ExpressionPlan(setup.build(), result);
            }
            return ClassfileExpressionUtils.syntheticExpression(boolean.class, _ -> plan);
        }

        @Override
        protected BytecodeExpression visitCase(Case node, Context context)
        {
            Class<?> resultType = ClassfileExpressionUtils.accessibleType(node.type().getJavaType());
            CodeBlock.Builder setup = CodeBlock.blockBuilder().description("CASE");
            Variable result = setup.declare(resultType, "caseResult");
            setup.append(generateCase(node.whenClauses(), 0, node.defaultValue(), result, context));
            ExpressionPlan plan = new ExpressionPlan(setup.build(), result);
            return ClassfileExpressionUtils.syntheticExpression(resultType, _ -> plan);
        }

        private CodeBlock generateCase(List<WhenClause> clauses, int index, Expression defaultValue, Variable result, Context context)
        {
            if (index == clauses.size()) {
                return block(result.set(process(defaultValue, context)));
            }
            WhenClause clause = clauses.get(index);
            CodeBlock.Builder body = CodeBlock.blockBuilder();
            Variable condition = body.declare("caseCondition" + index, process(clause.getOperand(), context));
            Variable conditionWasNull = body.declare("caseConditionWasNull" + index, wasNull);
            body.append(wasNull.set(constantFalse()));
            body.append(IfStatement.builder()
                    .condition(conditionWasNull.not().and(condition))
                    .then(block(result.set(process(clause.getResult(), context))))
                    .otherwise(generateCase(clauses, index + 1, defaultValue, result, context))
                    .build());
            return body.build();
        }

        @Override
        protected BytecodeExpression visitCoalesce(Coalesce node, Context context)
        {
            Class<?> resultType = ClassfileExpressionUtils.accessibleType(node.type().getJavaType());
            CodeBlock.Builder setup = CodeBlock.blockBuilder().description("COALESCE");
            Variable result = setup.declare(resultType, "coalesceResult");
            setup.append(generateCoalesce(node.operands(), 0, result, context));
            ExpressionPlan plan = new ExpressionPlan(setup.build(), result);
            return ClassfileExpressionUtils.syntheticExpression(resultType, _ -> plan);
        }

        @Override
        protected BytecodeExpression visitMatch(Match node, Context context)
        {
            Class<?> resultType = ClassfileExpressionUtils.accessibleType(node.type().getJavaType());
            ExpressionPlan plan;
            {
                CodeBlock.Builder setup = CodeBlock.blockBuilder().description("MATCH");
                Variable operand = setup.declare("matchOperand", process(node.operand(), context));
                Variable operandWasNull = setup.declare("matchOperandWasNull", wasNull);
                setup.append(wasNull.set(constantFalse()));
                Variable result = setup.declare("matchResult", defaultValue(resultType));
                Variable complete = setup.declare("matchComplete", constantFalse());

                String operandName = "$$CLASSFILE_MATCH_OPERAND$$";
                for (int suffix = 1; context.lets().containsKey(operandName); suffix++) {
                    operandName = "$$CLASSFILE_MATCH_OPERAND_" + suffix + "$$";
                }
                Map<String, LetBinding> lets = ImmutableMap.<String, LetBinding>builder()
                        .putAll(context.lets())
                        .put(operandName, new LetBinding(operand, operandWasNull))
                        .buildOrThrow();
                Context matchContext = new Context(context.lambdaInterface(), lets);

                for (int index = 0; index < node.clauses().size(); index++) {
                    MatchClause clause = node.clauses().get(index);
                    Expression predicate = inlineMatchPredicate(clause, new Reference(node.operand().type(), operandName));
                    CodeBlock.Builder evaluate = CodeBlock.blockBuilder().description("MATCH clause " + index);
                    evaluate.append(wasNull.set(operandWasNull));
                    Variable matches = evaluate.declare("matchPredicate" + index, process(predicate, matchContext));
                    evaluate.append(wasNull.set(constantFalse()));
                    evaluate.append(IfStatement.builder()
                            .condition(matches)
                            .then(block(result.set(process(clause.result(), context)), complete.set(constantTrue())))
                            .build());
                    setup.append(IfStatement.builder()
                            .condition(complete.not())
                            .then(evaluate.build())
                            .build());
                }
                setup.append(IfStatement.builder()
                        .condition(complete.not())
                        .then(block(result.set(process(node.defaultValue(), context))))
                        .build());
                plan = new ExpressionPlan(setup.build(), result);
            }
            return ClassfileExpressionUtils.syntheticExpression(resultType, _ -> plan);
        }

        private Expression inlineMatchPredicate(MatchClause clause, Reference operand)
        {
            Lambda lambda = clause.lambda();
            Bind bind = clause.bind();
            List<Symbol> arguments = lambda.arguments();
            int captureCount = bind == null ? 0 : bind.values().size();

            Map<String, Expression> substitutions = new HashMap<>();
            substitutions.put(arguments.getLast().name(), operand);
            for (int index = 0; index < captureCount; index++) {
                substitutions.put(arguments.get(index).name(), bind.values().get(index));
            }

            return ExpressionTreeRewriter.rewriteWith(new ExpressionRewriter<>()
            {
                @Override
                public Expression rewriteReference(Reference node, Void context, ExpressionTreeRewriter<Void> treeRewriter)
                {
                    return substitutions.get(node.name());
                }

                @Override
                public Expression rewriteLambda(Lambda node, Void context, ExpressionTreeRewriter<Void> treeRewriter)
                {
                    if (node.arguments().stream().anyMatch(argument -> substitutions.containsKey(argument.name()))) {
                        return node;
                    }
                    return null;
                }
            }, lambda.body());
        }

        private CodeBlock generateCoalesce(List<Expression> operands, int index, Variable result, Context context)
        {
            if (index == operands.size()) {
                return block(wasNull.set(constantTrue()), result.set(defaultValue(result.type())));
            }
            CodeBlock.Builder body = CodeBlock.blockBuilder();
            Variable value = body.declare("coalesceValue" + index, process(operands.get(index), context));
            body.append(IfStatement.builder()
                    .condition(wasNull)
                    .then(block(wasNull.set(constantFalse()), generateCoalesce(operands, index + 1, result, context)))
                    .otherwise(block(result.set(value)))
                    .build());
            return body.build();
        }

        @Override
        protected BytecodeExpression visitFieldReference(FieldReference node, Context context)
        {
            Class<?> resultType = ClassfileExpressionUtils.accessibleType(node.type().getJavaType());
            CodeBlock.Builder setup = CodeBlock.blockBuilder().description("DEREFERENCE");
            setup.append(wasNull.set(constantFalse()));
            Variable row = setup.declare("row", process(node.base(), context).cast(SqlRow.class));
            Variable result = setup.declare(resultType, "fieldValue");
            BytecodeExpression fieldBlock = row.invoke("getRawFieldBlock", Block.class, constantInt(node.field()));
            BytecodeExpression rawIndex = row.invoke("getRawIndex", int.class);
            setup.append(IfStatement.builder()
                    .condition(wasNull.or(fieldBlock.invoke("isNull", boolean.class, rawIndex)))
                    .then(block(wasNull.set(constantTrue()), result.set(defaultValue(resultType))))
                    .otherwise(block(wasNull.set(constantFalse()), result.set(ClassfileExpressionUtils.readValue(node.type(), fieldBlock, rawIndex))))
                    .build());
            ExpressionPlan plan = new ExpressionPlan(setup.build(), result);
            return ClassfileExpressionUtils.syntheticExpression(resultType, _ -> plan);
        }

        @Override
        protected BytecodeExpression visitArray(Array node, Context context)
        {
            Type elementType = node.elementType();
            CodeBlock.Builder setup = CodeBlock.blockBuilder().description("ARRAY constructor");
            Variable builder = setup.declare("arrayBuilder", ClassfileExpressionUtils.sqlType(elementType).invoke(
                    "createBlockBuilder",
                    BlockBuilder.class,
                    constantNull(BlockBuilderStatus.class),
                    constantInt(node.elements().size())));
            for (int index = 0; index < node.elements().size(); index++) {
                setup.append(wasNull.set(constantFalse()));
                Variable value = setup.declare("arrayElement" + index, process(node.elements().get(index), context));
                setup.append(IfStatement.builder()
                        .condition(wasNull)
                        .then(block(builder.invoke("appendNull", BlockBuilder.class).pop()))
                        .otherwise(block(ClassfileExpressionUtils.writeValue(elementType, builder, value)))
                        .build());
            }
            Variable result = setup.declare("arrayResult", builder.invoke("build", Block.class));
            setup.append(wasNull.set(constantFalse()));
            ExpressionPlan plan = new ExpressionPlan(setup.build(), result);
            return ClassfileExpressionUtils.syntheticExpression(Block.class, _ -> plan);
        }

        @Override
        protected BytecodeExpression visitRow(Row node, Context context)
        {
            RowType rowType = (RowType) node.type();
            CodeBlock.Builder setup = CodeBlock.blockBuilder().description("ROW constructor");
            Variable fieldBlocks = setup.declare("fieldBlocks", newArray(Block[].class, node.items().size()));
            List<Type> fieldTypes = rowType.getFieldTypes();
            for (int index = 0; index < node.items().size(); index++) {
                Type fieldType = fieldTypes.get(index);
                CodeBlock.Builder field = CodeBlock.blockBuilder();
                Variable builder = field.declare("fieldBuilder" + index, ClassfileExpressionUtils.sqlType(fieldType).invoke(
                        "createBlockBuilder",
                        BlockBuilder.class,
                        constantNull(BlockBuilderStatus.class),
                        constantInt(1)));
                Variable fieldWasNull = field.declare("fieldWasNull" + index, constantFalse());
                Variable value = field.declare("rowField" + index, compile(node.items().get(index), context, fieldWasNull));
                field.append(IfStatement.builder()
                        .condition(fieldWasNull)
                        .then(block(builder.invoke("appendNull", BlockBuilder.class).pop()))
                        .otherwise(block(ClassfileExpressionUtils.writeValue(fieldType, builder, value)))
                        .build());
                field.append(fieldBlocks.setElement(index, builder.invoke("build", Block.class)));
                setup.append(field.build());
            }
            Variable result = setup.declare("rowResult", newInstance(SqlRow.class, constantInt(0), fieldBlocks));
            setup.append(wasNull.set(constantFalse()));
            ExpressionPlan plan = new ExpressionPlan(setup.build(), result);
            return ClassfileExpressionUtils.syntheticExpression(SqlRow.class, _ -> plan);
        }

        @Override
        protected BytecodeExpression visitLet(Let node, Context context)
        {
            Class<?> valueType = ClassfileExpressionUtils.accessibleType(node.name().type().getJavaType());
            Class<?> resultType = ClassfileExpressionUtils.accessibleType(node.type().getJavaType());
            CodeBlock.Builder setup = CodeBlock.blockBuilder().description("LET");
            Variable value = setup.declare(valueType, "let_" + ClassfileExpressionUtils.sanitizeName(node.name().name()));
            setup.append(value.set(process(node.value(), context)));
            Variable valueWasNull = setup.declare("letWasNull_" + ClassfileExpressionUtils.sanitizeName(node.name().name()), wasNull);
            setup.append(wasNull.set(constantFalse()));
            Map<String, LetBinding> lets = ImmutableMap.<String, LetBinding>builder()
                    .putAll(context.lets())
                    .put(node.name().name(), new LetBinding(value, valueWasNull))
                    .buildOrThrow();
            Variable result = setup.declare(resultType, "letResult");
            setup.append(result.set(process(node.body(), new Context(context.lambdaInterface(), lets))));
            ExpressionPlan plan = new ExpressionPlan(setup.build(), result);
            return ClassfileExpressionUtils.syntheticExpression(resultType, _ -> plan);
        }
    }

    private static boolean isDeterminateConstant(Expression expression, MethodHandle indeterminate)
    {
        if (!(expression instanceof Constant constant) || constant.value() == null) {
            return false;
        }
        try {
            return !(boolean) indeterminate.invoke(constant.value());
        }
        catch (Throwable throwable) {
            throwIfUnchecked(throwable);
            throw new RuntimeException(throwable);
        }
    }

    record LetBinding(Variable value, Variable wasNull)
    {
        LetBinding
        {
            requireNonNull(value, "value is null");
            requireNonNull(wasNull, "wasNull is null");
        }
    }

    private record Context(Optional<Class<?>> lambdaInterface, Map<String, LetBinding> lets)
    {
        private Context
        {
            requireNonNull(lambdaInterface, "lambdaInterface is null");
            lets = Map.copyOf(requireNonNull(lets, "lets is null"));
        }
    }
}
