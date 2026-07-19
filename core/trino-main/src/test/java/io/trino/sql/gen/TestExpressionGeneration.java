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
import io.airlift.units.Duration;
import io.trino.metadata.InternalFunctionBundle;
import io.trino.metadata.TestingFunctionResolution;
import io.trino.operator.project.PageFilter;
import io.trino.operator.project.PageProjection;
import io.trino.operator.project.SelectedPositions;
import io.trino.spi.Page;
import io.trino.spi.block.Block;
import io.trino.spi.connector.SourcePage;
import io.trino.spi.type.ArrayType;
import io.trino.sql.gen.lambda.UnaryFunctionInterface;
import io.trino.sql.ir.Expression;
import io.trino.sql.ir.Lambda;
import io.trino.sql.ir.Reference;
import io.trino.sql.planner.Symbol;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static io.trino.block.BlockAssertions.createLongSequenceBlock;
import static io.trino.block.BlockAssertions.createLongsBlock;
import static io.trino.operator.scalar.ApplyFunction.APPLY_FUNCTION;
import static io.trino.spi.StandardErrorCode.NOT_SUPPORTED;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.sql.gen.ExpressionGenerationTestUtils.capturedLambdaBoundary;
import static io.trino.sql.gen.ExpressionGenerationTestUtils.capturedLambdaExpectedValue;
import static io.trino.testing.TestingConnectorSession.SESSION;
import static io.trino.testing.assertions.Assert.assertEventually;
import static io.trino.testing.assertions.TrinoExceptionAssert.assertTrinoExceptionThrownBy;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestExpressionGeneration
{
    private static final TestingFunctionResolution FUNCTIONS = new TestingFunctionResolution(new InternalFunctionBundle(APPLY_FUNCTION));
    private static final Map<Symbol, Integer> LAYOUT = ImmutableMap.of(new Symbol(BIGINT, "$col_0"), 0);

    @Test
    void testLegacyGeneratedTopology()
            throws ReflectiveOperationException
    {
        PageFunctionCompiler compiler = FUNCTIONS.getPageFunctionCompiler();

        PageProjection projection = compiler.compileProjection(ExpressionGenerationTestUtils.capturedLambda(FUNCTIONS, 2), LAYOUT, Optional.of("topology")).get();
        Field workFactoryField = projection.getClass().getDeclaredField("pageProjectionWorkFactory");
        workFactoryField.setAccessible(true);
        Class<?> projectionClass = ((MethodHandle) workFactoryField.get(projection)).type().returnType();
        assertLegacyGeneratedClass(projectionClass, "PageProjectionWork_topology_");

        PageFilter filter = compiler.compileFilter(ExpressionGenerationTestUtils.wideFilter(2), LAYOUT, Optional.of("topology")).get();
        assertLegacyGeneratedClass(filter.getClass(), "PageFilter_topology_");

        Lambda lambda = new Lambda(
                ImmutableList.of(new Symbol(BIGINT, "value")),
                new Reference(BIGINT, "value"));
        Class<? extends Supplier<Object>> providerClass = LambdaBytecodeGenerator.compileLambdaProvider(
                lambda,
                FUNCTIONS.getPlannerContext().getFunctionManager(),
                FUNCTIONS.getMetadata(),
                FUNCTIONS.getPlannerContext().getTypeManager(),
                UnaryFunctionInterface.class);
        assertLegacyGeneratedClass(providerClass, "LambdaProvider_");
        assertThat(providerClass.getDeclaredMethods())
                .extracting(java.lang.reflect.Method::getName)
                .contains("get", "lambda_0");
    }

    private static void assertLegacyGeneratedClass(Class<?> generatedClass, String namePrefix)
    {
        assertThat(generatedClass.isHidden()).isFalse();
        assertThat(generatedClass.getPackageName()).isEqualTo("io.trino.$gen");
        assertThat(generatedClass.getName()).startsWith("io.trino.$gen." + namePrefix);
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
                .compileProjection(ExpressionGenerationTestUtils.capturedLambda(FUNCTIONS, 2), LAYOUT, Optional.empty())
                .get();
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
                .compileFilter(ExpressionGenerationTestUtils.wideFilter(2), LAYOUT, Optional.empty())
                .get();
        return new WeakReference<>(filter.getClass());
    }

    private static WeakReference<Class<?>> compileCollectableLambdaProvider()
    {
        Lambda lambda = new Lambda(
                ImmutableList.of(new Symbol(BIGINT, "value")),
                new Reference(BIGINT, "value"));
        return new WeakReference<>(LambdaBytecodeGenerator.compileLambdaProvider(
                lambda,
                FUNCTIONS.getPlannerContext().getFunctionManager(),
                FUNCTIONS.getMetadata(),
                FUNCTIONS.getPlannerContext().getTypeManager(),
                UnaryFunctionInterface.class));
    }

    @Test
    void testGeometricScalingFloor()
    {
        for (int size : new int[] {1, 8, 64, 256}) {
            assertFilterLifecycle(ExpressionGenerationTestUtils.wideFilter(size), size, "WIDE");
            assertFilterLifecycle(ExpressionGenerationTestUtils.deepFilter(size), size, "DEEP");
        }
        for (int captures : new int[] {0, 1, 8, 32}) {
            assertProjectionLifecycle(ExpressionGenerationTestUtils.capturedLambda(FUNCTIONS, captures), captures, "CAPTURE", capturedLambdaExpectedValue(captures));
        }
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
        Supplier<PageProjection> supplier = FUNCTIONS.getPageFunctionCompiler().compileProjection(lastSupported, Map.of(), Optional.empty());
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
                .compileProjection(firstLinkageFailure, Map.of(), Optional.empty())
                .get();
        SourcePage linkagePage = linkageFailure.getInputChannels().getInputChannels(SourcePage.create(new Page(1)));
        assertThatThrownBy(() -> linkageFailure.project(SESSION, linkagePage, SelectedPositions.positionsRange(0, 1)))
                .isInstanceOf(BootstrapMethodError.class)
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .hasRootCauseMessage("bad parameter count 256");

        Expression firstGenerationRejection = capturedLambdaBoundary(FUNCTIONS, type, 253);
        assertTrinoExceptionThrownBy(() -> FUNCTIONS.getPageFunctionCompiler().compileProjection(firstGenerationRejection, Map.of(), Optional.empty()))
                .hasErrorCode(NOT_SUPPORTED)
                .hasMessageContaining("Too many arguments for lambda expression");
    }

    private static void assertFilterLifecycle(Expression expression, int size, String shape)
    {
        Supplier<PageFilter> supplier;
        try {
            supplier = FUNCTIONS.getPageFunctionCompiler().compileFilter(expression, LAYOUT, Optional.empty());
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
            assertThat(executeFilter(filter, -1).size()).isEqualTo(0);
        }
        catch (Throwable failure) {
            throw new AssertionError("shape=" + shape + " size=" + size + " stage=FIRST_EXECUTION", failure);
        }
    }

    private static io.trino.operator.project.SelectedPositions executeFilter(PageFilter filter, long value)
    {
        SourcePage page = filter.getInputChannels().getInputChannels(SourcePage.create(new Page(createLongsBlock(value))));
        return filter.filter(SESSION, page);
    }

    private static void assertProjectionLifecycle(Expression expression, int size, String shape, long expectedValue)
    {
        Supplier<PageProjection> supplier;
        try {
            supplier = FUNCTIONS.getPageFunctionCompiler().compileProjection(expression, LAYOUT, Optional.empty());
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
}
