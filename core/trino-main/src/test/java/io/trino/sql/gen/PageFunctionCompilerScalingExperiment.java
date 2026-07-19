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

import com.google.common.collect.ImmutableMap;
import io.trino.metadata.InternalFunctionBundle;
import io.trino.metadata.TestingFunctionResolution;
import io.trino.operator.project.PageFilter;
import io.trino.spi.Page;
import io.trino.spi.connector.SourcePage;
import io.trino.sql.ir.Expression;
import io.trino.sql.planner.Symbol;

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static io.trino.block.BlockAssertions.createLongSequenceBlock;
import static io.trino.operator.scalar.ApplyFunction.APPLY_FUNCTION;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.testing.TestingConnectorSession.SESSION;

public final class PageFunctionCompilerScalingExperiment
{
    private PageFunctionCompilerScalingExperiment() {}

    public static void main(String[] args)
    {
        int[] sizes = args.length == 0
                ? new int[] {1, 8, 64, 256, 512, 1_024, 2_048}
                : Arrays.stream(args).mapToInt(Integer::parseInt).toArray();
        Map<Symbol, Integer> layout = ImmutableMap.of(new Symbol(BIGINT, "$col_0"), 0);
        for (String shape : new String[] {"WIDE", "DEEP", "CAPTURE"}) {
            for (int size : sizes) {
                // Lambda methods include one parameter per capture and have an explicit 254-slot limit.
                if (shape.equals("CAPTURE") && size > 128) {
                    continue;
                }
                TestingFunctionResolution functions = new TestingFunctionResolution(new InternalFunctionBundle(APPLY_FUNCTION));
                Expression expression = switch (shape) {
                    case "WIDE" -> ExpressionGenerationTestUtils.wideFilter(size);
                    case "DEEP" -> ExpressionGenerationTestUtils.deepFilter(size);
                    case "CAPTURE" -> ExpressionGenerationTestUtils.capturedLambda(functions, size);
                    default -> throw new AssertionError(shape);
                };
                try {
                    if (shape.equals("CAPTURE")) {
                        runProjection(functions, expression, layout, shape, size);
                    }
                    else {
                        runFilter(functions, expression, layout, shape, size);
                    }
                }
                catch (AssertionError failure) {
                    Throwable root = failure;
                    while (root.getCause() != null) {
                        root = root.getCause();
                    }
                    System.out.printf(
                            "shape=%s size=%d success=false failure=%s root=%s message=%s%n",
                            shape,
                            size,
                            failure.getMessage(),
                            root.getClass().getName(),
                            root.getMessage());
                }
            }
        }
    }

    private static void runFilter(TestingFunctionResolution functions, Expression expression, Map<Symbol, Integer> layout, String shape, int size)
    {
        long start = System.nanoTime();
        Supplier<PageFilter> supplier;
        try {
            supplier = functions.getPageFunctionCompiler().compileFilter(expression, layout, Optional.empty());
        }
        catch (Throwable failure) {
            throw new AssertionError("shape=" + shape + " size=" + size + " stage=GENERATE_DEFINE", failure);
        }
        long generated = System.nanoTime();
        PageFilter filter;
        try {
            filter = supplier.get();
        }
        catch (Throwable failure) {
            throw new AssertionError("shape=" + shape + " size=" + size + " stage=CONSTRUCT", failure);
        }
        long constructed = System.nanoTime();
        try {
            SourcePage page = filter.getInputChannels().getInputChannels(SourcePage.create(new Page(createLongSequenceBlock(0, 32))));
            filter.filter(SESSION, page);
        }
        catch (Throwable failure) {
            throw new AssertionError("shape=" + shape + " size=" + size + " stage=FIRST_EXECUTION", failure);
        }
        long executed = System.nanoTime();
        print(shape, size, generated - start, constructed - generated, executed - constructed);
    }

    private static void runProjection(TestingFunctionResolution functions, Expression expression, Map<Symbol, Integer> layout, String shape, int size)
    {
        long start = System.nanoTime();
        Supplier<io.trino.operator.project.PageProjection> supplier;
        try {
            supplier = functions.getPageFunctionCompiler().compileProjection(expression, layout, Optional.empty());
        }
        catch (Throwable failure) {
            throw new AssertionError("shape=" + shape + " size=" + size + " stage=GENERATE_DEFINE", failure);
        }
        long generated = System.nanoTime();
        io.trino.operator.project.PageProjection projection;
        try {
            projection = supplier.get();
        }
        catch (Throwable failure) {
            throw new AssertionError("shape=" + shape + " size=" + size + " stage=CONSTRUCT", failure);
        }
        long constructed = System.nanoTime();
        try {
            SourcePage page = projection.getInputChannels().getInputChannels(SourcePage.create(new Page(createLongSequenceBlock(0, 32))));
            projection.project(SESSION, page, io.trino.operator.project.SelectedPositions.positionsRange(0, 32));
        }
        catch (Throwable failure) {
            throw new AssertionError("shape=" + shape + " size=" + size + " stage=FIRST_EXECUTION", failure);
        }
        long executed = System.nanoTime();
        print(shape, size, generated - start, constructed - generated, executed - constructed);
    }

    private static void print(String shape, int size, long generate, long construct, long firstExecution)
    {
        System.out.printf(
                "shape=%s size=%d generateDefineMicros=%d constructMicros=%d firstExecutionMicros=%d%n",
                shape,
                size,
                generate / 1_000,
                construct / 1_000,
                firstExecution / 1_000);
    }
}
