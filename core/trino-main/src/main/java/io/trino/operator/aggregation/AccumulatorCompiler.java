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
package io.trino.operator.aggregation;

import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.ClassCompiler;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.FieldDefinition;
import io.airlift.classfile.ForLoop;
import io.airlift.classfile.HiddenClassDefiner;
import io.airlift.classfile.IfStatement;
import io.airlift.classfile.MethodDefinition;
import io.airlift.classfile.Parameter;
import io.airlift.classfile.Statement;
import io.airlift.classfile.Variable;
import io.trino.operator.UpdateMemory;
import io.trino.operator.window.InternalWindowIndex;
import io.trino.spi.Page;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.block.RowBlock;
import io.trino.spi.block.RowBlockBuilder;
import io.trino.spi.block.RowValueBuilder;
import io.trino.spi.block.ValueBlock;
import io.trino.spi.function.AccumulatorState;
import io.trino.spi.function.AccumulatorStateFactory;
import io.trino.spi.function.AccumulatorStateSerializer;
import io.trino.spi.function.AggregationImplementation;
import io.trino.spi.function.AggregationImplementation.AccumulatorStateDescriptor;
import io.trino.spi.function.BoundSignature;
import io.trino.spi.function.FunctionNullability;
import io.trino.spi.function.GroupedAccumulatorState;
import io.trino.spi.function.WindowAccumulator;
import io.trino.spi.function.WindowIndex;

import java.lang.constant.ClassDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.DynamicCallSiteDesc;
import java.lang.constant.MethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.Iterables.getOnlyElement;
import static io.airlift.classfile.BytecodeExpressions.boundConstant;
import static io.airlift.classfile.BytecodeExpressions.boundMethodHandle;
import static io.airlift.classfile.BytecodeExpressions.constantFalse;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantLong;
import static io.airlift.classfile.BytecodeExpressions.constantString;
import static io.airlift.classfile.BytecodeExpressions.invokeDynamic;
import static io.airlift.classfile.BytecodeExpressions.invokeStatic;
import static io.airlift.classfile.BytecodeExpressions.newInstance;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.CodeBlock.blockBuilder;
import static io.airlift.classfile.DescriptorUtils.classDesc;
import static io.airlift.classfile.Parameter.arg;
import static io.trino.operator.aggregation.AggregationLoopBuilder.buildLoop;
import static io.trino.operator.aggregation.AggregationMaskCompiler.generateAggregationMaskBuilder;
import static java.lang.constant.ConstantDescs.CD_CallSite;
import static java.lang.constant.ConstantDescs.CD_MethodHandle;
import static java.lang.constant.ConstantDescs.CD_MethodHandles_Lookup;
import static java.lang.constant.ConstantDescs.CD_MethodType;
import static java.lang.constant.ConstantDescs.CD_Object;
import static java.lang.constant.ConstantDescs.CD_String;
import static java.lang.constant.ConstantDescs.CD_void;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.util.Objects.requireNonNull;

public final class AccumulatorCompiler
{
    // Benchmarks show that specialized dispatch wins for changing VALUE, DICTIONARY, and RLE
    // encodings through four arguments. Beyond this point, the 3^N generated family is too costly.
    private static final int MAX_SPECIALIZED_LOOP_ARGUMENTS = 4;
    private static final HiddenClassDefiner HIDDEN_CLASS_DEFINER = HiddenClassDefiner.builder(MethodHandles.lookup()).build();

    private AccumulatorCompiler() {}

    public static AccumulatorFactory generateAccumulatorFactory(
            BoundSignature boundSignature,
            AggregationImplementation implementation,
            FunctionNullability functionNullability)
    {
        return generateAccumulatorFactory(boundSignature, implementation, functionNullability, true);
    }

    static AccumulatorFactory generateAccumulatorFactory(
            BoundSignature boundSignature,
            AggregationImplementation implementation,
            FunctionNullability functionNullability,
            boolean specializedLoops)
    {
        implementation = normalizeAggregationMethods(implementation);

        List<Boolean> argumentNullable = functionNullability.getArgumentNullable()
                .subList(0, functionNullability.getArgumentNullable().size() - implementation.getLambdaInterfaces().size());

        Constructor<? extends GroupedAccumulator> groupedAccumulatorConstructor = generateAccumulatorClass(
                GroupedAccumulator.class,
                implementation,
                argumentNullable,
                specializedLoops);
        Constructor<? extends Accumulator> accumulatorConstructor = generateAccumulatorClass(
                Accumulator.class,
                implementation,
                argumentNullable,
                specializedLoops);

        List<Integer> nonNullArguments = new ArrayList<>();
        for (int argumentIndex = 0; argumentIndex < argumentNullable.size(); argumentIndex++) {
            if (!argumentNullable.get(argumentIndex)) {
                nonNullArguments.add(argumentIndex);
            }
        }
        Constructor<? extends AggregationMaskBuilder> maskBuilderConstructor = generateAggregationMaskBuilder(
                nonNullArguments.stream().mapToInt(Integer::intValue).toArray());

        return new CompiledAccumulatorFactory(
                accumulatorConstructor,
                groupedAccumulatorConstructor,
                implementation.getLambdaInterfaces(),
                maskBuilderConstructor);
    }

    private static <T> Constructor<? extends T> generateAccumulatorClass(
            Class<T> accumulatorInterface,
            AggregationImplementation implementation,
            List<Boolean> argumentNullable,
            boolean specializedLoops)
    {
        boolean grouped = accumulatorInterface == GroupedAccumulator.class;
        ClassDefinition definition = generatedClass(accumulatorInterface.getSimpleName())
                .addInterface(accumulatorInterface);

        List<StateFieldAndDescriptor> states = generateStateFields(definition, implementation, grouped);
        List<FieldDefinition> stateFields = states.stream()
                .map(StateFieldAndDescriptor::stateField)
                .collect(toImmutableList());
        List<FieldDefinition> lambdaProviderFields = generateLambdaProviderFields(definition, implementation.getLambdaInterfaces().size());

        generateConstructor(definition, states, lambdaProviderFields, grouped, true);
        generateCopy(definition, states, lambdaProviderFields, Accumulator.class);
        generateAddInput(
                definition,
                specializedLoops,
                stateFields,
                argumentNullable,
                lambdaProviderFields,
                implementation.getInputFunction(),
                grouped);
        generateGetEstimatedSize(definition, stateFields);

        if (grouped) {
            generateSetGroupCount(definition, stateFields);
        }
        generateAddIntermediateAsCombine(
                definition,
                states,
                lambdaProviderFields,
                implementation.getCombineFunction(),
                grouped);
        if (grouped) {
            generateGroupedEvaluateIntermediate(definition, states);
            generateGroupedEvaluateFinal(definition, stateFields, implementation.getOutputFunction());
            generatePrepareFinal(definition);
        }
        else {
            generateEvaluateIntermediate(definition, states);
            generateEvaluateFinal(definition, "evaluateFinal", true, stateFields, implementation.getOutputFunction());
        }

        Class<? extends T> accumulatorClass = HIDDEN_CLASS_DEFINER.defineUnit(
                        ClassCompiler.forTarget(HIDDEN_CLASS_DEFINER.compilationTarget()).compileUnit(definition.build()))
                .primaryClass(accumulatorInterface);
        try {
            return accumulatorClass.getConstructor(List.class);
        }
        catch (NoSuchMethodException e) {
            throw new RuntimeException(e);
        }
    }

    public static Function<List<Supplier<Object>>, WindowAccumulator> generateWindowAccumulatorClass(
            BoundSignature boundSignature,
            AggregationImplementation implementation,
            FunctionNullability functionNullability)
    {
        Optional<Class<? extends WindowAccumulator>> windowAccumulator = implementation.getWindowAccumulator();
        if (windowAccumulator.isPresent()) {
            return createWindowAccumulatorFactory(windowAccumulator.orElseThrow());
        }

        implementation = normalizeAggregationMethods(implementation);
        List<Boolean> argumentNullable = functionNullability.getArgumentNullable()
                .subList(0, functionNullability.getArgumentNullable().size() - implementation.getLambdaInterfaces().size());

        ClassDefinition definition = generatedClass(WindowAccumulator.class.getSimpleName())
                .addInterface(WindowAccumulator.class);
        List<StateFieldAndDescriptor> states = generateStateFields(definition, implementation, false);
        List<FieldDefinition> stateFields = states.stream()
                .map(StateFieldAndDescriptor::stateField)
                .collect(toImmutableList());
        List<FieldDefinition> lambdaProviderFields = generateLambdaProviderFields(definition, implementation.getLambdaInterfaces().size());

        generateConstructor(definition, states, lambdaProviderFields, false, false);
        generateCopy(definition, states, lambdaProviderFields, WindowAccumulator.class);
        generateAddInputWindowIndex(
                definition,
                stateFields,
                argumentNullable,
                lambdaProviderFields,
                implementation.getInputFunction());
        generateEvaluateFinal(definition, "output", false, stateFields, implementation.getOutputFunction());
        generateGetEstimatedSize(definition, stateFields);

        Class<? extends WindowAccumulator> accumulatorClass = HIDDEN_CLASS_DEFINER.defineUnit(
                        ClassCompiler.forTarget(HIDDEN_CLASS_DEFINER.compilationTarget()).compileUnit(definition.build()))
                .primaryClass(WindowAccumulator.class);
        return createWindowAccumulatorFactory(accumulatorClass);
    }

    private static ClassDefinition generatedClass(String name)
    {
        return ClassDefinition.define(ClassDesc.of(AccumulatorCompiler.class.getPackageName() + ".Generated" + name))
                .access(PUBLIC, FINAL);
    }

    private static List<StateFieldAndDescriptor> generateStateFields(
            ClassDefinition definition,
            AggregationImplementation implementation,
            boolean grouped)
    {
        List<StateFieldAndDescriptor> fields = new ArrayList<>();
        List<AccumulatorStateDescriptor<?>> descriptors = implementation.getAccumulatorStateDescriptors();
        for (int index = 0; index < descriptors.size(); index++) {
            fields.add(new StateFieldAndDescriptor(
                    descriptors.get(index),
                    definition.field("stateSerializer_" + index, AccumulatorStateSerializer.class).access(PRIVATE, FINAL).build(),
                    definition.field("stateFactory_" + index, AccumulatorStateFactory.class).access(PRIVATE, FINAL).build(),
                    definition.field("state_" + index, grouped ? GroupedAccumulatorState.class : AccumulatorState.class).access(PRIVATE, FINAL).build()));
        }
        return fields;
    }

    private static List<FieldDefinition> generateLambdaProviderFields(ClassDefinition definition, int lambdaCount)
    {
        List<FieldDefinition> fields = new ArrayList<>(lambdaCount);
        for (int index = 0; index < lambdaCount; index++) {
            fields.add(definition.field("lambdaProvider_" + index, Supplier.class).access(PRIVATE, FINAL).build());
        }
        return fields;
    }

    private static Function<List<Supplier<Object>>, WindowAccumulator> createWindowAccumulatorFactory(Class<? extends WindowAccumulator> windowAccumulator)
    {
        try {
            Constructor<? extends WindowAccumulator> constructor = windowAccumulator.getConstructor(List.class);
            return lambdaProviders -> {
                try {
                    return constructor.newInstance(lambdaProviders);
                }
                catch (ReflectiveOperationException e) {
                    throw new RuntimeException(e);
                }
            };
        }
        catch (ReflectiveOperationException _) {
        }

        try {
            Constructor<? extends WindowAccumulator> constructor = windowAccumulator.getConstructor();
            return _ -> {
                try {
                    return constructor.newInstance();
                }
                catch (ReflectiveOperationException e) {
                    throw new RuntimeException(e);
                }
            };
        }
        catch (ReflectiveOperationException _) {
        }
        throw new RuntimeException("Window accumulator class %s does not have a constructor with a single List argument or a no-argument constructor"
                .formatted(windowAccumulator.getName()));
    }

    private static void generateConstructor(
            ClassDefinition definition,
            List<StateFieldAndDescriptor> states,
            List<FieldDefinition> lambdaProviderFields,
            boolean grouped,
            boolean requireLambdaProviders)
    {
        Parameter lambdaProviders = arg("lambdaProviders", List.class);
        MethodDefinition constructor = definition.constructor(lambdaProviders).access(PUBLIC);
        CodeBlock.Builder body = constructor.body();
        Variable thisVariable = constructor.thisVariable();

        body.invokeSuperConstructor();
        if (requireLambdaProviders) {
            body.append(generateRequireNonNull(lambdaProviders, "lambdaProviders is null"));
        }
        for (StateFieldAndDescriptor state : states) {
            body.append(thisVariable.setField(
                            state.stateSerializerField(),
                            boundConstant(state.descriptor().getSerializer(), AccumulatorStateSerializer.class)))
                    .append(generateRequireNonNull(thisVariable, state.stateSerializerField()))
                    .append(thisVariable.setField(
                            state.stateFactoryField(),
                            boundConstant(state.descriptor().getFactory(), AccumulatorStateFactory.class)))
                    .append(generateRequireNonNull(thisVariable, state.stateFactoryField()));

            BytecodeExpression stateFactory = thisVariable.getField(state.stateFactoryField());
            BytecodeExpression stateInstance = stateFactory.invoke(
                    grouped ? "createGroupedState" : "createSingleState",
                    AccumulatorState.class);
            body.append(thisVariable.setField(state.stateField(), stateInstance.cast(state.stateField().type())))
                    .append(generateRequireNonNull(thisVariable, state.stateField()));
        }

        for (int index = 0; index < lambdaProviderFields.size(); index++) {
            FieldDefinition field = lambdaProviderFields.get(index);
            body.append(thisVariable.setField(field, lambdaProviders.invoke("get", Object.class, constantInt(index)).cast(Supplier.class)))
                    .append(generateRequireNonNull(thisVariable, field));
        }
        body.ret();
    }

    private static void generateCopy(
            ClassDefinition definition,
            List<StateFieldAndDescriptor> states,
            List<FieldDefinition> lambdaProviderFields,
            Class<?> returnType)
    {
        // A hidden class cannot name itself in a method descriptor, so pass the source as Object.
        Parameter sourceObject = arg("sourceObject", Object.class);
        MethodDefinition constructor = definition.constructor(sourceObject).access(PRIVATE);
        CodeBlock.Builder body = constructor.body();
        Variable thisVariable = constructor.thisVariable();
        body.invokeSuperConstructor();
        body.append(generateRequireNonNull(sourceObject, "sourceObject is null"));
        Variable source = body.declare("source", sourceObject.cast(definition.type()));

        for (StateFieldAndDescriptor state : states) {
            body.append(thisVariable.setField(state.stateSerializerField(), source.getField(state.stateSerializerField())))
                    .append(generateRequireNonNull(thisVariable, state.stateSerializerField()))
                    .append(thisVariable.setField(state.stateFactoryField(), source.getField(state.stateFactoryField())))
                    .append(generateRequireNonNull(thisVariable, state.stateFactoryField()))
                    .append(thisVariable.setField(
                            state.stateField(),
                            source.getField(state.stateField())
                                    .invoke("copy", AccumulatorState.class)
                                    .cast(state.stateField().type())))
                    .append(generateRequireNonNull(thisVariable, state.stateField()));
        }
        for (FieldDefinition field : lambdaProviderFields) {
            body.append(thisVariable.setField(field, source.getField(field)))
                    .append(generateRequireNonNull(thisVariable, field));
        }
        body.ret();

        MethodDefinition copy = definition.method("copy", returnType).access(PUBLIC);
        copy.body().ret(newInstance(
                definition.type(),
                MethodTypeDesc.of(CD_void, CD_Object),
                copy.thisVariable().cast(Object.class))
                .cast(returnType));
    }

    private static void generateGetEstimatedSize(ClassDefinition definition, List<FieldDefinition> stateFields)
    {
        MethodDefinition method = definition.method("getEstimatedSize", long.class).access(PUBLIC);
        CodeBlock.Builder body = method.body();
        Variable estimatedSize = body.declare("estimatedSize", constantLong(0));
        for (FieldDefinition stateField : stateFields) {
            body.append(estimatedSize.set(
                    estimatedSize.add(method.thisVariable().getField(stateField).invoke("getEstimatedSize", long.class))));
        }
        body.ret(estimatedSize);
    }

    private static void generateSetGroupCount(ClassDefinition definition, List<FieldDefinition> stateFields)
    {
        Parameter groupCount = arg("groupCount", int.class);
        MethodDefinition method = definition.method("setGroupCount", void.class, groupCount).access(PUBLIC);
        for (FieldDefinition stateField : stateFields) {
            method.body().append(method.thisVariable().getField(stateField).invoke("ensureCapacity", void.class, groupCount));
        }
        method.body().ret();
    }

    private static void generateAddInput(
            ClassDefinition definition,
            boolean specializedLoops,
            List<FieldDefinition> stateFields,
            List<Boolean> argumentNullable,
            List<FieldDefinition> lambdaProviderFields,
            MethodHandle inputFunction,
            boolean grouped)
    {
        List<Parameter> parameters = new ArrayList<>();
        Parameter groupIds = null;
        if (grouped) {
            groupIds = arg("groupIds", int[].class);
            parameters.add(groupIds);
        }
        Parameter arguments = arg("arguments", Page.class);
        Parameter mask = arg("mask", AggregationMask.class);
        parameters.add(arguments);
        parameters.add(mask);

        MethodDefinition method = definition.method("addInput", void.class, parameters.toArray(Parameter[]::new)).access(PUBLIC);
        CodeBlock.Builder body = method.body();
        List<Variable> blocks = new ArrayList<>();
        for (int index = 0; index < argumentNullable.size(); index++) {
            blocks.add(body.declare("block" + index, arguments.invoke("getBlock", Block.class, constantInt(index))));
        }

        body.append(generateInputForLoop(
                        specializedLoops,
                        method.thisVariable(),
                        stateFields,
                        inputFunction,
                        blocks,
                        lambdaProviderFields,
                        mask,
                        Optional.ofNullable(groupIds)))
                .ret();
    }

    private static CodeBlock generateInputForLoop(
            boolean specializedLoops,
            Variable thisVariable,
            List<FieldDefinition> stateFields,
            MethodHandle inputFunction,
            List<Variable> parameterVariables,
            List<FieldDefinition> lambdaProviderFields,
            Parameter mask,
            Optional<Parameter> groupIds)
    {
        if (specializedLoops && parameterVariables.size() <= MAX_SPECIALIZED_LOOP_ARGUMENTS) {
            MethodHandle mainLoop = buildLoop(inputFunction, stateFields.size(), parameterVariables.size(), groupIds.isPresent());
            List<BytecodeExpression> parameters = new ArrayList<>();
            parameters.add(mask);
            groupIds.ifPresent(parameters::add);
            for (FieldDefinition stateField : stateFields) {
                parameters.add(thisVariable.getField(stateField));
            }
            parameters.addAll(parameterVariables);
            for (FieldDefinition lambdaProviderField : lambdaProviderFields) {
                parameters.add(thisVariable.getField(lambdaProviderField).invoke("get", Object.class));
            }
            return block(boundMethodHandle(mainLoop).invoke(parameters.toArray(BytecodeExpression[]::new)));
        }

        CodeBlock.Builder body = blockBuilder();
        List<Variable> lambdaProviders = new ArrayList<>();
        for (int index = 0; index < lambdaProviderFields.size(); index++) {
            lambdaProviders.add(body.declare(
                    "lambdaProvider" + index,
                    thisVariable.getField(lambdaProviderFields.get(index)).invoke("get", Object.class)));
        }
        Variable position = body.declare(int.class, "position");
        Variable rows = body.declare(int.class, "rows");
        Variable selectedPositions = body.declare(int[].class, "selectedPositions");
        Variable selectedPosition = body.declare(int.class, "selectedPosition");

        Statement selectAllLoop = ForLoop.builder()
                .initialize(blockBuilder()
                        .append(rows.set(mask.invoke("getPositionCount", int.class)))
                        .append(position.set(constantInt(0)))
                        .build())
                .condition(position.lessThan(rows))
                .update(position.increment())
                .body(generateInvokeInputFunction(
                        thisVariable,
                        stateFields,
                        position,
                        parameterVariables,
                        lambdaProviders,
                        inputFunction,
                        groupIds))
                .build();

        Statement selectedLoop = ForLoop.builder()
                .initialize(blockBuilder()
                        .append(rows.set(mask.invoke("getSelectedPositionCount", int.class)))
                        .append(selectedPositions.set(mask.invoke("getSelectedPositions", int[].class)))
                        .append(position.set(constantInt(0)))
                        .build())
                .condition(position.lessThan(rows))
                .update(position.increment())
                .body(blockBuilder()
                        .append(selectedPosition.set(selectedPositions.getElement(position)))
                        .append(generateInvokeInputFunction(
                                thisVariable,
                                stateFields,
                                selectedPosition,
                                parameterVariables,
                                lambdaProviders,
                                inputFunction,
                                groupIds))
                        .build())
                .build();

        body.append(IfStatement.builder()
                .condition(mask.invoke("isSelectAll", boolean.class))
                .then(selectAllLoop)
                .otherwise(selectedLoop)
                .build());
        return body.build();
    }

    private static CodeBlock generateInvokeInputFunction(
            Variable thisVariable,
            List<FieldDefinition> stateFields,
            Variable position,
            List<Variable> parameterVariables,
            List<Variable> lambdaProviders,
            MethodHandle inputFunction,
            Optional<Parameter> groupIds)
    {
        CodeBlock.Builder body = blockBuilder().comment("Call input function with unpacked Block arguments");
        if (groupIds.isPresent()) {
            for (FieldDefinition stateField : stateFields) {
                body.append(thisVariable.getField(stateField).invoke(
                        "setGroupId",
                        void.class,
                        groupIds.orElseThrow().getElement(position)));
            }
        }

        List<BytecodeExpression> parameters = new ArrayList<>();
        for (FieldDefinition stateField : stateFields) {
            parameters.add(thisVariable.getField(stateField));
        }
        for (Variable variable : parameterVariables) {
            parameters.add(variable.invoke("getUnderlyingValueBlock", ValueBlock.class));
            parameters.add(variable.invoke("getUnderlyingValuePosition", int.class, position));
        }
        parameters.addAll(lambdaProviders);
        body.append(boundMethodHandle(inputFunction).invoke(parameters.toArray(BytecodeExpression[]::new)));
        return body.build();
    }

    private static void generateAddInputWindowIndex(
            ClassDefinition definition,
            List<FieldDefinition> stateFields,
            List<Boolean> argumentNullable,
            List<FieldDefinition> lambdaProviderFields,
            MethodHandle inputFunction)
    {
        Parameter index = arg("index", WindowIndex.class);
        Parameter startPosition = arg("startPosition", int.class);
        Parameter endPosition = arg("endPosition", int.class);
        MethodDefinition method = definition.method("addInput", void.class, index, startPosition, endPosition).access(PUBLIC);
        CodeBlock.Builder body = method.body();
        Variable position = body.declare(int.class, "position");

        CodeBlock.Builder invokeInput = blockBuilder();
        Variable inputBlockPosition = invokeInput.declare(
                "inputBlockPosition",
                index.cast(InternalWindowIndex.class).invoke("getRawBlockPosition", int.class, position));
        List<Variable> inputBlocks = new ArrayList<>();
        for (int channel = 0; channel < argumentNullable.size(); channel++) {
            inputBlocks.add(invokeInput.declare(
                    "inputBlock" + channel,
                    index.cast(InternalWindowIndex.class).invoke("getRawBlock", Block.class, constantInt(channel), position)));
        }

        List<BytecodeExpression> parameters = new ArrayList<>();
        for (FieldDefinition stateField : stateFields) {
            parameters.add(method.thisVariable().getField(stateField));
        }
        for (Variable inputBlock : inputBlocks) {
            parameters.add(inputBlock.invoke("getUnderlyingValueBlock", ValueBlock.class));
            parameters.add(inputBlock.invoke("getUnderlyingValuePosition", int.class, inputBlockPosition));
        }
        for (FieldDefinition lambdaProviderField : lambdaProviderFields) {
            parameters.add(method.thisVariable().getField(lambdaProviderField).invoke("get", Object.class));
        }
        invokeInput.append(boundMethodHandle(inputFunction).invoke(parameters.toArray(BytecodeExpression[]::new)));

        body.append(ForLoop.builder()
                        .initialize(position.set(startPosition))
                        .condition(position.lessThanOrEqual(endPosition))
                        .update(position.increment())
                        .body(IfStatement.builder()
                                .condition(anyParametersAreNull(argumentNullable, index, position))
                                .otherwise(invokeInput.build())
                                .build())
                        .build())
                .ret();
    }

    private static BytecodeExpression anyParametersAreNull(
            List<Boolean> argumentNullable,
            Parameter index,
            Variable position)
    {
        BytecodeExpression isNull = constantFalse();
        for (int inputChannel = 0; inputChannel < argumentNullable.size(); inputChannel++) {
            if (!argumentNullable.get(inputChannel)) {
                isNull = isNull.or(index.invoke("isNull", boolean.class, constantInt(inputChannel), position));
            }
        }
        return isNull;
    }

    private static void generateAddIntermediateAsCombine(
            ClassDefinition definition,
            List<StateFieldAndDescriptor> states,
            List<FieldDefinition> lambdaProviderFields,
            Optional<MethodHandle> combineFunction,
            boolean grouped)
    {
        List<Parameter> parameters = new ArrayList<>();
        Parameter groupIds = null;
        if (grouped) {
            groupIds = arg("groupIds", int[].class);
            parameters.add(groupIds);
        }
        Parameter block = arg("block", Block.class);
        parameters.add(block);
        MethodDefinition method = definition.method("addIntermediate", void.class, parameters.toArray(Parameter[]::new)).access(PUBLIC);
        if (combineFunction.isEmpty()) {
            method.body().throwObject(newInstance(
                    UnsupportedOperationException.class,
                    constantString("Aggregation is not decomposable")));
            return;
        }

        CodeBlock.Builder body = method.body();
        List<Variable> scratchStates = new ArrayList<>();
        for (int index = 0; index < states.size(); index++) {
            scratchStates.add(body.declare(AccumulatorState.class, "scratchState_" + index));
        }

        List<BytecodeExpression> blocks = new ArrayList<>();
        if (states.size() == 1) {
            blocks.add(block);
        }
        else {
            Variable fields = body.declare("fields", invokeStatic(RowBlock.class, "getRowFieldsFromBlock", List.class, block));
            for (int index = 0; index < states.size(); index++) {
                blocks.add(body.declare(
                        "columnBlock_" + index,
                        fields.invoke("get", Object.class, constantInt(index)).cast(Block.class)));
            }
        }

        for (int index = 0; index < states.size(); index++) {
            body.append(scratchStates.get(index).set(
                    method.thisVariable().getField(states.get(index).stateFactoryField())
                            .invoke("createSingleState", AccumulatorState.class)));
        }

        Variable position = body.declare(int.class, "position");
        CodeBlock.Builder loopBody = blockBuilder();
        List<BytecodeExpression> combineArguments = new ArrayList<>();
        for (StateFieldAndDescriptor state : states) {
            BytecodeExpression stateInstance = method.thisVariable().getField(state.stateField());
            if (groupIds != null) {
                loopBody.append(stateInstance.invoke("setGroupId", void.class, groupIds.getElement(position)));
            }
            combineArguments.add(stateInstance);
        }
        for (int index = 0; index < states.size(); index++) {
            StateFieldAndDescriptor state = states.get(index);
            loopBody.append(method.thisVariable().getField(state.stateSerializerField()).invoke(
                    "deserialize",
                    void.class,
                    blocks.get(index),
                    position,
                    scratchStates.get(index)));
            combineArguments.add(scratchStates.get(index));
        }
        for (FieldDefinition lambdaProviderField : lambdaProviderFields) {
            combineArguments.add(method.thisVariable().getField(lambdaProviderField).invoke("get", Object.class));
        }
        loopBody.append(boundMethodHandle(combineFunction.orElseThrow()).invoke(combineArguments.toArray(BytecodeExpression[]::new)));

        Variable rows = body.declare("rows", block.invoke("getPositionCount", int.class));
        body.append(ForLoop.builder()
                        .initialize(position.set(constantInt(0)))
                        .condition(position.lessThan(rows))
                        .update(position.increment())
                        .body(IfStatement.builder()
                                .condition(block.invoke("isNull", boolean.class, position))
                                .otherwise(loopBody.build())
                                .build())
                        .build())
                .ret();
    }

    private static void generateGroupedEvaluateIntermediate(
            ClassDefinition definition,
            List<StateFieldAndDescriptor> states)
    {
        Parameter groupId = arg("groupId", int.class);
        Parameter out = arg("out", BlockBuilder.class);
        MethodDefinition method = definition.method("evaluateIntermediate", void.class, groupId, out).access(PUBLIC);
        CodeBlock.Builder body = method.body();

        for (StateFieldAndDescriptor state : states) {
            body.append(method.thisVariable().getField(state.stateField()).invoke("setGroupId", void.class, groupId));
        }
        generateEvaluateIntermediate(definition, states, method, out);
    }

    private static void generateEvaluateIntermediate(
            ClassDefinition definition,
            List<StateFieldAndDescriptor> states)
    {
        Parameter out = arg("out", BlockBuilder.class);
        MethodDefinition method = definition.method("evaluateIntermediate", void.class, out).access(PUBLIC);
        generateEvaluateIntermediate(definition, states, method, out);
    }

    private static void generateEvaluateIntermediate(
            ClassDefinition definition,
            List<StateFieldAndDescriptor> states,
            MethodDefinition method,
            Parameter out)
    {
        CodeBlock.Builder body = method.body();
        if (states.size() == 1) {
            StateFieldAndDescriptor state = getOnlyElement(states);
            body.append(method.thisVariable().getField(state.stateSerializerField()).invoke(
                            "serialize",
                            void.class,
                            method.thisVariable().getField(state.stateField()).cast(AccumulatorState.class),
                            out))
                    .ret();
            return;
        }

        MethodDefinition serializeState = generateSerializeStateMethod(definition, states);
        BytecodeExpression rowEntryBuilder = generateRowValueBuilder(definition, serializeState, method.thisVariable());
        body.append(out.cast(RowBlockBuilder.class).invoke("buildEntry", void.class, rowEntryBuilder)).ret();
    }

    private static MethodDefinition generateSerializeStateMethod(
            ClassDefinition definition,
            List<StateFieldAndDescriptor> states)
    {
        Parameter fieldBuilders = arg("fieldBuilders", List.class);
        MethodDefinition method = definition.method("serializeState", void.class, fieldBuilders).access(PRIVATE);
        for (int index = 0; index < states.size(); index++) {
            StateFieldAndDescriptor state = states.get(index);
            BytecodeExpression fieldBuilder = fieldBuilders.invoke("get", Object.class, constantInt(index)).cast(BlockBuilder.class);
            method.body().append(method.thisVariable().getField(state.stateSerializerField()).invoke(
                    "serialize",
                    void.class,
                    method.thisVariable().getField(state.stateField()).cast(AccumulatorState.class),
                    fieldBuilder));
        }
        method.body().ret();
        return method;
    }

    private static BytecodeExpression generateRowValueBuilder(
            ClassDefinition definition,
            MethodDefinition targetMethod,
            BytecodeExpression thisVariable)
    {
        MethodTypeDesc samMethodType = MethodTypeDesc.of(CD_void, classDesc(List.class));
        MethodHandleDesc target = MethodHandleDesc.ofMethod(
                DirectMethodHandleDesc.Kind.VIRTUAL,
                definition.type(),
                targetMethod.name(),
                targetMethod.methodType());
        MethodTypeDesc metafactoryType = MethodTypeDesc.of(
                CD_CallSite,
                CD_MethodHandles_Lookup,
                CD_String,
                CD_MethodType,
                CD_MethodType,
                CD_MethodHandle,
                CD_MethodType);
        DirectMethodHandleDesc metafactory = MethodHandleDesc.ofMethod(
                DirectMethodHandleDesc.Kind.STATIC,
                classDesc(LambdaMetafactory.class),
                "metafactory",
                metafactoryType);
        DynamicCallSiteDesc callSite = DynamicCallSiteDesc.of(
                metafactory,
                "build",
                MethodTypeDesc.of(classDesc(RowValueBuilder.class), definition.type()),
                samMethodType,
                target,
                samMethodType);
        return invokeDynamic(callSite, thisVariable);
    }

    private static void generateGroupedEvaluateFinal(
            ClassDefinition definition,
            List<FieldDefinition> stateFields,
            MethodHandle outputFunction)
    {
        Parameter groupId = arg("groupId", int.class);
        Parameter out = arg("out", BlockBuilder.class);
        MethodDefinition method = definition.method("evaluateFinal", void.class, groupId, out).access(PUBLIC);
        List<BytecodeExpression> parameters = new ArrayList<>();
        for (FieldDefinition stateField : stateFields) {
            BytecodeExpression state = method.thisVariable().getField(stateField);
            method.body().append(state.invoke("setGroupId", void.class, groupId));
            parameters.add(state);
        }
        parameters.add(out);
        method.body().append(boundMethodHandle(outputFunction).invoke(parameters.toArray(BytecodeExpression[]::new))).ret();
    }

    private static void generateEvaluateFinal(
            ClassDefinition definition,
            String methodName,
            boolean acceptUpdateMemory,
            List<FieldDefinition> stateFields,
            MethodHandle outputFunction)
    {
        Parameter out = arg("out", BlockBuilder.class);
        List<Parameter> methodParameters = new ArrayList<>();
        methodParameters.add(out);
        if (acceptUpdateMemory) {
            methodParameters.add(arg("updateMemory", UpdateMemory.class));
        }
        MethodDefinition method = definition.method(methodName, void.class, methodParameters.toArray(Parameter[]::new)).access(PUBLIC);
        List<BytecodeExpression> parameters = new ArrayList<>();
        for (FieldDefinition stateField : stateFields) {
            parameters.add(method.thisVariable().getField(stateField));
        }
        parameters.add(out);
        method.body().append(boundMethodHandle(outputFunction).invoke(parameters.toArray(BytecodeExpression[]::new))).ret();
    }

    private static void generatePrepareFinal(ClassDefinition definition)
    {
        definition.method("prepareFinal", void.class, arg("updateMemory", UpdateMemory.class)).access(PUBLIC).body().ret();
    }

    private static BytecodeExpression generateRequireNonNull(Variable variable, FieldDefinition field)
    {
        return generateRequireNonNull(variable.getField(field), field.name() + " is null");
    }

    private static BytecodeExpression generateRequireNonNull(BytecodeExpression expression, String message)
    {
        return invokeStatic(
                Objects.class,
                "requireNonNull",
                Object.class,
                expression.cast(Object.class),
                constantString(message)).cast(expression.type());
    }

    private static AggregationImplementation normalizeAggregationMethods(AggregationImplementation implementation)
    {
        int lambdaParameterCount = implementation.getLambdaInterfaces().size();
        AggregationImplementation.Builder builder = AggregationImplementation.builder();
        builder.inputFunction(normalizeParameters(implementation.getInputFunction(), lambdaParameterCount));
        implementation.getCombineFunction()
                .map(combineFunction -> normalizeParameters(combineFunction, lambdaParameterCount))
                .ifPresent(builder::combineFunction);
        builder.outputFunction(normalizeParameters(implementation.getOutputFunction(), 0));
        builder.accumulatorStateDescriptors(implementation.getAccumulatorStateDescriptors());
        builder.lambdaInterfaces(implementation.getLambdaInterfaces());
        implementation.getWindowAccumulator().ifPresent(builder::windowAccumulator);
        return builder.build();
    }

    private static MethodHandle normalizeParameters(MethodHandle function, int lambdaParameterCount)
    {
        Class<?>[] parameterTypes = function.type().parameterArray();
        for (int index = 0; index < parameterTypes.length; index++) {
            Class<?> parameterType = parameterTypes[index];
            if (AccumulatorState.class.isAssignableFrom(parameterType)) {
                parameterTypes[index] = AccumulatorState.class;
            }
            else if (ValueBlock.class.isAssignableFrom(parameterType)) {
                parameterTypes[index] = ValueBlock.class;
            }
        }
        for (int index = parameterTypes.length - lambdaParameterCount; index < parameterTypes.length; index++) {
            parameterTypes[index] = Object.class;
        }
        MethodType newType = MethodType.methodType(function.type().returnType(), parameterTypes);
        return MethodHandles.explicitCastArguments(function, newType);
    }

    private record StateFieldAndDescriptor(
            AccumulatorStateDescriptor<?> descriptor,
            FieldDefinition stateSerializerField,
            FieldDefinition stateFactoryField,
            FieldDefinition stateField)
    {
        private StateFieldAndDescriptor
        {
            requireNonNull(descriptor, "descriptor is null");
            requireNonNull(stateSerializerField, "stateSerializerField is null");
            requireNonNull(stateFactoryField, "stateFactoryField is null");
            requireNonNull(stateField, "stateField is null");
        }
    }
}
