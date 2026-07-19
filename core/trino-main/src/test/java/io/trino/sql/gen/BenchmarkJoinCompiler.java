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
import io.trino.operator.PagesHashStrategy;
import io.trino.spi.Page;
import io.trino.spi.PageBuilder;
import io.trino.spi.block.Block;
import io.trino.spi.type.Type;
import io.trino.spi.type.TypeOperators;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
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

import static io.trino.sql.gen.JoinCompilerTestUtils.bigintTypes;
import static io.trino.sql.gen.JoinCompilerTestUtils.channelIndexes;
import static io.trino.sql.gen.JoinCompilerTestUtils.channels;
import static io.trino.sql.gen.JoinCompilerTestUtils.page;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(NANOSECONDS)
@Fork(1)
@Warmup(iterations = 5)
@Measurement(iterations = 10)
public class BenchmarkJoinCompiler
{
    @Param({"1", "8", "64"})
    private int channelCount;

    private List<Type> types;
    private List<Integer> joinChannels;
    private List<ObjectArrayList<Block>> channelBlocks;
    private JoinCompiler.PagesHashStrategyFactory factory;
    private PagesHashStrategy strategy;
    private Page page;
    private PageBuilder pageBuilder;

    @Setup(Level.Trial)
    public void setup()
    {
        types = bigintTypes(channelCount);
        joinChannels = channelIndexes(channelCount);
        factory = new JoinCompiler(new TypeOperators())
                .compilePagesHashStrategyFactory(types, joinChannels);
        channelBlocks = channels(channelCount, 128);
        strategy = factory.createPagesHashStrategy(channelBlocks);
        page = page(channelCount, 128);
        pageBuilder = new PageBuilder(types);
    }

    @Benchmark
    public JoinCompiler.PagesHashStrategyFactory generateAndDefine()
    {
        return new JoinCompiler(new TypeOperators()).compilePagesHashStrategyFactory(types, joinChannels);
    }

    @Benchmark
    public PagesHashStrategy construct()
    {
        return factory.createPagesHashStrategy(channelBlocks);
    }

    @Benchmark
    public long hashPosition()
    {
        return strategy.hashPosition(0, 127);
    }

    @Benchmark
    public long hashRow()
    {
        return strategy.hashRow(127, page);
    }

    @Benchmark
    public boolean valueIdentical()
    {
        return strategy.positionIdenticalToRow(0, 127, 127, page);
    }

    @Benchmark
    public boolean positionNull()
    {
        return strategy.isPositionNull(0, 127);
    }

    @Benchmark
    public PageBuilder appendTo()
    {
        pageBuilder.declarePosition();
        strategy.appendTo(0, 127, pageBuilder, 0);
        pageBuilder.reset();
        return pageBuilder;
    }

    public static void main(String[] args)
            throws Exception
    {
        Benchmarks.benchmark(BenchmarkJoinCompiler.class).run();
    }
}
