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

import io.trino.operator.scalar.CollectionLambdaTestSupport.Family;
import io.trino.operator.scalar.CollectionLambdaTestSupport.GeneratedFunction;

import static io.trino.operator.scalar.CollectionLambdaTestSupport.generate;

public final class CollectionLambdaScalingExperiment
{
    private CollectionLambdaScalingExperiment() {}

    public static void main(String[] args)
            throws Throwable
    {
        for (int size : new int[] {1, 8, 64, 512, 2_048, 16_384, 65_536}) {
            for (Family family : Family.values()) {
                long start = System.nanoTime();
                GeneratedFunction generated = atStage("GENERATE_DEFINE", family, size, () -> generate(family, size));
                long generatedNanos = System.nanoTime() - start;

                start = System.nanoTime();
                Object state = atStage("CONSTRUCT", family, size, generated::newState);
                long constructNanos = System.nanoTime() - start;

                start = System.nanoTime();
                Object result = atStage("FIRST_EXECUTION", family, size, () -> generated.execute(state, generated.identityFunction()));
                long executionNanos = System.nanoTime() - start;
                if (generated.resultSize(result) != size) {
                    throw new AssertionError("family=" + family + " size=" + size + " resultSize=" + generated.resultSize(result));
                }
                System.out.printf(
                        "family=%s size=%d generate_define_us=%.3f construct_us=%.3f first_execution_us=%.3f hidden=%s%n",
                        family,
                        size,
                        generatedNanos / 1_000.0,
                        constructNanos / 1_000.0,
                        executionNanos / 1_000.0,
                        generated.generatedClass().isHidden());
            }
        }
    }

    private static <T> T atStage(String stage, Family family, int size, ThrowingSupplier<T> action)
            throws Throwable
    {
        try {
            return action.get();
        }
        catch (Throwable throwable) {
            throw new AssertionError("stage=" + stage + " family=" + family + " size=" + size, throwable);
        }
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T>
    {
        T get()
                throws Throwable;
    }
}
