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

import io.trino.spi.block.ValueBlock;
import io.trino.spi.type.TypeOperators;

import java.util.ArrayList;
import java.util.List;

import static io.trino.block.BlockAssertions.createLongsBlock;
import static io.trino.operator.NullSafeHashCompiler.compileNullSafeHash;
import static io.trino.spi.type.BigintType.BIGINT;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.assertj.core.api.Assertions.assertThat;

public final class NullSafeHashCompilerScalingExperiment
{
    private NullSafeHashCompilerScalingExperiment() {}

    public static void main(String[] args)
    {
        int maximumClassCount = args.length == 0 ? 512 : Integer.parseInt(args[0]);
        for (int classCount = 1; classCount <= maximumClassCount; classCount *= 2) {
            verify(classCount);
        }
    }

    private static void verify(int classCount)
    {
        List<NullSafeHash> hashes = new ArrayList<>();
        TypeOperators typeOperators = new TypeOperators();
        long generationStart = System.nanoTime();
        try {
            for (int index = 0; index < classCount; index++) {
                hashes.add(compileNullSafeHash(BIGINT, typeOperators));
            }
        }
        catch (Throwable failure) {
            throw failure(Stage.GENERATE, classCount, generationStart, failure);
        }

        ValueBlock block = createLongsBlock(11L, null);
        long executionStart = System.nanoTime();
        try {
            for (NullSafeHash hash : hashes) {
                assertThat(hash.hash(block, 0)).isNotEqualTo(hash.hash(block, 1));
            }
        }
        catch (Throwable failure) {
            throw failure(Stage.FIRST_EXECUTION, classCount, executionStart, failure);
        }

        System.out.printf(
                "PASS classCount=%s generationMicros=%s firstExecutionMicros=%s%n",
                classCount,
                NANOSECONDS.toMicros(executionStart - generationStart),
                NANOSECONDS.toMicros(System.nanoTime() - executionStart));
    }

    private static AssertionError failure(Stage stage, int classCount, long start, Throwable failure)
    {
        return new AssertionError("FAIL stage=%s classCount=%s elapsedMicros=%s failure=%s message=%s"
                .formatted(stage, classCount, NANOSECONDS.toMicros(System.nanoTime() - start), failure.getClass().getName(), failure.getMessage()), failure);
    }

    private enum Stage
    {
        GENERATE,
        FIRST_EXECUTION,
    }
}
