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

import com.google.common.collect.ImmutableList;
import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.ClassCompiler;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.DefinedUnit;
import io.airlift.classfile.ForLoop;
import io.airlift.classfile.HiddenClassDefiner;
import io.airlift.classfile.IfStatement;
import io.airlift.classfile.MethodDefinition;
import io.airlift.classfile.Parameter;
import io.airlift.classfile.Statement;
import io.airlift.classfile.Variable;
import io.trino.spi.block.Block;
import io.trino.spi.block.DictionaryBlock;
import io.trino.spi.block.RunLengthEncodedBlock;
import io.trino.spi.block.ValueBlock;
import io.trino.spi.function.GroupedAccumulatorState;

import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.collect.Iterables.cycle;
import static com.google.common.collect.Iterables.limit;
import static io.airlift.classfile.BytecodeExpressions.boundMethodHandle;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantString;
import static io.airlift.classfile.BytecodeExpressions.invokeStatic;
import static io.airlift.classfile.BytecodeExpressions.newInstance;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.CodeBlock.blockBuilder;
import static io.airlift.classfile.Parameter.arg;
import static java.lang.invoke.MethodType.methodType;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.lang.reflect.AccessFlag.STATIC;

final class AggregationLoopBuilder
{
    private static final HiddenClassDefiner HIDDEN_CLASS_DEFINER = HiddenClassDefiner.builder(MethodHandles.lookup()).build();

    private AggregationLoopBuilder() {}

    /**
     * Build a loop over the aggregation function. Internally, there are multiple loops generated that are specialized for
     * RLE, Dictionary, and basic blocks, and for masked or unmasked input. The method handle is expected to have a {@link Block} and int
     * position argument for each parameter. The returned method handle signature will start with an {@link AggregationMask}
     * and then a single {@link Block} for each parameter.
     */
    public static MethodHandle buildLoop(MethodHandle function, int stateCount, int parameterCount, boolean grouped)
    {
        verifyFunctionSignature(function, stateCount, parameterCount);

        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(AggregationLoopBuilder.class.getPackageName() + ".AggregationLoop"))
                .access(PUBLIC, FINAL);
        definition.defaultConstructor().access(PRIVATE);

        AggregationParameters invocationParameters = AggregationParameters.create(function, stateCount, parameterCount, grouped);
        Map<List<BlockType>, MethodDefinition> coreLoops = new LinkedHashMap<>();
        buildCoreLoops(definition, function, invocationParameters, new ArrayDeque<>(parameterCount), parameterCount, coreLoops);

        MethodDefinition invoke = definition.method("invoke", void.class, invocationParameters.allParameters().toArray(Parameter[]::new))
                .access(PUBLIC, STATIC);
        Function<List<BlockType>, Statement> coreLoopInvocation = blockTypes -> invokeStatic(
                coreLoops.get(blockTypes),
                invocationParameters.allParameters().toArray(BytecodeExpression[]::new));
        invoke.body()
                .append(buildLoopSelection(
                        coreLoopInvocation,
                        new ArrayDeque<>(parameterCount),
                        new ArrayDeque<>(invocationParameters.blocks())))
                .ret();

        DefinedUnit unit = HIDDEN_CLASS_DEFINER.defineUnit(
                ClassCompiler.forTarget(HIDDEN_CLASS_DEFINER.compilationTarget()).compileUnit(definition.build()));
        try {
            return unit.primaryLookup().orElseThrow().findStatic(
                    unit.primaryClass(),
                    "invoke",
                    methodType(void.class, invocationParameters.parameterTypes()));
        }
        catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static void buildCoreLoops(
            ClassDefinition definition,
            MethodHandle function,
            AggregationParameters invocationParameters,
            ArrayDeque<BlockType> currentTypes,
            int remainingParameters,
            Map<List<BlockType>, MethodDefinition> coreLoops)
    {
        if (remainingParameters == 0) {
            List<BlockType> blockTypes = ImmutableList.copyOf(currentTypes);
            coreLoops.put(blockTypes, buildCoreLoop(definition, function, blockTypes, invocationParameters));
            return;
        }

        for (BlockType blockType : BlockType.values()) {
            currentTypes.addLast(blockType);
            buildCoreLoops(definition, function, invocationParameters, currentTypes, remainingParameters - 1, coreLoops);
            currentTypes.removeLast();
        }
    }

    private static CodeBlock buildLoopSelection(
            Function<List<BlockType>, Statement> coreLoopBuilder,
            ArrayDeque<BlockType> currentTypes,
            ArrayDeque<Parameter> remainingParameters)
    {
        if (remainingParameters.isEmpty()) {
            return block(coreLoopBuilder.apply(ImmutableList.copyOf(currentTypes)));
        }

        Parameter blockParameter = remainingParameters.removeFirst();

        currentTypes.addLast(BlockType.VALUE);
        CodeBlock valueLoop = buildLoopSelection(coreLoopBuilder, currentTypes, remainingParameters);
        currentTypes.removeLast();

        currentTypes.addLast(BlockType.DICTIONARY);
        CodeBlock dictionaryLoop = buildLoopSelection(coreLoopBuilder, currentTypes, remainingParameters);
        currentTypes.removeLast();

        currentTypes.addLast(BlockType.RLE);
        CodeBlock rleLoop = buildLoopSelection(coreLoopBuilder, currentTypes, remainingParameters);
        currentTypes.removeLast();

        Statement blockTypeSelection = IfStatement.builder()
                .condition(blockParameter.instanceOf(ValueBlock.class))
                .then(valueLoop)
                .otherwise(IfStatement.builder()
                        .condition(blockParameter.instanceOf(DictionaryBlock.class))
                        .then(dictionaryLoop)
                        .otherwise(IfStatement.builder()
                                .condition(blockParameter.instanceOf(RunLengthEncodedBlock.class))
                                .then(rleLoop)
                                .otherwise(newInstance(
                                        UnsupportedOperationException.class,
                                        constantString("Aggregation is not decomposable")).throwObject())
                                .build())
                        .build())
                .build();

        remainingParameters.addFirst(blockParameter);
        return block(blockTypeSelection);
    }

    private static MethodDefinition buildCoreLoop(
            ClassDefinition definition,
            MethodHandle function,
            List<BlockType> blockTypes,
            AggregationParameters invocationParameters)
    {
        StringBuilder methodName = new StringBuilder("invoke_");
        for (BlockType blockType : blockTypes) {
            methodName.append(blockType.name().charAt(0));
        }

        AggregationParameters parameters = AggregationParameters.create(
                function,
                invocationParameters.states().size(),
                invocationParameters.blocks().size(),
                invocationParameters.groupIds().isPresent());
        MethodDefinition method = definition.method(
                        methodName.toString(),
                        void.class,
                        parameters.allParameters().toArray(Parameter[]::new))
                .access(PUBLIC, STATIC);
        CodeBlock.Builder body = method.body();
        Variable position = body.declare(int.class, "position");

        ImmutableList.Builder<BytecodeExpression> aggregationArguments = ImmutableList.builder();
        aggregationArguments.addAll(parameters.states());
        addBlockPositionArguments(body, position, blockTypes, parameters.blocks(), aggregationArguments);
        aggregationArguments.addAll(parameters.lambdas());

        List<BytecodeExpression> arguments = aggregationArguments.build();

        Variable positionCount = body.declare("positionCount", parameters.mask().invoke("getSelectedPositionCount", int.class));
        Statement selectAllLoop = ForLoop.builder()
                .initialize(position.set(constantInt(0)))
                .condition(position.lessThan(positionCount))
                .update(position.increment())
                .body(buildInvokeFunction(parameters, function, position, arguments))
                .build();

        Variable index = body.declare("index", constantInt(0));
        Variable selectedPositions = body.declare(int[].class, "selectedPositions");
        Statement maskedLoop = ForLoop.builder()
                .initialize(selectedPositions.set(parameters.mask().invoke("getSelectedPositions", int[].class)))
                .condition(index.lessThan(positionCount))
                .update(index.increment())
                .body(blockBuilder()
                        .append(position.set(selectedPositions.getElement(index)))
                        .append(buildInvokeFunction(parameters, function, position, arguments))
                        .build())
                .build();

        body.append(IfStatement.builder()
                        .condition(parameters.mask().invoke("isSelectAll", boolean.class))
                        .then(selectAllLoop)
                        .otherwise(maskedLoop)
                        .build())
                .ret();
        return method;
    }

    private static CodeBlock buildInvokeFunction(
            AggregationParameters parameters,
            MethodHandle function,
            Variable position,
            List<BytecodeExpression> arguments)
    {
        CodeBlock.Builder body = blockBuilder();
        if (parameters.groupIds().isPresent()) {
            Variable groupId = body.declare("groupId", parameters.groupIds().orElseThrow().getElement(position));
            for (Parameter stateParameter : parameters.states()) {
                body.append(stateParameter.cast(GroupedAccumulatorState.class).invoke("setGroupId", void.class, groupId));
            }
        }
        return body.append(boundMethodHandle(function).invoke(arguments.toArray(BytecodeExpression[]::new))).build();
    }

    private static void addBlockPositionArguments(
            CodeBlock.Builder body,
            Variable position,
            List<BlockType> blockTypes,
            List<Parameter> blockParameters,
            ImmutableList.Builder<BytecodeExpression> aggregationArguments)
    {
        for (int i = 0; i < blockTypes.size(); i++) {
            BlockType blockType = blockTypes.get(i);
            switch (blockType) {
                case VALUE -> {
                    aggregationArguments.add(blockParameters.get(i).cast(ValueBlock.class));
                    aggregationArguments.add(position);
                }
                case DICTIONARY -> {
                    Variable valueBlock = body.declare(
                            "valueBlock" + i,
                            blockParameters.get(i).cast(DictionaryBlock.class).invoke("getDictionary", ValueBlock.class));
                    Variable rawIds = body.declare(
                            "rawIds" + i,
                            blockParameters.get(i).cast(DictionaryBlock.class).invoke("getRawIds", int[].class));
                    Variable rawIdsOffset = body.declare(
                            "rawIdsOffset" + i,
                            blockParameters.get(i).cast(DictionaryBlock.class).invoke("getRawIdsOffset", int.class));
                    aggregationArguments.add(valueBlock);
                    aggregationArguments.add(rawIds.getElement(rawIdsOffset.add(position)));
                }
                case RLE -> {
                    Variable valueBlock = body.declare(
                            "valueBlock" + i,
                            blockParameters.get(i).cast(RunLengthEncodedBlock.class).invoke("getValue", ValueBlock.class));
                    aggregationArguments.add(valueBlock);
                    aggregationArguments.add(constantInt(0));
                }
            }
        }
    }

    private static void verifyFunctionSignature(MethodHandle function, int stateCount, int parameterCount)
    {
        List<Class<?>> expectedParameterTypes = ImmutableList.<Class<?>>builder()
                .addAll(function.type().parameterList().subList(0, stateCount))
                .addAll(limit(cycle(ValueBlock.class, int.class), parameterCount * 2))
                .addAll(function.type().parameterList().subList(stateCount + (parameterCount * 2), function.type().parameterCount()))
                .build();
        MethodType expectedSignature = methodType(void.class, expectedParameterTypes);
        checkArgument(function.type().equals(expectedSignature), "Expected function signature to be %s, but is %s", expectedSignature, function.type());
    }

    private record AggregationParameters(
            Parameter mask,
            Optional<Parameter> groupIds,
            List<Parameter> states,
            List<Parameter> blocks,
            List<Parameter> lambdas,
            List<Class<?>> parameterTypes)
    {
        static AggregationParameters create(MethodHandle function, int stateCount, int parameterCount, boolean grouped)
        {
            Parameter mask = arg("aggregationMask", AggregationMask.class);

            Optional<Parameter> groupIds = Optional.empty();
            if (grouped) {
                groupIds = Optional.of(arg("groupIds", int[].class));
            }

            ImmutableList.Builder<Parameter> states = ImmutableList.builder();
            for (int i = 0; i < stateCount; i++) {
                states.add(arg("state" + i, function.type().parameterType(i)));
            }

            ImmutableList.Builder<Parameter> blocks = ImmutableList.builder();
            for (int i = 0; i < parameterCount; i++) {
                blocks.add(arg("block" + i, Block.class));
            }

            ImmutableList.Builder<Parameter> lambdas = ImmutableList.builder();
            int lambdaFunctionOffset = stateCount + (parameterCount * 2);
            for (int i = 0; i < function.type().parameterCount() - lambdaFunctionOffset; i++) {
                lambdas.add(arg("lambda" + i, function.type().parameterType(lambdaFunctionOffset + i)));
            }

            List<Parameter> stateParameters = states.build();
            List<Parameter> blockParameters = blocks.build();
            List<Parameter> lambdaParameters = lambdas.build();
            List<Class<?>> parameterTypes = ImmutableList.<Class<?>>builder()
                    .add(AggregationMask.class)
                    .addAll(grouped ? ImmutableList.of(int[].class) : ImmutableList.of())
                    .addAll(function.type().parameterList().subList(0, stateCount))
                    .addAll(limit(cycle(Block.class), parameterCount))
                    .addAll(function.type().parameterList().subList(lambdaFunctionOffset, function.type().parameterCount()))
                    .build();
            return new AggregationParameters(mask, groupIds, stateParameters, blockParameters, lambdaParameters, parameterTypes);
        }

        public List<Parameter> allParameters()
        {
            return ImmutableList.<Parameter>builder()
                    .add(mask)
                    .addAll(groupIds.stream().iterator())
                    .addAll(states)
                    .addAll(blocks)
                    .addAll(lambdas)
                    .build();
        }
    }

    private enum BlockType
    {
        VALUE, DICTIONARY, RLE
    }
}
