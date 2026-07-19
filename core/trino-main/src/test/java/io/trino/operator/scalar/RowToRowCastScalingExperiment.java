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

import io.trino.operator.scalar.RowToRowCastTestSupport.GeneratedCast;
import io.trino.spi.block.SqlRow;

import java.util.Arrays;

import static io.trino.operator.scalar.RowToRowCastTestSupport.bigintRow;
import static io.trino.operator.scalar.RowToRowCastTestSupport.generate;
import static io.trino.spi.type.DoubleType.DOUBLE;

public final class RowToRowCastScalingExperiment
{
    private RowToRowCastScalingExperiment() {}

    public static void main(String[] args)
            throws Throwable
    {
        int[] fieldCounts = args.length == 0
                ? new int[] {1, 8, 64, 256, 512, 1_024, 2_048}
                : Arrays.stream(args).mapToInt(Integer::parseInt).toArray();
        for (int fieldCount : fieldCounts) {
            long start = System.nanoTime();
            GeneratedCast generated = atStage("GENERATE_DEFINE", fieldCount, () -> generate(fieldCount));
            long generatedNanos = System.nanoTime() - start;

            start = System.nanoTime();
            SqlRow input = atStage("CONSTRUCT", fieldCount, () -> bigintRow(fieldCount, 17));
            long constructNanos = System.nanoTime() - start;

            start = System.nanoTime();
            SqlRow result = atStage("FIRST_EXECUTION", fieldCount, () -> generated.execute(input));
            long executionNanos = System.nanoTime() - start;
            if (result.getFieldCount() != fieldCount ||
                    DOUBLE.getDouble(result.getRawFieldBlock(fieldCount - 1), result.getRawIndex()) != 16.0 + fieldCount) {
                throw new AssertionError("fieldCount=" + fieldCount + " unexpected result");
            }

            System.out.printf(
                    "fields=%d generate_define_us=%.3f construct_us=%.3f first_execution_us=%.3f hidden=%s class=%s%n",
                    fieldCount,
                    generatedNanos / 1_000.0,
                    constructNanos / 1_000.0,
                    executionNanos / 1_000.0,
                    generated.generatedClass().isHidden(),
                    generated.generatedClass().getName());
        }
    }

    private static <T> T atStage(String stage, int fieldCount, ThrowingSupplier<T> action)
            throws Throwable
    {
        try {
            return action.get();
        }
        catch (Throwable throwable) {
            throw new AssertionError("stage=" + stage + " fields=" + fieldCount, throwable);
        }
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T>
    {
        T get()
                throws Throwable;
    }
}
