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
package io.trino.operator;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.google.common.collect.ImmutableList;
import com.google.inject.Inject;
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
import io.trino.annotation.UsedByGeneratedCode;
import io.trino.cache.CacheStatsMBean;
import io.trino.operator.scalar.CombineHashFunction;
import io.trino.spi.BlocksHashFactory;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.type.Type;
import io.trino.spi.type.TypeOperators;
import org.weakref.jmx.Managed;
import org.weakref.jmx.Nested;

import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.List;

import static io.airlift.classfile.BytecodeExpressions.boundConstant;
import static io.airlift.classfile.BytecodeExpressions.boundMethodHandle;
import static io.airlift.classfile.BytecodeExpressions.constantBoolean;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantLong;
import static io.airlift.classfile.BytecodeExpressions.constantNull;
import static io.airlift.classfile.BytecodeExpressions.inlineIf;
import static io.airlift.classfile.BytecodeExpressions.invokeStatic;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.CodeBlock.blockBuilder;
import static io.airlift.classfile.Parameter.arg;
import static io.trino.cache.SafeCaches.buildNonEvictableCache;
import static io.trino.operator.HashGenerator.INITIAL_HASH_VALUE;
import static io.trino.operator.InterpretedHashGenerator.createPagePrefixHashGenerator;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.BLOCK_POSITION_NOT_NULL;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.FLAT;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.BLOCK_BUILDER;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.FAIL_ON_NULL;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.FLAT_RETURN;
import static io.trino.spi.function.InvocationConvention.simpleConvention;
import static io.trino.spi.type.TypeUtils.NULL_HASH_CODE;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.util.Objects.requireNonNull;

public final class FlatHashStrategyCompiler
{
    private static final HiddenClassDefiner HIDDEN_CLASS_DEFINER = HiddenClassDefiner.builder(MethodHandles.lookup()).build();

    private final LoadingCache<List<Type>, FlatHashStrategy> flatHashStrategies;
    private final NullSafeHashCompiler nullSafeHashCompiler;

    @Inject
    public FlatHashStrategyCompiler(TypeOperators typeOperators, NullSafeHashCompiler nullSafeHashCompiler)
    {
        this.nullSafeHashCompiler = requireNonNull(nullSafeHashCompiler, "nullSafeHashCompiler is null");
        this.flatHashStrategies = buildNonEvictableCache(
                CacheBuilder.newBuilder()
                        .recordStats()
                        .maximumSize(1000),
                CacheLoader.from(key -> compileFlatHashStrategy(key, typeOperators)));
    }

    public FlatHashStrategy getFlatHashStrategy(List<Type> types)
    {
        return flatHashStrategies.getUnchecked(ImmutableList.copyOf(types));
    }

    public InterpretedHashGenerator getInterpretedHashGenerator(List<Type> types)
    {
        return createPagePrefixHashGenerator(types, nullSafeHashCompiler);
    }

    public BlocksHashFactory createBlocksHashFactory()
    {
        return (types, cacheHashValue, expectedSize) -> new FlatHash(getFlatHashStrategy(types), cacheHashValue, expectedSize, UpdateMemory.NOOP);
    }

    @Managed
    @Nested
    public CacheStatsMBean getFlatHashStrategiesStats()
    {
        return new CacheStatsMBean(flatHashStrategies);
    }

    @VisibleForTesting
    public static FlatHashStrategy compileFlatHashStrategy(List<Type> types, TypeOperators typeOperators)
    {
        CompiledUnit unit = compileFlatHashStrategyUnit(types, typeOperators);
        DefinedUnit definedUnit = defineFlatHashStrategyUnit(unit);
        return constructFlatHashStrategy(definedUnit);
    }

    @VisibleForTesting
    static DefinedUnit defineFlatHashStrategyUnit(CompiledUnit unit)
    {
        return HIDDEN_CLASS_DEFINER.defineUnit(unit);
    }

    @VisibleForTesting
    static FlatHashStrategy constructFlatHashStrategy(DefinedUnit unit)
    {
        try {
            return unit
                    .primaryClass(FlatHashStrategy.class)
                    .getConstructor()
                    .newInstance();
        }
        catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    @VisibleForTesting
    static CompiledUnit compileFlatHashStrategyUnit(List<Type> types, TypeOperators typeOperators)
    {
        List<KeyField> keyFields = new ArrayList<>();
        int fixedOffset = 0;
        for (int i = 0; i < types.size(); i++) {
            Type type = types.get(i);
            keyFields.add(new KeyField(
                    i,
                    type,
                    fixedOffset,
                    fixedOffset + 1,
                    typeOperators.getReadValueOperator(type, simpleConvention(BLOCK_BUILDER, FLAT)),
                    typeOperators.getReadValueOperator(type, simpleConvention(FLAT_RETURN, BLOCK_POSITION_NOT_NULL)),
                    typeOperators.getIdenticalOperator(type, simpleConvention(FAIL_ON_NULL, FLAT, BLOCK_POSITION_NOT_NULL)),
                    typeOperators.getHashCodeOperator(type, simpleConvention(FAIL_ON_NULL, FLAT)),
                    typeOperators.getHashCodeOperator(type, simpleConvention(FAIL_ON_NULL, BLOCK_POSITION_NOT_NULL))));
            fixedOffset += 1 + type.getFlatFixedSize();
        }

        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(FlatHashStrategyCompiler.class.getPackageName() + ".GeneratedFlatHashStrategy"))
                .access(PUBLIC, FINAL)
                .addInterface(FlatHashStrategy.class);

        // the 'types' field is not used, but it makes debugging easier
        // this is an instance field because a static field doesn't seem to show up in the IntelliJ debugger
        FieldDefinition typesField = definition.field("types", List.class).access(PRIVATE, FINAL).build();
        MethodDefinition constructor = definition.constructor().access(PUBLIC);
        constructor.body()
                .invokeSuperConstructor()
                .append(constructor.thisVariable().setField(typesField, boundConstant(ImmutableList.copyOf(types), List.class)))
                .ret();

        boolean anyVariableWidth = (int) types.stream().filter(Type::isFlatVariableWidth).count() > 0;
        definition.method("isAnyVariableWidth", boolean.class).access(PUBLIC).body()
                .ret(constantBoolean(anyVariableWidth));

        definition.method("getTotalFlatFixedLength", int.class).access(PUBLIC).body()
                .ret(constantInt(fixedOffset));

        generateGetTotalVariableWidth(definition, keyFields);
        generateReadFlat(definition, keyFields);
        generateWriteFlat(definition, keyFields);
        generateIdenticalMethod(definition, keyFields);
        generateHashBlock(definition, keyFields);
        generateHashFlat(definition, keyFields);

        return ClassCompiler.forTarget(HIDDEN_CLASS_DEFINER.compilationTarget())
                .compileUnit(definition.build());
    }

    private static void generateGetTotalVariableWidth(ClassDefinition definition, List<KeyField> keyFields)
    {
        Parameter blocks = arg("blocks", Block[].class);
        Parameter position = arg("position", int.class);
        MethodDefinition method = definition.method("getTotalVariableWidth", int.class, blocks, position)
                .access(PUBLIC);
        CodeBlock.Builder body = method.body();

        Variable variableWidth = body.declare("variableWidth", constantLong(0));
        for (FieldRun run : partitionIntoRuns(keyFields)) {
            Type type = run.first().type();
            if (!type.isFlatVariableWidth()) {
                continue;
            }
            if (run.size() < LOOP_THRESHOLD) {
                for (KeyField keyField : run.fields()) {
                    body.append(totalVariableWidthField(type, blocks.getElement(keyField.index()), position, variableWidth));
                }
            }
            else {
                Variable channel = body.declare(int.class, "channel_" + run.first().index());
                body.append(ForLoop.builder()
                        .initialize(channel.set(constantInt(run.first().index())))
                        .condition(channel.lessThan(constantInt(run.first().index() + run.size())))
                        .update(channel.increment())
                        .body(totalVariableWidthField(type, blocks.getElement(channel), position, variableWidth))
                        .build());
            }
        }
        body.ret(invokeStatic(Math.class, "toIntExact", int.class, variableWidth));
    }

    private static CodeBlock totalVariableWidthField(Type type, BytecodeExpression block, Parameter position, Variable variableWidth)
    {
        return block(IfStatement.builder()
                .condition(block.invoke("isNull", boolean.class, position).not())
                .then(block(variableWidth.set(variableWidth.add(
                        boundConstant(type, Type.class).invoke("getFlatVariableWidthSize", int.class, block, position).cast(long.class)))))
                .build());
    }

    private static void generateReadFlat(ClassDefinition definition, List<KeyField> keyFields)
    {
        Parameter fixedChunk = arg("fixedChunk", byte[].class);
        Parameter fixedOffset = arg("fixedOffset", int.class);
        Parameter variableChunk = arg("variableChunk", byte[].class);
        Parameter variableOffset = arg("variableOffset", int.class);
        Parameter blockBuilders = arg("blockBuilders", BlockBuilder[].class);
        MethodDefinition method = definition.method("readFlat", void.class, fixedChunk, fixedOffset, variableChunk, variableOffset, blockBuilders)
                .access(PUBLIC);
        CodeBlock.Builder body = method.body();
        Variable currentVariableOffset = body.declare("currentVariableOffset", variableOffset);
        for (FieldRun run : partitionIntoRuns(keyFields)) {
            if (run.size() < LOOP_THRESHOLD) {
                for (KeyField keyField : run.fields()) {
                    body.append(readFlatField(
                            keyField,
                            fixedOffset.add(constantInt(keyField.fieldFixedOffset())),
                            fixedOffset.add(constantInt(keyField.fieldIsNullOffset())),
                            blockBuilders.getElement(keyField.index()),
                            fixedChunk,
                            variableChunk,
                            currentVariableOffset));
                }
            }
            else {
                Variable channel = body.declare(int.class, "channel_" + run.first().index());
                Variable fieldOffset = body.declare(int.class, "fieldOffset_" + run.first().index());
                body.append(ForLoop.builder()
                        .initialize(blockBuilder()
                                .append(channel.set(constantInt(run.first().index())))
                                .append(fieldOffset.set(fixedOffset.add(constantInt(run.first().fieldFixedOffset()))))
                                .build())
                        .condition(channel.lessThan(constantInt(run.first().index() + run.size())))
                        .update(blockBuilder()
                                .append(channel.increment())
                                .append(fieldOffset.set(fieldOffset.add(constantInt(run.fixedOffsetStride()))))
                                .build())
                        .body(readFlatField(
                                run.first(),
                                fieldOffset,
                                fieldOffset.add(constantInt(run.isNullOffsetDelta())),
                                blockBuilders.getElement(channel),
                                fixedChunk,
                                variableChunk,
                                currentVariableOffset))
                        .build());
            }
        }
        body.ret();
    }

    private static CodeBlock readFlatField(
            KeyField keyField,
            BytecodeExpression fieldFixedOffset,
            BytecodeExpression fieldIsNullOffset,
            BytecodeExpression blockBuilder,
            Parameter fixedChunk,
            Parameter variableChunk,
            Variable variableOffset)
    {
        CodeBlock.Builder readNonNull = blockBuilder()
                .append(boundMethodHandle(keyField.readFlatMethod()).invoke(
                        fixedChunk,
                        fieldFixedOffset,
                        variableChunk,
                        variableOffset,
                        blockBuilder));
        if (keyField.type().isFlatVariableWidth()) {
            readNonNull.append(variableOffset.set(variableOffset.add(
                    boundConstant(keyField.type(), Type.class).invoke(
                            "getFlatVariableWidthLength",
                            int.class,
                            fixedChunk,
                            fieldFixedOffset))));
        }
        return block(IfStatement.builder()
                .condition(fixedChunk.getElement(fieldIsNullOffset).cast(int.class).notEqual(constantInt(0)))
                .then(block(blockBuilder.invoke("appendNull", BlockBuilder.class)))
                .otherwise(readNonNull.build())
                .build());
    }

    private static void generateWriteFlat(ClassDefinition definition, List<KeyField> keyFields)
    {
        Parameter blocks = arg("blocks", Block[].class);
        Parameter position = arg("position", int.class);
        Parameter fixedChunk = arg("fixedChunk", byte[].class);
        Parameter fixedOffset = arg("fixedOffset", int.class);
        Parameter variableChunk = arg("variableChunk", byte[].class);
        Parameter variableOffset = arg("variableOffset", int.class);
        MethodDefinition method = definition.method("writeFlat", void.class, blocks, position, fixedChunk, fixedOffset, variableChunk, variableOffset)
                .access(PUBLIC);
        CodeBlock.Builder body = method.body();
        Variable currentVariableOffset = body.declare("currentVariableOffset", variableOffset);
        for (FieldRun run : partitionIntoRuns(keyFields)) {
            if (run.size() < LOOP_THRESHOLD) {
                for (KeyField keyField : run.fields()) {
                    body.append(writeFlatField(
                            keyField,
                            fixedOffset.add(constantInt(keyField.fieldFixedOffset())),
                            fixedOffset.add(constantInt(keyField.fieldIsNullOffset())),
                            blocks.getElement(keyField.index()),
                            position,
                            fixedChunk,
                            variableChunk,
                            currentVariableOffset));
                }
            }
            else {
                Variable channel = body.declare(int.class, "channel_" + run.first().index());
                Variable fieldOffset = body.declare(int.class, "fieldOffset_" + run.first().index());
                body.append(ForLoop.builder()
                        .initialize(blockBuilder()
                                .append(channel.set(constantInt(run.first().index())))
                                .append(fieldOffset.set(fixedOffset.add(constantInt(run.first().fieldFixedOffset()))))
                                .build())
                        .condition(channel.lessThan(constantInt(run.first().index() + run.size())))
                        .update(blockBuilder()
                                .append(channel.increment())
                                .append(fieldOffset.set(fieldOffset.add(constantInt(run.fixedOffsetStride()))))
                                .build())
                        .body(writeFlatField(
                                run.first(),
                                fieldOffset,
                                fieldOffset.add(constantInt(run.isNullOffsetDelta())),
                                blocks.getElement(channel),
                                position,
                                fixedChunk,
                                variableChunk,
                                currentVariableOffset))
                        .build());
            }
        }
        body.ret();
    }

    private static CodeBlock writeFlatField(
            KeyField keyField,
            BytecodeExpression fieldFixedOffset,
            BytecodeExpression fieldIsNullOffset,
            BytecodeExpression inputBlock,
            Parameter position,
            Parameter fixedChunk,
            Parameter variableChunk,
            Variable variableOffset)
    {
        CodeBlock.Builder writeNonNullFlat = blockBuilder()
                .append(boundMethodHandle(keyField.writeFlatMethod()).invoke(
                        inputBlock,
                        position,
                        fixedChunk,
                        fieldFixedOffset,
                        variableChunk,
                        variableOffset));
        if (keyField.type().isFlatVariableWidth()) {
            writeNonNullFlat.append(variableOffset.set(variableOffset.add(boundConstant(keyField.type(), Type.class).invoke(
                    "getFlatVariableWidthLength",
                    int.class,
                    fixedChunk,
                    fieldFixedOffset))));
        }
        return block(IfStatement.builder()
                .condition(inputBlock.invoke("isNull", boolean.class, position))
                .then(block(fixedChunk.setElement(fieldIsNullOffset, constantInt(1).cast(byte.class))))
                .otherwise(writeNonNullFlat.build())
                .build());
    }

    private static void generateIdenticalMethod(ClassDefinition definition, List<KeyField> keyFields)
    {
        Parameter leftFixedChunk = arg("leftFixedChunk", byte[].class);
        Parameter leftFixedOffset = arg("leftFixedOffset", int.class);
        Parameter leftVariableChunk = arg("leftVariableChunk", byte[].class);
        Parameter leftVariableChunkOffset = arg("leftVariableChunkOffset", int.class);
        Parameter rightBlocks = arg("rightBlocks", Block[].class);
        Parameter rightPosition = arg("rightPosition", int.class);
        MethodDefinition method = definition.method("valueIdentical", boolean.class, leftFixedChunk, leftFixedOffset, leftVariableChunk, leftVariableChunkOffset, rightBlocks, rightPosition)
                .access(PUBLIC);
        CodeBlock.Builder body = method.body();
        Variable currentVariableChunkOffset = body.declare("currentVariableChunkOffset", leftVariableChunkOffset);
        // leftVariableChunkOffset = FlatHashStrategyCompiler.checkVariableWidthOffsetArgument(leftVariableChunkOffset)
        body.append(currentVariableChunkOffset.set(invokeStatic(FlatHashStrategyCompiler.class, "checkVariableWidthOffsetArgument", int.class, currentVariableChunkOffset)));
        for (FieldRun run : partitionIntoRuns(keyFields)) {
            if (run.size() < LOOP_THRESHOLD) {
                for (KeyField keyField : run.fields()) {
                    body.append(identicalField(
                            keyField,
                            leftFixedOffset.add(constantInt(keyField.fieldFixedOffset())),
                            leftFixedOffset.add(constantInt(keyField.fieldIsNullOffset())),
                            rightBlocks.getElement(keyField.index()),
                            leftFixedChunk,
                            leftVariableChunk,
                            currentVariableChunkOffset,
                            rightPosition));
                }
            }
            else {
                Variable channel = body.declare(int.class, "channel_" + run.first().index());
                Variable fieldOffset = body.declare(int.class, "fieldOffset_" + run.first().index());
                body.append(ForLoop.builder()
                        .initialize(blockBuilder()
                                .append(channel.set(constantInt(run.first().index())))
                                .append(fieldOffset.set(leftFixedOffset.add(constantInt(run.first().fieldFixedOffset()))))
                                .build())
                        .condition(channel.lessThan(constantInt(run.first().index() + run.size()))
                                .and(currentVariableChunkOffset.greaterThanOrEqual(constantInt(0))))
                        .update(blockBuilder()
                                .append(channel.increment())
                                .append(fieldOffset.set(fieldOffset.add(constantInt(run.fixedOffsetStride()))))
                                .build())
                        .body(identicalField(
                                run.first(),
                                fieldOffset,
                                fieldOffset.add(constantInt(run.isNullOffsetDelta())),
                                rightBlocks.getElement(channel),
                                leftFixedChunk,
                                leftVariableChunk,
                                currentVariableChunkOffset,
                                rightPosition))
                        .build());
            }
        }
        body.ret(currentVariableChunkOffset.greaterThanOrEqual(constantInt(0)));
    }

    private static CodeBlock identicalField(
            KeyField keyField,
            BytecodeExpression fieldFixedOffset,
            BytecodeExpression fieldIsNullOffset,
            BytecodeExpression inputBlock,
            Parameter leftFixedChunk,
            Parameter leftVariableChunk,
            Variable variableChunkOffset,
            Parameter rightPosition)
    {
        CodeBlock.Builder identical = blockBuilder();
        Variable rightBlock = identical.declare("rightBlock", inputBlock);
        Variable leftIsNull = identical.declare("leftIsNull", leftFixedChunk.getElement(fieldIsNullOffset).cast(int.class).notEqual(constantInt(0)));
        Variable rightIsNull = identical.declare("rightIsNull", rightBlock.invoke("isNull", boolean.class, rightPosition));

        CodeBlock.Builder compareNonNull = blockBuilder();
        if (keyField.type().isFlatVariableWidth()) {
            compareNonNull.append(variableChunkOffset.set(inlineIf(
                    boundMethodHandle(keyField.identicalFlatBlockMethod()).invoke(
                            leftFixedChunk,
                            fieldFixedOffset,
                            leftVariableChunk,
                            variableChunkOffset,
                            rightBlock,
                            rightPosition),
                    variableChunkOffset.add(boundConstant(keyField.type(), Type.class).invoke(
                            "getFlatVariableWidthLength",
                            int.class,
                            leftFixedChunk,
                            fieldFixedOffset)),
                    constantInt(-1))));
        }
        else {
            compareNonNull.append(variableChunkOffset.set(inlineIf(
                    boundMethodHandle(keyField.identicalFlatBlockMethod()).invoke(
                            leftFixedChunk,
                            fieldFixedOffset,
                            constantNull(byte[].class),
                            constantInt(0),
                            rightBlock,
                            rightPosition),
                    variableChunkOffset,
                    constantInt(-1))));
        }

        identical.append(IfStatement.builder()
                .condition(leftIsNull)
                .then(block(variableChunkOffset.set(inlineIf(rightIsNull, variableChunkOffset, constantInt(-1)))))
                .otherwise(block(IfStatement.builder()
                        .condition(rightIsNull)
                        .then(block(variableChunkOffset.set(constantInt(-1))))
                        .otherwise(compareNonNull.build())
                        .build()))
                .build());

        return block(IfStatement.builder()
                .condition(variableChunkOffset.greaterThanOrEqual(constantInt(0)))
                .then(identical.build())
                .build());
    }

    private static void generateHashBlock(ClassDefinition definition, List<KeyField> keyFields)
    {
        Parameter blocks = arg("blocks", Block[].class);
        Parameter position = arg("position", int.class);
        MethodDefinition method = definition.method("hash", long.class, blocks, position)
                .access(PUBLIC);
        CodeBlock.Builder body = method.body();

        Variable result = body.declare("result", constantLong(INITIAL_HASH_VALUE));

        for (FieldRun run : partitionIntoRuns(keyFields)) {
            if (run.size() < LOOP_THRESHOLD) {
                for (KeyField keyField : run.fields()) {
                    body.append(hashBlockField(keyField, blocks.getElement(keyField.index()), position, result));
                }
            }
            else {
                Variable channel = body.declare(int.class, "channel_" + run.first().index());
                body.append(ForLoop.builder()
                        .initialize(channel.set(constantInt(run.first().index())))
                        .condition(channel.lessThan(constantInt(run.first().index() + run.size())))
                        .update(channel.increment())
                        .body(hashBlockField(run.first(), blocks.getElement(channel), position, result))
                        .build());
            }
        }
        body.ret(result);
    }

    private static CodeBlock hashBlockField(KeyField keyField, BytecodeExpression inputBlock, Parameter position, Variable result)
    {
        CodeBlock.Builder field = blockBuilder();
        Variable hash = field.declare(long.class, "hash");
        Variable block = field.declare("block", inputBlock);
        field.append(IfStatement.builder()
                .condition(block.invoke("isNull", boolean.class, position))
                .then(block(hash.set(constantLong(NULL_HASH_CODE))))
                .otherwise(block(hash.set(boundMethodHandle(keyField.hashBlockMethod()).invoke(block, position))))
                .build());
        field.append(result.set(invokeStatic(CombineHashFunction.class, "getHash", long.class, result, hash)));
        return field.build();
    }

    private static void generateHashFlat(ClassDefinition definition, List<KeyField> keyFields)
    {
        Parameter fixedChunk = arg("fixedChunk", byte[].class);
        Parameter fixedOffset = arg("fixedOffset", int.class);
        Parameter variableChunk = arg("variableChunk", byte[].class);
        Parameter variableChunkOffset = arg("variableChunkOffset", int.class);
        MethodDefinition method = definition.method("hash", long.class, fixedChunk, fixedOffset, variableChunk, variableChunkOffset)
                .access(PUBLIC);
        CodeBlock.Builder body = method.body();

        Variable result = body.declare("result", constantLong(INITIAL_HASH_VALUE));
        Variable currentVariableChunkOffset = body.declare("currentVariableChunkOffset", variableChunkOffset);

        for (FieldRun run : partitionIntoRuns(keyFields)) {
            if (run.size() < LOOP_THRESHOLD) {
                for (KeyField keyField : run.fields()) {
                    body.append(hashFlatField(
                            keyField,
                            fixedOffset.add(constantInt(keyField.fieldFixedOffset())),
                            fixedOffset.add(constantInt(keyField.fieldIsNullOffset())),
                            fixedChunk,
                            variableChunk,
                            currentVariableChunkOffset,
                            result));
                }
            }
            else {
                Variable channel = body.declare(int.class, "channel_" + run.first().index());
                Variable fieldOffset = body.declare(int.class, "fieldOffset_" + run.first().index());
                body.append(ForLoop.builder()
                        .initialize(blockBuilder()
                                .append(channel.set(constantInt(run.first().index())))
                                .append(fieldOffset.set(fixedOffset.add(constantInt(run.first().fieldFixedOffset()))))
                                .build())
                        .condition(channel.lessThan(constantInt(run.first().index() + run.size())))
                        .update(blockBuilder()
                                .append(channel.increment())
                                .append(fieldOffset.set(fieldOffset.add(constantInt(run.fixedOffsetStride()))))
                                .build())
                        .body(hashFlatField(
                                run.first(),
                                fieldOffset,
                                fieldOffset.add(constantInt(run.isNullOffsetDelta())),
                                fixedChunk,
                                variableChunk,
                                currentVariableChunkOffset,
                                result))
                        .build());
            }
        }
        body.ret(result);
    }

    private static CodeBlock hashFlatField(
            KeyField keyField,
            BytecodeExpression fieldFixedOffset,
            BytecodeExpression fieldIsNullOffset,
            Parameter fixedChunk,
            Parameter variableChunk,
            Variable variableChunkOffset,
            Variable result)
    {
        CodeBlock.Builder field = blockBuilder();
        Variable hash = field.declare(long.class, "hash");
        CodeBlock.Builder hashNonNull = blockBuilder().append(hash.set(boundMethodHandle(keyField.hashFlatMethod()).invoke(
                fixedChunk,
                fieldFixedOffset,
                variableChunk,
                variableChunkOffset)));
        if (keyField.type().isFlatVariableWidth()) {
            hashNonNull.append(variableChunkOffset.set(variableChunkOffset.add(boundConstant(keyField.type(), Type.class).invoke(
                    "getFlatVariableWidthLength",
                    int.class,
                    fixedChunk,
                    fieldFixedOffset))));
        }
        field.append(IfStatement.builder()
                .condition(fixedChunk.getElement(fieldIsNullOffset).cast(int.class).notEqual(constantInt(0)))
                .then(block(hash.set(constantLong(NULL_HASH_CODE))))
                .otherwise(hashNonNull.build())
                .build());
        field.append(result.set(invokeStatic(CombineHashFunction.class, "getHash", long.class, result, hash)));
        return field.build();
    }

    @UsedByGeneratedCode
    public static int checkVariableWidthOffsetArgument(int variableWidthOffset)
    {
        if (variableWidthOffset < 0) {
            throw new IllegalStateException("variableWidthOffset must be >= 0, found: " + variableWidthOffset);
        }
        return variableWidthOffset;
    }

    /**
     * Consecutive fields with the same type, consecutive channels, and uniform offset
     * strides. Long runs are generated as loops over incremented offsets, so generated
     * code scales with the number of runs instead of the number of fields.
     */
    private record FieldRun(List<KeyField> fields)
    {
        KeyField first()
        {
            return fields.getFirst();
        }

        int size()
        {
            return fields.size();
        }

        int fixedOffsetStride()
        {
            return fields.size() == 1 ? 0 : fields.get(1).fieldFixedOffset() - fields.getFirst().fieldFixedOffset();
        }

        int isNullOffsetDelta()
        {
            return first().fieldIsNullOffset() - first().fieldFixedOffset();
        }
    }

    private static final int LOOP_THRESHOLD = 4;

    private static List<FieldRun> partitionIntoRuns(List<KeyField> keyFields)
    {
        List<FieldRun> runs = new ArrayList<>();
        int start = 0;
        while (start < keyFields.size()) {
            int end = start + 1;
            while (end < keyFields.size() && extendsRun(keyFields, start, end)) {
                end++;
            }
            runs.add(new FieldRun(keyFields.subList(start, end)));
            start = end;
        }
        return runs;
    }

    private static boolean extendsRun(List<KeyField> keyFields, int start, int candidate)
    {
        KeyField first = keyFields.get(start);
        KeyField previous = keyFields.get(candidate - 1);
        KeyField field = keyFields.get(candidate);
        if (!field.type().equals(first.type()) || field.index() != previous.index() + 1) {
            return false;
        }
        int stride = candidate - start == 1
                ? field.fieldFixedOffset() - first.fieldFixedOffset()
                : keyFields.get(start + 1).fieldFixedOffset() - first.fieldFixedOffset();
        return field.fieldFixedOffset() - previous.fieldFixedOffset() == stride &&
                field.fieldIsNullOffset() - previous.fieldIsNullOffset() == stride &&
                field.fieldIsNullOffset() - field.fieldFixedOffset() == first.fieldIsNullOffset() - first.fieldFixedOffset();
    }

    private record KeyField(
            int index,
            Type type,
            int fieldIsNullOffset,
            int fieldFixedOffset,
            MethodHandle readFlatMethod,
            MethodHandle writeFlatMethod,
            MethodHandle identicalFlatBlockMethod,
            MethodHandle hashFlatMethod,
            MethodHandle hashBlockMethod) {}
}
