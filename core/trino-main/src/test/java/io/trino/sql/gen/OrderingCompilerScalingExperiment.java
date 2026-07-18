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

import java.util.Arrays;

public final class OrderingCompilerScalingExperiment
{
    private OrderingCompilerScalingExperiment() {}

    public static void main(String[] args)
    {
        if (args.length > 0) {
            Arrays.stream(args)
                    .mapToInt(Integer::parseInt)
                    .forEach(OrderingCompilerScalingExperiment::verify);
            return;
        }

        verify(0);
        for (int sortKeyCount = 1; sortKeyCount <= 2048; sortKeyCount *= 2) {
            verify(sortKeyCount);
        }
    }

    private static void verify(int sortKeyCount)
    {
        long start = System.nanoTime();
        try {
            TestOrderingCompilerScaling.verifyComparators(sortKeyCount);
            System.out.printf("PASS sortKeyCount=%s elapsedMicros=%s%n", sortKeyCount, (System.nanoTime() - start) / 1_000);
        }
        catch (Throwable failure) {
            System.out.printf(
                    "FAIL sortKeyCount=%s elapsedMicros=%s failure=%s message=%s%n",
                    sortKeyCount,
                    (System.nanoTime() - start) / 1_000,
                    failure.getClass().getName(),
                    failure.getMessage());
            throw failure;
        }
    }
}
