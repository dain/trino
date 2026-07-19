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
import io.airlift.classfile.Variable;
import io.trino.metadata.SqlScalarFunction;
import io.trino.spi.TrinoException;
import io.trino.spi.block.ArrayValueBuilder;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.block.BufferedArrayValueBuilder;
import io.trino.spi.function.BoundSignature;
import io.trino.spi.function.FunctionDependencies;
import io.trino.spi.function.FunctionMetadata;
import io.trino.spi.function.Signature;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.Type;
import io.trino.sql.gen.lambda.UnaryFunctionInterface;

import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Optional;

import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantNull;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.CodeBlock.blockBuilder;
import static io.airlift.classfile.Parameter.arg;
import static io.trino.spi.StandardErrorCode.GENERIC_INTERNAL_ERROR;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.FUNCTION;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.NEVER_NULL;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.FAIL_ON_NULL;
import static io.trino.spi.type.TypeTemplates.arrayType;
import static io.trino.spi.type.TypeTemplates.functionType;
import static io.trino.spi.type.TypeTemplates.typeVariable;
import static io.trino.sql.gen.ClassfileExpressionUtils.accessibleType;
import static io.trino.sql.gen.ClassfileExpressionUtils.readValue;
import static io.trino.sql.gen.ClassfileExpressionUtils.writeValue;
import static io.trino.sql.gen.LambdaMetafactoryGenerator.generateMetafactory;
import static io.trino.type.UnknownType.UNKNOWN;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.lang.reflect.AccessFlag.STATIC;

public final class ArrayTransformFunction
        extends SqlScalarFunction
{
    private static final HiddenClassDefiner HIDDEN_CLASS_DEFINER = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
    private static final MethodHandle CREATE_STATE;

    static {
        try {
            CREATE_STATE = MethodHandles.lookup().findStatic(BufferedArrayValueBuilder.class, "createBuffered", MethodType.methodType(BufferedArrayValueBuilder.class, ArrayType.class));
        }
        catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public static final ArrayTransformFunction ARRAY_TRANSFORM_FUNCTION = new ArrayTransformFunction();
    public static final String ARRAY_TRANSFORM_NAME = "transform";

    private ArrayTransformFunction()
    {
        super(FunctionMetadata.scalarBuilder(ARRAY_TRANSFORM_NAME)
                .signature(Signature.builder()
                        .typeVariable("T")
                        .typeVariable("U")
                        .returnType(arrayType(typeVariable("U")))
                        .argumentType(arrayType(typeVariable("T")))
                        .argumentType(functionType(typeVariable("T"), typeVariable("U")))
                        .build())
                .description("Apply lambda to each element of the array")
                .build());
    }

    @Override
    public SpecializedSqlScalarFunction specialize(BoundSignature boundSignature, FunctionDependencies functionDependencies)
    {
        Type inputType = ((ArrayType) boundSignature.getArgumentTypes().getFirst()).getElementType();
        ArrayType returnType = (ArrayType) boundSignature.getReturnType();
        Type outputType = returnType.getElementType();
        return new ChoicesSpecializedSqlScalarFunction(
                boundSignature,
                FAIL_ON_NULL,
                ImmutableList.of(NEVER_NULL, FUNCTION),
                ImmutableList.of(UnaryFunctionInterface.class),
                generateTransform(inputType, outputType),
                Optional.of(CREATE_STATE.bindTo(returnType)));
    }

    private static MethodHandle generateTransform(Type inputType, Type outputType)
    {
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(ArrayTransformFunction.class.getPackageName() + ".ArrayTransform"))
                .access(PUBLIC, FINAL);
        definition.defaultConstructor().access(PRIVATE);

        MethodDefinition transformValue = generateTransformValueInner(definition, inputType, outputType);

        Parameter arrayValueBuilder = arg("arrayValueBuilder", BufferedArrayValueBuilder.class);
        Parameter inputBlock = arg("block", Block.class);
        Parameter function = arg("function", UnaryFunctionInterface.class);
        MethodDefinition method = definition.method("transform", Block.class, arrayValueBuilder, inputBlock, function)
                .access(PUBLIC, STATIC);

        BytecodeExpression arrayBuilder = generateMetafactory(ArrayValueBuilder.class, transformValue, ImmutableList.of(inputBlock, function));
        BytecodeExpression entryCount = inputBlock.invoke("getPositionCount", int.class);
        method.body().ret(arrayValueBuilder.invoke("build", Block.class, entryCount, arrayBuilder));

        MethodHandles.Lookup generatedLookup = HIDDEN_CLASS_DEFINER.defineClass(definition.build());
        try {
            return generatedLookup.findStatic(generatedLookup.lookupClass(), "transform", MethodType.methodType(Block.class, BufferedArrayValueBuilder.class, Block.class, UnaryFunctionInterface.class));
        }
        catch (ReflectiveOperationException e) {
            throw new TrinoException(GENERIC_INTERNAL_ERROR, e);
        }
    }

    private static MethodDefinition generateTransformValueInner(ClassDefinition definition, Type inputType, Type outputType)
    {
        Class<?> inputJavaType = accessibleType(Primitives.wrap(inputType.getJavaType()));
        Class<?> outputJavaType = accessibleType(Primitives.wrap(outputType.getJavaType()));

        Parameter inputBlock = arg("block", Block.class);
        Parameter function = arg("function", UnaryFunctionInterface.class);
        Parameter elementBuilder = arg("elementBuilder", BlockBuilder.class);
        MethodDefinition method = definition.method("transformValue", void.class, inputBlock, function, elementBuilder)
                .access(PRIVATE, STATIC);
        CodeBlock.Builder body = method.body();

        Variable positionCount = body.declare("positionCount", inputBlock.invoke("getPositionCount", int.class));
        Variable position = body.declare(int.class, "position");
        Variable inputElement = body.declare(inputJavaType, "inputElement");
        Variable outputElement = body.declare(outputJavaType, "outputElement");

        CodeBlock loadInputElement;
        if (!inputType.equals(UNKNOWN)) {
            loadInputElement = block(IfStatement.builder()
                    .condition(inputBlock.invoke("isNull", boolean.class, position))
                    .then(block(inputElement.set(constantNull(inputJavaType))))
                    .otherwise(block(inputElement.set(readValue(inputType, inputBlock, position).cast(inputJavaType))))
                    .build());
        }
        else {
            loadInputElement = block(inputElement.set(constantNull(inputJavaType)));
        }

        CodeBlock writeOutputElement;
        if (!outputType.equals(UNKNOWN)) {
            writeOutputElement = block(IfStatement.builder()
                    .condition(outputElement.isNull())
                    .then(block(elementBuilder.invoke("appendNull", BlockBuilder.class)))
                    .otherwise(block(writeValue(outputType, elementBuilder, outputElement)))
                    .build());
        }
        else {
            writeOutputElement = block(elementBuilder.invoke("appendNull", BlockBuilder.class));
        }

        body.append(ForLoop.builder()
                .initialize(position.set(constantInt(0)))
                .condition(position.lessThan(positionCount))
                .update(position.increment())
                .body(blockBuilder()
                        .append(loadInputElement)
                        .append(outputElement.set(function.invoke("apply", Object.class, inputElement.cast(Object.class)).cast(outputJavaType)))
                        .append(writeOutputElement)
                        .build())
                .build());
        body.ret();
        return method;
    }
}
