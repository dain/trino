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
package io.trino.operator.aggregation;

import com.google.common.collect.ImmutableList;
import io.trino.jmh.Benchmarks;
import io.trino.spi.Page;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.util.function.LongUnaryOperator;
import java.util.function.Supplier;
import java.util.stream.LongStream;

import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.aggregationWithLambda;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.eightArgumentAggregation;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.mixedEightArgumentPage;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.page;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.zeroArgumentAggregation;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(NANOSECONDS)
@Fork(1)
@Warmup(iterations = 5)
@Measurement(iterations = 10)
public class BenchmarkAccumulatorCompilerFixed
{
    private Accumulator specializedZeroArgumentAccumulator;
    private Accumulator genericZeroArgumentAccumulator;
    private Accumulator specializedLambdaAccumulator;
    private Accumulator genericLambdaAccumulator;
    private Accumulator wideAccumulator;
    private Page zeroArgumentPage;
    private Page lambdaPage;
    private Page widePage;
    private Page wideValuePage;
    private AggregationMask mask;

    @Setup(Level.Trial)
    public void setup()
    {
        specializedZeroArgumentAccumulator = zeroArgumentAggregation().compile(true).createAccumulator(ImmutableList.of());
        genericZeroArgumentAccumulator = zeroArgumentAggregation().compile(false).createAccumulator(ImmutableList.of());
        specializedLambdaAccumulator = aggregationWithLambda().compile(true).createAccumulator(ImmutableList.of(lambdaProvider()));
        genericLambdaAccumulator = aggregationWithLambda().compile(false).createAccumulator(ImmutableList.of(lambdaProvider()));
        wideAccumulator = eightArgumentAggregation().compile(true).createAccumulator(ImmutableList.of());

        long[] values = LongStream.range(0, 128).toArray();
        zeroArgumentPage = page(0, values);
        lambdaPage = page(1, values);
        widePage = mixedEightArgumentPage(values.length);
        wideValuePage = page(8, values);
        mask = AggregationMask.createSelectAll(values.length);
    }

    @Benchmark
    public Accumulator addInputZeroArgumentSpecialized()
    {
        specializedZeroArgumentAccumulator.addInput(zeroArgumentPage, mask);
        return specializedZeroArgumentAccumulator;
    }

    @Benchmark
    public Accumulator addInputZeroArgumentGeneric()
    {
        genericZeroArgumentAccumulator.addInput(zeroArgumentPage, mask);
        return genericZeroArgumentAccumulator;
    }

    @Benchmark
    public Accumulator addInputLambdaSpecialized()
    {
        specializedLambdaAccumulator.addInput(lambdaPage, mask);
        return specializedLambdaAccumulator;
    }

    @Benchmark
    public Accumulator addInputLambdaGeneric()
    {
        genericLambdaAccumulator.addInput(lambdaPage, mask);
        return genericLambdaAccumulator;
    }

    @Benchmark
    public Accumulator addInputWideMixed()
    {
        wideAccumulator.addInput(widePage, mask);
        return wideAccumulator;
    }

    @Benchmark
    public Accumulator addInputWideValue()
    {
        wideAccumulator.addInput(wideValuePage, mask);
        return wideAccumulator;
    }

    private static Supplier<Object> lambdaProvider()
    {
        return new Supplier<>()
        {
            private long offset;

            @Override
            public Object get()
            {
                long currentOffset = offset++;
                return (LongUnaryOperator) value -> value + currentOffset;
            }
        };
    }

    public static void main(String[] args)
            throws Exception
    {
        Benchmarks.benchmark(BenchmarkAccumulatorCompilerFixed.class).run();
    }
}
