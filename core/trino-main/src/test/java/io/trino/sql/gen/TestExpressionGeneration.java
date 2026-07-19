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
import com.google.common.collect.ImmutableMap;
import io.airlift.classfile.CompiledUnit;
import io.airlift.units.Duration;
import io.trino.metadata.InternalFunctionBundle;
import io.trino.metadata.TestingFunctionResolution;
import io.trino.operator.project.PageFilter;
import io.trino.operator.project.PageProjection;
import io.trino.operator.project.SelectedPositions;
import io.trino.spi.Page;
import io.trino.spi.block.Block;
import io.trino.spi.connector.SourcePage;
import io.trino.spi.function.ScalarFunction;
import io.trino.spi.function.SqlNullable;
import io.trino.spi.function.SqlType;
import io.trino.spi.type.ArrayType;
import io.trino.sql.gen.lambda.UnaryFunctionInterface;
import io.trino.sql.ir.Constant;
import io.trino.sql.ir.Expression;
import io.trino.sql.ir.Lambda;
import io.trino.sql.ir.Logical;
import io.trino.sql.ir.Match;
import io.trino.sql.ir.MatchClause;
import io.trino.sql.ir.Reference;
import io.trino.sql.planner.Symbol;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static io.trino.block.BlockAssertions.createLongSequenceBlock;
import static io.trino.block.BlockAssertions.createLongsBlock;
import static io.trino.operator.scalar.ApplyFunction.APPLY_FUNCTION;
import static io.trino.spi.StandardErrorCode.NOT_SUPPORTED;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.sql.analyzer.TypeDescriptorProvider.fromTypes;
import static io.trino.sql.gen.ExpressionGenerationTestUtils.capturedLambdaBoundary;
import static io.trino.sql.gen.ExpressionGenerationTestUtils.capturedLambdaExpectedValue;
import static io.trino.sql.ir.ComparisonOperator.EQUAL;
import static io.trino.sql.ir.IrExpressions.call;
import static io.trino.sql.ir.Logical.Operator.AND;
import static io.trino.sql.ir.Logical.Operator.OR;
import static io.trino.sql.ir.TestingIr.comparison;
import static io.trino.testing.TestingConnectorSession.SESSION;
import static io.trino.testing.assertions.Assert.assertEventually;
import static io.trino.testing.assertions.TrinoExceptionAssert.assertTrinoExceptionThrownBy;
import static io.trino.type.CharVarcharCoercion.SQL_STANDARD;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestExpressionGeneration
{
    private static final long THROWING_TERM = -1;
    private static final ThreadLocal<List<Long>> LOGICAL_CALLS = ThreadLocal.withInitial(ArrayList::new);
    private static final TestingFunctionResolution FUNCTIONS = new TestingFunctionResolution(InternalFunctionBundle.builder()
            .function(APPLY_FUNCTION)
            .scalar(TrackingBooleanFunction.class)
            .build());
    private static final Map<Symbol, Integer> LAYOUT = ImmutableMap.of(new Symbol(BIGINT, "$col_0"), 0);

    @Test
    void testGeneratedTopology()
            throws ReflectiveOperationException
    {
        PageFunctionCompiler compiler = FUNCTIONS.getPageFunctionCompiler();

        PageProjection projection = compiler.compileProjection(ExpressionGenerationTestUtils.capturedLambda(FUNCTIONS, 2), LAYOUT, SQL_STANDARD, Optional.of("topology")).get();
        Field workFactoryField = projection.getClass().getDeclaredField("pageProjectionWorkFactory");
        workFactoryField.setAccessible(true);
        Class<?> projectionClass = ((MethodHandle) workFactoryField.get(projection)).type().returnType();
        assertHiddenGeneratedClass(projectionClass, PageProjectionWork.class);

        PageFilter filter = compiler.compileFilter(ExpressionGenerationTestUtils.wideFilter(2), LAYOUT, SQL_STANDARD, Optional.of("topology")).get();
        assertHiddenGeneratedClass(filter.getClass(), PageFilter.class);

        Lambda lambda = new Lambda(
                ImmutableList.of(new Symbol(BIGINT, "value")),
                new Reference(BIGINT, "value"));
        Class<? extends Supplier<Object>> providerClass = ClassfileLambdaGenerator.compileLambdaProvider(
                lambda,
                FUNCTIONS.getPlannerContext().getFunctionManager(),
                FUNCTIONS.getMetadata(),
                FUNCTIONS.getPlannerContext().getTypeManager(),
                SQL_STANDARD,
                UnaryFunctionInterface.class);
        assertHiddenGeneratedClass(providerClass, Supplier.class);
        assertThat(providerClass.getDeclaredMethods())
                .extracting(java.lang.reflect.Method::getName)
                .contains("get", "lambda_0");
    }

    private static void assertHiddenGeneratedClass(Class<?> generatedClass, Class<?> generatedInterface)
    {
        assertThat(generatedClass.isHidden()).isTrue();
        assertThat(generatedClass.getPackageName()).isEqualTo("io.trino.sql.gen");
        assertThat(generatedClass).isAssignableTo(generatedInterface);
    }

    @Test
    void testGeneratedClassesAreCollectable()
    {
        WeakReference<Class<?>> projectionClass = compileCollectableProjection();
        WeakReference<Class<?>> filterClass = compileCollectableFilter();
        WeakReference<Class<?>> lambdaProviderClass = compileCollectableLambdaProvider();

        assertEventually(new Duration(10, SECONDS), () -> {
            System.gc();
            assertThat(projectionClass.get()).isNull();
            assertThat(filterClass.get()).isNull();
            assertThat(lambdaProviderClass.get()).isNull();
        });
    }

    private static WeakReference<Class<?>> compileCollectableProjection()
    {
        PageProjection projection = FUNCTIONS.getPageFunctionCompiler()
                .compileProjection(ExpressionGenerationTestUtils.capturedLambda(FUNCTIONS, 2), LAYOUT, SQL_STANDARD, Optional.empty())
                .get();
        SourcePage page = projection.getInputChannels().getInputChannels(SourcePage.create(new Page(createLongSequenceBlock(0, 1))));
        assertThat(projection.project(SESSION, page, SelectedPositions.positionsRange(0, 1)).getPositionCount()).isEqualTo(1);
        try {
            Field workFactoryField = projection.getClass().getDeclaredField("pageProjectionWorkFactory");
            workFactoryField.setAccessible(true);
            return new WeakReference<>(((MethodHandle) workFactoryField.get(projection)).type().returnType());
        }
        catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static WeakReference<Class<?>> compileCollectableFilter()
    {
        PageFilter filter = FUNCTIONS.getPageFunctionCompiler()
                .compileFilter(ExpressionGenerationTestUtils.wideFilter(2), LAYOUT, SQL_STANDARD, Optional.empty())
                .get();
        return new WeakReference<>(filter.getClass());
    }

    private static WeakReference<Class<?>> compileCollectableLambdaProvider()
    {
        Lambda lambda = new Lambda(
                ImmutableList.of(new Symbol(BIGINT, "value")),
                new Reference(BIGINT, "value"));
        Class<? extends Supplier<Object>> providerClass = ClassfileLambdaGenerator.compileLambdaProvider(
                lambda,
                FUNCTIONS.getPlannerContext().getFunctionManager(),
                FUNCTIONS.getMetadata(),
                FUNCTIONS.getPlannerContext().getTypeManager(),
                SQL_STANDARD,
                UnaryFunctionInterface.class);
        try {
            Supplier<Object> provider = providerClass.getConstructor(io.trino.spi.connector.ConnectorSession.class).newInstance(SESSION);
            assertThat(provider.get()).isInstanceOf(UnaryFunctionInterface.class);
        }
        catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        return new WeakReference<>(providerClass);
    }

    @Test
    void testLambdaProviderReusesLambdaIdentity()
            throws ReflectiveOperationException
    {
        Lambda lambda = new Lambda(
                ImmutableList.of(new Symbol(BIGINT, "value")),
                new Reference(BIGINT, "value"));
        Class<? extends Supplier<Object>> providerClass = ClassfileLambdaGenerator.compileLambdaProvider(
                lambda,
                FUNCTIONS.getPlannerContext().getFunctionManager(),
                FUNCTIONS.getMetadata(),
                FUNCTIONS.getPlannerContext().getTypeManager(),
                SQL_STANDARD,
                UnaryFunctionInterface.class);

        Supplier<Object> firstProvider = providerClass.getConstructor(io.trino.spi.connector.ConnectorSession.class).newInstance(SESSION);
        Object firstLambda = firstProvider.get();
        assertThat(firstProvider.get()).isSameAs(firstLambda);

        Supplier<Object> secondProvider = providerClass.getConstructor(io.trino.spi.connector.ConnectorSession.class).newInstance(SESSION);
        assertThat(secondProvider.get()).isNotSameAs(firstLambda);
    }

    @Test
    void testGeometricScalingFloor()
    {
        for (int size : new int[] {1, 8, 64, 256, 512}) {
            assertFilterLifecycle(ExpressionGenerationTestUtils.wideFilter(size), size, "WIDE");
            assertFilterLifecycle(ExpressionGenerationTestUtils.deepFilter(size), size, "DEEP");
        }
        for (int captures : new int[] {0, 1, 8, 32}) {
            assertProjectionLifecycle(ExpressionGenerationTestUtils.capturedLambda(FUNCTIONS, captures), captures, "CAPTURE", capturedLambdaExpectedValue(captures));
        }
    }

    @Test
    void testWideLogicalUsesCompilerOwnedHelpers()
    {
        Expression filter = ExpressionGenerationTestUtils.wideFilter(512);
        ClassfilePageFunctionCompiler compiler = new ClassfilePageFunctionCompiler(
                FUNCTIONS.getPlannerContext().getFunctionManager(),
                FUNCTIONS.getMetadata(),
                FUNCTIONS.getPlannerContext().getTypeManager());
        CompiledUnit unit = compiler.compileFilterUnit(filter, LAYOUT, SQL_STANDARD, Optional.empty());
        assertThat(unit.report().classes().stream()
                .flatMap(classInfo -> classInfo.methods().stream())
                .map(method -> method.name()))
                .anyMatch(name -> name.startsWith("filter$blocks$"));

        assertFilterLifecycle(filter, 512, "WIDE");
    }

    @Test
    void testLogicalStateOrderNullAndShortCircuit()
    {
        try {
            assertLogicalEvaluation(new Logical(OR, ImmutableList.of(
                    logicalTerm(1, false),
                    logicalTerm(2, true),
                    logicalTerm(THROWING_TERM, false))), true, 1L, 2L);
            assertLogicalEvaluation(new Logical(AND, ImmutableList.of(
                    logicalTerm(1, true),
                    logicalTerm(2, false),
                    logicalTerm(THROWING_TERM, true))), false, 1L, 2L);

            assertLogicalEvaluation(new Logical(OR, ImmutableList.of(logicalTerm(1, null), logicalTerm(2, true))), true, 1L, 2L);
            assertLogicalEvaluation(new Logical(OR, ImmutableList.of(logicalTerm(1, null), logicalTerm(2, false))), null, 1L, 2L);
            assertLogicalEvaluation(new Logical(OR, ImmutableList.of(logicalTerm(1, false), logicalTerm(2, false))), false, 1L, 2L);

            assertLogicalEvaluation(new Logical(AND, ImmutableList.of(logicalTerm(1, null), logicalTerm(2, false))), false, 1L, 2L);
            assertLogicalEvaluation(new Logical(AND, ImmutableList.of(logicalTerm(1, null), logicalTerm(2, true))), null, 1L, 2L);
            assertLogicalEvaluation(new Logical(AND, ImmutableList.of(logicalTerm(1, true), logicalTerm(2, true))), true, 1L, 2L);

            LOGICAL_CALLS.get().clear();
            Expression reachesThrowingTerm = new Logical(OR, ImmutableList.of(logicalTerm(1, false), logicalTerm(THROWING_TERM, true)));
            assertThatThrownBy(() -> evaluateProjection(reachesThrowingTerm))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("throwing logical term");
            assertThat(LOGICAL_CALLS.get()).containsExactly(1L, THROWING_TERM);
        }
        finally {
            LOGICAL_CALLS.remove();
        }
    }

    @Test
    void testNestedMatchRetainsOuterOperandBinding()
    {
        Symbol outer = new Symbol(BIGINT, "outer");
        Symbol inner = new Symbol(BIGINT, "inner");
        Match nested = new Match(
                new Constant(BIGINT, 2L),
                ImmutableList.of(new MatchClause(
                        new Lambda(ImmutableList.of(inner), comparison(EQUAL, new Reference(BIGINT, inner.name()), new Constant(BIGINT, 2L))),
                        comparison(EQUAL, new Reference(BIGINT, outer.name()), new Constant(BIGINT, 1L)))),
                new Constant(BOOLEAN, false));
        Match expression = new Match(
                new Constant(BIGINT, 1L),
                ImmutableList.of(new MatchClause(
                        new Lambda(ImmutableList.of(outer), nested),
                        new Constant(BOOLEAN, true))),
                new Constant(BOOLEAN, false));

        assertThat(evaluateProjection(expression)).isEqualTo(true);
    }

    private static void assertLogicalEvaluation(Expression expression, Boolean expected, Long... expectedCalls)
    {
        LOGICAL_CALLS.get().clear();
        assertThat(evaluateProjection(expression)).isEqualTo(expected);
        assertThat(LOGICAL_CALLS.get()).containsExactly(expectedCalls);
    }

    private static Expression logicalTerm(long id, Boolean value)
    {
        return call(
                FUNCTIONS.resolveFunction("tracking_boolean", fromTypes(BIGINT, BOOLEAN)),
                new Constant(BIGINT, id),
                new Constant(BOOLEAN, value));
    }

    private static Object evaluateProjection(Expression expression)
    {
        PageProjection projection = FUNCTIONS.getPageFunctionCompiler()
                .compileProjection(expression, Map.of(), SQL_STANDARD, Optional.empty())
                .get();
        SourcePage page = projection.getInputChannels().getInputChannels(SourcePage.create(new Page(1)));
        Block result = projection.project(SESSION, page, SelectedPositions.positionsRange(0, 1));
        return BOOLEAN.getObjectValue(result, 0);
    }

    @Test
    void testCaptureParameterBoundary()
    {
        // Lambda parameters are boxed, so Java long and double captures each consume one JVM slot.
        // The generated instance method reserves one slot for its receiver and one for the session.
        assertCaptureBoundary(BIGINT);
        assertCaptureBoundary(DOUBLE);
    }

    private static void assertCaptureBoundary(io.trino.spi.type.Type type)
    {
        Expression lastSupported = ExpressionGenerationTestUtils.capturedLambdaBoundary(FUNCTIONS, type, 251);
        Supplier<PageProjection> supplier = FUNCTIONS.getPageFunctionCompiler().compileProjection(lastSupported, Map.of(), SQL_STANDARD, Optional.empty());
        PageProjection projection = supplier.get();
        SourcePage page = projection.getInputChannels().getInputChannels(SourcePage.create(new Page(1)));
        Block result = projection.project(SESSION, page, SelectedPositions.positionsRange(0, 1));
        assertThat(result.getPositionCount()).isEqualTo(1);
        if (type == BIGINT) {
            assertThat(BIGINT.getLong(result, 0)).isEqualTo(37);
        }
        else {
            assertThat(DOUBLE.getDouble(result, 0)).isEqualTo(37.0);
        }

        // 252 captures pass the authored parameter-count check, but exceed the JVM's linked
        // MethodHandle parameter limit when the LambdaMetafactory site first executes.
        Expression firstLinkageFailure = capturedLambdaBoundary(FUNCTIONS, type, 252);
        PageProjection linkageFailure = FUNCTIONS.getPageFunctionCompiler()
                .compileProjection(firstLinkageFailure, Map.of(), SQL_STANDARD, Optional.empty())
                .get();
        SourcePage linkagePage = linkageFailure.getInputChannels().getInputChannels(SourcePage.create(new Page(1)));
        assertThatThrownBy(() -> linkageFailure.project(SESSION, linkagePage, SelectedPositions.positionsRange(0, 1)))
                .isInstanceOf(BootstrapMethodError.class)
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .hasRootCauseMessage("bad parameter count 256");

        Expression firstGenerationRejection = capturedLambdaBoundary(FUNCTIONS, type, 253);
        assertTrinoExceptionThrownBy(() -> FUNCTIONS.getPageFunctionCompiler().compileProjection(firstGenerationRejection, Map.of(), SQL_STANDARD, Optional.empty()))
                .hasErrorCode(NOT_SUPPORTED)
                .hasMessageContaining("Too many arguments for lambda expression");
    }

    private static void assertFilterLifecycle(Expression expression, int size, String shape)
    {
        Supplier<PageFilter> supplier;
        try {
            supplier = FUNCTIONS.getPageFunctionCompiler().compileFilter(expression, LAYOUT, SQL_STANDARD, Optional.empty());
        }
        catch (Throwable failure) {
            throw new AssertionError("shape=" + shape + " size=" + size + " stage=GENERATE_DEFINE", failure);
        }

        PageFilter filter;
        try {
            filter = supplier.get();
        }
        catch (Throwable failure) {
            throw new AssertionError("shape=" + shape + " size=" + size + " stage=CONSTRUCT", failure);
        }

        try {
            SourcePage page = filter.getInputChannels().getInputChannels(SourcePage.create(new Page(createLongSequenceBlock(0, 16))));
            assertThat(filter.filter(SESSION, page).size()).isEqualTo(Math.min(size, 16));

            long lateMatch = shape.equals("DEEP") ? 0 : size - 1L;
            assertThat(executeFilter(filter, lateMatch).size()).isEqualTo(1);
            assertThat(executeFilter(filter, -1L).size()).isEqualTo(0);
            assertThat(executeFilter(filter, null).size()).isEqualTo(0);
        }
        catch (Throwable failure) {
            throw new AssertionError("shape=" + shape + " size=" + size + " stage=FIRST_EXECUTION", failure);
        }
    }

    private static io.trino.operator.project.SelectedPositions executeFilter(PageFilter filter, Long value)
    {
        SourcePage page = filter.getInputChannels().getInputChannels(SourcePage.create(new Page(createLongsBlock(value))));
        return filter.filter(SESSION, page);
    }

    private static void assertProjectionLifecycle(Expression expression, int size, String shape, long expectedValue)
    {
        Supplier<PageProjection> supplier;
        try {
            supplier = FUNCTIONS.getPageFunctionCompiler().compileProjection(expression, LAYOUT, SQL_STANDARD, Optional.empty());
        }
        catch (Throwable failure) {
            throw new AssertionError("shape=" + shape + " size=" + size + " stage=GENERATE_DEFINE", failure);
        }

        PageProjection projection;
        try {
            projection = supplier.get();
        }
        catch (Throwable failure) {
            throw new AssertionError("shape=" + shape + " size=" + size + " stage=CONSTRUCT", failure);
        }

        try {
            Page input = new Page(createLongSequenceBlock(0, 16));
            SourcePage page = projection.getInputChannels().getInputChannels(SourcePage.create(input));
            Block result = projection.project(SESSION, page, SelectedPositions.positionsRange(0, 16));
            assertThat(result.getPositionCount()).isEqualTo(16);
            assertThat(new ArrayType(BIGINT).getObjectValue(result, 0)).isEqualTo(ImmutableList.of(expectedValue));
        }
        catch (Throwable failure) {
            throw new AssertionError("shape=" + shape + " size=" + size + " stage=FIRST_EXECUTION", failure);
        }
    }

    @ScalarFunction("tracking_boolean")
    public static final class TrackingBooleanFunction
    {
        private TrackingBooleanFunction() {}

        @SqlNullable
        @SqlType("boolean")
        public static Boolean trackingBoolean(@SqlType("bigint") long id, @SqlNullable @SqlType("boolean") Boolean value)
        {
            LOGICAL_CALLS.get().add(id);
            if (id == THROWING_TERM) {
                throw new IllegalStateException("throwing logical term");
            }
            return value;
        }
    }
}
