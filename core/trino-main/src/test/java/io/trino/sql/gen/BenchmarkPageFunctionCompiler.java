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

import com.google.common.collect.ImmutableMap;
import io.trino.jmh.Benchmarks;
import io.trino.metadata.InternalFunctionBundle;
import io.trino.metadata.TestingFunctionResolution;
import io.trino.operator.project.PageFilter;
import io.trino.operator.project.PageProjection;
import io.trino.operator.project.SelectedPositions;
import io.trino.spi.Page;
import io.trino.spi.block.Block;
import io.trino.spi.connector.SourcePage;
import io.trino.sql.ir.Expression;
import io.trino.sql.planner.Symbol;
import org.junit.jupiter.api.Test;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static io.trino.block.BlockAssertions.createLongSequenceBlock;
import static io.trino.block.BlockAssertions.createLongsBlock;
import static io.trino.operator.scalar.ApplyFunction.APPLY_FUNCTION;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.testing.TestingConnectorSession.SESSION;
import static io.trino.type.CharVarcharCoercion.SQL_STANDARD;

@State(Scope.Thread)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@BenchmarkMode(Mode.AverageTime)
@Fork(2)
@Warmup(iterations = 10)
@Measurement(iterations = 10)
public class BenchmarkPageFunctionCompiler
{
    private static final String[] SHAPES = {"simple", "wide64", "capture16", "logical512Early", "logical512Late", "logical512Null"};

    @Param({"simple", "wide64", "capture16", "logical512Early", "logical512Late", "logical512Null"})
    private String shape;

    private TestingFunctionResolution functions;
    private Expression expression;
    private Map<Symbol, Integer> layout;
    private Supplier<PageProjection> projectionSupplier;
    private Supplier<PageFilter> filterSupplier;
    private PageProjection projection;
    private PageFilter filter;
    private SourcePage sourcePage;

    @Setup
    public void setup()
    {
        functions = new TestingFunctionResolution(new InternalFunctionBundle(APPLY_FUNCTION));
        layout = ImmutableMap.of(new Symbol(BIGINT, "$col_0"), 0);
        expression = switch (shape) {
            case "simple" -> ExpressionGenerationTestUtils.wideFilter(1);
            case "wide64" -> ExpressionGenerationTestUtils.wideFilter(64);
            case "capture16" -> ExpressionGenerationTestUtils.capturedLambda(functions, 16);
            case "logical512Early", "logical512Late", "logical512Null" -> ExpressionGenerationTestUtils.wideFilter(512);
            default -> throw new IllegalArgumentException(shape);
        };
        sourcePage = SourcePage.create(new Page(switch (shape) {
            case "logical512Early" -> repeatedLongBlock(0L);
            case "logical512Late" -> repeatedLongBlock(511L);
            case "logical512Null" -> repeatedLongBlock(null);
            default -> createLongSequenceBlock(0, 32);
        }));
        if (shape.equals("capture16")) {
            projectionSupplier = functions.getPageFunctionCompiler().compileProjection(expression, layout, SQL_STANDARD, Optional.empty());
            projection = projectionSupplier.get();
        }
        else {
            filterSupplier = functions.getPageFunctionCompiler().compileFilter(expression, layout, SQL_STANDARD, Optional.empty());
            filter = filterSupplier.get();
        }
    }

    @Benchmark
    public Object generateDefine()
    {
        PageFunctionCompiler compiler = functions.getPageFunctionCompiler();
        if (shape.equals("capture16")) {
            return compiler.compileProjection(expression, layout, SQL_STANDARD, Optional.empty());
        }
        return compiler.compileFilter(expression, layout, SQL_STANDARD, Optional.empty());
    }

    @Benchmark
    public Object construct()
    {
        if (shape.equals("capture16")) {
            return projectionSupplier.get();
        }
        return filterSupplier.get();
    }

    @Benchmark
    public Object constructAndExecution()
    {
        if (shape.equals("capture16")) {
            PageProjection newProjection = projectionSupplier.get();
            SourcePage input = newProjection.getInputChannels().getInputChannels(sourcePage);
            return newProjection.project(SESSION, input, SelectedPositions.positionsRange(0, 32));
        }
        PageFilter newFilter = filterSupplier.get();
        SourcePage input = newFilter.getInputChannels().getInputChannels(sourcePage);
        return newFilter.filter(SESSION, input);
    }

    @Benchmark
    public Object execution()
    {
        if (shape.equals("capture16")) {
            SourcePage input = projection.getInputChannels().getInputChannels(sourcePage);
            return projection.project(SESSION, input, SelectedPositions.positionsRange(0, 32));
        }
        SourcePage input = filter.getInputChannels().getInputChannels(sourcePage);
        return filter.filter(SESSION, input);
    }

    @Test
    void testBenchmark()
    {
        for (String shape : SHAPES) {
            this.shape = shape;
            setup();
            generateDefine();
            construct();
            constructAndExecution();
            execution();
        }
    }

    private static Block repeatedLongBlock(Long value)
    {
        Long[] values = new Long[32];
        Arrays.fill(values, value);
        return createLongsBlock(values);
    }

    public static void main(String[] args)
            throws Exception
    {
        Benchmarks.benchmark(BenchmarkPageFunctionCompiler.class).run();
    }
}
