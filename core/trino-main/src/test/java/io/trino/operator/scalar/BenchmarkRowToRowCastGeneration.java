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

import io.trino.jmh.Benchmarks;
import io.trino.metadata.TestingFunctionResolution;
import io.trino.operator.scalar.RowToRowCastTestSupport.GeneratedCast;
import io.trino.spi.block.SqlRow;
import io.trino.spi.type.RowType;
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

import java.util.concurrent.TimeUnit;

import static io.trino.operator.scalar.RowToRowCastTestSupport.bigintRow;
import static io.trino.operator.scalar.RowToRowCastTestSupport.generate;
import static io.trino.operator.scalar.RowToRowCastTestSupport.namedRowType;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.DoubleType.DOUBLE;

@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(2)
@Warmup(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@BenchmarkMode(Mode.AverageTime)
public class BenchmarkRowToRowCastGeneration
{
    @Benchmark
    public GeneratedCast generateDefine(GenerationData data)
    {
        long id = data.nextId++;
        RowType fromType = namedRowType(data.fieldCount, BIGINT, "from_" + id + "_");
        RowType toType = namedRowType(data.fieldCount, DOUBLE, "to_" + id + "_");
        return generate(data.functions, fromType, toType);
    }

    @Benchmark
    public SqlRow hotExecution(ExecutionData data)
            throws Throwable
    {
        SqlRow input = data.inputs[data.nextInput++ & (data.inputs.length - 1)];
        return data.generated.execute(input);
    }

    @State(Scope.Thread)
    public static class GenerationData
    {
        @Param({"1", "8", "64", "512"})
        public int fieldCount;

        private TestingFunctionResolution functions;
        private long nextId;

        @Setup
        public void setup()
        {
            functions = new TestingFunctionResolution();
        }
    }

    @State(Scope.Thread)
    public static class ExecutionData
    {
        @Param({"1", "8", "64", "512"})
        public int fieldCount;

        private GeneratedCast generated;
        private SqlRow[] inputs;
        private int nextInput;

        @Setup
        public void setup()
                throws Throwable
        {
            generated = generate(fieldCount);
            inputs = new SqlRow[64];
            for (int input = 0; input < inputs.length; input++) {
                inputs[input] = bigintRow(fieldCount, input * 1_000L);
            }
            generated.execute(inputs[0]);
        }
    }

    @Test
    void testBenchmark()
            throws Throwable
    {
        GenerationData generation = new GenerationData();
        generation.fieldCount = 8;
        generation.setup();
        generateDefine(generation);

        ExecutionData execution = new ExecutionData();
        execution.fieldCount = 8;
        execution.setup();
        hotExecution(execution);
    }

    public static void main(String[] args)
            throws Exception
    {
        Benchmarks.benchmark(BenchmarkRowToRowCastGeneration.class).run();
    }
}
