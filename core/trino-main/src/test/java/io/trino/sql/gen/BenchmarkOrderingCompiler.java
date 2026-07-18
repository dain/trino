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

import io.trino.operator.PageWithPositionComparator;
import io.trino.operator.PagesIndexComparator;
import io.trino.spi.connector.SortOrder;
import io.trino.spi.type.Type;
import io.trino.spi.type.TypeOperators;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static io.trino.jmh.Benchmarks.benchmark;
import static io.trino.spi.connector.SortOrder.ASC_NULLS_FIRST;
import static io.trino.spi.type.BigintType.BIGINT;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class BenchmarkOrderingCompiler
{
    @Benchmark
    public PagesIndexComparator generatePagesIndexComparator(GenerationData data)
    {
        return data.compiler.internalCompilePagesIndexOrdering(data.types, data.channels, data.orders).getComparator();
    }

    @Benchmark
    public PageWithPositionComparator generatePageComparator(GenerationData data)
    {
        return data.compiler.compilePageWithPositionComparator(data.types, data.channels, data.orders);
    }

    public static void main(String[] args)
            throws Exception
    {
        benchmark(BenchmarkOrderingCompiler.class).run();
    }

    @State(Scope.Thread)
    public static class GenerationData
    {
        @Param({"0", "1", "3", "8", "32", "64"})
        public int sortKeyCount;

        private final TypeOperators typeOperators = new TypeOperators();
        private List<Type> types;
        private List<Integer> channels;
        private List<SortOrder> orders;
        private OrderingCompiler compiler;

        @Setup(Level.Trial)
        public void setupTrial()
        {
            types = java.util.Collections.nCopies(sortKeyCount, BIGINT);
            channels = IntStream.range(0, sortKeyCount).boxed().toList();
            orders = java.util.Collections.nCopies(sortKeyCount, ASC_NULLS_FIRST);
        }

        @Setup(Level.Invocation)
        public void setupInvocation()
        {
            compiler = new OrderingCompiler(typeOperators);
        }
    }
}
