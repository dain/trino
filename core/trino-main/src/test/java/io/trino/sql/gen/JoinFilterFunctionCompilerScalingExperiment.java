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

import io.trino.metadata.TestingFunctionResolution;
import io.trino.operator.join.JoinFilterFunction;
import io.trino.sql.gen.JoinFilterFunctionCompiler.JoinFilterFunctionFactory;
import io.trino.sql.ir.Expression;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static io.trino.sql.gen.JoinFilterFunctionCompilerTestUtils.LAYOUT;
import static io.trino.sql.gen.JoinFilterFunctionCompilerTestUtils.addresses;
import static io.trino.sql.gen.JoinFilterFunctionCompilerTestUtils.page;
import static io.trino.sql.gen.JoinFilterFunctionCompilerTestUtils.wideFilter;
import static io.trino.testing.TestingConnectorSession.SESSION;
import static io.trino.type.CharVarcharCoercion.SQL_STANDARD;

public final class JoinFilterFunctionCompilerScalingExperiment
{
    private JoinFilterFunctionCompilerScalingExperiment() {}

    public static void main(String[] args)
    {
        int[] sizes = args.length == 0
                ? new int[] {1, 8, 64, 256, 512, 1_024, 2_048}
                : Arrays.stream(args).mapToInt(Integer::parseInt).toArray();
        List<AssertionError> failures = new ArrayList<>();
        for (int size : sizes) {
            try {
                run(size);
            }
            catch (AssertionError failure) {
                failures.add(failure);
                Throwable root = failure;
                while (root.getCause() != null) {
                    root = root.getCause();
                }
                System.out.printf(
                        "size=%d success=false failure=%s root=%s message=%s%n",
                        size,
                        failure.getMessage(),
                        root.getClass().getName(),
                        root.getMessage());
            }
        }
        if (!failures.isEmpty()) {
            AssertionError failure = new AssertionError("Join filter scaling failed for " + failures.size() + " shape(s)");
            failures.forEach(failure::addSuppressed);
            throw failure;
        }
    }

    private static void run(int size)
    {
        TestingFunctionResolution functions = new TestingFunctionResolution();
        JoinFilterFunctionCompiler compiler = new JoinFilterFunctionCompiler(
                functions.getPlannerContext().getFunctionManager(),
                functions.getMetadata(),
                functions.getPlannerContext().getTypeManager());
        Expression expression = wideFilter(size);

        long start = System.nanoTime();
        JoinFilterFunctionFactory factory;
        try {
            factory = compiler.compileJoinFilterFunction(expression, LAYOUT, 1, SQL_STANDARD);
        }
        catch (Throwable failure) {
            throw new AssertionError("size=" + size + " stage=GENERATE_DEFINE", failure);
        }
        long generated = System.nanoTime();

        JoinFilterFunction filter;
        try {
            filter = factory.create(SESSION, addresses(1), List.of(page((long) size - 1)));
        }
        catch (Throwable failure) {
            throw new AssertionError("size=" + size + " stage=CONSTRUCT", failure);
        }
        long constructed = System.nanoTime();

        try {
            if (!filter.filter(0, 0, page((long) size - 1))) {
                throw new AssertionError("late term did not match");
            }
            if (filter.filter(0, 0, page(-1L))) {
                throw new AssertionError("unexpected no-match result");
            }
        }
        catch (Throwable failure) {
            throw new AssertionError("size=" + size + " stage=FIRST_EXECUTION", failure);
        }
        long executed = System.nanoTime();

        System.out.printf(
                "size=%d success=true generateDefineMicros=%d constructMicros=%d firstExecutionMicros=%d%n",
                size,
                (generated - start) / 1_000,
                (constructed - generated) / 1_000,
                (executed - constructed) / 1_000);
    }
}
