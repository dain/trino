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

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import io.trino.metadata.InternalFunctionDependencies;
import io.trino.spi.block.Block;
import io.trino.spi.block.SqlMap;
import io.trino.spi.function.BoundSignature;
import io.trino.spi.function.FunctionDependencies;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.FunctionType;
import io.trino.spi.type.MapType;
import io.trino.sql.gen.lambda.BinaryFunctionInterface;
import io.trino.sql.gen.lambda.UnaryFunctionInterface;
import io.trino.type.BlockTypeOperators;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.List;

import static com.google.common.collect.Iterables.getOnlyElement;
import static io.trino.block.BlockAssertions.createLongSequenceBlock;
import static io.trino.metadata.GlobalFunctionCatalog.builtinFunctionName;
import static io.trino.spi.block.MapHashTables.HashBuildMode.STRICT_NOT_DISTINCT_FROM;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.testing.TestingConnectorSession.SESSION;
import static io.trino.util.StructuralTestUtil.mapType;
import static java.util.Objects.requireNonNull;

public final class CollectionLambdaTestSupport
{
    private static final ArrayType ARRAY_TYPE = new ArrayType(BIGINT);
    private static final MapType MAP_TYPE = mapType(BIGINT, BIGINT);
    private static final MapTransformKeysFunction MAP_TRANSFORM_KEYS_FUNCTION = new MapTransformKeysFunction(new BlockTypeOperators());
    private static final FunctionDependencies NO_FUNCTION_DEPENDENCIES = new InternalFunctionDependencies(
            (_, _) -> { throw new UnsupportedOperationException(); },
            ImmutableMap.of(),
            ImmutableSet.of());

    private CollectionLambdaTestSupport() {}

    public enum Family
    {
        ARRAY_TRANSFORM,
        MAP_FILTER,
        MAP_TRANSFORM_KEYS,
        MAP_TRANSFORM_VALUES,
    }

    public static GeneratedFunction generate(Family family, int inputSize)
    {
        return specialize(family).withInput(inputSize);
    }

    public static GeneratedSpecialization specialize(Family family)
    {
        requireNonNull(family, "family is null");

        ChoicesSpecializedSqlScalarFunction specialized;
        switch (family) {
            case ARRAY_TRANSFORM -> specialized = (ChoicesSpecializedSqlScalarFunction) ArrayTransformFunction.ARRAY_TRANSFORM_FUNCTION.specialize(new BoundSignature(
                    builtinFunctionName(ArrayTransformFunction.ARRAY_TRANSFORM_NAME),
                    ARRAY_TYPE,
                    List.of(ARRAY_TYPE, new FunctionType(List.of(BIGINT), BIGINT))), NO_FUNCTION_DEPENDENCIES);
            case MAP_FILTER -> specialized = (ChoicesSpecializedSqlScalarFunction) MapFilterFunction.MAP_FILTER_FUNCTION.specialize(new BoundSignature(
                    builtinFunctionName("map_filter"),
                    MAP_TYPE,
                    List.of(MAP_TYPE, new FunctionType(List.of(BIGINT, BIGINT), io.trino.spi.type.BooleanType.BOOLEAN))), NO_FUNCTION_DEPENDENCIES);
            case MAP_TRANSFORM_KEYS -> specialized = (ChoicesSpecializedSqlScalarFunction) MAP_TRANSFORM_KEYS_FUNCTION.specialize(new BoundSignature(
                    builtinFunctionName(MapTransformKeysFunction.NAME),
                    MAP_TYPE,
                    List.of(MAP_TYPE, new FunctionType(List.of(BIGINT, BIGINT), BIGINT))), NO_FUNCTION_DEPENDENCIES);
            case MAP_TRANSFORM_VALUES -> specialized = (ChoicesSpecializedSqlScalarFunction) MapTransformValuesFunction.MAP_TRANSFORM_VALUES_FUNCTION.specialize(new BoundSignature(
                    builtinFunctionName("transform_values"),
                    MAP_TYPE,
                    List.of(MAP_TYPE, new FunctionType(List.of(BIGINT, BIGINT), BIGINT))), NO_FUNCTION_DEPENDENCIES);
            default -> throw new IllegalArgumentException("Unsupported family: " + family);
        }

        ChoicesSpecializedSqlScalarFunction.ScalarImplementationChoice choice = getOnlyElement(specialized.getChoices());
        MethodHandle method = choice.getMethodHandle();
        MethodHandle factory = choice.getInstanceFactory().orElseThrow();
        Class<?> generatedClass = MethodHandles.lookup().revealDirect(method).getDeclaringClass();
        return new GeneratedSpecialization(family, method, factory, generatedClass);
    }

    public record GeneratedSpecialization(Family family, MethodHandle method, MethodHandle factory, Class<?> generatedClass)
    {
        public GeneratedSpecialization
        {
            requireNonNull(family, "family is null");
            requireNonNull(method, "method is null");
            requireNonNull(factory, "factory is null");
            requireNonNull(generatedClass, "generatedClass is null");
        }

        public GeneratedFunction withInput(int inputSize)
        {
            Object input = switch (family) {
                case ARRAY_TRANSFORM -> createLongSequenceBlock(0, inputSize);
                case MAP_FILTER, MAP_TRANSFORM_KEYS, MAP_TRANSFORM_VALUES -> createMap(inputSize);
            };
            return new GeneratedFunction(family, method, factory, generatedClass, input);
        }
    }

    private static SqlMap createMap(int size)
    {
        Block keys = createLongSequenceBlock(0, size);
        Block values = createLongSequenceBlock(100, 100 + size);
        return new SqlMap(MAP_TYPE, STRICT_NOT_DISTINCT_FROM, keys, values);
    }

    public record GeneratedFunction(Family family, MethodHandle method, MethodHandle factory, Class<?> generatedClass, Object input)
    {
        public GeneratedFunction
        {
            requireNonNull(family, "family is null");
            requireNonNull(method, "method is null");
            requireNonNull(factory, "factory is null");
            requireNonNull(generatedClass, "generatedClass is null");
            requireNonNull(input, "input is null");
        }

        public Object newState()
                throws Throwable
        {
            return factory.invoke();
        }

        public Object execute(Object state, Object function)
                throws Throwable
        {
            return switch (family) {
                case ARRAY_TRANSFORM -> (Block) method.invoke(state, (Block) input, (UnaryFunctionInterface) function);
                case MAP_FILTER -> (SqlMap) method.invoke(state, (SqlMap) input, (BinaryFunctionInterface) function);
                case MAP_TRANSFORM_KEYS -> (SqlMap) method.invoke(state, SESSION, (SqlMap) input, (BinaryFunctionInterface) function);
                case MAP_TRANSFORM_VALUES -> (SqlMap) method.invoke(state, (SqlMap) input, (BinaryFunctionInterface) function);
            };
        }

        public Object identityFunction()
        {
            return switch (family) {
                case ARRAY_TRANSFORM -> (UnaryFunctionInterface) value -> value;
                case MAP_FILTER -> (BinaryFunctionInterface) (_, _) -> true;
                case MAP_TRANSFORM_KEYS -> (BinaryFunctionInterface) (key, _) -> key;
                case MAP_TRANSFORM_VALUES -> (BinaryFunctionInterface) (_, value) -> value;
            };
        }

        public int resultSize(Object result)
        {
            return switch (family) {
                case ARRAY_TRANSFORM -> ((Block) result).getPositionCount();
                case MAP_FILTER, MAP_TRANSFORM_KEYS, MAP_TRANSFORM_VALUES -> ((SqlMap) result).getSize();
            };
        }
    }
}
