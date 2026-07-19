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

import io.trino.operator.scalar.GreatestLeastTestSupport.GeneratedFunction;

import java.util.Arrays;

import static io.trino.operator.scalar.GreatestLeastTestSupport.generate;
import static io.trino.operator.scalar.GreatestLeastTestSupport.longComparison;

public final class GreatestLeastScalingExperiment
{
    private GreatestLeastScalingExperiment() {}

    public static void main(String[] args)
            throws Throwable
    {
        int[] arities = args.length == 0 ? new int[] {1, 8, 32, 64, 127, 128} : Arrays.stream(args).mapToInt(Integer::parseInt).toArray();
        for (int arity : arities) {
            run(arity);
        }
    }

    private static void run(int arity)
            throws Throwable
    {
        long start = System.nanoTime();
        GeneratedFunction generated = atStage("GENERATE_DEFINE", arity, () -> generate(false, arity, Long.class, longComparison(false)));
        long generatedNanos = System.nanoTime() - start;
        Object[] arguments = atStage("PREPARE_ARGUMENTS", arity, () -> {
            Object[] values = new Object[arity];
            Arrays.setAll(values, index -> (long) index);
            return values;
        });
        Object result = atStage("FIRST_EXECUTION", arity, () -> generated.execute(arguments));
        System.out.printf("arity=%d generateDefineMicros=%.3f class=%s result=%s%n", arity, generatedNanos / 1_000.0, generated.generatedClass().getName(), result);
    }

    private static <T> T atStage(String stage, int arity, ThrowingSupplier<T> action)
            throws Throwable
    {
        try {
            return action.get();
        }
        catch (Throwable throwable) {
            throw new AssertionError("stage=" + stage + " arity=" + arity, throwable);
        }
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T>
    {
        T get()
                throws Throwable;
    }
}
