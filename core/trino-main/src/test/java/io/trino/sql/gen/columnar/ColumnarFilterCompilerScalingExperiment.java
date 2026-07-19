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
import io.trino.metadata.TestingFunctionResolution;
import io.trino.spi.Page;
import io.trino.spi.connector.SourcePage;
import io.trino.sql.ir.Constant;
import io.trino.sql.ir.Expression;
import io.trino.sql.ir.In;
import io.trino.sql.ir.Reference;
import io.trino.sql.planner.Symbol;

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

import static io.trino.block.BlockAssertions.createLongSequenceBlock;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.testing.TestingConnectorSession.SESSION;
import static io.trino.type.CharVarcharCoercion.SQL_STANDARD;

public final class ColumnarFilterCompilerScalingExperiment
{
    private ColumnarFilterCompilerScalingExperiment() {}

    public static void main(String[] args)
    {
        int[] sizes = args.length == 0
                ? new int[] {1, 2, 4, 7, 8, 16, 64, 256, 512, 1_024, 2_048}
                : Arrays.stream(args).mapToInt(Integer::parseInt).toArray();
        Map<Symbol, Integer> layout = ImmutableMap.of(new Symbol(BIGINT, "$col_0"), 0);

        for (int size : sizes) {
            ColumnarFilterCompiler compiler = new TestingFunctionResolution().getColumnarFilterCompiler();
            Reference reference = new Reference(BIGINT, "$col_0");
            Expression expression = new In(reference, IntStream.range(0, size)
                    .mapToObj(value -> (Expression) new Constant(BIGINT, (long) value))
                    .toList());
            long start = System.nanoTime();
            java.util.function.Supplier<ColumnarFilter> supplier;
            try {
                Optional<java.util.function.Supplier<ColumnarFilter>> generated = compiler.generateFilter(SQL_STANDARD, expression, layout);
                if (generated.isEmpty()) {
                    throw new AssertionError("size=" + size + " stage=FALLBACK");
                }
                supplier = generated.orElseThrow();
            }
            catch (Throwable failure) {
                if (failure instanceof AssertionError assertionError) {
                    throw assertionError;
                }
                throw new AssertionError("size=" + size + " stage=GENERATE", failure);
            }
            long generated = System.nanoTime();
            ColumnarFilter filter;
            try {
                filter = supplier.get();
            }
            catch (Throwable failure) {
                throw new AssertionError("size=" + size + " stage=CONSTRUCT", failure);
            }
            long constructed = System.nanoTime();
            try {
                SourcePage page = filter.getInputChannels().getInputChannels(SourcePage.create(new Page(createLongSequenceBlock(0, 32))));
                filter.filterPositionsRange(SESSION, new int[32], 0, 32, page);
            }
            catch (Throwable failure) {
                throw new AssertionError("size=" + size + " stage=FIRST_RANGE", failure);
            }
            long executed = System.nanoTime();
            System.out.printf(
                    "size=%d generateMicros=%d constructMicros=%d firstRangeMicros=%d%n",
                    size,
                    (generated - start) / 1_000,
                    (constructed - generated) / 1_000,
                    (executed - constructed) / 1_000);
        }
    }
}
