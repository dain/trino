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
import com.google.common.util.concurrent.UncheckedExecutionException;
import io.airlift.classfile.CompiledUnit;
import io.airlift.units.Duration;
import io.trino.metadata.InternalFunctionBundle;
import io.trino.metadata.ResolvedFunction;
import io.trino.metadata.TestingFunctionResolution;
import io.trino.operator.join.InternalJoinFilterFunction;
import io.trino.operator.join.JoinFilterFunction;
import io.trino.operator.join.StandardJoinFilterFunction;
import io.trino.spi.Page;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.function.ScalarFunction;
import io.trino.spi.function.SqlType;
import io.trino.spi.security.ConnectorIdentity;
import io.trino.spi.type.StandardTypes;
import io.trino.sql.gen.JoinFilterFunctionCompiler.JoinFilterFunctionFactory;
import io.trino.sql.ir.Case;
import io.trino.sql.ir.Constant;
import io.trino.sql.ir.Expression;
import io.trino.sql.ir.Logical;
import io.trino.sql.ir.Reference;
import io.trino.sql.ir.WhenClause;
import io.trino.sql.planner.Symbol;
import io.trino.sql.query.QueryAssertions;
import io.trino.testing.TestingConnectorSession;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static io.trino.spi.StandardErrorCode.QUERY_EXCEEDED_COMPILER_LIMIT;
import static io.trino.spi.function.OperatorType.ADD;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.sql.analyzer.TypeDescriptorProvider.fromTypes;
import static io.trino.sql.gen.JoinFilterFunctionCompilerTestUtils.LAYOUT;
import static io.trino.sql.gen.JoinFilterFunctionCompilerTestUtils.addresses;
import static io.trino.sql.gen.JoinFilterFunctionCompilerTestUtils.page;
import static io.trino.sql.gen.JoinFilterFunctionCompilerTestUtils.wideFilter;
import static io.trino.sql.ir.ComparisonOperator.GREATER_THAN;
import static io.trino.sql.ir.ComparisonOperator.LESS_THAN;
import static io.trino.sql.ir.IrExpressions.call;
import static io.trino.sql.ir.Logical.Operator.AND;
import static io.trino.sql.ir.TestingIr.comparison;
import static io.trino.testing.TestingConnectorSession.SESSION;
import static io.trino.testing.assertions.Assert.assertEventually;
import static io.trino.testing.assertions.TrinoExceptionAssert.assertThatTrinoException;
import static io.trino.type.CharVarcharCoercion.SQL_STANDARD;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

public class TestJoinFilterFunctionCompiler
{
    private static final TestingFunctionResolution FUNCTION_RESOLUTION = new TestingFunctionResolution();
    private static final TestingFunctionResolution TEST_FUNCTIONS = new TestingFunctionResolution(InternalFunctionBundle.builder()
            .scalar(SessionFunction.class)
            .scalar(InstanceFunction.class)
            .scalar(ThrowingFunction.class)
            .build());

    // left.col > right.col
    private static final Expression JOIN_FILTER = comparison(
            GREATER_THAN,
            new Reference(BIGINT, "left_col"),
            new Reference(BIGINT, "right_col"));

    @Test
    public void testMethodTooLargeSurfacesAsTrinoException()
    {
        // a join condition wide enough that the generated filter method overflows the
        // JVM's 64KB method size limit; the compiler must translate that into a TrinoException
        // instead of letting the raw compilation failure propagate
        JoinFilterFunctionCompiler compiler = new JoinFilterFunctionCompiler(
                FUNCTION_RESOLUTION.getPlannerContext().getFunctionManager(),
                FUNCTION_RESOLUTION.getMetadata(),
                FUNCTION_RESOLUTION.getPlannerContext().getTypeManager());
        Map<Symbol, Integer> layout = ImmutableMap.of(
                new Symbol(BIGINT, "left_col"), 0,
                new Symbol(BIGINT, "right_col"), 1);
        Expression filter = comparison(GREATER_THAN, hugeSumExpression(), new Reference(BIGINT, "right_col"));

        Throwable thrown = catchThrowable(() -> compiler.compileJoinFilterFunction(filter, layout, 1, SQL_STANDARD));
        assertThatTrinoException(thrown.getCause())
                .hasErrorCode(QUERY_EXCEEDED_COMPILER_LIMIT);
        assertThat(thrown.getCause()).hasMessage("Failed to execute query; the join condition may be too complex");
    }

    // a balanced tree of 8192 leaves, large enough to overflow the generated method's bytecode
    private static Expression hugeSumExpression()
    {
        List<Expression> leaves = new ArrayList<>();
        for (int i = 0; i < 8192; i++) {
            leaves.add(i % 2 == 0 ? new Reference(BIGINT, "left_col") : new Constant(BIGINT, (long) i));
        }
        while (leaves.size() > 1) {
            List<Expression> parents = new ArrayList<>();
            for (int i = 0; i < leaves.size(); i += 2) {
                parents.add(call(FUNCTION_RESOLUTION.resolveOperator(ADD, ImmutableList.of(BIGINT, BIGINT)), leaves.get(i), leaves.get(i + 1)));
            }
            leaves = parents;
        }
        return leaves.get(0);
    }

    @Test
    public void testCache()
    {
        JoinFilterFunctionCompiler compiler = compiler(FUNCTION_RESOLUTION);

        JoinFilterFunctionFactory first = compiler.compileJoinFilterFunction(JOIN_FILTER, LAYOUT, 1, SQL_STANDARD);
        assertThat(compiler.getJoinFilterFunctionFactoryStats().getRequestCount()).isEqualTo(1);
        assertThat(compiler.getJoinFilterFunctionFactoryStats().getLoadCount()).isEqualTo(1);

        JoinFilterFunctionFactory second = compiler.compileJoinFilterFunction(JOIN_FILTER, LAYOUT, 1, SQL_STANDARD);
        assertThat(second).isSameAs(first);
        assertThat(compiler.getJoinFilterFunctionFactoryStats().getRequestCount()).isEqualTo(2);
        assertThat(compiler.getJoinFilterFunctionFactoryStats().getLoadCount()).isEqualTo(1);

        Page leftPage = page(10L, 1L, 5L);
        Page rightPage = page(3L, 3L, 3L);
        JoinFilterFunction filterFunction = first.create(SESSION, addresses(3), List.of(leftPage));
        assertThat(filterFunction.filter(0, 0, rightPage)).isTrue();
        assertThat(filterFunction.filter(1, 1, rightPage)).isFalse();
        assertThat(filterFunction.filter(2, 2, rightPage)).isTrue();
    }

    @Test
    public void testCacheWithDifferentSymbolNames()
    {
        JoinFilterFunctionCompiler compiler = compiler(FUNCTION_RESOLUTION);

        Expression filter1 = comparison(GREATER_THAN, new Reference(BIGINT, "a"), new Reference(BIGINT, "b"));
        Map<Symbol, Integer> layout1 = ImmutableMap.of(new Symbol(BIGINT, "a"), 0, new Symbol(BIGINT, "b"), 1);
        Expression filter2 = comparison(GREATER_THAN, new Reference(BIGINT, "x"), new Reference(BIGINT, "y"));
        Map<Symbol, Integer> layout2 = ImmutableMap.of(new Symbol(BIGINT, "x"), 0, new Symbol(BIGINT, "y"), 1);

        JoinFilterFunctionFactory first = compiler.compileJoinFilterFunction(filter1, layout1, 1, SQL_STANDARD);
        JoinFilterFunctionFactory second = compiler.compileJoinFilterFunction(filter2, layout2, 1, SQL_STANDARD);
        assertThat(second).isSameAs(first);
        assertThat(compiler.getJoinFilterFunctionFactoryStats().getRequestCount()).isEqualTo(2);
        assertThat(compiler.getJoinFilterFunctionFactoryStats().getLoadCount()).isEqualTo(1);
    }

    @Test
    public void testCacheWithDifferentPositions()
    {
        JoinFilterFunctionCompiler compiler = compiler(FUNCTION_RESOLUTION);
        Map<Symbol, Integer> layout2 = ImmutableMap.of(
                new Symbol(BIGINT, "left_col"), 1,
                new Symbol(BIGINT, "right_col"), 2);

        JoinFilterFunctionFactory first = compiler.compileJoinFilterFunction(JOIN_FILTER, LAYOUT, 1, SQL_STANDARD);
        JoinFilterFunctionFactory second = compiler.compileJoinFilterFunction(JOIN_FILTER, layout2, 2, SQL_STANDARD);

        assertThat(second).isNotSameAs(first);
        assertThat(compiler.getJoinFilterFunctionFactoryStats().getRequestCount()).isEqualTo(2);
        assertThat(compiler.getJoinFilterFunctionFactoryStats().getLoadCount()).isEqualTo(2);
    }

    @Test
    public void testFilterTemplateReuse()
    {
        JoinFilterFunctionCompiler compiler = new JoinFilterFunctionCompiler(
                FUNCTION_RESOLUTION.getPlannerContext().getFunctionManager(),
                FUNCTION_RESOLUTION.getMetadata(),
                FUNCTION_RESOLUTION.getPlannerContext().getTypeManager());

        Map<Symbol, Integer> layout = ImmutableMap.of(
                new Symbol(BIGINT, "left_col"), 0,
                new Symbol(BIGINT, "right_col"), 1);

        // same structure with different constants shares one compiled template
        // left[0]=10 > 3 + right[0]=3 → true; 10 > 8 + 3 → false
        assertThat(filterWithThreshold(compiler, layout, 3)).isTrue();
        assertThat(filterWithThreshold(compiler, layout, 8)).isFalse();

        // two lookups, one template stored on the first miss and hit by the second
        assertThat(compiler.getJoinFilterTemplateCache().getRequestCount()).isEqualTo(2);
        assertThat(compiler.getJoinFilterTemplateCache().size()).isEqualTo(1);
        assertThat(compiler.getJoinFilterTemplateCache().getHitRate()).isEqualTo(0.5);
    }

    private static boolean filterWithThreshold(JoinFilterFunctionCompiler compiler, Map<Symbol, Integer> layout, long threshold)
    {
        // left_col > threshold + right_col
        Expression filter = comparison(
                GREATER_THAN,
                new Reference(BIGINT, "left_col"),
                call(
                        FUNCTION_RESOLUTION.resolveOperator(ADD, ImmutableList.of(BIGINT, BIGINT)),
                        new Constant(BIGINT, threshold),
                        new Reference(BIGINT, "right_col")));
        JoinFilterFunctionFactory factory = compiler.compileJoinFilterFunction(filter, layout, 1, SQL_STANDARD);

        Page leftPage = page(10L);
        Page rightPage = page(3L);
        LongArrayList addresses = new LongArrayList(new long[] {0});
        JoinFilterFunction filterFunction = factory.create(SESSION, addresses, List.of(leftPage));
        return filterFunction.filter(0, 0, rightPage);
    }

    @Test
    public void testBuildProbeChannelMappingAndNulls()
    {
        Symbol leftFirst = new Symbol(BIGINT, "left_first");
        Symbol leftSecond = new Symbol(BIGINT, "left_second");
        Symbol rightFirst = new Symbol(BIGINT, "right_first");
        Symbol rightSecond = new Symbol(BIGINT, "right_second");
        Map<Symbol, Integer> layout = ImmutableMap.of(
                leftFirst, 0,
                leftSecond, 1,
                rightFirst, 2,
                rightSecond, 3);
        Expression expression = new Logical(AND, ImmutableList.of(
                comparison(GREATER_THAN, new Reference(BIGINT, leftFirst.name()), new Reference(BIGINT, rightSecond.name())),
                comparison(LESS_THAN, new Reference(BIGINT, leftSecond.name()), new Reference(BIGINT, rightFirst.name()))));
        JoinFilterFunctionFactory factory = compiler(FUNCTION_RESOLUTION).compileJoinFilterFunction(expression, layout, 2, SQL_STANDARD);

        Page leftPage = new Page(page(20L, 2L, null).getBlock(0), page(3L, 30L, 1L).getBlock(0));
        Page rightPage = new Page(page(10L, 10L, 10L).getBlock(0), page(4L, 25L, 4L).getBlock(0));
        JoinFilterFunction filter = factory.create(SESSION, addresses(3), List.of(leftPage));

        assertThat(filter.filter(0, 0, rightPage)).isTrue();
        assertThat(filter.filter(1, 1, rightPage)).isFalse();
        assertThat(filter.filter(2, 2, rightPage)).isFalse();
    }

    @Test
    public void testSessionAndCachedInstanceBindings()
    {
        InstanceFunction.CONSTRUCTIONS.set(0);
        ResolvedFunction isUser = TEST_FUNCTIONS.resolveFunction("join_filter_is_user", fromTypes());
        ResolvedFunction instanceEquals = TEST_FUNCTIONS.resolveFunction("join_filter_instance_equals", fromTypes(BIGINT));
        Expression expression = new Logical(AND, ImmutableList.of(
                call(isUser),
                new Case(
                        ImmutableList.of(new WhenClause(
                                new Constant(BOOLEAN, true),
                                call(instanceEquals, new Reference(BIGINT, "left_col")))),
                        new Constant(BOOLEAN, false))));
        JoinFilterFunctionFactory factory = compiler(TEST_FUNCTIONS).compileJoinFilterFunction(expression, LAYOUT, 1, SQL_STANDARD);
        assertThat(InstanceFunction.CONSTRUCTIONS).hasValue(0);

        JoinFilterFunction userFilter = factory.create(SESSION, addresses(1), List.of(page(42L)));
        assertThat(InstanceFunction.CONSTRUCTIONS).hasValue(1);
        assertThat(userFilter.filter(0, 0, page(0L))).isTrue();
        assertThat(userFilter.filter(0, 0, page(0L))).isTrue();
        assertThat(InstanceFunction.CONSTRUCTIONS).hasValue(1);

        ConnectorSession other = TestingConnectorSession.builder().setIdentity(ConnectorIdentity.ofUser("other")).build();
        JoinFilterFunction otherFilter = factory.create(other, addresses(1), List.of(page(42L)));
        assertThat(InstanceFunction.CONSTRUCTIONS).hasValue(2);
        assertThat(otherFilter.filter(0, 0, page(0L))).isFalse();
    }

    @Test
    public void testExceptionIdentity()
    {
        ResolvedFunction throwing = TEST_FUNCTIONS.resolveFunction("join_filter_throw", fromTypes());
        JoinFilterFunctionFactory factory = compiler(TEST_FUNCTIONS).compileJoinFilterFunction(call(throwing), Map.of(), 0, SQL_STANDARD);
        JoinFilterFunction filter = factory.create(SESSION, new LongArrayList(new long[] {0}), List.of());

        assertThatThrownBy(() -> filter.filter(0, 0, new Page(1)))
                .isSameAs(ThrowingFunction.FAILURE);
    }

    @Test
    public void testFailureDoesNotPoisonCache()
    {
        JoinFilterFunctionCompiler compiler = compiler(FUNCTION_RESOLUTION);
        Map<Symbol, Integer> missingRight = ImmutableMap.of(new Symbol(BIGINT, "left_col"), 0);

        assertThatThrownBy(() -> compiler.compileJoinFilterFunction(JOIN_FILTER, missingRight, 1, SQL_STANDARD))
                .isInstanceOf(UncheckedExecutionException.class)
                .hasRootCauseInstanceOf(UnsupportedOperationException.class)
                .hasRootCauseMessage("Reference not found in join layout: right_col");

        JoinFilterFunctionFactory factory = compiler.compileJoinFilterFunction(JOIN_FILTER, LAYOUT, 1, SQL_STANDARD);
        assertThat(factory.create(SESSION, addresses(1), List.of(page(2L))).filter(0, 0, page(1L))).isTrue();
        assertThat(compiler.getJoinFilterFunctionFactoryStats().getRequestCount()).isEqualTo(2);
        assertThat(compiler.getJoinFilterFunctionFactoryStats().getLoadCount()).isEqualTo(2);
    }

    @Test
    public void testGeneratedTopologyAndLoaderVisibility()
            throws ReflectiveOperationException
    {
        JoinFilterFunctionFactory factory = compiler(FUNCTION_RESOLUTION).compileJoinFilterFunction(JOIN_FILTER, LAYOUT, 1, SQL_STANDARD);
        GeneratedTopology topology = generatedTopology(factory);

        assertThat(topology.internalClass().isHidden()).isTrue();
        assertThat(topology.internalClass().getPackageName()).isEqualTo(JoinFilterFunctionCompiler.class.getPackageName());
        assertThat(topology.internalClass()).isAssignableTo(InternalJoinFilterFunction.class);
        assertThat(topology.wrapperClass().isHidden()).isFalse();
        assertThat(topology.wrapperClass().getName()).isEqualTo(StandardJoinFilterFunction.class.getName());
        assertThat(topology.wrapperClass()).isNotSameAs(StandardJoinFilterFunction.class);
        assertThat(topology.wrapperClass()).isAssignableTo(JoinFilterFunction.class);
        assertThat(topology.wrapperClass().getClassLoader()).isNotSameAs(StandardJoinFilterFunction.class.getClassLoader());

        JoinFilterFunction filter = factory.create(SESSION, addresses(1), List.of(page(2L)));
        assertThat(filter.getClass()).isEqualTo(topology.wrapperClass());
        assertThat(filter.filter(0, 0, page(1L))).isTrue();
    }

    @Test
    public void testGeneratedClassesAreCollectable()
    {
        CollectableClasses classes = compileCollectableClasses();
        assertEventually(new Duration(10, SECONDS), () -> {
            System.gc();
            assertThat(classes.internalClass().get()).isNull();
            assertThat(classes.wrapperClass().get()).isNull();
            assertThat(classes.wrapperLoader().get()).isNull();
        });
    }

    @Test
    public void testGeometricScalingFloor()
    {
        for (int size : new int[] {1, 8, 64, 256, 512}) {
            assertLifecycle(size);
        }
    }

    @Test
    public void testWideFilterUsesCompilerOwnedHelpers()
    {
        CompiledUnit unit = compiler(FUNCTION_RESOLUTION).compileInternalJoinFilterFunctionUnit(wideFilter(512), LAYOUT, 1, SQL_STANDARD);

        assertThat(unit.report().classes()).hasSameSizeAs(unit.types());
        assertThat(unit.report().classes())
                .flatExtracting(classInfo -> classInfo.methods())
                .hasSizeGreaterThan(3);
    }

    @Test
    public void testActualJoinConsumer()
    {
        try (QueryAssertions assertions = new QueryAssertions()) {
            assertThat(assertions.query(
                    "SELECT * FROM (VALUES 1, 2, NULL) l(a) JOIN (VALUES 1, 3, NULL) r(b) ON l.a < r.b"))
                    .matches("VALUES (1, 3), (2, 3)");
        }
    }

    private static void assertLifecycle(int size)
    {
        JoinFilterFunctionFactory factory;
        try {
            factory = compiler(FUNCTION_RESOLUTION).compileJoinFilterFunction(wideFilter(size), LAYOUT, 1, SQL_STANDARD);
        }
        catch (Throwable failure) {
            throw new AssertionError("size=" + size + " stage=GENERATE_DEFINE", failure);
        }

        JoinFilterFunction filter;
        try {
            filter = factory.create(SESSION, addresses(1), List.of(page((long) size - 1)));
        }
        catch (Throwable failure) {
            throw new AssertionError("size=" + size + " stage=CONSTRUCT", failure);
        }

        try {
            assertThat(filter.filter(0, 0, page((long) size - 1))).isTrue();
            assertThat(filter.filter(0, 0, page(-1L))).isFalse();
        }
        catch (Throwable failure) {
            throw new AssertionError("size=" + size + " stage=FIRST_EXECUTION", failure);
        }
    }

    private static CollectableClasses compileCollectableClasses()
    {
        try {
            JoinFilterFunctionCompiler compiler = compiler(FUNCTION_RESOLUTION);
            JoinFilterFunctionFactory factory = compiler.compileJoinFilterFunction(JOIN_FILTER, LAYOUT, 1, SQL_STANDARD);
            GeneratedTopology topology = generatedTopology(factory);
            JoinFilterFunction filter = factory.create(SESSION, addresses(1), List.of(page(2L)));
            assertThat(filter.filter(0, 0, page(1L))).isTrue();
            return new CollectableClasses(
                    new WeakReference<>(topology.internalClass()),
                    new WeakReference<>(topology.wrapperClass()),
                    new WeakReference<>(topology.wrapperClass().getClassLoader()));
        }
        catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static GeneratedTopology generatedTopology(JoinFilterFunctionFactory factory)
            throws ReflectiveOperationException
    {
        Field internalConstructorField = factory.getClass().getDeclaredField("internalJoinFilterFunctionConstructor");
        internalConstructorField.setAccessible(true);
        Constructor<?> internalConstructor = (Constructor<?>) internalConstructorField.get(factory);
        Field wrapperConstructorField = factory.getClass().getDeclaredField("isolatedJoinFilterFunctionConstructor");
        wrapperConstructorField.setAccessible(true);
        Constructor<?> wrapperConstructor = (Constructor<?>) wrapperConstructorField.get(factory);
        return new GeneratedTopology(internalConstructor.getDeclaringClass(), wrapperConstructor.getDeclaringClass());
    }

    private static JoinFilterFunctionCompiler compiler(TestingFunctionResolution functions)
    {
        return new JoinFilterFunctionCompiler(
                functions.getPlannerContext().getFunctionManager(),
                functions.getMetadata(),
                functions.getPlannerContext().getTypeManager());
    }

    private record GeneratedTopology(Class<?> internalClass, Class<?> wrapperClass) {}

    private record CollectableClasses(
            WeakReference<Class<?>> internalClass,
            WeakReference<Class<?>> wrapperClass,
            WeakReference<ClassLoader> wrapperLoader) {}

    @ScalarFunction("join_filter_is_user")
    public static final class SessionFunction
    {
        private SessionFunction() {}

        @SqlType(StandardTypes.BOOLEAN)
        public static boolean isUser(ConnectorSession session)
        {
            return session.getUser().equals("user");
        }
    }

    @ScalarFunction("join_filter_instance_equals")
    public static final class InstanceFunction
    {
        private static final AtomicInteger CONSTRUCTIONS = new AtomicInteger();

        public InstanceFunction()
        {
            CONSTRUCTIONS.incrementAndGet();
        }

        @SqlType(StandardTypes.BOOLEAN)
        public boolean instanceEquals(@SqlType(StandardTypes.BIGINT) long value)
        {
            return value == 42;
        }
    }

    @ScalarFunction("join_filter_throw")
    public static final class ThrowingFunction
    {
        private static final IllegalStateException FAILURE = new IllegalStateException("join filter failure");

        private ThrowingFunction() {}

        @SqlType(StandardTypes.BOOLEAN)
        public static boolean fail()
        {
            throw FAILURE;
        }
    }
}
