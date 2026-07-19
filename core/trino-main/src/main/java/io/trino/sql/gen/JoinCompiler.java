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

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Throwables;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.collect.ImmutableList;
import com.google.inject.Inject;
import io.airlift.bytecode.DynamicClassLoader;
import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.ClassCompiler;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.CompilationException;
import io.airlift.classfile.FieldDefinition;
import io.airlift.classfile.HiddenClassDefiner;
import io.airlift.classfile.IfStatement;
import io.airlift.classfile.MethodDefinition;
import io.airlift.classfile.Parameter;
import io.airlift.classfile.Variable;
import io.airlift.slice.SizeOf;
import io.trino.Session;
import io.trino.annotation.UsedByGeneratedCode;
import io.trino.cache.CacheStatsMBean;
import io.trino.cache.NonEvictableLoadingCache;
import io.trino.operator.HashArraySizeSupplier;
import io.trino.operator.PagesHashStrategy;
import io.trino.operator.join.BigintPagesHash;
import io.trino.operator.join.DefaultPagesHash;
import io.trino.operator.join.JoinHash;
import io.trino.operator.join.JoinHashSupplier;
import io.trino.operator.join.LookupSourceSupplier;
import io.trino.operator.join.PagesHash;
import io.trino.operator.join.nonspilling.PartitionedLookupSource;
import io.trino.spi.Page;
import io.trino.spi.PageBuilder;
import io.trino.spi.TrinoException;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.block.ValueBlock;
import io.trino.spi.type.Type;
import io.trino.spi.type.TypeOperators;
import io.trino.sql.gen.JoinFilterFunctionCompiler.JoinFilterFunctionFactory;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.weakref.jmx.Managed;
import org.weakref.jmx.Nested;

import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.stream.IntStream;

import static com.google.common.base.Throwables.getCausalChain;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static io.airlift.classfile.BytecodeExpressions.boundMethodHandle;
import static io.airlift.classfile.BytecodeExpressions.constantBoolean;
import static io.airlift.classfile.BytecodeExpressions.constantClass;
import static io.airlift.classfile.BytecodeExpressions.constantFalse;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantLong;
import static io.airlift.classfile.BytecodeExpressions.getStatic;
import static io.airlift.classfile.BytecodeExpressions.invokeStatic;
import static io.airlift.classfile.BytecodeExpressions.newInstance;
import static io.airlift.classfile.BytecodeExpressions.setStatic;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.CodeBlock.blockBuilder;
import static io.airlift.classfile.Parameter.arg;
import static io.trino.cache.SafeCaches.buildNonEvictableCache;
import static io.trino.operator.join.JoinUtils.getSingleBigintJoinChannel;
import static io.trino.spi.StandardErrorCode.COMPILER_ERROR;
import static io.trino.spi.StandardErrorCode.QUERY_EXCEEDED_COMPILER_LIMIT;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.BLOCK_POSITION;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.BLOCK_POSITION_NOT_NULL;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.DEFAULT_ON_NULL;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.FAIL_ON_NULL;
import static io.trino.spi.function.InvocationConvention.simpleConvention;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.lang.reflect.AccessFlag.STATIC;
import static java.util.Objects.requireNonNull;

public class JoinCompiler
{
    private static final HiddenClassDefiner HIDDEN_CLASS_DEFINER = HiddenClassDefiner.builder(MethodHandles.lookup()).build();

    private final TypeOperators typeOperators;
    private final boolean enableSingleChannelBigintLookupSource;

    private final NonEvictableLoadingCache<CacheKey, LookupSourceSupplierFactory> lookupSourceFactories = buildNonEvictableCache(
            CacheBuilder.newBuilder()
                    .recordStats()
                    .maximumSize(1000),
            CacheLoader.from(key ->
                    internalCompileLookupSourceFactory(key.getTypes(), key.getOutputChannels(), key.getJoinChannels(), key.getSortChannel())));

    private final NonEvictableLoadingCache<CacheKey, Class<? extends PagesHashStrategy>> hashStrategies = buildNonEvictableCache(
            CacheBuilder.newBuilder()
                    .recordStats()
                    .maximumSize(1000),
            CacheLoader.from(key ->
                    internalCompileHashStrategy(key.getTypes(), key.getOutputChannels(), key.getJoinChannels(), key.getSortChannel())));

    @Inject
    public JoinCompiler(TypeOperators typeOperators)
    {
        this(typeOperators, true);
    }

    @VisibleForTesting
    public JoinCompiler(TypeOperators typeOperators, boolean enableSingleChannelBigintLookupSource)
    {
        this.typeOperators = requireNonNull(typeOperators, "typeOperators is null");
        this.enableSingleChannelBigintLookupSource = enableSingleChannelBigintLookupSource;
    }

    @Managed
    @Nested
    public CacheStatsMBean getLookupSourceStats()
    {
        return new CacheStatsMBean(lookupSourceFactories);
    }

    @Managed
    @Nested
    public CacheStatsMBean getHashStrategiesStats()
    {
        return new CacheStatsMBean(hashStrategies);
    }

    public LookupSourceSupplierFactory compileLookupSourceFactory(List<? extends Type> types, List<Integer> joinChannels, OptionalInt sortChannel, Optional<List<Integer>> outputChannels)
    {
        try {
            return lookupSourceFactories.getUnchecked(new CacheKey(
                    types,
                    outputChannels.orElseGet(() -> rangeList(types.size())),
                    joinChannels,
                    sortChannel));
        }
        catch (RuntimeException e) {
            throw convertCompilationException(e);
        }
    }

    public PagesHashStrategyFactory compilePagesHashStrategyFactory(List<Type> types, List<Integer> joinChannels)
    {
        return compilePagesHashStrategyFactory(types, joinChannels, Optional.empty());
    }

    public PagesHashStrategyFactory compilePagesHashStrategyFactory(List<Type> types, List<Integer> joinChannels, Optional<List<Integer>> outputChannels)
    {
        requireNonNull(types, "types is null");
        requireNonNull(joinChannels, "joinChannels is null");
        requireNonNull(outputChannels, "outputChannels is null");

        try {
            return new PagesHashStrategyFactory(hashStrategies.getUnchecked(new CacheKey(
                    types,
                    outputChannels.orElseGet(() -> rangeList(types.size())),
                    joinChannels,
                    OptionalInt.empty())));
        }
        catch (RuntimeException e) {
            throw convertCompilationException(e);
        }
    }

    private List<Integer> rangeList(int endExclusive)
    {
        return IntStream.range(0, endExclusive)
                .boxed()
                .collect(toImmutableList());
    }

    private LookupSourceSupplierFactory internalCompileLookupSourceFactory(List<Type> types, List<Integer> outputChannels, List<Integer> joinChannels, OptionalInt sortChannel)
    {
        Class<? extends PagesHashStrategy> pagesHashStrategyClass = hashStrategies.getUnchecked(new CacheKey(types, outputChannels, joinChannels, sortChannel));

        OptionalInt singleBigintJoinChannel = OptionalInt.empty();
        if (enableSingleChannelBigintLookupSource) {
            singleBigintJoinChannel = getSingleBigintJoinChannel(joinChannels, types);
        }

        Class<? extends LookupSourceSupplier> joinHashSupplierClass = IsolatedClass.isolateClass(
                new DynamicClassLoader(getClass().getClassLoader()),
                LookupSourceSupplier.class,
                JoinHashSupplier.class,
                JoinHash.class,
                PagesHash.class,
                BigintPagesHash.class,
                DefaultPagesHash.class,
                PartitionedLookupSource.class);
        return new LookupSourceSupplierFactory(joinHashSupplierClass, new PagesHashStrategyFactory(pagesHashStrategyClass), singleBigintJoinChannel);
    }

    private static FieldDefinition generateInstanceSize(ClassDefinition definition)
    {
        // Store instance size in static field
        FieldDefinition instanceSize = definition.field("INSTANCE_SIZE", long.class).access(PRIVATE, STATIC, FINAL).build();
        definition.classInitializer()
                .body()
                .append(setStatic(instanceSize, invokeStatic(SizeOf.class, "instanceSize", int.class, constantClass(definition.type())).cast(long.class)));
        return instanceSize;
    }

    private Class<? extends PagesHashStrategy> internalCompileHashStrategy(List<Type> types, List<Integer> outputChannels, List<Integer> joinChannels, OptionalInt sortChannel)
    {
        ClassDefinition classDefinition = ClassDefinition.define(ClassDesc.of(JoinCompiler.class.getPackageName() + ".GeneratedPagesHashStrategy"))
                .access(PUBLIC, FINAL)
                .addInterface(PagesHashStrategy.class);

        FieldDefinition instanceSizeField = generateInstanceSize(classDefinition);
        FieldDefinition sizeField = classDefinition.field("size", long.class).access(PRIVATE, FINAL).build();
        List<FieldDefinition> channelFields = new ArrayList<>();
        for (int i = 0; i < types.size(); i++) {
            FieldDefinition channelField = classDefinition.field("channel_" + i, List.class).access(PRIVATE, FINAL).build();
            channelFields.add(channelField);
        }
        List<Type> joinChannelTypes = new ArrayList<>();
        List<FieldDefinition> joinChannelFields = new ArrayList<>();
        for (int i = 0; i < joinChannels.size(); i++) {
            joinChannelTypes.add(types.get(joinChannels.get(i)));
            FieldDefinition channelField = classDefinition.field("joinChannel_" + i, List.class).access(PRIVATE, FINAL).build();
            joinChannelFields.add(channelField);
        }

        generateConstructor(classDefinition, joinChannels, sizeField, instanceSizeField, channelFields, joinChannelFields);
        generateGetChannelCountMethod(classDefinition, outputChannels.size());
        generateGetSizeInBytesMethod(classDefinition, sizeField);
        generateAppendToMethod(classDefinition, outputChannels, channelFields);
        generateHashPositionMethod(classDefinition, joinChannelTypes, joinChannelFields);
        generateHashRowMethod(classDefinition, joinChannelTypes);
        generateRowIdenticalToRowMethod(classDefinition, joinChannelTypes);
        generatePositionEqualsRowMethod(classDefinition, joinChannelTypes, joinChannelFields);
        generatePositionIdenticalRowMethod(classDefinition, joinChannelTypes, joinChannelFields);
        generatePositionIdenticalToRowWithPageMethod(classDefinition, joinChannelTypes, joinChannelFields);
        generatePositionEqualsPositionMethod(classDefinition, joinChannelTypes, joinChannelFields);
        generatePositionIdenticalToPositionMethod(classDefinition, joinChannelTypes, joinChannelFields);
        generateIsPositionNull(classDefinition, joinChannelFields);
        generateCompareSortChannelPositionsMethod(classDefinition, types, channelFields, sortChannel);
        generateIsSortChannelPositionNull(classDefinition, channelFields, sortChannel);

        try {
            return HIDDEN_CLASS_DEFINER.defineUnit(
                            ClassCompiler.forTarget(HIDDEN_CLASS_DEFINER.compilationTarget()).compileUnit(classDefinition.build()))
                    .primaryClass(PagesHashStrategy.class);
        }
        catch (RuntimeException e) {
            Throwable rootCause = Throwables.getRootCause(e);
            if (rootCause instanceof IllegalArgumentException && rootCause.getMessage() != null && rootCause.getMessage().startsWith("Code length ")) {
                throw new TrinoException(QUERY_EXCEEDED_COMPILER_LIMIT, "Query exceeded maximum method size.", e);
            }
            throw e;
        }
    }

    private static void generateConstructor(
            ClassDefinition classDefinition,
            List<Integer> joinChannels,
            FieldDefinition sizeField,
            FieldDefinition instanceSizeField,
            List<FieldDefinition> channelFields,
            List<FieldDefinition> joinChannelFields)
    {
        Parameter channels = arg("channels", List.class);
        MethodDefinition constructorDefinition = classDefinition.constructor(channels).access(PUBLIC);
        CodeBlock.Builder constructor = constructorDefinition.body();
        Variable thisVariable = constructorDefinition.thisVariable();

        constructor.invokeSuperConstructor();
        constructor.append(thisVariable.setField(
                sizeField,
                invokeStatic(JoinCompiler.class, "computeRetainedSize", long.class, channels).add(getStatic(instanceSizeField))));

        for (int index = 0; index < channelFields.size(); index++) {
            BytecodeExpression channel = channels.invoke("get", Object.class, constantInt(index))
                    .cast(ObjectArrayList.class);

            constructor.append(thisVariable.setField(channelFields.get(index), channel));
        }

        for (int index = 0; index < joinChannelFields.size(); index++) {
            BytecodeExpression joinChannel = channels.invoke("get", Object.class, constantInt(joinChannels.get(index)))
                    .cast(List.class);

            constructor.append(thisVariable.setField(joinChannelFields.get(index), joinChannel));
        }
        constructor.ret();
    }

    private static void generateGetChannelCountMethod(ClassDefinition classDefinition, int outputChannelCount)
    {
        classDefinition.method("getChannelCount", int.class)
                .access(PUBLIC)
                .body()
                .ret(constantInt(outputChannelCount));
    }

    private static void generateGetSizeInBytesMethod(ClassDefinition classDefinition, FieldDefinition sizeField)
    {
        MethodDefinition method = classDefinition.method("getSizeInBytes", long.class).access(PUBLIC);
        method.body().ret(method.thisVariable().getField(sizeField));
    }

    private static void generateAppendToMethod(ClassDefinition classDefinition, List<Integer> outputChannels, List<FieldDefinition> channelFields)
    {
        Parameter blockIndex = arg("blockIndex", int.class);
        Parameter blockPosition = arg("blockPosition", int.class);
        Parameter pageBuilder = arg("pageBuilder", PageBuilder.class);
        Parameter outputChannelOffset = arg("outputChannelOffset", int.class);
        MethodDefinition appendToMethod = classDefinition.method("appendTo", void.class, blockIndex, blockPosition, pageBuilder, outputChannelOffset).access(PUBLIC);
        Variable thisVariable = appendToMethod.thisVariable();
        CodeBlock.Builder appendToBody = appendToMethod.body();

        int pageBuilderOutputChannel = 0;
        for (int outputChannel : outputChannels) {
            CodeBlock.Builder append = blockBuilder();
            Variable block = append.declare("block", thisVariable.getField(channelFields.get(outputChannel))
                    .invoke("get", Object.class, blockIndex)
                    .cast(Block.class));

            BytecodeExpression blockBuilderExpression = pageBuilder
                    .invoke("getBlockBuilder", BlockBuilder.class, outputChannelOffset.add(constantInt(pageBuilderOutputChannel)));
            append.append(blockBuilderExpression.invoke(
                    "append",
                    void.class,
                    block.invoke("getUnderlyingValueBlock", ValueBlock.class),
                    block.invoke("getUnderlyingValuePosition", int.class, blockPosition)));
            appendToBody.append(append.build());
            pageBuilderOutputChannel++;
        }
        appendToBody.ret();
    }

    private static void generateIsPositionNull(ClassDefinition classDefinition, List<FieldDefinition> joinChannelFields)
    {
        Parameter blockIndex = arg("blockIndex", int.class);
        Parameter blockPosition = arg("blockPosition", int.class);
        MethodDefinition isPositionNullMethod = classDefinition.method("isPositionNull", boolean.class, blockIndex, blockPosition).access(PUBLIC);

        for (FieldDefinition joinChannelField : joinChannelFields) {
            BytecodeExpression block = isPositionNullMethod
                    .thisVariable()
                    .getField(joinChannelField)
                    .invoke("get", Object.class, blockIndex)
                    .cast(Block.class);

            isPositionNullMethod.body().append(block(IfStatement.builder()
                    .condition(block.invoke("isNull", boolean.class, blockPosition))
                    .then(block(constantBoolean(true).ret()))
                    .build()));
        }

        isPositionNullMethod.body().ret(constantFalse());
    }

    private void generateHashPositionMethod(ClassDefinition classDefinition, List<Type> joinChannelTypes, List<FieldDefinition> joinChannelFields)
    {
        Parameter blockIndex = arg("blockIndex", int.class);
        Parameter blockPosition = arg("blockPosition", int.class);
        MethodDefinition method = classDefinition.method("hashPosition", long.class, blockIndex, blockPosition).access(PUBLIC);
        CodeBlock.Builder body = method.body();
        Variable result = body.declare("result", constantLong(0));

        for (int index = 0; index < joinChannelTypes.size(); index++) {
            CodeBlock.Builder field = blockBuilder();
            Variable block = field.declare("block", method
                    .thisVariable()
                    .getField(joinChannelFields.get(index))
                    .invoke("get", Object.class, blockIndex)
                    .cast(Block.class));
            field.append(result.set(result.multiply(constantLong(31)).add(typeHashCode(field, joinChannelTypes.get(index), block, blockPosition))));
            body.append(field.build());
        }
        body.ret(result);
    }

    private void generateHashRowMethod(ClassDefinition classDefinition, List<Type> joinChannelTypes)
    {
        Parameter position = arg("position", int.class);
        Parameter page = arg("blocks", Page.class);
        MethodDefinition method = classDefinition.method("hashRow", long.class, position, page).access(PUBLIC);
        CodeBlock.Builder body = method.body();
        Variable result = body.declare("result", constantLong(0));

        for (int index = 0; index < joinChannelTypes.size(); index++) {
            CodeBlock.Builder field = blockBuilder();
            Variable block = field.declare("block", page.invoke("getBlock", Block.class, constantInt(index)));
            field.append(result.set(result.multiply(constantLong(31)).add(typeHashCode(field, joinChannelTypes.get(index), block, position))));
            body.append(field.build());
        }
        body.ret(result);
    }

    private BytecodeExpression typeHashCode(CodeBlock.Builder body, Type type, BytecodeExpression block, BytecodeExpression position)
    {
        MethodHandle hashCodeOperator = typeOperators.getHashCodeOperator(type, simpleConvention(FAIL_ON_NULL, BLOCK_POSITION_NOT_NULL));
        Variable hash = body.declare(long.class, "hash");
        body.append(IfStatement.builder()
                .condition(block.invoke("isNull", boolean.class, position))
                .then(block(hash.set(constantLong(0))))
                .otherwise(block(hash.set(boundMethodHandle(hashCodeOperator).invoke(block, position))))
                .build());
        return hash;
    }

    private void generateRowIdenticalToRowMethod(
            ClassDefinition classDefinition,
            List<Type> joinChannelTypes)
    {
        Parameter leftPosition = arg("leftPosition", int.class);
        Parameter leftPage = arg("leftPage", Page.class);
        Parameter rightPosition = arg("rightPosition", int.class);
        Parameter rightPage = arg("rightPage", Page.class);
        MethodDefinition method = classDefinition.method("rowIdenticalToRow", boolean.class, leftPosition, leftPage, rightPosition, rightPage).access(PUBLIC);
        CodeBlock.Builder body = method.body();

        for (int index = 0; index < joinChannelTypes.size(); index++) {
            CodeBlock.Builder field = blockBuilder();
            BytecodeExpression identical = typeIdentical(
                    field,
                    joinChannelTypes.get(index),
                    leftPage.invoke("getBlock", Block.class, constantInt(index)),
                    leftPosition,
                    rightPage.invoke("getBlock", Block.class, constantInt(index)),
                    rightPosition);
            field.append(IfStatement.builder()
                    .condition(identical.not())
                    .then(block(constantFalse().ret()))
                    .build());
            body.append(field.build());
        }
        body.ret(constantBoolean(true));
    }

    private void generatePositionEqualsRowMethod(
            ClassDefinition classDefinition,
            List<Type> joinChannelTypes,
            List<FieldDefinition> joinChannelFields)
    {
        Parameter leftBlockIndex = arg("leftBlockIndex", int.class);
        Parameter leftBlockPosition = arg("leftBlockPosition", int.class);
        Parameter rightPosition = arg("rightPosition", int.class);
        Parameter rightPage = arg("rightPage", Page.class);
        MethodDefinition method = classDefinition.method("positionEqualsRowIgnoreNulls", boolean.class, leftBlockIndex, leftBlockPosition, rightPosition, rightPage).access(PUBLIC);
        CodeBlock.Builder body = method.body();

        for (int index = 0; index < joinChannelTypes.size(); index++) {
            CodeBlock.Builder field = blockBuilder();
            Variable leftBlock = field.declare("leftBlock", method.thisVariable()
                    .getField(joinChannelFields.get(index))
                    .invoke("get", Object.class, leftBlockIndex)
                    .cast(Block.class));
            Variable rightBlock = field.declare("rightBlock", rightPage.invoke("getBlock", Block.class, constantInt(index)));
            field.append(IfStatement.builder()
                    .condition(typeEqualsBothNotNull(joinChannelTypes.get(index), leftBlock, leftBlockPosition, rightBlock, rightPosition).not())
                    .then(block(constantFalse().ret()))
                    .build());
            body.append(field.build());
        }
        body.ret(constantBoolean(true));
    }

    private void generatePositionIdenticalRowMethod(
            ClassDefinition classDefinition,
            List<Type> joinChannelTypes,
            List<FieldDefinition> joinChannelFields)
    {
        Parameter leftBlockIndex = arg("leftBlockIndex", int.class);
        Parameter leftBlockPosition = arg("leftBlockPosition", int.class);
        Parameter rightPosition = arg("rightPosition", int.class);
        Parameter rightPage = arg("rightPage", Page.class);
        MethodDefinition method = classDefinition.method("positionIdenticalToRow", boolean.class, leftBlockIndex, leftBlockPosition, rightPosition, rightPage).access(PUBLIC);
        CodeBlock.Builder body = method.body();

        for (int index = 0; index < joinChannelTypes.size(); index++) {
            CodeBlock.Builder field = blockBuilder();
            BytecodeExpression identical = typeIdentical(
                    field,
                    joinChannelTypes.get(index),
                    method.thisVariable().getField(joinChannelFields.get(index)).invoke("get", Object.class, leftBlockIndex).cast(Block.class),
                    leftBlockPosition,
                    rightPage.invoke("getBlock", Block.class, constantInt(index)),
                    rightPosition);
            field.append(IfStatement.builder()
                    .condition(identical.not())
                    .then(block(constantFalse().ret()))
                    .build());
            body.append(field.build());
        }
        body.ret(constantBoolean(true));
    }

    private void generatePositionIdenticalToRowWithPageMethod(
            ClassDefinition classDefinition,
            List<Type> joinChannelTypes,
            List<FieldDefinition> joinChannelFields)
    {
        Parameter leftBlockIndex = arg("leftBlockIndex", int.class);
        Parameter leftBlockPosition = arg("leftBlockPosition", int.class);
        Parameter rightPosition = arg("rightPosition", int.class);
        Parameter page = arg("page", Page.class);
        Parameter rightChannels = arg("rightChannels", int[].class);

        MethodDefinition method = classDefinition.method("positionIdenticalToRow", boolean.class, leftBlockIndex, leftBlockPosition, rightPosition, page, rightChannels).access(PUBLIC);
        CodeBlock.Builder body = method.body();
        for (int index = 0; index < joinChannelTypes.size(); index++) {
            CodeBlock.Builder field = blockBuilder();
            BytecodeExpression identical = typeIdentical(
                    field,
                    joinChannelTypes.get(index),
                    method.thisVariable().getField(joinChannelFields.get(index)).invoke("get", Object.class, leftBlockIndex).cast(Block.class),
                    leftBlockPosition,
                    page.invoke("getBlock", Block.class, rightChannels.getElement(index)),
                    rightPosition);
            field.append(IfStatement.builder()
                    .condition(identical.not())
                    .then(block(constantFalse().ret()))
                    .build());
            body.append(field.build());
        }
        body.ret(constantBoolean(true));
    }

    private BytecodeExpression typeIdentical(
            CodeBlock.Builder body,
            Type type,
            BytecodeExpression leftBlock,
            BytecodeExpression leftBlockPosition,
            BytecodeExpression rightBlock,
            BytecodeExpression rightBlockPosition)
    {
        Variable leftBlockVariable = body.declare("leftBlock", leftBlock);
        Variable rightBlockVariable = body.declare("rightBlock", rightBlock);
        Variable leftNull = body.declare("leftNull", leftBlockVariable.invoke("isNull", boolean.class, leftBlockPosition));
        Variable rightNull = body.declare("rightNull", rightBlockVariable.invoke("isNull", boolean.class, rightBlockPosition));
        Variable identical = body.declare(boolean.class, "identical");
        body.append(IfStatement.builder()
                .condition(leftNull.or(rightNull))
                .then(block(identical.set(leftNull.and(rightNull))))
                .otherwise(block(identical.set(typeIdenticalIgnoreNulls(type, leftBlockVariable, leftBlockPosition, rightBlockVariable, rightBlockPosition))))
                .build());
        return identical;
    }

    // Both inputs are non-null here; the isNull guard in typeIdentical handles the null cases, so the
    // identical operator can skip its internal isNull checks.
    private BytecodeExpression typeIdenticalIgnoreNulls(
            Type type,
            BytecodeExpression leftBlock,
            BytecodeExpression leftBlockPosition,
            BytecodeExpression rightBlock,
            BytecodeExpression rightBlockPosition)
    {
        MethodHandle identicalOperator = typeOperators.getIdenticalOperator(type, simpleConvention(FAIL_ON_NULL, BLOCK_POSITION_NOT_NULL, BLOCK_POSITION_NOT_NULL));
        return boundMethodHandle(identicalOperator).invoke(leftBlock, leftBlockPosition, rightBlock, rightBlockPosition);
    }

    private void generatePositionEqualsPositionMethod(
            ClassDefinition classDefinition,
            List<Type> joinChannelTypes,
            List<FieldDefinition> joinChannelFields)
    {
        Parameter leftBlockIndex = arg("leftBlockIndex", int.class);
        Parameter leftBlockPosition = arg("leftBlockPosition", int.class);
        Parameter rightBlockIndex = arg("rightBlockIndex", int.class);
        Parameter rightBlockPosition = arg("rightBlockPosition", int.class);
        MethodDefinition method = classDefinition.method("positionEqualsPositionIgnoreNulls", boolean.class, leftBlockIndex, leftBlockPosition, rightBlockIndex, rightBlockPosition).access(PUBLIC);
        CodeBlock.Builder body = method.body();
        for (int index = 0; index < joinChannelTypes.size(); index++) {
            CodeBlock.Builder field = blockBuilder();
            Variable leftBlock = field.declare("leftBlock", method.thisVariable()
                    .getField(joinChannelFields.get(index))
                    .invoke("get", Object.class, leftBlockIndex)
                    .cast(Block.class));
            Variable rightBlock = field.declare("rightBlock", method.thisVariable()
                    .getField(joinChannelFields.get(index))
                    .invoke("get", Object.class, rightBlockIndex)
                    .cast(Block.class));
            field.append(IfStatement.builder()
                    .condition(typeEqualsBothNotNull(joinChannelTypes.get(index), leftBlock, leftBlockPosition, rightBlock, rightBlockPosition).not())
                    .then(block(constantFalse().ret()))
                    .build());
            body.append(field.build());
        }
        body.ret(constantBoolean(true));
    }

    private void generatePositionIdenticalToPositionMethod(
            ClassDefinition classDefinition,
            List<Type> joinChannelTypes,
            List<FieldDefinition> joinChannelFields)
    {
        Parameter leftBlockIndex = arg("leftBlockIndex", int.class);
        Parameter leftBlockPosition = arg("leftBlockPosition", int.class);
        Parameter rightBlockIndex = arg("rightBlockIndex", int.class);
        Parameter rightBlockPosition = arg("rightBlockPosition", int.class);
        MethodDefinition method = classDefinition.method("positionIdenticalToPosition", boolean.class, leftBlockIndex, leftBlockPosition, rightBlockIndex, rightBlockPosition).access(PUBLIC);
        CodeBlock.Builder body = method.body();
        for (int index = 0; index < joinChannelTypes.size(); index++) {
            CodeBlock.Builder field = blockBuilder();
            BytecodeExpression identical = typeIdentical(
                    field,
                    joinChannelTypes.get(index),
                    method.thisVariable().getField(joinChannelFields.get(index)).invoke("get", Object.class, leftBlockIndex).cast(Block.class),
                    leftBlockPosition,
                    method.thisVariable().getField(joinChannelFields.get(index)).invoke("get", Object.class, rightBlockIndex).cast(Block.class),
                    rightBlockPosition);
            field.append(IfStatement.builder()
                    .condition(identical.not())
                    .then(block(constantFalse().ret()))
                    .build());
            body.append(field.build());
        }
        body.ret(constantBoolean(true));
    }

    private void generateCompareSortChannelPositionsMethod(
            ClassDefinition classDefinition,
            List<Type> types,
            List<FieldDefinition> channelFields,
            OptionalInt sortChannel)
    {
        Parameter leftBlockIndex = arg("leftBlockIndex", int.class);
        Parameter leftBlockPosition = arg("leftBlockPosition", int.class);
        Parameter rightBlockIndex = arg("rightBlockIndex", int.class);
        Parameter rightBlockPosition = arg("rightBlockPosition", int.class);
        MethodDefinition compareMethod = classDefinition.method("compareSortChannelPositions", int.class, leftBlockIndex, leftBlockPosition, rightBlockIndex, rightBlockPosition).access(PUBLIC);

        if (sortChannel.isEmpty()) {
            compareMethod.body().throwObject(newInstance(UnsupportedOperationException.class));
            return;
        }

        Variable thisVariable = compareMethod.thisVariable();

        int index = sortChannel.orElseThrow();

        BytecodeExpression leftBlock = thisVariable
                .getField(channelFields.get(index))
                .invoke("get", Object.class, leftBlockIndex)
                .cast(Block.class);

        BytecodeExpression rightBlock = thisVariable
                .getField(channelFields.get(index))
                .invoke("get", Object.class, rightBlockIndex)
                .cast(Block.class);

        // choice of placing unordered values first or last does not matter for this code
        MethodHandle comparisonOperator = typeOperators.getComparisonUnorderedLastOperator(types.get(index), simpleConvention(FAIL_ON_NULL, BLOCK_POSITION, BLOCK_POSITION));
        compareMethod.body().ret(boundMethodHandle(comparisonOperator)
                .invoke(leftBlock, leftBlockPosition, rightBlock, rightBlockPosition)
                .cast(int.class));
    }

    private static void generateIsSortChannelPositionNull(
            ClassDefinition classDefinition,
            List<FieldDefinition> channelFields,
            OptionalInt sortChannel)
    {
        Parameter blockIndex = arg("blockIndex", int.class);
        Parameter blockPosition = arg("blockPosition", int.class);
        MethodDefinition isSortChannelPositionNullMethod = classDefinition.method("isSortChannelPositionNull", boolean.class, blockIndex, blockPosition).access(PUBLIC);

        if (sortChannel.isEmpty()) {
            isSortChannelPositionNullMethod.body().throwObject(newInstance(UnsupportedOperationException.class));
            return;
        }

        Variable thisVariable = isSortChannelPositionNullMethod.thisVariable();

        int index = sortChannel.orElseThrow();

        BytecodeExpression block = thisVariable
                .getField(channelFields.get(index))
                .invoke("get", Object.class, blockIndex)
                .cast(Block.class);

        isSortChannelPositionNullMethod.body().ret(block.invoke("isNull", boolean.class, blockPosition));
    }

    // Both inputs are non-null on every equi-join key, so the equal operator skips its internal isNull checks.
    // Callers guarantee this: DefaultPagesHash.indexPages skips null build positions, JoinProbe filters null
    // probe rows, IndexSnapshotBuilder skips null index keys.
    private BytecodeExpression typeEqualsBothNotNull(
            Type type,
            BytecodeExpression leftBlock,
            BytecodeExpression leftBlockPosition,
            BytecodeExpression rightBlock,
            BytecodeExpression rightBlockPosition)
    {
        MethodHandle equalOperator = typeOperators.getEqualOperator(type, simpleConvention(DEFAULT_ON_NULL, BLOCK_POSITION_NOT_NULL, BLOCK_POSITION_NOT_NULL));
        return boundMethodHandle(equalOperator).invoke(leftBlock, leftBlockPosition, rightBlock, rightBlockPosition);
    }

    private static RuntimeException convertCompilationException(RuntimeException e)
    {
        if (getCausalChain(e).stream().anyMatch(cause -> cause instanceof IllegalArgumentException exception && exception.getMessage() != null && exception.getMessage().startsWith("Code length "))) {
            return new TrinoException(
                    QUERY_EXCEEDED_COMPILER_LIMIT,
                    "Compiler failed. Possible reasons include: the query may have too many columns",
                    e);
        }
        if (getCausalChain(e).stream().anyMatch(CompilationException.class::isInstance)) {
            return new TrinoException(COMPILER_ERROR, e);
        }
        return e;
    }

    @UsedByGeneratedCode
    public static long computeRetainedSize(List<List<Block>> channels)
    {
        long result = 0;

        for (List<Block> channel : channels) {
            ObjectArrayList<Block> blocks = (ObjectArrayList<Block>) channel;
            result += SizeOf.sizeOf(blocks.elements());
            for (Block block : channel) {
                result += block.getRetainedSizeInBytes();
            }
        }

        return result;
    }

    public static class LookupSourceSupplierFactory
    {
        private final Constructor<? extends LookupSourceSupplier> constructor;
        private final PagesHashStrategyFactory pagesHashStrategyFactory;
        private final OptionalInt singleBigintJoinChannel;

        public LookupSourceSupplierFactory(Class<? extends LookupSourceSupplier> joinHashSupplierClass, PagesHashStrategyFactory pagesHashStrategyFactory, OptionalInt singleBigintJoinChannel)
        {
            this.pagesHashStrategyFactory = pagesHashStrategyFactory;
            try {
                constructor = joinHashSupplierClass.getConstructor(Session.class, PagesHashStrategy.class, LongArrayList.class, List.class, Optional.class, OptionalInt.class, List.class, HashArraySizeSupplier.class, OptionalInt.class);
            }
            catch (NoSuchMethodException e) {
                throw new RuntimeException(e);
            }
            this.singleBigintJoinChannel = requireNonNull(singleBigintJoinChannel, "singleBigintJoinChannel is null");
        }

        public LookupSourceSupplier createLookupSourceSupplier(
                Session session,
                LongArrayList addresses,
                List<ObjectArrayList<Block>> channels,
                Optional<JoinFilterFunctionFactory> filterFunctionFactory,
                OptionalInt sortChannel,
                List<JoinFilterFunctionFactory> searchFunctionFactories,
                HashArraySizeSupplier hashArraySizeSupplier)
        {
            PagesHashStrategy pagesHashStrategy = pagesHashStrategyFactory.createPagesHashStrategy(channels);
            try {
                return constructor.newInstance(session, pagesHashStrategy, addresses, channels, filterFunctionFactory, sortChannel, searchFunctionFactories, hashArraySizeSupplier, singleBigintJoinChannel);
            }
            catch (ReflectiveOperationException e) {
                throw new RuntimeException(e);
            }
        }
    }

    public static class PagesHashStrategyFactory
    {
        private final Constructor<? extends PagesHashStrategy> constructor;

        public PagesHashStrategyFactory(Class<? extends PagesHashStrategy> pagesHashStrategyClass)
        {
            try {
                constructor = pagesHashStrategyClass.getConstructor(List.class);
            }
            catch (NoSuchMethodException e) {
                throw new RuntimeException(e);
            }
        }

        public PagesHashStrategy createPagesHashStrategy(List<ObjectArrayList<Block>> channels)
        {
            try {
                return constructor.newInstance(channels);
            }
            catch (ReflectiveOperationException e) {
                throw new RuntimeException(e);
            }
        }
    }

    private static final class CacheKey
    {
        private final List<Type> types;
        private final List<Integer> outputChannels;
        private final List<Integer> joinChannels;
        private final OptionalInt sortChannel;

        private CacheKey(List<? extends Type> types, List<Integer> outputChannels, List<Integer> joinChannels, OptionalInt sortChannel)
        {
            this.types = ImmutableList.copyOf(requireNonNull(types, "types is null"));
            this.outputChannels = ImmutableList.copyOf(requireNonNull(outputChannels, "outputChannels is null"));
            this.joinChannels = ImmutableList.copyOf(requireNonNull(joinChannels, "joinChannels is null"));
            this.sortChannel = requireNonNull(sortChannel, "sortChannel is null");
        }

        private List<Type> getTypes()
        {
            return types;
        }

        private List<Integer> getOutputChannels()
        {
            return outputChannels;
        }

        private List<Integer> getJoinChannels()
        {
            return joinChannels;
        }

        private OptionalInt getSortChannel()
        {
            return sortChannel;
        }

        @Override
        public int hashCode()
        {
            return Objects.hash(types, outputChannels, joinChannels, sortChannel);
        }

        @Override
        public boolean equals(Object obj)
        {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof CacheKey other)) {
                return false;
            }
            return Objects.equals(this.types, other.types) &&
                    Objects.equals(this.outputChannels, other.outputChannels) &&
                    Objects.equals(this.joinChannels, other.joinChannels) &&
                    Objects.equals(this.sortChannel, other.sortChannel);
        }
    }
}
