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
import io.trino.metadata.ResolvedFunction;
import io.trino.metadata.TestingFunctionResolution;
import io.trino.spi.block.Block;
import io.trino.spi.block.SqlRow;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.function.InvocationConvention;
import io.trino.spi.function.ScalarFunctionImplementation;
import io.trino.spi.type.RowType;
import io.trino.spi.type.Type;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.List;

import static io.trino.block.BlockAssertions.createLongsBlock;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.NEVER_NULL;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.FAIL_ON_NULL;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.testing.TestingConnectorSession.SESSION;
import static java.lang.invoke.MethodType.methodType;
import static java.util.Objects.requireNonNull;

public final class RowToRowCastTestSupport
{
    private static final InvocationConvention INVOCATION_CONVENTION = new InvocationConvention(List.of(NEVER_NULL), FAIL_ON_NULL, true, false);

    private RowToRowCastTestSupport() {}

    public static GeneratedCast generate(int fieldCount)
    {
        return generate(new TestingFunctionResolution(), anonymousRowType(fieldCount, BIGINT), anonymousRowType(fieldCount, DOUBLE));
    }

    public static GeneratedCast generate(TestingFunctionResolution functions, RowType fromType, RowType toType)
    {
        requireNonNull(functions, "functions is null");
        requireNonNull(fromType, "fromType is null");
        requireNonNull(toType, "toType is null");

        ResolvedFunction resolvedFunction = functions.getCoercion(fromType, toType);
        ScalarFunctionImplementation implementation = functions.getPlannerContext().getFunctionManager()
                .getScalarFunctionImplementation(resolvedFunction, INVOCATION_CONVENTION);
        if (implementation.getInstanceFactory().isPresent()) {
            throw new AssertionError("row cast unexpectedly has an instance factory");
        }

        MethodHandle directMethod = implementation.getMethodHandle();
        Class<?> generatedClass = MethodHandles.lookup().revealDirect(directMethod).getDeclaringClass();
        MethodHandle method = directMethod.asType(methodType(SqlRow.class, ConnectorSession.class, SqlRow.class));
        return new GeneratedCast(implementation, method, generatedClass, fromType, toType);
    }

    public static RowType anonymousRowType(int fieldCount, Type fieldType)
    {
        return RowType.anonymous(java.util.Collections.nCopies(fieldCount, fieldType));
    }

    public static RowType namedRowType(int fieldCount, Type fieldType, String prefix)
    {
        ImmutableList.Builder<RowType.Field> fields = ImmutableList.builderWithExpectedSize(fieldCount);
        for (int field = 0; field < fieldCount; field++) {
            fields.add(RowType.field(prefix + field, fieldType));
        }
        return RowType.from(fields.build());
    }

    public static SqlRow bigintRow(int fieldCount, long seed)
    {
        Block[] fieldBlocks = new Block[fieldCount];
        for (int field = 0; field < fieldCount; field++) {
            fieldBlocks[field] = createLongsBlock(Long.valueOf(seed + field));
        }
        return new SqlRow(0, fieldBlocks);
    }

    public record GeneratedCast(
            ScalarFunctionImplementation implementation,
            MethodHandle method,
            Class<?> generatedClass,
            RowType fromType,
            RowType toType)
    {
        public GeneratedCast
        {
            requireNonNull(implementation, "implementation is null");
            requireNonNull(method, "method is null");
            requireNonNull(generatedClass, "generatedClass is null");
            requireNonNull(fromType, "fromType is null");
            requireNonNull(toType, "toType is null");
        }

        public SqlRow execute(SqlRow input)
                throws Throwable
        {
            return (SqlRow) method.invokeExact((ConnectorSession) SESSION, input);
        }
    }
}
