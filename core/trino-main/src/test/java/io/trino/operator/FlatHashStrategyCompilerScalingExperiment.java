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

import io.trino.spi.block.Block;
import io.trino.spi.type.TypeOperators;

import java.util.Arrays;

import static io.trino.block.BlockAssertions.createLongsBlock;
import static io.trino.spi.type.BigintType.BIGINT;
import static java.util.Collections.nCopies;

public final class FlatHashStrategyCompilerScalingExperiment
{
    private FlatHashStrategyCompilerScalingExperiment() {}

    public static void main(String[] args)
    {
        int[] columnCounts = args.length == 0
                ? new int[] {1, 8, 64, 512, 1_024, 2_048}
                : Arrays.stream(args).mapToInt(Integer::parseInt).toArray();

        for (int columnCount : columnCounts) {
            long start = System.nanoTime();
            FlatHashStrategy strategy;
            try {
                strategy = FlatHashStrategyCompiler.compileFlatHashStrategy(nCopies(columnCount, BIGINT), new TypeOperators());
            }
            catch (Throwable failure) {
                throw new AssertionError("columns=" + columnCount + " stage=GENERATE", failure);
            }
            long generated = System.nanoTime();

            try {
                Block value = createLongsBlock(37L);
                Block[] blocks = new Block[columnCount];
                Arrays.fill(blocks, value);
                strategy.hash(blocks, 0);
            }
            catch (Throwable failure) {
                throw new AssertionError("columns=" + columnCount + " stage=FIRST_EXECUTION", failure);
            }
            long executed = System.nanoTime();
            System.out.printf(
                    "columns=%d generateMicros=%d firstExecutionMicros=%d%n",
                    columnCount,
                    (generated - start) / 1_000,
                    (executed - generated) / 1_000);
        }
    }
}
