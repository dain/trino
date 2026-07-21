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
package io.trino.sql.routine;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.VerifyException;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.ClassCompiler;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.CodeLabel;
import io.airlift.classfile.CompiledUnit;
import io.airlift.classfile.DefinedUnit;
import io.airlift.classfile.DoWhileLoop;
import io.airlift.classfile.ExpressionPlan;
import io.airlift.classfile.HiddenClassDefiner;
import io.airlift.classfile.IfStatement;
import io.airlift.classfile.MethodDefinition;
import io.airlift.classfile.Parameter;
import io.airlift.classfile.Statement;
import io.airlift.classfile.Variable;
import io.airlift.classfile.WhileLoop;
import io.trino.metadata.FunctionManager;
import io.trino.metadata.Metadata;
import io.trino.operator.scalar.SpecializedSqlScalarFunction;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.function.InvocationConvention;
import io.trino.spi.function.ScalarFunctionAdapter;
import io.trino.spi.function.ScalarFunctionImplementation;
import io.trino.spi.type.BooleanType;
import io.trino.spi.type.Type;
import io.trino.spi.type.TypeManager;
import io.trino.sql.gen.ClassfileCachedInstanceBinder;
import io.trino.sql.gen.ClassfileExpressionCompiler;
import io.trino.sql.gen.ClassfileLambdaGenerator.CompiledLambda;
import io.trino.sql.ir.Expression;
import io.trino.sql.ir.Lambda;
import io.trino.sql.ir.Reference;
import io.trino.sql.routine.ir.DefaultIrNodeVisitor;
import io.trino.sql.routine.ir.IrBlock;
import io.trino.sql.routine.ir.IrBreak;
import io.trino.sql.routine.ir.IrContinue;
import io.trino.sql.routine.ir.IrIf;
import io.trino.sql.routine.ir.IrLabel;
import io.trino.sql.routine.ir.IrLoop;
import io.trino.sql.routine.ir.IrNode;
import io.trino.sql.routine.ir.IrNodeVisitor;
import io.trino.sql.routine.ir.IrRepeat;
import io.trino.sql.routine.ir.IrReturn;
import io.trino.sql.routine.ir.IrRoutine;
import io.trino.sql.routine.ir.IrSet;
import io.trino.sql.routine.ir.IrStatement;
import io.trino.sql.routine.ir.IrVariable;
import io.trino.sql.routine.ir.IrWhile;
import io.trino.type.CharVarcharCoercion;

import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Verify.verify;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.primitives.Primitives.wrap;
import static io.airlift.classfile.BytecodeExpressions.constantFalse;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantNull;
import static io.airlift.classfile.BytecodeExpressions.constantString;
import static io.airlift.classfile.BytecodeExpressions.invokeStatic;
import static io.airlift.classfile.BytecodeExpressions.newInstance;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.Parameter.arg;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.BOXED_NULLABLE;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.NULLABLE_RETURN;
import static io.trino.sql.gen.ClassfileExpressionUtils.accessibleType;
import static io.trino.sql.gen.ClassfileExpressionUtils.boxIfNecessary;
import static io.trino.sql.gen.ClassfileExpressionUtils.syntheticExpression;
import static io.trino.sql.gen.ClassfileExpressionUtils.unboxIfNecessary;
import static io.trino.sql.gen.ClassfileLambdaGenerator.generateMethodsForLambda;
import static io.trino.sql.gen.LambdaExpressionExtractor.extractLambdaExpressions;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.util.Objects.requireNonNull;

public final class SqlRoutineCompiler
{
    private static final HiddenClassDefiner HIDDEN_CLASS_DEFINER = HiddenClassDefiner.builder(MethodHandles.lookup()).build();

    private final FunctionManager functionManager;
    private final Metadata metadata;
    private final TypeManager typeManager;

    public SqlRoutineCompiler(FunctionManager functionManager, Metadata metadata, TypeManager typeManager)
    {
        this.functionManager = requireNonNull(functionManager, "functionManager is null");
        this.metadata = requireNonNull(metadata, "metadata is null");
        this.typeManager = requireNonNull(typeManager, "typeManager is null");
    }

    public SpecializedSqlScalarFunction compile(CharVarcharCoercion charVarcharCoercion, IrRoutine routine)
    {
        Type returnType = routine.returnType();
        List<Type> parameterTypes = routine.parameters().stream()
                .map(IrVariable::type)
                .collect(toImmutableList());

        InvocationConvention callingConvention = new InvocationConvention(
                // todo this should be based on the declared nullability of the parameters
                Collections.nCopies(parameterTypes.size(), BOXED_NULLABLE),
                NULLABLE_RETURN,
                true,
                true);

        DefinedUnit unit = defineUnit(compileUnit(charVarcharCoercion, routine));
        Class<?> clazz = unit.primaryClass();
        MethodHandles.Lookup lookup = unit.primaryLookup().orElseThrow();
        MethodType runType = MethodType.methodType(
                compilerType(routine.returnType()),
                ImmutableList.<Class<?>>builder()
                        .add(ConnectorSession.class)
                        .addAll(parameterTypes.stream().map(SqlRoutineCompiler::compilerType).toList())
                        .build());
        MethodHandle handle;
        MethodHandle instanceFactory;
        try {
            handle = lookup.findVirtual(clazz, "run", runType);
            instanceFactory = lookup.findConstructor(clazz, MethodType.methodType(void.class));
        }
        catch (NoSuchMethodException | IllegalAccessException e) {
            throw new RuntimeException(e);
        }

        MethodHandle objectHandle = handle.asType(handle.type().changeParameterType(0, Object.class));
        MethodHandle objectInstanceFactory = instanceFactory.asType(instanceFactory.type().changeReturnType(Object.class));

        return invocationConvention -> {
            MethodHandle adapted = ScalarFunctionAdapter.adapt(
                    objectHandle,
                    returnType,
                    parameterTypes,
                    callingConvention,
                    invocationConvention);
            return ScalarFunctionImplementation.builder()
                    .methodHandle(adapted)
                    .instanceFactory(objectInstanceFactory)
                    .build();
        };
    }

    @VisibleForTesting
    public Class<?> compileClass(CharVarcharCoercion charVarcharCoercion, IrRoutine routine)
    {
        return defineUnit(compileUnit(charVarcharCoercion, routine)).primaryClass();
    }

    @VisibleForTesting
    DefinedUnit defineUnit(CompiledUnit unit)
    {
        return HIDDEN_CLASS_DEFINER.defineUnit(unit);
    }

    @VisibleForTesting
    CompiledUnit compileUnit(CharVarcharCoercion charVarcharCoercion, IrRoutine routine)
    {
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(SqlRoutineCompiler.class.getPackageName() + ".SqlRoutine"))
                .access(PUBLIC, FINAL)
                .sourceFile("SqlRoutine.java");
        ClassfileCachedInstanceBinder cachedInstances = new ClassfileCachedInstanceBinder(definition);
        Map<Lambda, CompiledLambda> compiledLambdas = generateMethodsForLambda(
                definition,
                cachedInstances,
                extractLambda(routine),
                functionManager,
                metadata,
                typeManager,
                charVarcharCoercion,
                null);
        generateRunMethod(definition, cachedInstances, compiledLambdas, routine, charVarcharCoercion);
        declareConstructor(definition, cachedInstances);
        return ClassCompiler.forTarget(HIDDEN_CLASS_DEFINER.compilationTarget()).compileUnit(definition.build());
    }

    private void generateRunMethod(
            ClassDefinition classDefinition,
            ClassfileCachedInstanceBinder cachedInstanceBinder,
            Map<Lambda, CompiledLambda> compiledLambdaMap,
            IrRoutine routine,
            CharVarcharCoercion charVarcharCoercion)
    {
        ImmutableList.Builder<Parameter> parameterBuilder = ImmutableList.builder();
        parameterBuilder.add(arg("session", ConnectorSession.class));
        for (IrVariable sqlVariable : routine.parameters()) {
            parameterBuilder.add(arg("arg_" + name(sqlVariable), compilerType(sqlVariable.type())));
        }

        List<Parameter> parameters = parameterBuilder.build();
        MethodDefinition method = classDefinition.method(
                        "run",
                        compilerType(routine.returnType()),
                        parameters.toArray(Parameter[]::new))
                .access(PUBLIC);
        CodeBlock.Builder body = method.body();
        Variable wasNull = body.declare("wasNull", constantFalse());
        Map<Integer, Variable> variables = new HashMap<>();
        for (int index = 0; index < routine.parameters().size(); index++) {
            IrVariable variable = routine.parameters().get(index);
            variables.put(variable.field(), body.declare(name(variable), parameters.get(index + 1)));
        }
        for (IrVariable variable : VariableExtractor.extract(routine)) {
            variables.computeIfAbsent(variable.field(), _ -> body.declare(name(variable), constantNull(compilerType(variable.type()))));
        }
        BytecodeVisitor visitor = new BytecodeVisitor(
                classDefinition,
                cachedInstanceBinder,
                compiledLambdaMap,
                variables,
                parameters,
                method.thisVariable(),
                parameters.getFirst(),
                wasNull,
                charVarcharCoercion);
        body.append(visitor.process(routine, body));
    }

    private static Statement throwIfInterrupted()
    {
        return IfStatement.builder()
                .condition(invokeStatic(Thread.class, "currentThread", Thread.class).invoke("isInterrupted", boolean.class))
                .then(block(newInstance(RuntimeException.class, constantString("Thread interrupted")).throwObject()))
                .build();
    }

    private static void declareConstructor(ClassDefinition classDefinition, ClassfileCachedInstanceBinder cachedInstanceBinder)
    {
        MethodDefinition constructorDefinition = classDefinition.constructor().access(PUBLIC);
        CodeBlock.Builder body = constructorDefinition.body();
        body.invokeSuperConstructor();
        cachedInstanceBinder.generateInitializations(constructorDefinition.thisVariable(), body);
        body.ret();
    }

    private static Class<?> compilerType(Type type)
    {
        return accessibleType(wrap(type.getJavaType()));
    }

    private static String name(IrVariable variable)
    {
        return name(variable.field());
    }

    private static String name(int field)
    {
        return "v" + field;
    }

    private class BytecodeVisitor
            implements IrNodeVisitor<CodeBlock.Builder, Statement>
    {
        private final Map<Integer, Variable> variables;
        private final Map<String, Variable> referenceVariables;
        private final Variable wasNull;
        private final ClassfileExpressionCompiler expressionCompiler;
        private final Map<IrLabel, CodeLabel> continueLabels = new HashMap<>();
        private final Map<IrLabel, CodeLabel> breakLabels = new HashMap<>();

        public BytecodeVisitor(
                ClassDefinition classDefinition,
                ClassfileCachedInstanceBinder cachedInstanceBinder,
                Map<Lambda, CompiledLambda> compiledLambdaMap,
                Map<Integer, Variable> variables,
                List<Parameter> parameters,
                Variable thisVariable,
                Parameter session,
                Variable wasNull,
                CharVarcharCoercion charVarcharCoercion)
        {
            this.variables = Map.copyOf(requireNonNull(variables, "variables is null"));
            this.referenceVariables = variables.entrySet().stream()
                    .collect(toImmutableMap(entry -> SqlRoutinePlanner.variableReferenceName(entry.getKey()), Map.Entry::getValue));
            this.wasNull = requireNonNull(wasNull, "wasNull is null");
            BiFunction<Reference, Variable, BytecodeExpression> referenceCompiler = (reference, referenceWasNull) -> {
                Variable variable = referenceVariables.get(reference.name());
                if (variable == null) {
                    throw new UnsupportedOperationException("Reference not found in routine variables: " + reference.name());
                }
                return unboxIfNecessary(variable, compilerType(reference.type()), referenceWasNull);
            };
            this.expressionCompiler = new ClassfileExpressionCompiler(
                    classDefinition,
                    cachedInstanceBinder,
                    referenceCompiler,
                    functionManager,
                    metadata,
                    typeManager,
                    charVarcharCoercion,
                    null,
                    compiledLambdaMap,
                    thisVariable,
                    session,
                    wasNull,
                    parameters);
        }

        @Override
        public Statement visitNode(IrNode node, CodeBlock.Builder context)
        {
            throw new VerifyException("Unsupported node: " + node.getClass().getSimpleName());
        }

        @Override
        public Statement visitRoutine(IrRoutine node, CodeBlock.Builder context)
        {
            if (node.body() instanceof IrBlock block && block.label().isEmpty()) {
                appendBlockContents(block, context);
                return CodeBlock.blockBuilder().build();
            }
            return process(node.body(), context);
        }

        @Override
        public Statement visitSet(IrSet node, CodeBlock.Builder context)
        {
            return block(variables.get(node.target().field()).set(compile(node.value())));
        }

        @Override
        public Statement visitBlock(IrBlock node, CodeBlock.Builder context)
        {
            CodeBlock.Builder block = CodeBlock.blockBuilder();
            appendBlockContents(node, block);
            return block.build();
        }

        private void appendBlockContents(IrBlock node, CodeBlock.Builder block)
        {
            for (IrVariable sqlVariable : node.variables()) {
                block.append(variables.get(sqlVariable.field()).set(compile(sqlVariable.defaultValue())));
            }

            node.label().ifPresent(label -> {
                CodeLabel continueLabel = block.label("continue");
                CodeLabel breakLabel = block.label("break");
                verify(continueLabels.putIfAbsent(label, continueLabel) == null, "continue label for loop label %s already exists", label);
                verify(breakLabels.putIfAbsent(label, breakLabel) == null, "break label for loop label %s already exists", label);
                block.mark(continueLabel);
            });

            for (IrStatement statement : node.statements()) {
                block.append(process(statement, block));
            }
            node.label().ifPresent(label -> block.mark(breakLabels.get(label)));
        }

        @Override
        public Statement visitReturn(IrReturn node, CodeBlock.Builder context)
        {
            return compile(node.value()).ret();
        }

        @Override
        public Statement visitContinue(IrContinue node, CodeBlock.Builder context)
        {
            CodeLabel label = continueLabels.get(node.target());
            verify(label != null, "continue target does not exist");
            return CodeBlock.blockBuilder().jump(label).build();
        }

        @Override
        public Statement visitBreak(IrBreak node, CodeBlock.Builder context)
        {
            CodeLabel label = breakLabels.get(node.target());
            verify(label != null, "break target does not exist");
            return CodeBlock.blockBuilder().jump(label).build();
        }

        @Override
        public Statement visitIf(IrIf node, CodeBlock.Builder context)
        {
            IfStatement.Builder statement = IfStatement.builder()
                    .condition(compileBoolean(node.condition()))
                    .then(process(node.ifTrue(), context));
            node.ifFalse().ifPresent(ifFalse -> statement.otherwise(process(ifFalse, context)));
            return statement.build();
        }

        @Override
        public Statement visitWhile(IrWhile node, CodeBlock.Builder context)
        {
            return compileLoop(node.label(), interruption -> WhileLoop.builder()
                    .condition(compileBoolean(node.condition()))
                    .body(block(interruption, process(node.body(), context)))
                    .build());
        }

        @Override
        public Statement visitRepeat(IrRepeat node, CodeBlock.Builder context)
        {
            return compileLoop(node.label(), interruption -> DoWhileLoop.builder()
                    .condition(compileBoolean(node.condition()).not())
                    .body(block(interruption, process(node.block(), context)))
                    .build());
        }

        @Override
        public Statement visitLoop(IrLoop node, CodeBlock.Builder context)
        {
            return compileLoop(node.label(), interruption -> WhileLoop.builder()
                    .condition(constantFalse().not())
                    .body(block(interruption, process(node.block(), context)))
                    .build());
        }

        private Statement compileLoop(Optional<IrLabel> label, Function<Statement, Statement> loop)
        {
            CodeBlock.Builder block = CodeBlock.blockBuilder();
            Variable interruptionCounter = block.declare("interruptionCounter", constantInt(0));
            Statement interruption = block(
                    interruptionCounter.increment(),
                    IfStatement.builder()
                            .condition(interruptionCounter.greaterThanOrEqual(constantInt(1000)))
                            .then(block(interruptionCounter.set(constantInt(0)), throwIfInterrupted()))
                            .build());

            if (label.isPresent()) {
                CodeLabel continueLabel = block.label("continue");
                CodeLabel breakLabel = block.label("break");
                verify(continueLabels.putIfAbsent(label.get(), continueLabel) == null, "continue label for loop label %s already exists", label.get());
                verify(breakLabels.putIfAbsent(label.get(), breakLabel) == null, "break label for loop label %s already exists", label.get());
                block.mark(continueLabel);
            }

            block.append(loop.apply(interruption));
            label.ifPresent(value -> block.mark(breakLabels.get(value)));
            return block.build();
        }

        private BytecodeExpression compile(Expression expression)
        {
            Class<?> resultType = compilerType(expression.type());
            BytecodeExpression value = expressionCompiler.compile(expression);
            return syntheticExpression(resultType, _ -> {
                CodeBlock.Builder setup = CodeBlock.blockBuilder();
                setup.append(wasNull.set(constantFalse()));
                Variable result = setup.declare("expressionResult", value);
                return new ExpressionPlan(setup.build(), boxIfNecessary(result, resultType, wasNull));
            });
        }

        private BytecodeExpression compileBoolean(Expression expression)
        {
            checkArgument(expression.type().equals(BooleanType.BOOLEAN), "type must be boolean");
            BytecodeExpression value = expressionCompiler.compile(expression);
            return syntheticExpression(boolean.class, _ -> {
                CodeBlock.Builder setup = CodeBlock.blockBuilder();
                setup.append(wasNull.set(constantFalse()));
                Variable result = setup.declare("condition", value);
                return new ExpressionPlan(setup.build(), wasNull.not().and(result));
            });
        }
    }

    private static Set<Lambda> extractLambda(IrNode node)
    {
        ImmutableSet.Builder<Lambda> lambdas = ImmutableSet.builder();
        node.accept(new DefaultIrNodeVisitor()
        {
            @Override
            public void visitRowExpression(Expression expression)
            {
                lambdas.addAll(extractLambdaExpressions(expression));
            }
        }, null);
        return lambdas.build();
    }

    private static class VariableExtractor
            extends DefaultIrNodeVisitor
    {
        private final List<IrVariable> variables = new ArrayList<>();

        @Override
        public Void visitVariable(IrVariable node, Void context)
        {
            variables.add(node);
            return null;
        }

        public static List<IrVariable> extract(IrNode node)
        {
            VariableExtractor extractor = new VariableExtractor();
            extractor.process(node, null);
            return extractor.variables;
        }
    }
}
