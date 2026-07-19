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
package io.trino.operator.scalar;

import com.google.common.collect.ImmutableList;
import com.google.common.primitives.Primitives;
import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.ForLoop;
import io.airlift.classfile.HiddenClassDefiner;
import io.airlift.classfile.IfStatement;
import io.airlift.classfile.MethodDefinition;
import io.airlift.classfile.Parameter;
import io.airlift.classfile.TryCatch;
import io.airlift.classfile.Variable;
import io.trino.annotation.UsedByGeneratedCode;
import io.trino.metadata.SqlScalarFunction;
import io.trino.spi.ErrorCodeSupplier;
import io.trino.spi.TrinoException;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.block.BufferedMapValueBuilder;
import io.trino.spi.block.DuplicateMapKeyException;
import io.trino.spi.block.MapValueBuilder;
import io.trino.spi.block.SqlMap;
import io.trino.spi.block.ValueBlock;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.function.BoundSignature;
import io.trino.spi.function.FunctionDependencies;
import io.trino.spi.function.FunctionMetadata;
import io.trino.spi.function.Signature;
import io.trino.spi.type.MapType;
import io.trino.spi.type.Type;
import io.trino.sql.gen.lambda.BinaryFunctionInterface;
import io.trino.type.BlockTypeOperators;

import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Optional;

import static io.airlift.classfile.BytecodeExpressions.boundConstant;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantNull;
import static io.airlift.classfile.BytecodeExpressions.constantString;
import static io.airlift.classfile.BytecodeExpressions.newInstance;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.CodeBlock.blockBuilder;
import static io.airlift.classfile.Parameter.arg;
import static io.trino.spi.StandardErrorCode.GENERIC_INTERNAL_ERROR;
import static io.trino.spi.StandardErrorCode.INVALID_FUNCTION_ARGUMENT;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.FUNCTION;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.NEVER_NULL;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.FAIL_ON_NULL;
import static io.trino.spi.type.TypeTemplates.functionType;
import static io.trino.spi.type.TypeTemplates.mapType;
import static io.trino.spi.type.TypeTemplates.typeVariable;
import static io.trino.sql.gen.ClassfileExpressionUtils.accessibleType;
import static io.trino.sql.gen.ClassfileExpressionUtils.readValue;
import static io.trino.sql.gen.ClassfileExpressionUtils.sqlType;
import static io.trino.sql.gen.ClassfileExpressionUtils.writeValue;
import static io.trino.sql.gen.LambdaMetafactoryGenerator.generateMetafactory;
import static io.trino.type.UnknownType.UNKNOWN;
import static io.trino.util.Reflection.methodHandle;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.lang.reflect.AccessFlag.STATIC;

public final class MapTransformKeysFunction
        extends SqlScalarFunction
{
    private static final HiddenClassDefiner HIDDEN_CLASS_DEFINER = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
    public static final String NAME = "transform_keys";
    private static final MethodHandle STATE_FACTORY = methodHandle(MapTransformKeysFunction.class, "createState", MapType.class);

    public MapTransformKeysFunction(BlockTypeOperators blockTypeOperators)
    {
        super(FunctionMetadata.scalarBuilder(NAME)
                .signature(Signature.builder()
                        .typeVariable("K1")
                        .typeVariable("K2")
                        .typeVariable("V")
                        .returnType(mapType(typeVariable("K2"), typeVariable("V")))
                        .argumentType(mapType(typeVariable("K1"), typeVariable("V")))
                        .argumentType(functionType(typeVariable("K1"), typeVariable("V"), typeVariable("K2")))
                        .build())
                .description("Apply lambda to each entry of the map and transform the key")
                .build());
    }

    @Override
    public SpecializedSqlScalarFunction specialize(BoundSignature boundSignature, FunctionDependencies functionDependencies)
    {
        MapType inputMapType = (MapType) boundSignature.getArgumentType(0);
        Type inputKeyType = inputMapType.getKeyType();
        MapType outputMapType = (MapType) boundSignature.getReturnType();
        Type outputKeyType = outputMapType.getKeyType();
        Type valueType = outputMapType.getValueType();
        return new ChoicesSpecializedSqlScalarFunction(
                boundSignature,
                FAIL_ON_NULL,
                ImmutableList.of(NEVER_NULL, FUNCTION),
                ImmutableList.of(BinaryFunctionInterface.class),
                generateTransformKey(inputKeyType, outputKeyType, valueType),
                Optional.of(STATE_FACTORY.bindTo(outputMapType)));
    }

    @UsedByGeneratedCode
    public static Object createState(MapType mapType)
    {
        return BufferedMapValueBuilder.createBufferedDistinctStrict(mapType);
    }

    private static MethodHandle generateTransformKey(Type keyType, Type transformedKeyType, Type valueType)
    {
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(MapTransformKeysFunction.class.getPackageName() + ".MapTransformKey"))
                .access(PUBLIC, FINAL);
        definition.defaultConstructor().access(PRIVATE);
        MethodDefinition transformMap = generateTransformKeyInner(definition, keyType, transformedKeyType, valueType);

        Parameter state = arg("state", Object.class);
        Parameter session = arg("session", ConnectorSession.class);
        Parameter map = arg("map", SqlMap.class);
        Parameter function = arg("function", BinaryFunctionInterface.class);
        MethodDefinition method = definition.method("transform", SqlMap.class, state, session, map, function)
                .access(PUBLIC, STATIC);
        CodeBlock.Builder body = method.body();
        Variable mapValueBuilder = body.declare("mapValueBuilder", state.cast(BufferedMapValueBuilder.class));
        BytecodeExpression mapEntryBuilder = generateMetafactory(MapValueBuilder.class, transformMap, ImmutableList.of(session, map, function));
        body.append(TryCatch.builder()
                .tryBlock(blockBuilder()
                        .ret(mapValueBuilder.invoke("build", SqlMap.class, map.invoke("getSize", int.class), mapEntryBuilder))
                        .build())
                .catching(DuplicateMapKeyException.class, "duplicateKeyException", (catchBody, exception) -> catchBody
                        .append(exception.invoke("withDetailedMessage", DuplicateMapKeyException.class, sqlType(transformedKeyType), session).throwObject()))
                .build());

        MethodHandles.Lookup generatedLookup = HIDDEN_CLASS_DEFINER.defineClass(definition.build());
        try {
            return generatedLookup.findStatic(generatedLookup.lookupClass(), "transform", MethodType.methodType(SqlMap.class, Object.class, ConnectorSession.class, SqlMap.class, BinaryFunctionInterface.class));
        }
        catch (ReflectiveOperationException e) {
            throw new TrinoException(GENERIC_INTERNAL_ERROR, e);
        }
    }

    private static MethodDefinition generateTransformKeyInner(ClassDefinition definition, Type keyType, Type transformedKeyType, Type valueType)
    {
        Parameter session = arg("session", ConnectorSession.class);
        Parameter map = arg("map", SqlMap.class);
        Parameter function = arg("function", BinaryFunctionInterface.class);
        Parameter keyBuilder = arg("keyBuilder", BlockBuilder.class);
        Parameter valueBuilder = arg("valueBuilder", BlockBuilder.class);
        MethodDefinition method = definition.method("transform", void.class, session, map, function, keyBuilder, valueBuilder)
                .access(PRIVATE, STATIC);
        CodeBlock.Builder body = method.body();

        Class<?> keyJavaType = accessibleType(Primitives.wrap(keyType.getJavaType()));
        Class<?> transformedKeyJavaType = accessibleType(Primitives.wrap(transformedKeyType.getJavaType()));
        Class<?> valueJavaType = accessibleType(Primitives.wrap(valueType.getJavaType()));
        Variable size = body.declare("size", map.invoke("getSize", int.class));
        Variable rawOffset = body.declare("rawOffset", map.invoke("getRawOffset", int.class));
        Variable rawKeyBlock = body.declare("rawKeyBlock", map.invoke("getRawKeyBlock", Block.class));
        Variable rawValueBlock = body.declare("rawValueBlock", map.invoke("getRawValueBlock", Block.class));
        Variable index = body.declare(int.class, "index");
        Variable keyElement = body.declare(keyJavaType, "keyElement");
        Variable transformedKeyElement = body.declare(transformedKeyJavaType, "transformedKeyElement");
        Variable valueElement = body.declare(valueJavaType, "valueElement");

        CodeBlock throwNullKeyException = block(newInstance(
                TrinoException.class,
                boundConstant(INVALID_FUNCTION_ARGUMENT, ErrorCodeSupplier.class),
                constantString("map key cannot be null")).throwObject());
        CodeBlock loadKeyElement = keyType.equals(UNKNOWN)
                ? block(keyElement.set(constantNull(keyJavaType)), throwNullKeyException)
                : block(keyElement.set(readValue(keyType, rawKeyBlock, index.add(rawOffset)).cast(keyJavaType)));
        CodeBlock loadValueElement = valueType.equals(UNKNOWN)
                ? block(valueElement.set(constantNull(valueJavaType)))
                : block(IfStatement.builder()
                        .condition(rawValueBlock.invoke("isNull", boolean.class, index.add(rawOffset)))
                        .then(block(valueElement.set(constantNull(valueJavaType))))
                        .otherwise(block(valueElement.set(readValue(valueType, rawValueBlock, index.add(rawOffset)).cast(valueJavaType))))
                        .build());

        CodeBlock writeKeyElement;
        if (!transformedKeyType.equals(UNKNOWN)) {
            writeKeyElement = blockBuilder()
                    .append(transformedKeyElement.set(function.invoke("apply", Object.class, keyElement.cast(Object.class), valueElement.cast(Object.class)).cast(transformedKeyJavaType)))
                    .append(IfStatement.builder()
                            .condition(transformedKeyElement.isNull())
                            .then(throwNullKeyException)
                            .otherwise(blockBuilder()
                                    .append(writeValue(transformedKeyType, keyBuilder, transformedKeyElement))
                                    .append(valueBuilder.invoke(
                                            "append",
                                            void.class,
                                            rawValueBlock.invoke("getUnderlyingValueBlock", ValueBlock.class),
                                            rawValueBlock.invoke("getUnderlyingValuePosition", int.class, index.add(rawOffset))))
                                    .build())
                            .build())
                    .build();
        }
        else {
            writeKeyElement = throwNullKeyException;
        }

        body.append(ForLoop.builder()
                .initialize(index.set(constantInt(0)))
                .condition(index.lessThan(size))
                .update(index.increment())
                .body(block(loadKeyElement, loadValueElement, writeKeyElement))
                .build());
        body.ret();
        return method;
    }
}
