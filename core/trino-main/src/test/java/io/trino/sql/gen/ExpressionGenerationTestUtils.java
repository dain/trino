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

import com.google.common.collect.ImmutableList;
import io.trino.metadata.ResolvedFunction;
import io.trino.metadata.TestingFunctionResolution;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.FunctionType;
import io.trino.spi.type.Type;
import io.trino.sql.ir.Array;
import io.trino.sql.ir.Bind;
import io.trino.sql.ir.Constant;
import io.trino.sql.ir.Expression;
import io.trino.sql.ir.Lambda;
import io.trino.sql.ir.Logical;
import io.trino.sql.ir.Reference;
import io.trino.sql.planner.Symbol;

import java.util.ArrayList;
import java.util.List;

import static io.trino.spi.function.OperatorType.ADD;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.sql.analyzer.TypeDescriptorProvider.fromTypes;
import static io.trino.sql.ir.ComparisonOperator.EQUAL;
import static io.trino.sql.ir.IrExpressions.call;
import static io.trino.sql.ir.Logical.Operator.OR;
import static io.trino.sql.ir.TestingIr.comparison;

final class ExpressionGenerationTestUtils
{
    private ExpressionGenerationTestUtils() {}

    static Expression wideFilter(int terms)
    {
        Reference input = new Reference(BIGINT, "$col_0");
        List<Expression> comparisons = new ArrayList<>(terms);
        for (int index = 0; index < terms; index++) {
            comparisons.add(comparison(EQUAL, input, new Constant(BIGINT, (long) index)));
        }
        if (comparisons.size() == 1) {
            return comparisons.getFirst();
        }
        return new Logical(OR, comparisons);
    }

    static Expression deepFilter(int depth)
    {
        Expression expression = new Constant(BOOLEAN, false);
        Reference input = new Reference(BIGINT, "$col_0");
        for (int index = 0; index < depth; index++) {
            expression = Logical.or(
                    comparison(EQUAL, input, new Constant(BIGINT, (long) index)),
                    expression);
        }
        return expression;
    }

    static Expression capturedLambda(TestingFunctionResolution functions, int captures)
    {
        ImmutableList.Builder<Symbol> arguments = ImmutableList.builderWithExpectedSize(captures + 1);
        ImmutableList.Builder<Expression> values = ImmutableList.builderWithExpectedSize(captures);
        List<Symbol> capturedSymbols = new ArrayList<>(captures);
        for (int index = 0; index < captures; index++) {
            Symbol capture = new Symbol(BIGINT, "capture_" + index);
            arguments.add(capture);
            capturedSymbols.add(capture);
            values.add(new Constant(BIGINT, (long) index + 1));
        }
        Symbol value = new Symbol(BIGINT, "value");
        arguments.add(value);

        ResolvedFunction add = functions.resolveOperator(ADD, ImmutableList.of(BIGINT, BIGINT));
        Expression body = new Reference(BIGINT, value.name());
        for (Symbol capture : capturedSymbols) {
            body = call(add, body, new Reference(BIGINT, capture.name()));
        }
        Lambda lambda = new Lambda(arguments.build(), body);
        Bind bind = new Bind(values.build(), lambda);
        FunctionType unaryBigint = new FunctionType(ImmutableList.of(BIGINT), BIGINT);
        ResolvedFunction transform = functions.resolveFunction("transform", fromTypes(new ArrayType(BIGINT), unaryBigint));
        return call(transform, new Array(BIGINT, ImmutableList.of(new Constant(BIGINT, 37L))), bind);
    }

    static long capturedLambdaExpectedValue(int captures)
    {
        return 37L + ((long) captures * (captures + 1) / 2);
    }

    static Expression capturedLambdaBoundary(TestingFunctionResolution functions, Type type, int captures)
    {
        ImmutableList.Builder<Symbol> arguments = ImmutableList.builderWithExpectedSize(captures + 1);
        ImmutableList.Builder<Expression> values = ImmutableList.builderWithExpectedSize(captures);
        for (int index = 0; index < captures; index++) {
            arguments.add(new Symbol(type, "capture_" + index));
            Object capture;
            if (type.getJavaType() == long.class) {
                capture = (long) index;
            }
            else {
                capture = (double) index;
            }
            values.add(new Constant(type, capture));
        }
        Symbol value = new Symbol(type, "value");
        arguments.add(value);

        Lambda lambda = new Lambda(arguments.build(), new Reference(type, value.name()));
        Bind bind = new Bind(values.build(), lambda);
        FunctionType unaryFunction = new FunctionType(ImmutableList.of(type), type);
        ResolvedFunction apply = functions.resolveFunction("apply", fromTypes(type, unaryFunction));
        Object input;
        if (type.getJavaType() == long.class) {
            input = 37L;
        }
        else {
            input = 37.0;
        }
        return call(apply, new Constant(type, input), bind);
    }
}
