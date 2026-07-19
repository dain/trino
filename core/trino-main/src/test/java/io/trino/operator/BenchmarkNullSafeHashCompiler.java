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

import io.trino.spi.block.DictionaryBlock;
import io.trino.spi.block.ValueBlock;
import io.trino.spi.type.TypeOperators;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

import java.util.stream.LongStream;

import static io.trino.block.BlockAssertions.createLongsBlock;
import static io.trino.jmh.Benchmarks.benchmark;
import static io.trino.spi.type.BigintType.BIGINT;

public class BenchmarkNullSafeHashCompiler
{
    @Benchmark
    public NullSafeHash generate()
    {
        return NullSafeHashCompiler.compileNullSafeHash(BIGINT, new TypeOperators());
    }

    @Benchmark
    public long scalar(HashData data)
    {
        return data.hash.hash(data.values, data.position);
    }

    @Benchmark
    public long[] batched(HashData data)
    {
        data.hash.hashBatched(data.values, data.hashes, 0, data.positionCount);
        return data.hashes;
    }

    @Benchmark
    public long[] dictionary(HashData data)
    {
        data.hash.hashBatchedDictionary(data.dictionary, data.hashes, 0, data.positionCount);
        return data.hashes;
    }

    public static void main(String[] args)
            throws Exception
    {
        benchmark(BenchmarkNullSafeHashCompiler.class).run();
    }

    @State(Scope.Thread)
    public static class HashData
    {
        @Param({"16", "1024"})
        public int positionCount;

        private NullSafeHash hash;
        private ValueBlock values;
        private DictionaryBlock dictionary;
        private long[] hashes;
        private int position;

        @Setup(Level.Trial)
        public void setup()
        {
            hash = NullSafeHashCompiler.compileNullSafeHash(BIGINT, new TypeOperators());
            values = createLongsBlock(LongStream.range(0, positionCount).boxed().toList());
            int[] ids = new int[positionCount];
            for (int index = 0; index < positionCount; index++) {
                ids[index] = positionCount - index - 1;
            }
            dictionary = (DictionaryBlock) DictionaryBlock.create(positionCount, values, ids);
            hashes = new long[positionCount];
            position = positionCount / 2;
        }
    }
}
