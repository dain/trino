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
import com.google.common.collect.Lists;
import com.google.inject.Inject;
import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.FieldDefinition;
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
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;

import static com.google.common.base.Preconditions.checkArgument;
import static io.airlift.classfile.BytecodeExpressions.boundConstant;
import static io.airlift.classfile.BytecodeExpressions.boundMethodHandle;
import static io.airlift.classfile.BytecodeExpressions.constantBoolean;
import static io.airlift.classfile.BytecodeExpressions.constantFalse;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantLong;
import static io.airlift.classfile.BytecodeExpressions.constantNull;
import static io.airlift.classfile.BytecodeExpressions.constantTrue;
import static io.airlift.classfile.BytecodeExpressions.inlineIf;
import static io.airlift.classfile.BytecodeExpressions.invokeStatic;
import static io.airlift.classfile.BytecodeExpressions.newInstance;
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
import static java.lang.reflect.AccessFlag.STATIC;
import static java.util.Objects.requireNonNull;

public final class FlatHashStrategyCompiler
{
    private static final HiddenClassDefiner HIDDEN_CLASS_DEFINER = HiddenClassDefiner.builder(MethodHandles.lookup()).build();

    @VisibleForTesting
    static final int COLUMNS_PER_CHUNK = 500;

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

        List<ChunkClass> chunkClasses = new ArrayList<>();
        int chunkNumber = 0;
        // generate a separate class for each chunk of 500 types to avoid hitting the JVM method size and constant pool limits
        boolean singleChunkClass = keyFields.size() <= COLUMNS_PER_CHUNK;
        for (List<KeyField> chunk : Lists.partition(keyFields, COLUMNS_PER_CHUNK)) {
            chunkClasses.add(compileFlatHashStrategyChunk(chunk, chunkNumber, singleChunkClass));
            chunkNumber++;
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

        generateGetTotalVariableWidth(definition, chunkClasses);

        generateReadFlat(definition, chunkClasses);
        generateWriteFlat(definition, chunkClasses);
        generateIdenticalMethod(definition, chunkClasses);
        generateHashBlock(definition, chunkClasses);
        generateHashFlat(definition, chunkClasses, singleChunkClass);

        try {
            return HIDDEN_CLASS_DEFINER.defineClass(definition.build())
                    .lookupClass()
                    .asSubclass(FlatHashStrategy.class)
                    .getConstructor()
                    .newInstance();
        }
        catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static ChunkClass compileFlatHashStrategyChunk(List<KeyField> keyFields, int chunkNumber, boolean singleChunkClass)
    {
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(FlatHashStrategyCompiler.class.getPackageName() + ".GeneratedFlatHashStrategyChunk$" + chunkNumber))
                .access(PUBLIC, FINAL);

        definition.defaultConstructor().access(PRIVATE);

        MethodDefinition getTotalVariableWidthChunk = generateGetTotalVariableWidthChunk(definition, keyFields);
        MethodDefinition readFlatChunk = generateReadFlatChunk(definition, keyFields);
        MethodDefinition writeFlatChunk = generateWriteFlatChunk(definition, keyFields);
        MethodDefinition identicalChunkMethod = generateIdenticalChunkMethod(definition, keyFields);
        MethodDefinition hashBlockChunk = generateHashBlockChunk(definition, keyFields);
        MethodDefinition hashFlatChunk;
        if (singleChunkClass) {
            hashFlatChunk = generateHashFlatSingleChunk(definition, keyFields);
        }
        else {
            hashFlatChunk = generateHashFlatMultiChunk(definition, keyFields);
        }

        MethodHandles.Lookup lookup = HIDDEN_CLASS_DEFINER.defineClass(definition.build());
        return new ChunkClass(
                findStatic(lookup, getTotalVariableWidthChunk),
                findStatic(lookup, readFlatChunk),
                findStatic(lookup, writeFlatChunk),
                findStatic(lookup, identicalChunkMethod),
                findStatic(lookup, hashBlockChunk),
                findStatic(lookup, hashFlatChunk));
    }

    private static MethodHandle findStatic(MethodHandles.Lookup lookup, MethodDefinition method)
    {
        try {
            MethodType methodType = MethodType.fromMethodDescriptorString(method.methodType().descriptorString(), FlatHashStrategyCompiler.class.getClassLoader());
            return lookup.findStatic(lookup.lookupClass(), method.name(), methodType);
        }
        catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static void generateGetTotalVariableWidth(ClassDefinition definition, List<ChunkClass> chunkClasses)
    {
        Parameter blocks = arg("blocks", Block[].class);
        Parameter position = arg("position", int.class);
        MethodDefinition method = definition.method("getTotalVariableWidth", int.class, blocks, position)
                .access(PUBLIC);
        CodeBlock.Builder body = method.body();

        Variable variableWidth = body.declare("variableWidth", constantLong(0));
        for (ChunkClass chunkClass : chunkClasses) {
            body.append(variableWidth.set(variableWidth.add(boundMethodHandle(chunkClass.getTotalVariableWidth()).invoke(blocks, position))));
        }
        body.ret(invokeStatic(Math.class, "toIntExact", int.class, variableWidth));
    }

    private static MethodDefinition generateGetTotalVariableWidthChunk(ClassDefinition definition, List<KeyField> keyFields)
    {
        Parameter blocks = arg("blocks", Block[].class);
        Parameter position = arg("position", int.class);
        MethodDefinition method = definition.method("getTotalVariableWidth", long.class, blocks, position)
                .access(PUBLIC, STATIC);
        CodeBlock.Builder body = method.body();

        Variable variableWidth = body.declare("variableWidth", constantLong(0));

        for (KeyField keyField : keyFields) {
            Type type = keyField.type();
            if (type.isFlatVariableWidth()) {
                body.append(IfStatement.builder()
                        .condition(blocks.getElement(keyField.index()).invoke("isNull", boolean.class, position).not())
                        .then(block(variableWidth.set(variableWidth.add(
                                boundConstant(type, Type.class).invoke("getFlatVariableWidthSize", int.class, blocks.getElement(keyField.index()), position).cast(long.class)))))
                        .build());
            }
        }
        body.ret(variableWidth);
        return method;
    }

    private static void generateReadFlat(ClassDefinition definition, List<ChunkClass> chunkClasses)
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
        for (ChunkClass chunkClass : chunkClasses) {
            body.append(currentVariableOffset.set(boundMethodHandle(chunkClass.readFlatChunk()).invoke(fixedChunk, fixedOffset, variableChunk, currentVariableOffset, blockBuilders)));
        }
        body.ret();
    }

    private static MethodDefinition generateReadFlatChunk(ClassDefinition definition, List<KeyField> keyFields)
    {
        Parameter fixedChunk = arg("fixedChunk", byte[].class);
        Parameter fixedOffset = arg("fixedOffset", int.class);
        Parameter variableChunk = arg("variableChunk", byte[].class);
        Parameter variableOffset = arg("variableOffset", int.class);
        Parameter blockBuilders = arg("blockBuilders", BlockBuilder[].class);
        MethodDefinition method = definition.method("readFlat", int.class, fixedChunk, fixedOffset, variableChunk, variableOffset, blockBuilders)
                .access(PUBLIC, STATIC);
        CodeBlock.Builder body = method.body();
        Variable currentVariableOffset = body.declare("currentVariableOffset", variableOffset);

        for (KeyField keyField : keyFields) {
            CodeBlock.Builder readNonNull = blockBuilder()
                    .append(boundMethodHandle(keyField.readFlatMethod()).invoke(
                            fixedChunk,
                            fixedOffset.add(constantInt(keyField.fieldFixedOffset())),
                            variableChunk,
                            currentVariableOffset,
                            blockBuilders.getElement(keyField.index())));
            if (keyField.type().isFlatVariableWidth()) {
                // variableOffset += type.getFlatVariableWidthLength(fixedChunk, fixedOffset + fieldFixedOffset);
                readNonNull.append(currentVariableOffset.set(currentVariableOffset.add(
                        boundConstant(keyField.type(), Type.class).invoke(
                                "getFlatVariableWidthLength",
                                int.class,
                                fixedChunk,
                                fixedOffset.add(constantInt(keyField.fieldFixedOffset()))))));
            }
            body.append(IfStatement.builder()
                    .condition(fixedChunk.getElement(fixedOffset.add(constantInt(keyField.fieldIsNullOffset()))).cast(int.class).notEqual(constantInt(0)))
                    .then(block(blockBuilders.getElement(keyField.index()).invoke("appendNull", BlockBuilder.class)))
                    .otherwise(readNonNull.build())
                    .build());
        }
        body.ret(currentVariableOffset);
        return method;
    }

    private static void generateWriteFlat(ClassDefinition definition, List<ChunkClass> chunkClasses)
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
        for (ChunkClass chunkClass : chunkClasses) {
            body.append(currentVariableOffset.set(boundMethodHandle(chunkClass.writeFlatChunk()).invoke(blocks, position, fixedChunk, fixedOffset, variableChunk, currentVariableOffset)));
        }
        body.ret();
    }

    private static MethodDefinition generateWriteFlatChunk(ClassDefinition definition, List<KeyField> keyFields)
    {
        Parameter blocks = arg("blocks", Block[].class);
        Parameter position = arg("position", int.class);
        Parameter fixedChunk = arg("fixedChunk", byte[].class);
        Parameter fixedOffset = arg("fixedOffset", int.class);
        Parameter variableChunk = arg("variableChunk", byte[].class);
        Parameter variableOffset = arg("variableOffset", int.class);
        MethodDefinition method = definition.method("writeFlat", int.class, blocks, position, fixedChunk, fixedOffset, variableChunk, variableOffset)
                .access(PUBLIC, STATIC);
        CodeBlock.Builder body = method.body();
        Variable currentVariableOffset = body.declare("currentVariableOffset", variableOffset);
        for (KeyField keyField : keyFields) {
            CodeBlock.Builder writeNonNullFlat = blockBuilder()
                    .append(boundMethodHandle(keyField.writeFlatMethod()).invoke(
                            blocks.getElement(keyField.index()),
                            position,
                            fixedChunk,
                            fixedOffset.add(constantInt(keyField.fieldFixedOffset())),
                            variableChunk,
                            currentVariableOffset));
            if (keyField.type().isFlatVariableWidth()) {
                // variableOffset += type.getFlatVariableWidthLength(fixedChunk, fixedOffset + fieldFixedOffset);
                writeNonNullFlat.append(currentVariableOffset.set(currentVariableOffset.add(boundConstant(keyField.type(), Type.class).invoke(
                        "getFlatVariableWidthLength",
                        int.class,
                        fixedChunk,
                        fixedOffset.add(constantInt(keyField.fieldFixedOffset()))))));
            }
            body.append(IfStatement.builder()
                    .condition(blocks.getElement(keyField.index()).invoke("isNull", boolean.class, position))
                    .then(block(fixedChunk.setElement(fixedOffset.add(constantInt(keyField.fieldIsNullOffset())), constantInt(1).cast(byte.class))))
                    .otherwise(writeNonNullFlat.build())
                    .build());
        }
        body.ret(currentVariableOffset);
        return method;
    }

    private static void generateIdenticalMethod(ClassDefinition definition, List<ChunkClass> chunkClasses)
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
        for (ChunkClass chunkClass : chunkClasses) {
            // leftVariableChunkOffset = Chunk.valueIdentical(leftFixedChunk, leftFixedOffset, leftVariableChunk, leftVariableChunkOffset, rightBlocks, rightPosition);
            body.append(currentVariableChunkOffset.set(boundMethodHandle(chunkClass.identicalMethodChunk()).invoke(leftFixedChunk, leftFixedOffset, leftVariableChunk, currentVariableChunkOffset, rightBlocks, rightPosition)));
            // if (leftVariableChunkOffset < 0) {
            //    return false;
            // }
            body.append(IfStatement.builder()
                    .condition(currentVariableChunkOffset.lessThan(constantInt(0)))
                    .then(block(constantFalse().ret()))
                    .build());
        }
        body.ret(constantTrue());
    }

    private static MethodDefinition generateIdenticalChunkMethod(ClassDefinition definition, List<KeyField> keyFields)
    {
        Parameter leftFixedChunk = arg("leftFixedChunk", byte[].class);
        Parameter leftFixedOffset = arg("leftFixedOffset", int.class);
        Parameter leftVariableChunk = arg("leftVariableChunk", byte[].class);
        Parameter leftVariableChunkOffset = arg("leftVariableChunkOffset", int.class);
        Parameter rightBlocks = arg("rightBlocks", Block[].class);
        Parameter rightPosition = arg("rightPosition", int.class);
        MethodDefinition method = definition.method("valueIdentical", int.class, leftFixedChunk, leftFixedOffset, leftVariableChunk, leftVariableChunkOffset, rightBlocks, rightPosition)
                .access(PUBLIC, STATIC);
        CodeBlock.Builder body = method.body();
        Variable currentVariableChunkOffset = body.declare("currentVariableChunkOffset", leftVariableChunkOffset);
        // leftVariableChunkOffset = FlatHashStrategyCompiler.checkVariableWidthOffsetArgument(leftVariableChunkOffset)
        body.append(currentVariableChunkOffset.set(invokeStatic(FlatHashStrategyCompiler.class, "checkVariableWidthOffsetArgument", int.class, currentVariableChunkOffset)));

        for (KeyField keyField : keyFields) {
            // variable width identical methods take leftVariableChunk and leftVariableChunkOffset arguments, while
            // fixed width types omit those arguments entirely. Variable width methods return -1 for false, otherwise
            // they return the current variableWidthOffset which will be >= 0
            if (keyField.type().isFlatVariableWidth()) {
                MethodDefinition identicalMethod = generateVariableWidthIdenticalMethod(definition, keyField);
                // leftVariableChunkOffset = identicalMethod(leftFixedChunk, leftFixedOffset, leftVariableChunk, leftVariableChunkOffset, rightBlocks[index], rightPosition)
                body.append(currentVariableChunkOffset.set(invokeStatic(identicalMethod, leftFixedChunk, leftFixedOffset, leftVariableChunk, currentVariableChunkOffset, rightBlocks.getElement(keyField.index()), rightPosition)));
                // if (leftVariableChunkOffset < 0) {
                //    return -1;
                // }
                body.append(IfStatement.builder()
                        .condition(currentVariableChunkOffset.lessThan(constantInt(0)))
                        .then(block(constantInt(-1).ret()))
                        .build());
            }
            else {
                MethodDefinition identicalMethod = generateFixedWidthIdenticalMethod(definition, keyField);
                // if (!identicalMethod(leftFixedChunk, leftFixedOffset, rightBlocks[index], rightPosition)) {
                //   return -1;
                // }
                body.append(IfStatement.builder()
                        .condition(invokeStatic(identicalMethod, leftFixedChunk, leftFixedOffset, rightBlocks.getElement(keyField.index()), rightPosition))
                        .otherwise(block(constantInt(-1).ret()))
                        .build());
            }
        }
        body.ret(currentVariableChunkOffset);
        return method;
    }

    private static MethodDefinition generateFixedWidthIdenticalMethod(ClassDefinition definition, KeyField keyField)
    {
        checkArgument(!keyField.type().isFlatVariableWidth(), "type is not fixed width");

        Parameter leftFixedChunk = arg("leftFixedChunk", byte[].class);
        Parameter leftFixedOffset = arg("leftFixedOffset", int.class);
        Parameter rightBlock = arg("rightBlock", Block.class);
        Parameter rightPosition = arg("rightPosition", int.class);
        MethodDefinition method = definition.method("valueIdentical" + keyField.index(), boolean.class, leftFixedChunk, leftFixedOffset, rightBlock, rightPosition)
                .access(PUBLIC, STATIC);
        CodeBlock.Builder body = method.body();

        Variable leftIsNull = body.declare("leftIsNull", leftFixedChunk.getElement(leftFixedOffset.add(constantInt(keyField.fieldIsNullOffset()))).cast(int.class).notEqual(constantInt(0)));
        Variable rightIsNull = body.declare("rightIsNull", rightBlock.invoke("isNull", boolean.class, rightPosition));

        // if (leftIsNull) {
        //     return rightIsNull;
        // }
        body.append(IfStatement.builder()
                .condition(leftIsNull)
                .then(block(rightIsNull.ret()))
                .build());

        // if (rightIsNull) {
        //     return false;
        // }
        body.append(IfStatement.builder()
                .condition(rightIsNull)
                .then(block(constantFalse().ret()))
                .build());

        body.ret(boundMethodHandle(keyField.identicalFlatBlockMethod()).invoke(
                leftFixedChunk,
                leftFixedOffset.add(constantInt(keyField.fieldFixedOffset())),
                constantNull(byte[].class),
                constantInt(0),
                rightBlock,
                rightPosition));
        return method;
    }

    private static MethodDefinition generateVariableWidthIdenticalMethod(ClassDefinition definition, KeyField keyField)
    {
        checkArgument(keyField.type().isFlatVariableWidth(), "type is not variable width");

        Parameter leftFixedChunk = arg("leftFixedChunk", byte[].class);
        Parameter leftFixedOffset = arg("leftFixedOffset", int.class);
        Parameter leftVariableChunk = arg("leftVariableChunk", byte[].class);
        Parameter leftVariableChunkOffset = arg("leftVariableChunkOffset", int.class);
        Parameter rightBlock = arg("rightBlock", Block.class);
        Parameter rightPosition = arg("rightPosition", int.class);
        MethodDefinition method = definition.method("valueIdentical" + keyField.index(), int.class, leftFixedChunk, leftFixedOffset, leftVariableChunk, leftVariableChunkOffset, rightBlock, rightPosition)
                .access(PUBLIC, STATIC);
        CodeBlock.Builder body = method.body();

        Variable leftIsNull = body.declare("leftIsNull", leftFixedChunk.getElement(leftFixedOffset.add(constantInt(keyField.fieldIsNullOffset()))).cast(int.class).notEqual(constantInt(0)));
        Variable rightIsNull = body.declare("rightIsNull", rightBlock.invoke("isNull", boolean.class, rightPosition));

        // if (leftIsNull) {
        //    return rightIsNull ? leftVariableChunkOffset : -1;
        // }
        body.append(IfStatement.builder()
                .condition(leftIsNull)
                .then(block(inlineIf(rightIsNull, leftVariableChunkOffset, constantInt(-1)).ret()))
                .build());

        // if (rightIsNull) {
        //     return -1;
        // }
        body.append(IfStatement.builder()
                .condition(rightIsNull)
                .then(block(constantInt(-1).ret()))
                .build());

        // if (identical(leftFixedChunk, leftFixedOffset + fieldFixedOffset, leftVariableChunk, leftVariableOffset, rightBlock, rightPosition)) {
        //   return leftVariableOffset + type.getFlatVariableWidthLength(leftFixedChunk, leftFixedOffset + fieldFixedOffset);
        // }
        // else {
        //   return -1;
        // }
        body.append(IfStatement.builder().condition(boundMethodHandle(keyField.identicalFlatBlockMethod()).invoke(
                        leftFixedChunk,
                        leftFixedOffset.add(constantInt(keyField.fieldFixedOffset())),
                        leftVariableChunk,
                        leftVariableChunkOffset,
                        rightBlock,
                        rightPosition))
                .then(block(leftVariableChunkOffset.add(boundConstant(keyField.type(), Type.class).invoke(
                        "getFlatVariableWidthLength",
                        int.class,
                        leftFixedChunk,
                        leftFixedOffset.add(constantInt(keyField.fieldFixedOffset())))).ret()))
                .otherwise(block(constantInt(-1).ret()))
                .build());
        return method;
    }

    private static void generateHashBlock(ClassDefinition definition, List<ChunkClass> chunkClasses)
    {
        Parameter blocks = arg("blocks", Block[].class);
        Parameter position = arg("position", int.class);
        MethodDefinition method = definition.method("hash", long.class, blocks, position)
                .access(PUBLIC);
        CodeBlock.Builder body = method.body();

        Variable result = body.declare("result", constantLong(INITIAL_HASH_VALUE));
        for (ChunkClass chunkClass : chunkClasses) {
            body.append(result.set(boundMethodHandle(chunkClass.hashBlockChunk()).invoke(blocks, position, result)));
        }
        body.ret(result);
    }

    private static MethodDefinition generateHashBlockChunk(ClassDefinition definition, List<KeyField> keyFields)
    {
        Parameter blocks = arg("blocks", Block[].class);
        Parameter position = arg("position", int.class);
        Parameter seed = arg("seed", long.class);
        MethodDefinition method = definition.method("hashBlocks", long.class, blocks, position, seed)
                .access(PUBLIC, STATIC);
        CodeBlock.Builder body = method.body();

        Variable result = body.declare("result", seed);
        Variable hash = body.declare(long.class, "hash");
        Variable block = body.declare(Block.class, "block");

        for (KeyField keyField : keyFields) {
            body.append(block.set(blocks.getElement(keyField.index())));
            body.append(IfStatement.builder()
                    .condition(block.invoke("isNull", boolean.class, position))
                    .then(block(hash.set(constantLong(NULL_HASH_CODE))))
                    .otherwise(block(hash.set(boundMethodHandle(keyField.hashBlockMethod()).invoke(block, position))))
                    .build());
            body.append(result.set(invokeStatic(CombineHashFunction.class, "getHash", long.class, result, hash)));
        }
        body.ret(result);
        return method;
    }

    private static void generateHashFlat(ClassDefinition definition, List<ChunkClass> chunkClasses, boolean singleChunkClass)
    {
        Parameter fixedChunk = arg("fixedChunk", byte[].class);
        Parameter fixedOffset = arg("fixedOffset", int.class);
        Parameter variableChunk = arg("variableChunk", byte[].class);
        Parameter variableChunkOffset = arg("variableChunkOffset", int.class);
        MethodDefinition method = definition.method("hash", long.class, fixedChunk, fixedOffset, variableChunk, variableChunkOffset)
                .access(PUBLIC);
        CodeBlock.Builder body = method.body();

        if (singleChunkClass) {
            ChunkClass chunkClass = chunkClasses.getFirst();
            // single chunk implementation takes variableChunkOffset directly
            body.ret(boundMethodHandle(chunkClass.hashFlatChunk()).invoke(fixedChunk, fixedOffset, variableChunk, variableChunkOffset, constantLong(INITIAL_HASH_VALUE)));
        }
        else {
            // multi chunk implementation must pass variableChunkOffset as a MutableVariableWidthOffset to propagate the
            // value between chunk class method calls
            Variable result = body.declare("result", constantLong(INITIAL_HASH_VALUE));
            Variable mutableVariableWidthOffset = body.declare("mutableOffset", newInstance(MutableVariableWidthOffset.class, variableChunkOffset));
            for (ChunkClass chunkClass : chunkClasses) {
                body.append(result.set(boundMethodHandle(chunkClass.hashFlatChunk()).invoke(fixedChunk, fixedOffset, variableChunk, mutableVariableWidthOffset, result)));
            }
            body.ret(result);
        }
    }

    private static MethodDefinition generateHashFlatSingleChunk(ClassDefinition definition, List<KeyField> keyFields)
    {
        Parameter fixedChunk = arg("fixedChunk", byte[].class);
        Parameter fixedOffset = arg("fixedOffset", int.class);
        Parameter variableChunk = arg("variableChunk", byte[].class);
        Parameter variableChunkOffset = arg("variableChunkOffset", int.class);
        Parameter seed = arg("seed", long.class);
        MethodDefinition method = definition.method("hashFlat", long.class, fixedChunk, fixedOffset, variableChunk, variableChunkOffset, seed)
                .access(PUBLIC, STATIC);
        CodeBlock.Builder body = method.body();

        Variable result = body.declare("result", seed);
        Variable hash = body.declare(long.class, "hash");
        Variable currentVariableChunkOffset = body.declare("currentVariableChunkOffset", variableChunkOffset);

        for (KeyField keyField : keyFields) {
            CodeBlock.Builder hashNonNull = blockBuilder().append(hash.set(boundMethodHandle(keyField.hashFlatMethod()).invoke(
                    fixedChunk,
                    fixedOffset.add(constantInt(keyField.fieldFixedOffset())),
                    variableChunk,
                    currentVariableChunkOffset)));
            if (keyField.type().isFlatVariableWidth()) {
                // variableChunkOffset += type.getFlatVariableWidthLength(fixedChunk, fixedOffset + fieldFixedOffset);
                hashNonNull.append(
                        currentVariableChunkOffset.set(currentVariableChunkOffset.add(boundConstant(keyField.type(), Type.class).invoke(
                                "getFlatVariableWidthLength",
                                int.class,
                                fixedChunk,
                                fixedOffset.add(constantInt(keyField.fieldFixedOffset()))))));
            }
            body.append(IfStatement.builder()
                    .condition(fixedChunk.getElement(fixedOffset.add(constantInt(keyField.fieldIsNullOffset()))).cast(int.class).notEqual(constantInt(0)))
                    .then(block(hash.set(constantLong(NULL_HASH_CODE))))
                    .otherwise(hashNonNull.build())
                    .build());
            body.append(result.set(invokeStatic(CombineHashFunction.class, "getHash", long.class, result, hash)));
        }
        body.ret(result);
        return method;
    }

    private static MethodDefinition generateHashFlatMultiChunk(ClassDefinition definition, List<KeyField> keyFields)
    {
        Parameter fixedChunk = arg("fixedChunk", byte[].class);
        Parameter fixedOffset = arg("fixedOffset", int.class);
        Parameter variableChunk = arg("variableChunk", byte[].class);
        Parameter mutableVariableChunkOffset = arg("mutableVariableChunkOffset", MutableVariableWidthOffset.class);
        Parameter seed = arg("seed", long.class);
        MethodDefinition method = definition.method("hashFlat", long.class, fixedChunk, fixedOffset, variableChunk, mutableVariableChunkOffset, seed)
                .access(PUBLIC, STATIC);
        CodeBlock.Builder body = method.body();

        Variable result = body.declare("result", seed);
        Variable hash = body.declare(long.class, "hash");

        for (KeyField keyField : keyFields) {
            BytecodeExpression variableWidthOffset;
            if (keyField.type().isFlatVariableWidth()) {
                // mutableVariableChunkOffset.getAndAdd(type.getFlatVariableWidthLength(fixedChunk, fixedOffset + fieldFixedOffset))
                variableWidthOffset = mutableVariableChunkOffset.invoke(
                        "getAndAdd",
                        int.class,
                        boundConstant(keyField.type(), Type.class).invoke(
                                "getFlatVariableWidthLength",
                                int.class,
                                fixedChunk,
                                fixedOffset.add(constantInt(keyField.fieldFixedOffset()))));
            }
            else {
                variableWidthOffset = constantInt(0);
            }
            body.append(IfStatement.builder()
                    .condition(fixedChunk.getElement(fixedOffset.add(constantInt(keyField.fieldIsNullOffset()))).cast(int.class).notEqual(constantInt(0)))
                    .then(block(hash.set(constantLong(NULL_HASH_CODE))))
                    .otherwise(block(hash.set(boundMethodHandle(keyField.hashFlatMethod()).invoke(
                            fixedChunk,
                            fixedOffset.add(constantInt(keyField.fieldFixedOffset())),
                            variableChunk,
                            variableWidthOffset))))
                    .build());
            body.append(result.set(invokeStatic(CombineHashFunction.class, "getHash", long.class, result, hash)));
        }
        body.ret(result);
        return method;
    }

    @UsedByGeneratedCode
    public static final class MutableVariableWidthOffset
    {
        private int offset;

        public MutableVariableWidthOffset(int offset)
        {
            this.offset = offset;
        }

        public int getAndAdd(int length)
        {
            int offset = this.offset;
            this.offset += length;
            return offset;
        }
    }

    @UsedByGeneratedCode
    public static int checkVariableWidthOffsetArgument(int variableWidthOffset)
    {
        if (variableWidthOffset < 0) {
            throw new IllegalStateException("variableWidthOffset must be >= 0, found: " + variableWidthOffset);
        }
        return variableWidthOffset;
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

    private record ChunkClass(
            MethodHandle getTotalVariableWidth,
            MethodHandle readFlatChunk,
            MethodHandle writeFlatChunk,
            MethodHandle identicalMethodChunk,
            MethodHandle hashBlockChunk,
            MethodHandle hashFlatChunk) {}
}
