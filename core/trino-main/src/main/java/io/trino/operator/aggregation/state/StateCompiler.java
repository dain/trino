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
package io.trino.operator.aggregation.state;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Ordering;
import io.airlift.classfile.BoundMethodHandle;
import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.ClassCompiler;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.CompiledClass;
import io.airlift.classfile.FieldDefinition;
import io.airlift.classfile.HiddenClassDefiner;
import io.airlift.classfile.IfStatement;
import io.airlift.classfile.MethodDefinition;
import io.airlift.classfile.Parameter;
import io.airlift.classfile.StandardClassDefiner;
import io.airlift.classfile.Statement;
import io.airlift.classfile.Variable;
import io.airlift.slice.SizeOf;
import io.airlift.slice.Slice;
import io.trino.array.BlockBigArray;
import io.trino.array.BooleanBigArray;
import io.trino.array.ByteBigArray;
import io.trino.array.DoubleBigArray;
import io.trino.array.IntBigArray;
import io.trino.array.LongBigArray;
import io.trino.array.ObjectBigArray;
import io.trino.array.SliceBigArray;
import io.trino.array.SqlMapBigArray;
import io.trino.array.SqlRowBigArray;
import io.trino.server.PluginClassLoader;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.block.RowBlockBuilder;
import io.trino.spi.block.RowValueBuilder;
import io.trino.spi.block.SqlMap;
import io.trino.spi.block.SqlRow;
import io.trino.spi.function.AccumulatorState;
import io.trino.spi.function.AccumulatorStateFactory;
import io.trino.spi.function.AccumulatorStateMetadata;
import io.trino.spi.function.AccumulatorStateSerializer;
import io.trino.spi.function.GroupedAccumulatorState;
import io.trino.spi.function.InOut;
import io.trino.spi.function.InternalDataAccessor;
import io.trino.spi.type.RowType;
import io.trino.spi.type.TrinoNumber;
import io.trino.spi.type.Type;

import java.lang.annotation.Annotation;
import java.lang.constant.ClassDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.DynamicCallSiteDesc;
import java.lang.constant.MethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Function;

import static com.google.common.base.CaseFormat.LOWER_CAMEL;
import static com.google.common.base.CaseFormat.UPPER_CAMEL;
import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.Iterables.getOnlyElement;
import static io.airlift.classfile.BytecodeExpressions.boundConstant;
import static io.airlift.classfile.BytecodeExpressions.boundMethodHandle;
import static io.airlift.classfile.BytecodeExpressions.constantBoolean;
import static io.airlift.classfile.BytecodeExpressions.constantClass;
import static io.airlift.classfile.BytecodeExpressions.constantFalse;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantLong;
import static io.airlift.classfile.BytecodeExpressions.constantNull;
import static io.airlift.classfile.BytecodeExpressions.constantNumber;
import static io.airlift.classfile.BytecodeExpressions.constantString;
import static io.airlift.classfile.BytecodeExpressions.constantTrue;
import static io.airlift.classfile.BytecodeExpressions.defaultValue;
import static io.airlift.classfile.BytecodeExpressions.getStatic;
import static io.airlift.classfile.BytecodeExpressions.invokeDynamic;
import static io.airlift.classfile.BytecodeExpressions.invokeStatic;
import static io.airlift.classfile.BytecodeExpressions.newInstance;
import static io.airlift.classfile.BytecodeExpressions.setStatic;
import static io.airlift.classfile.DescriptorUtils.classDesc;
import static io.airlift.classfile.Parameter.arg;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.NumberType.NUMBER;
import static io.trino.spi.type.TinyintType.TINYINT;
import static io.trino.spi.type.VarbinaryType.VARBINARY;
import static io.trino.type.UnknownType.UNKNOWN;
import static java.lang.String.format;
import static java.lang.constant.ConstantDescs.CD_CallSite;
import static java.lang.constant.ConstantDescs.CD_MethodHandle;
import static java.lang.constant.ConstantDescs.CD_MethodHandles_Lookup;
import static java.lang.constant.ConstantDescs.CD_MethodType;
import static java.lang.constant.ConstantDescs.CD_String;
import static java.lang.constant.ConstantDescs.CD_void;
import static java.lang.invoke.MethodType.methodType;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.lang.reflect.AccessFlag.STATIC;
import static java.util.Objects.requireNonNull;

public final class StateCompiler
{
    private static final String GENERATED_PACKAGE = "io.trino.$gen";
    private static final AtomicLong CLASS_ID = new AtomicLong();
    private static final MethodHandles.Lookup ENGINE_LOOKUP = MethodHandles.lookup();
    private static final HiddenClassContext ENGINE_HIDDEN_CLASS_CONTEXT = HiddenClassContext.createEngineContext();

    private StateCompiler() {}

    private static ClassDefinition generatedClass(String name)
    {
        return ClassDefinition.define(ClassDesc.of(GENERATED_PACKAGE + "." + name + "_" + CLASS_ID.incrementAndGet()))
                .access(PUBLIC, FINAL);
    }

    private record HiddenClassContext(HiddenClassDefiner definer)
    {
        private static HiddenClassContext createEngineContext()
        {
            String anchorName = GENERATED_PACKAGE + "." + UUID.randomUUID().toString().replace("-", "");
            ClassDefinition hostDefinition = ClassDefinition.define(ClassDesc.of(anchorName)).access(FINAL);
            hostDefinition.method("lookup", MethodHandles.Lookup.class)
                    .access(PRIVATE, STATIC)
                    .body()
                    .ret(invokeStatic(MethodHandles.class, "lookup", MethodHandles.Lookup.class));

            StandardClassDefiner hostDefiner = StandardClassDefiner.builder(StateCompiler.class.getClassLoader()).build();
            Class<?> hostClass = hostDefiner.defineClass(hostDefinition.build());
            try {
                Method lookupMethod = hostClass.getDeclaredMethod("lookup");
                if (!lookupMethod.trySetAccessible()) {
                    throw new IllegalStateException("Could not access generated class lookup anchor");
                }
                MethodHandles.Lookup hostLookup = (MethodHandles.Lookup) lookupMethod.invoke(null);
                return new HiddenClassContext(HiddenClassDefiner.builder(hostLookup).build());
            }
            catch (ReflectiveOperationException e) {
                throw new RuntimeException(e);
            }
        }

        private <T> HiddenClass<T> define(ClassDefinition definition, Class<T> expectedType)
        {
            CompiledClass compiledClass = ClassCompiler.forTarget(definer.compilationTarget()).compileClass(definition.build());
            MethodHandles.Lookup lookup = definer.defineCompiledClass(compiledClass);
            return new HiddenClass<>(lookup, lookup.lookupClass().asSubclass(expectedType));
        }
    }

    private static HiddenClassContext hiddenClassContext(ClassLoader classLoader)
    {
        if (classLoader == StateCompiler.class.getClassLoader()) {
            return ENGINE_HIDDEN_CLASS_CONTEXT;
        }
        if (classLoader instanceof PluginClassLoader pluginClassLoader) {
            return new HiddenClassContext(pluginClassLoader.getGeneratedClassDefiner(ENGINE_LOOKUP));
        }
        throw new IllegalArgumentException("State interface must be loaded by the engine or a PluginClassLoader: " + classLoader);
    }

    private record HiddenClass<T>(MethodHandles.Lookup lookup, Class<? extends T> type)
    {
        private MethodHandle constructor()
        {
            try {
                return lookup.findConstructor(type, methodType(void.class))
                        .asType(methodType(AccumulatorState.class));
            }
            catch (NoSuchMethodException | IllegalAccessException e) {
                throw new RuntimeException(e);
            }
        }
    }

    private static Class<?> getBigArrayType(Class<?> type)
    {
        if (type.equals(long.class)) {
            return LongBigArray.class;
        }
        if (type.equals(byte.class)) {
            return ByteBigArray.class;
        }
        if (type.equals(double.class)) {
            return DoubleBigArray.class;
        }
        if (type.equals(boolean.class)) {
            return BooleanBigArray.class;
        }
        if (type.equals(int.class)) {
            return IntBigArray.class;
        }
        if (type.equals(Slice.class)) {
            return SliceBigArray.class;
        }
        if (type.equals(Block.class)) {
            return BlockBigArray.class;
        }
        if (type.equals(SqlMap.class)) {
            return SqlMapBigArray.class;
        }
        if (type.equals(SqlRow.class)) {
            return SqlRowBigArray.class;
        }
        return ObjectBigArray.class;
    }

    private static Class<?> bigArrayElementType(Class<?> bigArrayType)
    {
        if (bigArrayType.equals(LongBigArray.class)) {
            return long.class;
        }
        if (bigArrayType.equals(ByteBigArray.class)) {
            return byte.class;
        }
        if (bigArrayType.equals(DoubleBigArray.class)) {
            return double.class;
        }
        if (bigArrayType.equals(BooleanBigArray.class)) {
            return boolean.class;
        }
        if (bigArrayType.equals(IntBigArray.class)) {
            return int.class;
        }
        if (bigArrayType.equals(SliceBigArray.class)) {
            return Slice.class;
        }
        if (bigArrayType.equals(BlockBigArray.class)) {
            return Block.class;
        }
        if (bigArrayType.equals(SqlMapBigArray.class)) {
            return SqlMap.class;
        }
        if (bigArrayType.equals(SqlRowBigArray.class)) {
            return SqlRow.class;
        }
        if (bigArrayType.equals(ObjectBigArray.class)) {
            return Object.class;
        }
        throw new IllegalArgumentException("Unsupported bigArrayType: " + bigArrayType.getName());
    }

    public static <T extends AccumulatorState> AccumulatorStateSerializer<T> generateStateSerializer(Class<T> clazz)
    {
        return generateStateSerializer(clazz, ImmutableMap.of());
    }

    @VisibleForTesting
    static <T extends AccumulatorState> AccumulatorStateSerializer<T> generateStateSerializer(Class<T> clazz, Map<String, Type> fieldTypes)
    {
        AccumulatorStateMetadata metadata = getMetadataAnnotation(clazz);
        if (metadata != null && metadata.stateSerializerClass() != AccumulatorStateSerializer.class) {
            try {
                //noinspection unchecked
                return (AccumulatorStateSerializer<T>) metadata.stateSerializerClass().getConstructor().newInstance();
            }
            catch (InstantiationException | IllegalAccessException | NoSuchMethodException | InvocationTargetException e) {
                throw new RuntimeException(e);
            }
        }

        HiddenClassContext context = hiddenClassContext(clazz.getClassLoader());
        ClassDefinition definition = generatedClass(clazz.getSimpleName() + "Serializer")
                .addInterface(AccumulatorStateSerializer.class);
        definition.defaultConstructor().access(PUBLIC);

        List<StateField> fields = enumerateFields(clazz, fieldTypes);
        generateGetSerializedType(definition, fields);
        generateSerialize(definition, clazz, fields);
        generateDeserialize(definition, clazz, fields);

        Class<? extends AccumulatorStateSerializer> serializerClass = context.define(definition, AccumulatorStateSerializer.class).type();
        try {
            //noinspection unchecked
            return (AccumulatorStateSerializer<T>) serializerClass.getConstructor().newInstance();
        }
        catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static void generateGetSerializedType(ClassDefinition definition, List<StateField> fields)
    {
        Type type = getSerializedType(fields);
        MethodDefinition method = definition.method("getSerializedType", Type.class).access(PUBLIC);
        method.body()
                .comment("return " + type.getTypeDescriptor())
                .ret(sqlType(type));
    }

    private static Type getSerializedType(List<StateField> fields)
    {
        if (fields.size() > 1) {
            List<Type> types = fields.stream().map(StateField::getSqlType).collect(toImmutableList());
            return RowType.anonymous(types);
        }
        if (fields.size() == 1) {
            return getOnlyElement(fields).getSqlType();
        }
        return UNKNOWN;
    }

    public static <T> AccumulatorStateMetadata getMetadataAnnotation(Class<T> clazz)
    {
        AccumulatorStateMetadata metadata = clazz.getAnnotation(AccumulatorStateMetadata.class);
        if (metadata != null) {
            return metadata;
        }
        // If the annotation wasn't found, then search the super classes
        for (Class<?> superInterface : clazz.getInterfaces()) {
            metadata = superInterface.getAnnotation(AccumulatorStateMetadata.class);
            if (metadata != null) {
                return metadata;
            }
        }

        return null;
    }

    private static <T extends AccumulatorState> void generateDeserialize(ClassDefinition definition, Class<T> clazz, List<StateField> fields)
    {
        Parameter block = arg("block", Block.class);
        Parameter index = arg("index", int.class);
        Parameter state = arg("state", AccumulatorState.class);
        MethodDefinition method = definition.method("deserialize", void.class, block, index, state).access(PUBLIC);
        CodeBlock.Builder deserializerBody = method.body();
        if (fields.size() == 1) {
            StateField field = getOnlyElement(fields);
            Method setter = getSetter(clazz, field);
            if (!field.isPrimitiveType()) {
                deserializerBody.append(IfStatement.builder()
                        .condition(block.invoke("isNull", boolean.class, index))
                        .then(state.cast(setter.getDeclaringClass()).invoke(setter, constantNull(field.getType())))
                        .otherwise(state.cast(setter.getDeclaringClass()).invoke(setter, readValue(field.getSqlType(), block, index).cast(field.getType())))
                        .build());
            }
            else {
                // For primitive type, we need to cast here because we serialize byte fields with TINYINT/INTEGER (whose java type is long).
                deserializerBody.append(
                        state.cast(setter.getDeclaringClass()).invoke(
                                setter,
                                readValue(field.getSqlType(), block, index).cast(field.getType())));
            }
        }
        else if (fields.size() > 1) {
            Variable row = deserializerBody.declare("row", sqlType(getSerializedType(fields)).cast(RowType.class).invoke("getObject", SqlRow.class, block, index));
            Variable rawIndex = deserializerBody.declare("rawIndex", row.invoke("getRawIndex", int.class));

            for (int position = 0; position < fields.size(); position++) {
                StateField field = fields.get(position);
                Method setter = getSetter(clazz, field);
                CodeBlock.Builder fieldBody = CodeBlock.blockBuilder();
                Variable fieldBlock = fieldBody.declare("fieldBlock", row.invoke("getRawFieldBlock", Block.class, constantInt(position)));
                if (!field.isPrimitiveType()) {
                    fieldBody.append(IfStatement.builder()
                            .condition(fieldBlock.invoke("isNull", boolean.class, rawIndex))
                            .then(state.cast(setter.getDeclaringClass()).invoke(setter, constantNull(field.getType())))
                            .otherwise(state.cast(setter.getDeclaringClass()).invoke(setter, readValue(field.getSqlType(), fieldBlock, rawIndex).cast(field.getType())))
                            .build());
                }
                else {
                    // For primitive type, we need to cast here because we serialize byte fields with TINYINT/INTEGER (whose java type is long).
                    fieldBody.append(
                            state.cast(setter.getDeclaringClass()).invoke(
                                    setter,
                                    readValue(field.getSqlType(), fieldBlock, rawIndex).cast(field.getType())));
                }
                deserializerBody.append(fieldBody.build());
            }
        }
        deserializerBody.ret();
    }

    private static <T> void generateSerialize(ClassDefinition definition, Class<T> clazz, List<StateField> fields)
    {
        Parameter state = arg("state", AccumulatorState.class);
        Parameter out = arg("out", BlockBuilder.class);
        MethodDefinition method = definition.method("serialize", void.class, state, out).access(PUBLIC);
        CodeBlock.Builder serializerBody = method.body();

        if (fields.isEmpty()) {
            serializerBody.append(out.invoke("appendNull", BlockBuilder.class).pop());
        }
        else if (fields.size() == 1) {
            Method getter = getGetter(clazz, getOnlyElement(fields));
            Type type = getOnlyElement(fields).getSqlType();
            Variable fieldValue = serializerBody.declare(getter.getReturnType(), "value");
            serializerBody.append(fieldValue.set(state.cast(getter.getDeclaringClass()).invoke(getter)));
            if (!getOnlyElement(fields).isPrimitiveType()) {
                serializerBody.append(IfStatement.builder()
                        .condition(fieldValue.isNull())
                        .then(out.invoke("appendNull", BlockBuilder.class).pop())
                        .otherwise(writeValue(type, out, fieldValue))
                        .build());
            }
            else {
                // For primitive type, we need to cast here because we serialize byte fields with TINYINT/INTEGER (whose java type is long).
                serializerBody.append(writeValue(type, out, fieldValue.cast(type.getJavaType())));
            }
        }
        else {
            MethodDefinition serializeToRow = generateSerializeToRow(definition, clazz, fields);
            BytecodeExpression rowEntryBuilder = generateRowValueBuilder(definition, serializeToRow, state);
            serializerBody.append(out.cast(RowBlockBuilder.class).invoke("buildEntry", void.class, rowEntryBuilder));
        }
        serializerBody.ret();
    }

    private static MethodDefinition generateSerializeToRow(
            ClassDefinition definition,
            Class<?> clazz,
            List<StateField> fields)
    {
        Parameter state = arg("state", AccumulatorState.class);
        Parameter fieldBuilders = arg("fieldBuilders", List.class);
        MethodDefinition method = definition.method("serialize", void.class, state, fieldBuilders).access(PRIVATE, STATIC);
        CodeBlock.Builder body = method.body();

        for (int i = 0; i < fields.size(); i++) {
            StateField field = fields.get(i);
            Method getter = getGetter(clazz, field);
            CodeBlock.Builder fieldBody = CodeBlock.blockBuilder();
            Variable fieldValue = fieldBody.declare("fieldValue", state.cast(getter.getDeclaringClass()).invoke(getter));
            Variable fieldBuilder = fieldBody.declare("fieldBuilder", fieldBuilders.invoke("get", Object.class, constantInt(i)).cast(BlockBuilder.class));

            if (!field.isPrimitiveType()) {
                fieldBody.append(IfStatement.builder()
                        .condition(fieldValue.isNull())
                        .then(fieldBuilder.invoke("appendNull", BlockBuilder.class).pop())
                        .otherwise(writeValue(field.getSqlType(), fieldBuilder, fieldValue))
                        .build());
            }
            else {
                // For primitive type, we need to cast here because we serialize byte fields with TINYINT/INTEGER (whose java type is long).
                fieldBody.append(writeValue(field.getSqlType(), fieldBuilder, fieldValue.cast(field.getSqlType().getJavaType())));
            }
            body.append(fieldBody.build());
        }
        body.ret();
        return method;
    }

    private static BytecodeExpression generateRowValueBuilder(ClassDefinition definition, MethodDefinition targetMethod, BytecodeExpression state)
    {
        MethodTypeDesc samMethodType = MethodTypeDesc.of(CD_void, classDesc(List.class));
        MethodHandleDesc target = MethodHandleDesc.ofMethod(
                DirectMethodHandleDesc.Kind.STATIC,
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
                MethodTypeDesc.of(classDesc(RowValueBuilder.class), classDesc(AccumulatorState.class)),
                samMethodType,
                target,
                samMethodType);
        return invokeDynamic(callSite, state);
    }

    private static BytecodeExpression sqlType(Type type)
    {
        return boundConstant(type, Type.class);
    }

    private static BytecodeExpression readValue(Type type, BytecodeExpression block, BytecodeExpression position)
    {
        Class<?> javaType = type.getJavaType();
        if (javaType == boolean.class) {
            return sqlType(type).invoke("getBoolean", boolean.class, block, position);
        }
        if (javaType == long.class) {
            return sqlType(type).invoke("getLong", long.class, block, position);
        }
        if (javaType == double.class) {
            return sqlType(type).invoke("getDouble", double.class, block, position);
        }
        if (javaType == Slice.class) {
            return sqlType(type).invoke("getSlice", Slice.class, block, position);
        }
        return sqlType(type).invoke("getObject", Object.class, block, position);
    }

    private static Statement writeValue(Type type, BytecodeExpression blockBuilder, BytecodeExpression value)
    {
        Class<?> javaType = type.getJavaType();
        if (javaType == boolean.class) {
            return sqlType(type).invoke("writeBoolean", void.class, blockBuilder, value.cast(boolean.class));
        }
        if (javaType == long.class) {
            return sqlType(type).invoke("writeLong", void.class, blockBuilder, value.cast(long.class));
        }
        if (javaType == double.class) {
            return sqlType(type).invoke("writeDouble", void.class, blockBuilder, value.cast(double.class));
        }
        if (javaType == Slice.class) {
            return sqlType(type).invoke("writeSlice", void.class, blockBuilder, value.cast(Slice.class));
        }
        return sqlType(type).invoke("writeObject", void.class, blockBuilder, value.cast(Object.class));
    }

    private static Method getSetter(Class<?> clazz, StateField field)
    {
        try {
            return clazz.getMethod(field.getSetterName(), field.getType());
        }
        catch (NoSuchMethodException e) {
            throw new RuntimeException(e);
        }
    }

    private static Method getGetter(Class<?> clazz, StateField field)
    {
        try {
            return clazz.getMethod(field.getGetterName());
        }
        catch (NoSuchMethodException e) {
            throw new RuntimeException(e);
        }
    }

    public static AccumulatorStateFactory<InOut> generateInOutStateFactory(Type type)
    {
        HiddenClassContext context = hiddenClassContext(InOut.class.getClassLoader());
        HiddenClass<InOut> singleStateClass = context.define(generateInOutSingleStateClass(type), InOut.class);
        HiddenClass<InOut> groupedStateClass = context.define(generateInOutGroupedStateClass(type), InOut.class);

        return generateStateFactory(InOut.class, singleStateClass.constructor(), groupedStateClass.constructor(), context);
    }

    private static ClassDefinition generateInOutSingleStateClass(Type type)
    {
        ClassDefinition definition = generatedClass("SingleInOut")
                .addInterface(InOut.class)
                .addInterface(InternalDataAccessor.class);

        estimatedSize(definition);

        // Generate constructor
        MethodDefinition constructor = definition.constructor().access(PUBLIC);
        constructor.body().invokeSuperConstructor();

        // Generate fields
        FieldDefinition valueField = definition.field("value", inOutGetterReturnType(type)).access(PRIVATE).build();
        Function<Variable, BytecodeExpression> valueGetter = thisVariable -> thisVariable.getField(valueField);

        Optional<FieldDefinition> nullField;
        Function<Variable, BytecodeExpression> nullGetter;
        if (type.getJavaType().isPrimitive()) {
            nullField = Optional.of(definition.field("valueIdNull", boolean.class).access(PRIVATE).build());
            constructor.body().append(constructor.thisVariable().setField(nullField.get(), constantTrue()));
            nullGetter = thisVariable -> thisVariable.getField(nullField.get());
        }
        else {
            nullField = Optional.empty();
            nullGetter = thisVariable -> valueGetter.apply(thisVariable).isNull();
        }

        constructor.body().ret();

        inOutSingleCopy(definition, valueField, nullField);

        Function<Variable, Statement> setNullGenerator = thisVariable -> {
            CodeBlock.Builder body = CodeBlock.blockBuilder();
            nullField.ifPresent(field -> body.append(thisVariable.setField(field, constantTrue())));
            body.append(thisVariable.setField(valueField, defaultValue(valueField.type())));
            return body.build();
        };

        BiFunction<Variable, BytecodeExpression, Statement> setValueGenerator = (thisVariable, value) -> {
            CodeBlock.Builder body = CodeBlock.blockBuilder();
            nullField.ifPresent(field -> body.append(thisVariable.setField(field, constantFalse())));
            body.append(thisVariable.setField(valueField, value));
            return body.build();
        };

        generateInOutMethods(type, definition, valueGetter, nullGetter, setNullGenerator, setValueGenerator);
        return definition;
    }

    private static ClassDefinition generateInOutGroupedStateClass(Type type)
    {
        ClassDefinition definition = generatedClass("GroupedInOut") // todo add type
                .addInterface(InOut.class)
                .addInterface(GroupedAccumulatorState.class)
                .addInterface(InternalDataAccessor.class);

        MethodDefinition constructor = definition.constructor().access(PUBLIC);
        constructor.body().invokeSuperConstructor();

        ImmutableList.Builder<FieldDefinition> fieldDefinitions = ImmutableList.builder();
        FieldDefinition groupIdField = definition.field("groupId", int.class).access(PRIVATE).build();
        Class<?> bigArrayType = getBigArrayType(type.getJavaType());
        Class<?> valueElementType = bigArrayElementType(bigArrayType);
        FieldDefinition valueField = definition.field("value", bigArrayType).access(PRIVATE, FINAL).build();
        fieldDefinitions.add(valueField);
        constructor.body().append(constructor.thisVariable().setField(valueField, newInstance(bigArrayType)));
        Function<Variable, BytecodeExpression> valueGetter = thisVariable -> thisVariable.getField(valueField).invoke("get", valueElementType, thisVariable.getField(groupIdField).cast(long.class));

        Optional<FieldDefinition> nullField;
        Function<Variable, BytecodeExpression> nullGetter;
        if (type.getJavaType().isPrimitive()) {
            FieldDefinition valueIdNullDefinition = definition.field("valueIdNull", BooleanBigArray.class).access(PRIVATE, FINAL).build();
            nullField = Optional.of(valueIdNullDefinition);
            fieldDefinitions.add(valueIdNullDefinition);
            constructor.body().append(constructor.thisVariable().setField(nullField.get(), newInstance(BooleanBigArray.class, constantTrue())));
            nullGetter = thisVariable -> thisVariable.getField(nullField.get()).invoke("get", boolean.class, thisVariable.getField(groupIdField).cast(long.class));
        }
        else {
            nullField = Optional.empty();
            nullGetter = thisVariable -> valueGetter.apply(thisVariable).isNull();
        }

        constructor.body().ret();

        // Generate getEstimatedSize
        estimatedSize(definition, fieldDefinitions.build());

        inOutGroupedSetGroupId(definition, groupIdField);
        inOutGroupedEnsureCapacity(definition, valueField, nullField);
        inOutGroupedCopy(definition, valueField, nullField);

        Function<Variable, Statement> setNullGenerator = thisVariable -> {
            CodeBlock.Builder body = CodeBlock.blockBuilder();
            nullField.ifPresent(field -> body.append(thisVariable.getField(field).invoke("set", void.class, thisVariable.getField(groupIdField).cast(long.class), constantTrue())));
            body.append(thisVariable.getField(valueField).invoke("set", void.class, thisVariable.getField(groupIdField).cast(long.class), defaultValue(valueElementType)));
            return body.build();
        };
        BiFunction<Variable, BytecodeExpression, Statement> setValueGenerator = (thisVariable, value) -> {
            CodeBlock.Builder body = CodeBlock.blockBuilder();
            nullField.ifPresent(field -> body.append(thisVariable.getField(field).invoke("set", void.class, thisVariable.getField(groupIdField).cast(long.class), constantFalse())));
            body.append(thisVariable.getField(valueField).invoke("set", void.class, thisVariable.getField(groupIdField).cast(long.class), value.cast(valueElementType)));
            return body.build();
        };

        generateInOutMethods(type, definition, valueGetter, nullGetter, setNullGenerator, setValueGenerator);

        return definition;
    }

    private static void generateInOutMethods(
            Type type,
            ClassDefinition definition,
            Function<Variable, BytecodeExpression> valueGetter,
            Function<Variable, BytecodeExpression> nullGetter,
            Function<Variable, Statement> setNullGenerator,
            BiFunction<Variable, BytecodeExpression, Statement> setValueGenerator)
    {
        generateInOutGetType(definition, type);
        generateInOutIsNull(definition, nullGetter);
        generateInOutGetBlockBuilder(definition, type, valueGetter);
        generateInOutSetBlockPosition(definition, type, setNullGenerator, setValueGenerator);
        generateInOutSetInOut(definition, type, setNullGenerator, setValueGenerator);
        generateInOutGetValue(definition, type, valueGetter);
    }

    private static void estimatedSize(ClassDefinition definition)
    {
        FieldDefinition instanceSize = generateInstanceSize(definition);

        // Add getter for class size
        definition.method("getEstimatedSize", long.class)
                .access(PUBLIC)
                .body()
                .ret(getStatic(instanceSize));
    }

    private static void estimatedSize(ClassDefinition definition, List<FieldDefinition> fieldDefinitions)
    {
        FieldDefinition instanceSize = generateInstanceSize(definition);

        MethodDefinition getEstimatedSize = definition.method("getEstimatedSize", long.class).access(PUBLIC);
        CodeBlock.Builder body = getEstimatedSize.body();
        Variable size = body.declare("size", getStatic(instanceSize));

        // add field to size
        for (FieldDefinition field : fieldDefinitions) {
            body.append(size.set(size.add(getEstimatedSize.thisVariable().getField(field).invoke("sizeOf", long.class))));
        }

        // return size
        body.ret(size);
    }

    private static void inOutSingleCopy(ClassDefinition definition, FieldDefinition valueField, Optional<FieldDefinition> nullField)
    {
        MethodDefinition copy = definition.method("copy", AccumulatorState.class).access(PUBLIC);
        Variable thisVariable = copy.thisVariable();
        CodeBlock.Builder body = copy.body();

        Variable copyVariable = body.declare(definition.type(), "copy");
        body.append(copyVariable.set(newInstance(definition.type(), MethodTypeDesc.of(CD_void))));
        body.append(copyVariable.setField(valueField, thisVariable.getField(valueField)));
        nullField.ifPresent(field -> body.append(copyVariable.setField(field, thisVariable.getField(field))));
        body.ret(copyVariable);
    }

    private static void inOutGroupedSetGroupId(ClassDefinition definition, FieldDefinition groupIdField)
    {
        Parameter groupIdArg = arg("groupId", int.class);
        MethodDefinition method = definition.method("setGroupId", void.class, groupIdArg).access(PUBLIC);
        method.body()
                .append(method.thisVariable().setField(groupIdField, groupIdArg))
                .ret();
    }

    private static void inOutGroupedEnsureCapacity(ClassDefinition definition, FieldDefinition valueField, Optional<FieldDefinition> nullField)
    {
        Parameter size = arg("size", int.class);
        MethodDefinition method = definition.method("ensureCapacity", void.class, size).access(PUBLIC);
        Variable thisVariable = method.thisVariable();
        CodeBlock.Builder body = method.body();

        body.append(thisVariable.getField(valueField).invoke("ensureCapacity", void.class, size.cast(long.class)));
        nullField.ifPresent(field -> body.append(thisVariable.getField(field).invoke("ensureCapacity", void.class, size.cast(long.class))));
        body.ret();
    }

    private static void inOutGroupedCopy(ClassDefinition definition, FieldDefinition valueField, Optional<FieldDefinition> nullField)
    {
        MethodDefinition copy = definition.method("copy", AccumulatorState.class).access(PUBLIC);
        Variable thisVariable = copy.thisVariable();
        CodeBlock.Builder body = copy.body();

        Variable copyVariable = body.declare(definition.type(), "copy");
        body.append(copyVariable.set(newInstance(definition.type(), MethodTypeDesc.of(CD_void))));
        copyBigArray(body, thisVariable, copyVariable, valueField);
        nullField.ifPresent(field -> copyBigArray(body, thisVariable, copyVariable, field));
        body.ret(copyVariable);
    }

    private static void copyBigArray(CodeBlock.Builder body, Variable source, Variable destination, FieldDefinition bigArrayField)
    {
        body.append(destination.getField(bigArrayField).invoke("ensureCapacity", void.class, source.getField(bigArrayField).invoke("getCapacity", long.class)));
        body.append(source.getField(bigArrayField).invoke(
                "copyTo",
                void.class,
                constantLong(0),
                destination.getField(bigArrayField),
                constantLong(0),
                source.getField(bigArrayField).invoke("getCapacity", long.class)));
    }

    private static void generateInOutGetType(ClassDefinition definition, Type type)
    {
        definition.method("getType", Type.class)
                .access(PUBLIC)
                .body()
                .ret(sqlType(type));
    }

    private static void generateInOutIsNull(ClassDefinition definition, Function<Variable, BytecodeExpression> nullGetter)
    {
        MethodDefinition isNullMethod = definition.method("isNull", boolean.class).access(PUBLIC);
        isNullMethod.body().ret(nullGetter.apply(isNullMethod.thisVariable()));
    }

    private static void generateInOutGetBlockBuilder(ClassDefinition definition, Type type, Function<Variable, BytecodeExpression> valueGetter)
    {
        Parameter blockBuilderArg = arg("blockBuilder", BlockBuilder.class);
        MethodDefinition getBlockBuilderMethod = definition.method("get", void.class, blockBuilderArg).access(PUBLIC);
        Variable thisVariable = getBlockBuilderMethod.thisVariable();
        CodeBlock.Builder body = getBlockBuilderMethod.body();

        body.append(IfStatement.builder()
                .condition(thisVariable.invoke("isNull", boolean.class))
                .then(blockBuilderArg.invoke("appendNull", BlockBuilder.class).pop())
                .otherwise(writeValue(type, blockBuilderArg, valueGetter.apply(thisVariable)))
                .build());
        body.ret();
    }

    private static void generateInOutSetBlockPosition(
            ClassDefinition definition,
            Type type,
            Function<Variable, Statement> setNullGenerator,
            BiFunction<Variable, BytecodeExpression, Statement> setValueGenerator)
    {
        Parameter blockArg = arg("block", Block.class);
        Parameter positionArg = arg("position", int.class);
        MethodDefinition setBlockBuilderMethod = definition.method("set", void.class, blockArg, positionArg).access(PUBLIC);
        Variable thisVariable = setBlockBuilderMethod.thisVariable();
        CodeBlock.Builder body = setBlockBuilderMethod.body();

        body.append(IfStatement.builder()
                .condition(blockArg.invoke("isNull", boolean.class, positionArg))
                .then(setNullGenerator.apply(thisVariable))
                .otherwise(setValueGenerator.apply(thisVariable, readValue(type, blockArg, positionArg).cast(inOutGetterReturnType(type))))
                .build());
        body.ret();
    }

    private static void generateInOutSetInOut(
            ClassDefinition definition,
            Type type,
            Function<Variable, Statement> setNullGenerator,
            BiFunction<Variable, BytecodeExpression, Statement> setValueGenerator)
    {
        Parameter otherState = arg("otherState", InOut.class);
        MethodDefinition setter = definition.method("set", void.class, otherState).access(PUBLIC);
        Variable thisVariable = setter.thisVariable();
        CodeBlock.Builder body = setter.body();

        body.append(IfStatement.builder()
                .condition(otherState.invoke("isNull", boolean.class))
                .then(setNullGenerator.apply(thisVariable))
                .otherwise(setValueGenerator.apply(thisVariable, otherState.cast(InternalDataAccessor.class).invoke(inOutGetterName(type), inOutGetterReturnType(type))))
                .build());
        body.ret();
    }

    private static void generateInOutGetValue(ClassDefinition definition, Type type, Function<Variable, BytecodeExpression> valueGetter)
    {
        MethodDefinition getter = definition.method(inOutGetterName(type), inOutGetterReturnType(type)).access(PUBLIC);
        getter.body().ret(valueGetter.apply(getter.thisVariable()).cast(inOutGetterReturnType(type)));
    }

    private static Class<?> inOutGetterReturnType(Type type)
    {
        Class<?> javaType = type.getJavaType();
        if (javaType.equals(boolean.class)) {
            return boolean.class;
        }
        if (javaType.equals(long.class)) {
            return long.class;
        }
        if (javaType.equals(double.class)) {
            return double.class;
        }
        return Object.class;
    }

    private static String inOutGetterName(Type type)
    {
        Class<?> javaType = type.getJavaType();
        if (javaType.equals(boolean.class)) {
            return "getBooleanValue";
        }
        if (javaType.equals(long.class)) {
            return "getLongValue";
        }
        if (javaType.equals(double.class)) {
            return "getDoubleValue";
        }
        return "getObjectValue";
    }

    public static <T extends AccumulatorState> AccumulatorStateFactory<T> generateStateFactory(Class<T> clazz)
    {
        return generateStateFactory(clazz, ImmutableMap.of());
    }

    @VisibleForTesting
    static <T extends AccumulatorState> AccumulatorStateFactory<T> generateStateFactory(Class<T> clazz, Map<String, Type> fieldTypes)
    {
        AccumulatorStateMetadata metadata = getMetadataAnnotation(clazz);
        if (metadata != null && metadata.stateFactoryClass() != AccumulatorStateFactory.class) {
            try {
                //noinspection unchecked
                return (AccumulatorStateFactory<T>) metadata.stateFactoryClass().getConstructor().newInstance();
            }
            catch (InstantiationException | IllegalAccessException | NoSuchMethodException | InvocationTargetException e) {
                throw new RuntimeException(e);
            }
        }

        HiddenClassContext context = hiddenClassContext(clazz.getClassLoader());
        HiddenClass<T> singleStateClass = context.define(generateSingleStateClass(clazz, fieldTypes), clazz);
        HiddenClass<T> groupedStateClass = context.define(generateGroupedStateClass(clazz, fieldTypes), clazz);

        return generateStateFactory(clazz, singleStateClass.constructor(), groupedStateClass.constructor(), context);
    }

    private static <T extends AccumulatorState> AccumulatorStateFactory<T> generateStateFactory(
            Class<T> clazz,
            MethodHandle singleStateConstructor,
            MethodHandle groupedStateConstructor,
            HiddenClassContext context)
    {
        ClassDefinition definition = generatedClass(clazz.getSimpleName() + "Factory")
                .addInterface(AccumulatorStateFactory.class);

        // Generate constructor
        definition.defaultConstructor().access(PUBLIC);

        // Generate single state creation method
        BoundMethodHandle singleConstructor = boundMethodHandle(singleStateConstructor);
        definition.method("createSingleState", AccumulatorState.class)
                .access(PUBLIC)
                .body()
                .ret(singleConstructor.invoke());

        // Generate grouped state creation method
        BoundMethodHandle groupedConstructor = boundMethodHandle(groupedStateConstructor);
        definition.method("createGroupedState", AccumulatorState.class)
                .access(PUBLIC)
                .body()
                .ret(groupedConstructor.invoke());

        Class<? extends AccumulatorStateFactory> factoryClass = context.define(definition, AccumulatorStateFactory.class).type();
        try {
            //noinspection unchecked
            return (AccumulatorStateFactory<T>) factoryClass.getConstructor().newInstance();
        }
        catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static <T> ClassDefinition generateSingleStateClass(Class<T> clazz, Map<String, Type> fieldTypes)
    {
        ClassDefinition definition = generatedClass("Single" + clazz.getSimpleName())
                .addInterface(clazz);

        FieldDefinition instanceSize = generateInstanceSize(definition);

        // Add getter for class size
        definition.method("getEstimatedSize", long.class)
                .access(PUBLIC)
                .body()
                .ret(getStatic(instanceSize));

        // Generate constructor
        MethodDefinition constructor = definition.constructor().access(PUBLIC);
        constructor.body().invokeSuperConstructor();

        // Generate fields
        List<StateField> fields = enumerateFields(clazz, fieldTypes);
        List<FieldDefinition> fieldDefinitions = new ArrayList<>();
        for (StateField field : fields) {
            fieldDefinitions.add(generateField(definition, constructor, field));
        }

        constructor.body().ret();

        generateCopy(definition, fields, fieldDefinitions);

        return definition;
    }

    private static void generateCopy(ClassDefinition definition, List<StateField> fields, List<FieldDefinition> fieldDefinitions)
    {
        MethodDefinition copy = definition.method("copy", AccumulatorState.class).access(PUBLIC);
        Variable thisVariable = copy.thisVariable();
        CodeBlock.Builder body = copy.body();

        List<BytecodeExpression> fieldCopyExpressions = new ArrayList<>();
        for (int i = 0; i < fields.size(); i++) {
            Optional<BytecodeExpression> fieldCopy = copyField(thisVariable, fieldDefinitions.get(i), fields.get(i).getType());
            if (fieldCopy.isEmpty()) {
                body.throwObject(newInstance(
                        UnsupportedOperationException.class,
                        constantString(format("copy not supported for %s (cannot copy field of type %s)", definition.type().displayName(), fields.get(i).getType()))));

                return;
            }

            fieldCopyExpressions.add(fieldCopy.get());
        }

        Variable instanceCopy = body.declare(definition.type(), "instanceCopy");
        body.append(instanceCopy.set(newInstance(definition.type(), MethodTypeDesc.of(CD_void))));

        for (int i = 0; i < fieldDefinitions.size(); i++) {
            FieldDefinition fieldDefinition = fieldDefinitions.get(i);
            Class<?> type = fields.get(i).getType();

            if (type == long.class || type == double.class || type == boolean.class || type == byte.class || type == int.class) {
                body.append(instanceCopy.setField(fieldDefinition, fieldCopyExpressions.get(i)));
            }
            else {
                body.append(IfStatement.builder()
                        .description("if field value is null")
                        .condition(thisVariable.getField(fieldDefinition).isNull())
                        .then(instanceCopy.setField(fieldDefinition, thisVariable.getField(fieldDefinition)))
                        .otherwise(instanceCopy.setField(fieldDefinition, fieldCopyExpressions.get(i)))
                        .build());
            }
        }
        body.ret(instanceCopy);
    }

    private static Optional<BytecodeExpression> copyField(Variable thisVariable, FieldDefinition fieldDefinition, Class<?> type)
    {
        if (type == long.class || type == double.class || type == boolean.class || type == byte.class || type == int.class) {
            return Optional.of(thisVariable.getField(fieldDefinition));
        }

        if (type == Block.class) {
            return Optional.of(thisVariable.getField(fieldDefinition).invoke("copyRegion", Block.class, constantInt(0), thisVariable.getField(fieldDefinition).invoke("getPositionCount", int.class)));
        }

        return Optional.empty();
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

    private static <T> ClassDefinition generateGroupedStateClass(Class<T> clazz, Map<String, Type> fieldTypes)
    {
        ClassDefinition definition = generatedClass("Grouped" + clazz.getSimpleName())
                .superClass(AbstractGroupedAccumulatorState.class)
                .addInterface(clazz);

        List<StateField> fields = enumerateFields(clazz, fieldTypes);

        // Create constructor
        MethodDefinition constructor = definition.constructor().access(PUBLIC);
        constructor.body().invokeSuperConstructor();

        // Create ensureCapacity
        Parameter size = arg("size", int.class);
        MethodDefinition ensureCapacity = definition.method("ensureCapacity", void.class, size).access(PUBLIC);

        // Generate fields, constructor, and ensureCapacity
        List<FieldDefinition> fieldDefinitions = new ArrayList<>();
        for (StateField field : fields) {
            fieldDefinitions.add(generateGroupedField(definition, constructor, ensureCapacity, size, field));
        }

        constructor.body().ret();
        ensureCapacity.body().ret();

        // Generate getEstimatedSize
        estimatedSize(definition, fieldDefinitions);

        return definition;
    }

    private static FieldDefinition generateField(ClassDefinition definition, MethodDefinition constructor, StateField stateField)
    {
        FieldDefinition field = definition.field(UPPER_CAMEL.to(LOWER_CAMEL, stateField.getName()) + "Value", stateField.getType()).access(PRIVATE).build();

        // Generate getter
        MethodDefinition getter = definition.method(stateField.getGetterName(), stateField.getType()).access(PUBLIC);
        getter.body().ret(getter.thisVariable().getField(field));

        // Generate setter
        Parameter value = arg("value", stateField.getType());
        MethodDefinition setter = definition.method(stateField.getSetterName(), void.class, value).access(PUBLIC);
        setter.body()
                .append(setter.thisVariable().setField(field, value))
                .ret();

        constructor.body()
                .append(constructor.thisVariable().setField(field, stateField.initialValueExpression()));

        return field;
    }

    private static FieldDefinition generateGroupedField(ClassDefinition definition, MethodDefinition constructor, MethodDefinition ensureCapacity, Parameter size, StateField stateField)
    {
        Class<?> bigArrayType = getBigArrayType(stateField.getType());
        Class<?> elementType = bigArrayElementType(bigArrayType);
        FieldDefinition field = definition.field(UPPER_CAMEL.to(LOWER_CAMEL, stateField.getName()) + "Values", bigArrayType).access(PRIVATE).build();

        // Generate getter
        MethodDefinition getter = definition.method(stateField.getGetterName(), stateField.getType()).access(PUBLIC);
        getter.body().ret(getter.thisVariable().getField(field).invoke(
                        "get",
                        elementType,
                        getter.thisVariable().invoke("getGroupId", int.class).cast(long.class))
                .cast(stateField.getType()));

        // Generate setter
        Parameter value = arg("value", stateField.getType());
        MethodDefinition setter = definition.method(stateField.getSetterName(), void.class, value).access(PUBLIC);
        setter.body()
                .append(setter.thisVariable().getField(field).invoke(
                        "set",
                        void.class,
                        setter.thisVariable().invoke("getGroupId", int.class).cast(long.class),
                        value.cast(elementType)))
                .ret();

        ensureCapacity.body()
                .append(ensureCapacity.thisVariable().getField(field).invoke("ensureCapacity", void.class, size.cast(long.class)));

        // Initialize field in constructor
        constructor.body()
                .append(constructor.thisVariable().setField(field, newInstance(bigArrayType, stateField.initialValueExpression())));

        return field;
    }

    /**
     * Enumerates all the fields in this state interface.
     *
     * @param clazz a subclass of AccumulatorState
     * @param fieldTypes a map of field name and Type
     * @return list of state fields. Ordering is guaranteed to be stable, and have all primitive fields at the beginning.
     */
    private static List<StateField> enumerateFields(Class<?> clazz, Map<String, Type> fieldTypes)
    {
        ImmutableList.Builder<StateField> builder = ImmutableList.builder();
        for (Method method : clazz.getMethods()) {
            // ignore default methods
            if (method.isDefault() || method.getName().equals("getEstimatedSize")) {
                continue;
            }
            if (method.getName().startsWith("get")) {
                Class<?> type = method.getReturnType();
                String name = method.getName().substring(3);
                builder.add(new StateField(name, type, getInitialValue(method), method.getName(), Optional.ofNullable(fieldTypes.get(name))));
            }
            if (method.getName().startsWith("is")) {
                Class<?> type = method.getReturnType();
                checkArgument(type == boolean.class, "Only boolean is support for 'is' methods");
                String name = method.getName().substring(2);
                builder.add(new StateField(name, type, getInitialValue(method), method.getName(), Optional.of(BOOLEAN)));
            }
        }

        // We need this ordering because the serializer and deserializer are on different machines, and so the ordering of fields must be stable
        // NOTE min_max_by depends on this exact ordering, so any changes here will break it
        // TODO remove this when transition from state classes to multiple intermediates is complete
        Ordering<StateField> ordering = new Ordering<>()
        {
            @Override
            public int compare(StateField left, StateField right)
            {
                return left.getName().compareTo(right.getName());
            }
        };
        List<StateField> fields = ordering.sortedCopy(builder.build());
        checkInterface(clazz, fields);

        return fields;
    }

    private static Object getInitialValue(Method method)
    {
        Object value = null;

        for (Annotation annotation : method.getAnnotations()) {
            if (annotation instanceof InitialLongValue initialValue) {
                checkArgument(value == null, "%s has multiple initialValue annotations", method.getName());
                checkArgument(method.getReturnType() == long.class, "%s does not return a long, but is annotated with @InitialLongValue", method.getName());
                value = initialValue.value();
            }
            else if (annotation instanceof InitialDoubleValue initialValue) {
                checkArgument(value == null, "%s has multiple initialValue annotations", method.getName());
                checkArgument(method.getReturnType() == double.class, "%s does not return a double, but is annotated with @InitialDoubleValue", method.getName());
                value = initialValue.value();
            }
            else if (annotation instanceof InitialBooleanValue initialValue) {
                checkArgument(value == null, "%s has multiple initialValue annotations", method.getName());
                checkArgument(method.getReturnType() == boolean.class, "%s does not return a boolean, but is annotated with @InitialBooleanValue", method.getName());
                value = initialValue.value();
            }
        }

        return value;
    }

    private static void checkInterface(Class<?> clazz, List<StateField> fields)
    {
        checkArgument(clazz.isInterface(), "%s is not an interface", clazz.getName());
        Set<String> setters = new HashSet<>();
        Set<String> getters = new HashSet<>();
        Set<String> isGetters = new HashSet<>();

        Map<String, Class<?>> fieldTypes = new HashMap<>();
        for (StateField field : fields) {
            fieldTypes.put(field.getName(), field.getType());
        }

        for (Method method : clazz.getMethods()) {
            // ignore static and default methods
            if (Modifier.isStatic(method.getModifiers()) || method.isDefault()) {
                continue;
            }

            if (method.getName().equals("copy")) {
                checkArgument(method.getParameterTypes().length == 0, "copy may not have parameters");
                continue;
            }

            if (method.getName().equals("getEstimatedSize")) {
                checkArgument(method.getReturnType().equals(long.class), "getEstimatedSize must return long");
                checkArgument(method.getParameterTypes().length == 0, "getEstimatedSize may not have parameters");
                continue;
            }

            if (method.getName().startsWith("get")) {
                String name = method.getName().substring(3);
                checkArgument(fieldTypes.get(name).equals(method.getReturnType()),
                        "Expected %s to return type %s, but found %s",
                        method.getName(),
                        fieldTypes.get(name),
                        method.getReturnType());
                checkArgument(method.getParameterTypes().length == 0, "Expected %s to have zero parameters", method.getName());
                getters.add(name);
            }
            else if (method.getName().startsWith("is")) {
                String name = method.getName().substring(2);
                checkArgument(fieldTypes.get(name) == boolean.class,
                        "Expected %s to have type boolean, but found %s",
                        name,
                        fieldTypes.get(name));
                checkArgument(method.getParameterTypes().length == 0, "Expected %s to have zero parameters", method.getName());
                checkArgument(method.getReturnType() == boolean.class, "Expected %s to return boolean", method.getName());
                isGetters.add(name);
            }
            else if (method.getName().startsWith("set")) {
                String name = method.getName().substring(3);
                checkArgument(method.getParameterTypes().length == 1, "Expected setter to have one parameter");
                checkArgument(fieldTypes.get(name).equals(method.getParameterTypes()[0]),
                        "Expected %s to accept type %s, but found %s",
                        method.getName(),
                        fieldTypes.get(name),
                        method.getParameterTypes()[0]);
                checkArgument(getInitialValue(method) == null, "initial value annotation not allowed on setter");
                checkArgument(method.getReturnType().equals(void.class), "%s may not return a value", method.getName());
                setters.add(name);
            }
            else {
                throw new IllegalArgumentException("Cannot generate implementation for method: " + method.getName());
            }
        }
        checkArgument(getters.size() + isGetters.size() == setters.size() && setters.size() == fields.size(), "Wrong number of getters/setters");
    }

    private static final class StateField
    {
        private final String name;
        private final String getterName;
        private final Class<?> type;
        private final Object initialValue;
        private final Optional<Type> sqlType;

        private StateField(String name, Class<?> type, Object initialValue, String getterName, Optional<Type> sqlType)
        {
            this.name = requireNonNull(name, "name is null");
            checkArgument(!name.isEmpty(), "name is empty");
            this.type = requireNonNull(type, "type is null");
            this.getterName = requireNonNull(getterName, "getterName is null");
            this.initialValue = initialValue;
            requireNonNull(sqlType, "sqlType is null");
            if (sqlType.isPresent()) {
                checkArgument(
                        type.isAssignableFrom(sqlType.get().getJavaType()) ||
                                ((type == byte.class) && TINYINT.equals(sqlType.get())) ||
                                ((type == int.class) && INTEGER.equals(sqlType.get())),
                        "Stack type (%s) and provided sql type (%s) are incompatible",
                        type.getName(),
                        sqlType.get().getDisplayName());
            }
            else {
                sqlType = sqlTypeFromStackType(type);
            }
            this.sqlType = sqlType;
        }

        private static Optional<Type> sqlTypeFromStackType(Class<?> stackType)
        {
            if (stackType == long.class) {
                return Optional.of(BIGINT);
            }
            if (stackType == double.class) {
                return Optional.of(DOUBLE);
            }
            if (stackType == boolean.class) {
                return Optional.of(BOOLEAN);
            }
            if (stackType == byte.class) {
                return Optional.of(TINYINT);
            }
            if (stackType == int.class) {
                return Optional.of(INTEGER);
            }
            if (stackType == Slice.class) {
                return Optional.of(VARBINARY);
            }
            if (stackType == TrinoNumber.class) {
                return Optional.of(NUMBER);
            }
            return Optional.empty();
        }

        String getGetterName()
        {
            return getterName;
        }

        String getSetterName()
        {
            return "set" + getName();
        }

        public String getName()
        {
            return name;
        }

        public Class<?> getType()
        {
            return type;
        }

        Type getSqlType()
        {
            return sqlType.orElseThrow(() -> new IllegalArgumentException("Unsupported type: " + type));
        }

        boolean isPrimitiveType()
        {
            Class<?> type = getType();
            return (type == long.class || type == double.class || type == boolean.class || type == byte.class || type == int.class);
        }

        public BytecodeExpression initialValueExpression()
        {
            return switch (initialValue) {
                case null -> defaultValue(type);
                case Number number -> constantNumber(number);
                case Boolean _ -> constantBoolean((boolean) initialValue);
                default -> throw new IllegalArgumentException("Unsupported initial value type: " + initialValue.getClass());
            };
        }
    }
}
