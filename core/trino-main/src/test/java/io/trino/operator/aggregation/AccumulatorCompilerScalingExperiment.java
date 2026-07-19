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
package io.trino.operator.aggregation;

import com.google.common.collect.ImmutableList;

import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.aggregation;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.evaluate;
import static io.trino.operator.aggregation.AccumulatorCompilerTestUtils.page;

public final class AccumulatorCompilerScalingExperiment
{
    private AccumulatorCompilerScalingExperiment() {}

    public static void main(String[] args)
            throws Throwable
    {
        int[] sizes = args.length == 0 ? new int[] {1, 2, 4, 5, 8, 16, 32, 64, 120, 126, 127} : java.util.Arrays.stream(args).mapToInt(Integer::parseInt).toArray();
        for (int arguments : sizes) {
            run(arguments);
        }
    }

    private static void run(int arguments)
            throws Throwable
    {
        AccumulatorCompilerTestUtils.TestAggregation aggregation = atStage("BUILD_SHAPE", arguments, () -> aggregation(arguments));

        long start = System.nanoTime();
        AccumulatorFactory factory = atStage("GENERATE_DEFINE", arguments, () -> aggregation.compile(true));
        long generated = System.nanoTime();
        Accumulator accumulator = atStage("CONSTRUCT", arguments, () -> factory.createAccumulator(ImmutableList.of()));
        long constructed = System.nanoTime();
        long result = atStage("FIRST_EXECUTION", arguments, () -> {
            accumulator.addInput(page(arguments, 1), AggregationMask.createSelectAll(1));
            return evaluate(accumulator);
        });
        long executed = System.nanoTime();

        System.out.printf(
                "arguments=%d generate_define_ms=%.3f construct_ms=%.3f first_execution_ms=%.3f result=%d class=%s hidden=%s loader=%s%n",
                arguments,
                (generated - start) / 1_000_000.0,
                (constructed - generated) / 1_000_000.0,
                (executed - constructed) / 1_000_000.0,
                result,
                accumulator.getClass().getName(),
                accumulator.getClass().isHidden(),
                accumulator.getClass().getClassLoader().getClass().getName());
    }

    private static <T> T atStage(String stage, int arguments, CheckedSupplier<T> supplier)
            throws Throwable
    {
        try {
            return supplier.get();
        }
        catch (Throwable throwable) {
            throw new AssertionError("stage=" + stage + " arguments=" + arguments, throwable);
        }
    }

    @FunctionalInterface
    private interface CheckedSupplier<T>
    {
        T get()
                throws Throwable;
    }
}
