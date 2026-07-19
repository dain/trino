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
import io.airlift.classfile.ClassCompiler;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.CompiledUnit;
import io.airlift.classfile.DefinedUnit;
import io.airlift.classfile.FieldDefinition;
import io.airlift.classfile.ForLoop;
import io.airlift.classfile.HiddenClassDefiner;
import io.airlift.classfile.IfStatement;
import io.airlift.classfile.MethodDefinition;
import io.airlift.classfile.Parameter;
import io.airlift.classfile.Variable;
import io.airlift.slice.Slice;
import io.trino.metadata.FunctionManager;
import io.trino.metadata.Metadata;
import io.trino.operator.project.InputChannels;
import io.trino.operator.project.PageFilter;
import io.trino.operator.project.SelectedPositions;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.connector.SourcePage;
import io.trino.spi.type.Type;
import io.trino.spi.type.TypeManager;
import io.trino.sql.ir.Expression;
import io.trino.sql.ir.Lambda;
import io.trino.sql.ir.Reference;
import io.trino.sql.planner.Symbol;
import io.trino.type.CharVarcharCoercion;

import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiFunction;

import static io.airlift.classfile.BytecodeExpressions.boundConstant;
import static io.airlift.classfile.BytecodeExpressions.constantBoolean;
import static io.airlift.classfile.BytecodeExpressions.constantFalse;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.invokeStatic;
import static io.airlift.classfile.BytecodeExpressions.newArray;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.Parameter.arg;
import static io.trino.sql.planner.DeterminismEvaluator.isDeterministic;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.util.Objects.requireNonNull;

final class ClassfilePageFunctionCompiler
{
    private static final HiddenClassDefiner HIDDEN_CLASS_DEFINER = HiddenClassDefiner.builder(MethodHandles.lookup()).build();

    private final FunctionManager functionManager;
    private final Metadata metadata;
    private final TypeManager typeManager;

    ClassfilePageFunctionCompiler(FunctionManager functionManager, Metadata metadata, TypeManager typeManager)
    {
        this.functionManager = requireNonNull(functionManager, "functionManager is null");
        this.metadata = requireNonNull(metadata, "metadata is null");
        this.typeManager = requireNonNull(typeManager, "typeManager is null");
    }

    MethodHandle compileProjection(Expression projection, Map<Symbol, Integer> compactLayout, CharVarcharCoercion charVarcharCoercion, Optional<String> classNameSuffix)
            throws NoSuchMethodException, IllegalAccessException
    {
        ClassDefinition definition = defineProjection(projection, compactLayout, charVarcharCoercion, classNameSuffix, null);
        DefinedUnit unit = compileAndDefine(definition);
        return unit.primaryLookup().orElseThrow().findConstructor(
                unit.primaryClass(PageProjectionWork.class),
                MethodType.methodType(void.class, BlockBuilder.class, ConnectorSession.class, SourcePage.class, SelectedPositions.class));
    }

    Class<? extends PageFilter> compileFilter(Expression filter, Map<Symbol, Integer> compactLayout, CharVarcharCoercion charVarcharCoercion, Optional<String> classNameSuffix)
    {
        return HIDDEN_CLASS_DEFINER.defineUnit(compileFilterUnit(filter, compactLayout, charVarcharCoercion, classNameSuffix)).primaryClass(PageFilter.class);
    }

    CompiledUnit compileFilterUnit(Expression filter, Map<Symbol, Integer> compactLayout, CharVarcharCoercion charVarcharCoercion, Optional<String> classNameSuffix)
    {
        return compile(defineFilter(filter, compactLayout, charVarcharCoercion, classNameSuffix, null));
    }

    private static DefinedUnit compileAndDefine(ClassDefinition definition)
    {
        return HIDDEN_CLASS_DEFINER.defineUnit(compile(definition));
    }

    private static CompiledUnit compile(ClassDefinition definition)
    {
        return ClassCompiler.forTarget(HIDDEN_CLASS_DEFINER.compilationTarget()).compileUnit(definition.build());
    }

    ClassDefinition defineProjection(
            Expression projection,
            Map<Symbol, Integer> compactLayout,
            CharVarcharCoercion charVarcharCoercion,
            Optional<String> classNameSuffix,
            ClassfileClassTemplateCache.Bindings templateBindings)
    {
        ClassDefinition definition = ClassDefinition.define(generatedType("GeneratedPageProjectionWork", classNameSuffix))
                .access(PUBLIC, FINAL)
                .addInterface(PageProjectionWork.class)
                .sourceFile("PageProjectionWork.java");

        FieldDefinition blockBuilderField = definition.field("blockBuilder", BlockBuilder.class).access(PRIVATE).build();
        FieldDefinition sessionField = definition.field("session", ConnectorSession.class).access(PRIVATE).build();
        FieldDefinition selectedPositionsField = definition.field("selectedPositions", SelectedPositions.class).access(PRIVATE).build();
        Map<Integer, FieldDefinition> blockFields = new LinkedHashMap<>();
        for (int channel : getInputChannels(projection, compactLayout)) {
            blockFields.put(channel, definition.field("block_" + channel, Block.class).access(PRIVATE, FINAL).build());
        }

        ClassfileCachedInstanceBinder cachedInstances = new ClassfileCachedInstanceBinder(definition);
        Map<Lambda, ClassfileLambdaGenerator.CompiledLambda> compiledLambdas = ClassfileLambdaGenerator.generateMethodsForLambda(
                definition,
                cachedInstances,
                projection,
                functionManager,
                metadata,
                typeManager,
                charVarcharCoercion,
                templateBindings);
        generateProjectionProcess(definition, blockBuilderField, sessionField, selectedPositionsField);
        generateProjectionEvaluate(definition, projection, compactLayout, blockFields, blockBuilderField, cachedInstances, compiledLambdas, charVarcharCoercion, templateBindings);

        Parameter blockBuilder = arg("blockBuilder", BlockBuilder.class);
        Parameter session = arg("session", ConnectorSession.class);
        Parameter page = arg("page", SourcePage.class);
        Parameter selectedPositions = arg("selectedPositions", SelectedPositions.class);
        MethodDefinition constructor = definition.constructor(blockBuilder, session, page, selectedPositions).access(PUBLIC);
        CodeBlock.Builder body = constructor.body();
        Variable thisVariable = constructor.thisVariable();
        body.invokeSuperConstructor()
                .append(thisVariable.setField(blockBuilderField, blockBuilder))
                .append(thisVariable.setField(sessionField, session))
                .append(thisVariable.setField(selectedPositionsField, selectedPositions));
        blockFields.forEach((channel, field) -> body.append(thisVariable.setField(field, page.invoke("getBlock", Block.class, constantInt(channel)))));
        cachedInstances.generateInitializations(thisVariable, body);
        body.ret();
        return definition;
    }

    private static void generateProjectionProcess(
            ClassDefinition definition,
            FieldDefinition blockBuilder,
            FieldDefinition session,
            FieldDefinition selectedPositions)
    {
        MethodDefinition method = definition.method("process", Block.class).access(PUBLIC);
        CodeBlock.Builder body = method.body();
        Variable thisVariable = method.thisVariable();
        Variable from = body.declare("from", thisVariable.getField(selectedPositions).invoke("getOffset", int.class));
        Variable to = body.declare("to", from.add(thisVariable.getField(selectedPositions).invoke("size", int.class)));
        Variable positions = body.declare(int[].class, "positions");
        Variable index = body.declare(int.class, "index");

        body.append(IfStatement.builder()
                        .condition(thisVariable.getField(selectedPositions).invoke("isList", boolean.class))
                        .then(CodeBlock.blockBuilder()
                                .append(positions.set(thisVariable.getField(selectedPositions).invoke("getPositions", int[].class)))
                                .append(ForLoop.builder()
                                        .description("positions loop")
                                        .initialize(index.set(from))
                                        .condition(index.lessThan(to))
                                        .update(index.increment())
                                        .body(thisVariable.invoke("evaluate", void.class, thisVariable.getField(session), positions.getElement(index)))
                                        .build())
                                .build())
                        .otherwise(ForLoop.builder()
                                .description("range based loop")
                                .initialize(index.set(from))
                                .condition(index.lessThan(to))
                                .update(index.increment())
                                .body(thisVariable.invoke("evaluate", void.class, thisVariable.getField(session), index))
                                .build())
                        .build())
                .ret(thisVariable.getField(blockBuilder).invoke("build", Block.class));
    }

    private void generateProjectionEvaluate(
            ClassDefinition definition,
            Expression projection,
            Map<Symbol, Integer> compactLayout,
            Map<Integer, FieldDefinition> blockFields,
            FieldDefinition blockBuilder,
            ClassfileCachedInstanceBinder cachedInstances,
            Map<Lambda, ClassfileLambdaGenerator.CompiledLambda> compiledLambdas,
            CharVarcharCoercion charVarcharCoercion,
            ClassfileClassTemplateCache.Bindings templateBindings)
    {
        Parameter session = arg("session", ConnectorSession.class);
        Parameter position = arg("position", int.class);
        MethodDefinition method = definition.method("evaluate", void.class, session, position).access(PRIVATE).comment("Projection: " + projection);
        CodeBlock.Builder body = method.body();
        Variable wasNull = body.declare("wasNull", constantFalse());
        BiFunction<Reference, Variable, BytecodeExpression> referenceCompiler = (reference, referenceWasNull) -> {
            int channel = compactLayout.get(Symbol.from(reference));
            return new ClassfileInputReferenceExpression(reference.type(), method.thisVariable().getField(blockFields.get(channel)), position, referenceWasNull);
        };
        ClassfileExpressionCompiler compiler = new ClassfileExpressionCompiler(
                definition,
                cachedInstances,
                referenceCompiler,
                functionManager,
                metadata,
                typeManager,
                charVarcharCoercion,
                templateBindings,
                compiledLambdas,
                method.thisVariable(),
                session,
                wasNull,
                java.util.List.of(session, position));
        Variable value = body.declare("value", compiler.compile(projection));
        body.append(writeValue(projection.type(), method.thisVariable().getField(blockBuilder), value, wasNull)).ret();
    }

    ClassDefinition defineFilter(
            Expression filter,
            Map<Symbol, Integer> compactLayout,
            CharVarcharCoercion charVarcharCoercion,
            Optional<String> classNameSuffix,
            ClassfileClassTemplateCache.Bindings templateBindings)
    {
        ClassDefinition definition = ClassDefinition.define(generatedType("GeneratedPageFilter", classNameSuffix))
                .access(PUBLIC, FINAL)
                .addInterface(PageFilter.class)
                .sourceFile("PageFilter.java");
        ClassfileCachedInstanceBinder cachedInstances = new ClassfileCachedInstanceBinder(definition);
        Map<Lambda, ClassfileLambdaGenerator.CompiledLambda> compiledLambdas = ClassfileLambdaGenerator.generateMethodsForLambda(
                definition,
                cachedInstances,
                filter,
                functionManager,
                metadata,
                typeManager,
                charVarcharCoercion,
                templateBindings);
        FieldDefinition inputChannelsField = definition.field("inputChannels", InputChannels.class).access(PRIVATE, FINAL).build();
        FieldDefinition selectedPositionsField = definition.field("selectedPositions", boolean[].class).access(PRIVATE).build();

        generateFilterExpression(definition, filter, compactLayout, cachedInstances, compiledLambdas, charVarcharCoercion, templateBindings);
        generatePageFilter(definition, selectedPositionsField);
        definition.method("isDeterministic", boolean.class).access(PUBLIC).body().ret(constantBoolean(isDeterministic(filter)));
        MethodDefinition getInputChannels = definition.method("getInputChannels", InputChannels.class).access(PUBLIC);
        getInputChannels.body().ret(getInputChannels.thisVariable().getField(inputChannelsField));
        Parameter inputChannels = arg("inputChannels", InputChannels.class);
        MethodDefinition constructor = definition.constructor(inputChannels).access(PUBLIC);
        constructor.body()
                .invokeSuperConstructor()
                .append(constructor.thisVariable().setField(inputChannelsField, inputChannels))
                .append(constructor.thisVariable().setField(selectedPositionsField, newArray(boolean[].class, constantInt(0))));
        cachedInstances.generateInitializations(constructor.thisVariable(), constructor.body());
        constructor.body().ret();
        return definition;
    }

    private static void generatePageFilter(ClassDefinition definition, FieldDefinition selectedPositionsField)
    {
        Parameter session = arg("session", ConnectorSession.class);
        Parameter page = arg("page", SourcePage.class);
        MethodDefinition method = definition.method("filter", SelectedPositions.class, session, page).access(PUBLIC);
        CodeBlock.Builder body = method.body();
        Variable thisVariable = method.thisVariable();
        Variable positionCount = body.declare("positionCount", page.invoke("getPositionCount", int.class));
        body.append(IfStatement.builder()
                .description("grow selectedPositions if necessary")
                .condition(thisVariable.getField(selectedPositionsField).length().lessThan(positionCount))
                .then(thisVariable.setField(selectedPositionsField, newArray(boolean[].class, positionCount)))
                .build());
        Variable selectedPositions = body.declare("selectedPositions", thisVariable.getField(selectedPositionsField));
        Variable position = body.declare(int.class, "position");
        body.append(ForLoop.builder()
                        .initialize(position.set(constantInt(0)))
                        .condition(position.lessThan(positionCount))
                        .update(position.increment())
                        .body(selectedPositions.setElement(position, thisVariable.invoke("filter", boolean.class, session, page, position)))
                        .build())
                .ret(invokeStatic(PageFilter.class, "positionsArrayToSelectedPositions", SelectedPositions.class, selectedPositions, positionCount));
    }

    private void generateFilterExpression(
            ClassDefinition definition,
            Expression filter,
            Map<Symbol, Integer> compactLayout,
            ClassfileCachedInstanceBinder cachedInstances,
            Map<Lambda, ClassfileLambdaGenerator.CompiledLambda> compiledLambdas,
            CharVarcharCoercion charVarcharCoercion,
            ClassfileClassTemplateCache.Bindings templateBindings)
    {
        Parameter session = arg("session", ConnectorSession.class);
        Parameter page = arg("page", SourcePage.class);
        Parameter position = arg("position", int.class);
        MethodDefinition method = definition.method("filter", boolean.class, session, page, position).access(PUBLIC).comment("Filter: " + filter);
        CodeBlock.Builder body = method.body();
        Variable wasNull = body.declare("wasNull", constantFalse());
        BiFunction<Reference, Variable, BytecodeExpression> referenceCompiler = (reference, referenceWasNull) -> {
            int channel = compactLayout.get(Symbol.from(reference));
            return new ClassfileInputReferenceExpression(
                    reference.type(),
                    page.invoke("getBlock", Block.class, constantInt(channel)),
                    position,
                    referenceWasNull);
        };
        ClassfileExpressionCompiler compiler = new ClassfileExpressionCompiler(
                definition,
                cachedInstances,
                referenceCompiler,
                functionManager,
                metadata,
                typeManager,
                charVarcharCoercion,
                templateBindings,
                compiledLambdas,
                method.thisVariable(),
                session,
                wasNull,
                java.util.List.of(page, position));
        Variable result = body.declare("result", compiler.compile(filter));
        body.ret(wasNull.not().and(result));
    }

    private static CodeBlock writeValue(Type type, BytecodeExpression output, BytecodeExpression value, Variable wasNull)
    {
        BytecodeExpression write;
        Class<?> javaType = type.getJavaType();
        BytecodeExpression sqlType = boundConstant(type, Type.class);
        if (javaType == boolean.class) {
            write = sqlType.invoke("writeBoolean", void.class, output, value.cast(boolean.class));
        }
        else if (javaType == long.class) {
            write = sqlType.invoke("writeLong", void.class, output, value.cast(long.class));
        }
        else if (javaType == double.class) {
            write = sqlType.invoke("writeDouble", void.class, output, value.cast(double.class));
        }
        else if (javaType == Slice.class) {
            write = sqlType.invoke("writeSlice", void.class, output, value.cast(Slice.class));
        }
        else {
            write = sqlType.invoke("writeObject", void.class, output, value.cast(Object.class));
        }
        return block(IfStatement.builder()
                .condition(wasNull)
                .then(output.invoke("appendNull", BlockBuilder.class).pop())
                .otherwise(write)
                .build());
    }

    private static ClassDesc generatedType(String baseName, Optional<String> suffix)
    {
        String name = baseName + suffix.map(value -> "_" + ClassfileExpressionUtils.sanitizeName(value)).orElse("");
        return ClassDesc.of(ClassfilePageFunctionCompiler.class.getPackageName() + "." + name);
    }

    private static Set<Integer> getInputChannels(Expression expression, Map<Symbol, Integer> compactLayout)
    {
        Set<Integer> channels = new TreeSet<>();
        collectChannels(expression, compactLayout, channels);
        return channels;
    }

    private static void collectChannels(Expression expression, Map<Symbol, Integer> compactLayout, Set<Integer> channels)
    {
        if (expression instanceof Reference reference) {
            Integer channel = compactLayout.get(Symbol.from(reference));
            if (channel != null) {
                channels.add(channel);
            }
            return;
        }
        expression.children().forEach(child -> collectChannels(child, compactLayout, channels));
    }
}
