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

import io.trino.jmh.Benchmarks;
import io.trino.metadata.TestingFunctionResolution;
import io.trino.operator.join.JoinFilterFunction;
import io.trino.spi.Page;
import io.trino.sql.gen.JoinFilterFunctionCompiler.JoinFilterFunctionFactory;
import io.trino.sql.ir.Expression;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import org.junit.jupiter.api.Test;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static io.trino.sql.gen.JoinFilterFunctionCompilerTestUtils.LAYOUT;
import static io.trino.sql.gen.JoinFilterFunctionCompilerTestUtils.addresses;
import static io.trino.sql.gen.JoinFilterFunctionCompilerTestUtils.page;
import static io.trino.sql.gen.JoinFilterFunctionCompilerTestUtils.simpleFilter;
import static io.trino.sql.gen.JoinFilterFunctionCompilerTestUtils.wideFilter;
import static io.trino.testing.TestingConnectorSession.SESSION;
import static io.trino.type.CharVarcharCoercion.SQL_STANDARD;

@State(Scope.Thread)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@BenchmarkMode(Mode.AverageTime)
@Fork(2)
@Warmup(iterations = 10)
@Measurement(iterations = 10)
public class BenchmarkJoinFilterFunctionCompiler
{
    @Param({"simple", "wide64"})
    private String shape;

    private TestingFunctionResolution functions;
    private Expression expression;
    private JoinFilterFunctionFactory factory;
    private JoinFilterFunction filter;
    private Page rightPage;
    private LongArrayList addresses;

    @Setup
    public void setup()
    {
        functions = new TestingFunctionResolution();
        expression = switch (shape) {
            case "simple" -> simpleFilter();
            case "wide64" -> wideFilter(64);
            default -> throw new IllegalArgumentException(shape);
        };
        addresses = addresses(32);
        Long[] values = new Long[32];
        for (int index = 0; index < values.length; index++) {
            values[index] = (long) index;
        }
        Page leftPage = page(values);
        rightPage = page(values);
        factory = compiler().compileJoinFilterFunction(expression, LAYOUT, 1, SQL_STANDARD);
        filter = factory.create(SESSION, addresses, List.of(leftPage));
    }

    @Benchmark
    public JoinFilterFunctionFactory generateDefine()
    {
        return compiler().compileJoinFilterFunction(expression, LAYOUT, 1, SQL_STANDARD);
    }

    @Benchmark
    public JoinFilterFunction construct()
    {
        return factory.create(SESSION, addresses, List.of(rightPage));
    }

    @Benchmark
    @OperationsPerInvocation(32)
    public int execution()
    {
        int matches = 0;
        for (int position = 0; position < 32; position++) {
            matches += filter.filter(position, position, rightPage) ? 1 : 0;
        }
        return matches;
    }

    private JoinFilterFunctionCompiler compiler()
    {
        return new JoinFilterFunctionCompiler(
                functions.getPlannerContext().getFunctionManager(),
                functions.getMetadata(),
                functions.getPlannerContext().getTypeManager());
    }

    @Test
    void testBenchmark()
    {
        for (String shape : new String[] {"simple", "wide64"}) {
            this.shape = shape;
            setup();
            generateDefine();
            construct();
            execution();
        }
    }

    public static void main(String[] args)
            throws Exception
    {
        Benchmarks.benchmark(BenchmarkJoinFilterFunctionCompiler.class).run();
    }
}
