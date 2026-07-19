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
package io.trino.sql.gen.columnar;

import com.google.common.collect.ImmutableMap;
import io.trino.jmh.Benchmarks;
import io.trino.metadata.TestingFunctionResolution;
import io.trino.sql.ir.Constant;
import io.trino.sql.ir.Expression;
import io.trino.sql.ir.In;
import io.trino.sql.ir.Reference;
import io.trino.sql.planner.Symbol;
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

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.type.CharVarcharCoercion.SQL_STANDARD;

@State(Scope.Thread)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@BenchmarkMode(Mode.AverageTime)
@Fork(2)
@Warmup(iterations = 10)
@Measurement(iterations = 10)
public class BenchmarkColumnarFilterCompiler
{
    @Param({"1", "7", "8", "128", "2048"})
    private int values;

    private Expression expression;
    private Map<Symbol, Integer> layout;
    private ColumnarFilterCompiler compiler;

    @Setup
    public void setup()
    {
        Reference reference = new Reference(BIGINT, "$col_0");
        expression = new In(reference, IntStream.range(0, values)
                .mapToObj(value -> (Expression) new Constant(BIGINT, (long) value))
                .toList());
        layout = ImmutableMap.of(new Symbol(BIGINT, "$col_0"), 0);
        compiler = new TestingFunctionResolution().getColumnarFilterCompiler();
    }

    @Benchmark
    public Supplier<ColumnarFilter> generate()
    {
        return compiler.generateFilter(SQL_STANDARD, expression, layout).orElseThrow();
    }

    public static void main(String[] args)
            throws Exception
    {
        Benchmarks.benchmark(BenchmarkColumnarFilterCompiler.class).run();
    }
}
