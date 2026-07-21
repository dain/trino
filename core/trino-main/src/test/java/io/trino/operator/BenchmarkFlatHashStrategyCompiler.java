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
package io.trino.operator;

import io.trino.jmh.Benchmarks;
import io.trino.spi.block.Block;
import io.trino.spi.type.Type;
import io.trino.spi.type.TypeOperators;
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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static io.trino.block.BlockAssertions.createLongsBlock;
import static io.trino.block.BlockAssertions.createStringsBlock;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.VarcharType.VARCHAR;
import static java.util.Collections.nCopies;

@State(Scope.Thread)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@BenchmarkMode(Mode.Throughput)
@Fork(2)
@Warmup(iterations = 10)
@Measurement(iterations = 10)
public class BenchmarkFlatHashStrategyCompiler
{
    private static final TypeOperators TYPE_OPERATORS = new TypeOperators();

    @Param({"1", "8", "16", "32", "50", "64"})
    private int columns;

    @Param({"fixed", "mixed", "mixedNull"})
    private String shape;

    private List<Type> types;
    private FlatHashStrategy strategy;
    private Block[] blocks;
    private byte[] fixedChunk;
    private byte[] variableChunk;

    @Setup
    public void setup()
    {
        types = types(columns, shape);
        strategy = FlatHashStrategyCompiler.compileFlatHashStrategy(types, TYPE_OPERATORS);
        blocks = new Block[columns];
        for (int column = 0; column < columns; column++) {
            boolean isNull = shape.equals("mixedNull") && column % 5 == 0;
            if (types.get(column).equals(VARCHAR)) {
                blocks[column] = createStringsBlock(isNull ? null : "value");
            }
            else {
                blocks[column] = createLongsBlock(isNull ? null : 37L);
            }
        }
        fixedChunk = new byte[strategy.getTotalFlatFixedLength()];
        variableChunk = new byte[strategy.getTotalVariableWidth(blocks, 0)];
        strategy.writeFlat(blocks, 0, fixedChunk, 0, variableChunk, 0);
    }

    @Benchmark
    public FlatHashStrategy generate()
    {
        return FlatHashStrategyCompiler.compileFlatHashStrategy(types, TYPE_OPERATORS);
    }

    @Benchmark
    public long hashBlocks()
    {
        return strategy.hash(blocks, 0);
    }

    @Benchmark
    public long hashFlat()
    {
        return strategy.hash(fixedChunk, 0, variableChunk, 0);
    }

    @Benchmark
    public boolean valueIdentical()
    {
        return strategy.valueIdentical(fixedChunk, 0, variableChunk, 0, blocks, 0);
    }

    private static List<Type> types(int columns, String shape)
    {
        return switch (shape) {
            case "fixed" -> nCopies(columns, BIGINT);
            case "mixed", "mixedNull" -> {
                List<Type> types = new ArrayList<>(columns);
                for (int column = 0; column < columns; column++) {
                    types.add(column % 2 == 0 ? BIGINT : VARCHAR);
                }
                yield types;
            }
            default -> throw new IllegalArgumentException("Unsupported shape: " + shape);
        };
    }

    public static void main(String[] args)
            throws Exception
    {
        Benchmarks.benchmark(BenchmarkFlatHashStrategyCompiler.class).run();
    }
}
