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
package io.trino.sql.routine;

import com.google.common.collect.ImmutableList;
import io.trino.Session;
import io.trino.execution.warnings.WarningCollector;
import io.trino.metadata.FunctionManager;
import io.trino.metadata.ResolvedFunction;
import io.trino.metadata.TestingFunctionResolution;
import io.trino.security.AllowAllAccessControl;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.FunctionType;
import io.trino.spi.type.Type;
import io.trino.sql.PlannerContext;
import io.trino.sql.ir.Array;
import io.trino.sql.ir.Bind;
import io.trino.sql.ir.Constant;
import io.trino.sql.ir.Expression;
import io.trino.sql.ir.Lambda;
import io.trino.sql.ir.Reference;
import io.trino.sql.parser.SqlParser;
import io.trino.sql.planner.Symbol;
import io.trino.sql.routine.ir.IrBlock;
import io.trino.sql.routine.ir.IrReturn;
import io.trino.sql.routine.ir.IrRoutine;
import io.trino.sql.routine.ir.IrSet;
import io.trino.sql.routine.ir.IrStatement;
import io.trino.sql.routine.ir.IrVariable;
import io.trino.sql.tree.FunctionSpecification;
import io.trino.transaction.TransactionManager;
import org.intellij.lang.annotations.Language;

import java.util.ArrayList;
import java.util.List;

import static io.trino.metadata.FunctionManager.createTestingFunctionManager;
import static io.trino.spi.function.OperatorType.ADD;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.sql.analyzer.TypeDescriptorProvider.fromTypes;
import static io.trino.sql.ir.IrExpressions.call;
import static io.trino.sql.planner.TestingPlannerContext.plannerContextBuilder;
import static io.trino.sql.routine.SqlRoutinePlanner.variableReferenceName;
import static io.trino.testing.TestingSession.testSessionBuilder;
import static io.trino.testing.TransactionBuilder.transaction;
import static io.trino.transaction.InMemoryTransactionManager.createTestTransactionManager;
import static io.trino.type.CharVarcharCoercion.SQL_STANDARD;
import static java.util.Objects.requireNonNull;

final class SqlRoutineCompilerTestUtils
{
    static final Session SESSION = testSessionBuilder().build();

    private static final SqlParser SQL_PARSER = new SqlParser();
    private static final TransactionManager TRANSACTION_MANAGER = createTestTransactionManager();
    private static final PlannerContext PLANNER_CONTEXT = plannerContextBuilder()
            .withTransactionManager(TRANSACTION_MANAGER)
            .build();

    private SqlRoutineCompilerTestUtils() {}

    static SqlRoutineCompiler compiler()
    {
        FunctionManager functionManager = createTestingFunctionManager();
        return new SqlRoutineCompiler(functionManager, PLANNER_CONTEXT.getMetadata(), PLANNER_CONTEXT.getTypeManager());
    }

    static IrRoutine plan(@Language("SQL") String sql)
    {
        IrRoutine[] result = new IrRoutine[1];
        transaction(TRANSACTION_MANAGER, PLANNER_CONTEXT.getMetadata(), new AllowAllAccessControl())
                .singleStatement()
                .execute(SESSION, session -> {
                    FunctionSpecification function = SQL_PARSER.createFunctionSpecification(sql);
                    SqlRoutineAnalyzer analyzer = new SqlRoutineAnalyzer(PLANNER_CONTEXT, WarningCollector.NOOP);
                    SqlRoutineAnalysis analysis = analyzer.analyze(session, new AllowAllAccessControl(), function);
                    result[0] = new SqlRoutinePlanner(PLANNER_CONTEXT).planSqlFunction(session, analysis);
                });
        return requireNonNull(result[0], "routine was not planned");
    }

    static IrRoutine incrementRoutine(int statementCount)
    {
        IrVariable value = new IrVariable(0, BIGINT, new Constant(BIGINT, 0L));
        ResolvedFunction add = operator(ADD, BIGINT, BIGINT);
        List<IrStatement> statements = new ArrayList<>(statementCount + 1);
        for (int index = 0; index < statementCount; index++) {
            statements.add(new IrSet(value, call(add, reference(value), new Constant(BIGINT, 1L))));
        }
        statements.add(new io.trino.sql.routine.ir.IrReturn(reference(value)));
        return new IrRoutine(BIGINT, ImmutableList.of(), new IrBlock(ImmutableList.of(value), statements));
    }

    static IrRoutine inputIncrementRoutine(int statementCount)
    {
        IrVariable input = new IrVariable(0, BIGINT, new Constant(BIGINT, 0L));
        IrVariable value = new IrVariable(1, BIGINT, reference(input));
        ResolvedFunction add = operator(ADD, BIGINT, BIGINT);
        List<IrStatement> statements = new ArrayList<>(statementCount + 1);
        for (int index = 0; index < statementCount; index++) {
            statements.add(new IrSet(value, call(add, reference(value), new Constant(BIGINT, 1L))));
        }
        statements.add(new io.trino.sql.routine.ir.IrReturn(reference(value)));
        return new IrRoutine(BIGINT, ImmutableList.of(input), new IrBlock(ImmutableList.of(value), statements));
    }

    static IrRoutine lambdaCachedRoutine()
    {
        return plan(
                """
                FUNCTION lambda_cached(p BIGINT)
                RETURNS BIGINT
                RETURN transform(ARRAY[p], x -> x + length(current_user))[1] +
                        length(regexp_replace('abc', 'b', 'x'))
                """);
    }

    static IrRoutine capturedLambdaRoutine(int captures)
    {
        TestingFunctionResolution functions = new TestingFunctionResolution();
        ImmutableList.Builder<Symbol> arguments = ImmutableList.builderWithExpectedSize(captures + 1);
        ImmutableList.Builder<Expression> values = ImmutableList.builderWithExpectedSize(captures);
        for (int index = 0; index < captures; index++) {
            arguments.add(new Symbol(BIGINT, "capture_" + index));
            values.add(new Constant(BIGINT, (long) index));
        }
        Symbol value = new Symbol(BIGINT, "value");
        arguments.add(value);

        Lambda lambda = new Lambda(arguments.build(), new Reference(BIGINT, value.name()));
        Bind bind = new Bind(values.build(), lambda);
        ArrayType arrayType = new ArrayType(BIGINT);
        FunctionType unaryFunction = new FunctionType(ImmutableList.of(BIGINT), BIGINT);
        ResolvedFunction transform = functions.resolveFunction("transform", fromTypes(arrayType, unaryFunction));
        Expression expression = call(transform, new Array(BIGINT, ImmutableList.of(new Constant(BIGINT, 37L))), bind);
        return new IrRoutine(arrayType, ImmutableList.of(), new IrReturn(expression));
    }

    static Expression reference(IrVariable variable)
    {
        return new Reference(variable.type(), variableReferenceName(variable));
    }

    private static ResolvedFunction operator(io.trino.spi.function.OperatorType operator, Type... argumentTypes)
    {
        return PLANNER_CONTEXT.getMetadata().resolveOperator(SQL_STANDARD, operator, ImmutableList.copyOf(argumentTypes));
    }
}
