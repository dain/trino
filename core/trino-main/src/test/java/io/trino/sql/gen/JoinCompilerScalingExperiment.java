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

import io.trino.operator.PagesHashStrategy;
import io.trino.spi.Page;
import io.trino.spi.type.TypeOperators;

import java.util.Arrays;

import static io.trino.sql.gen.JoinCompilerTestUtils.bigintTypes;
import static io.trino.sql.gen.JoinCompilerTestUtils.channelIndexes;
import static io.trino.sql.gen.JoinCompilerTestUtils.createStrategy;
import static io.trino.sql.gen.JoinCompilerTestUtils.page;

public final class JoinCompilerScalingExperiment
{
    private JoinCompilerScalingExperiment() {}

    public static void main(String[] args)
            throws Throwable
    {
        if (Arrays.equals(args, new String[] {"--constructor-boundary"})) {
            run(2_055);
            verifyConstructorBoundary();
            return;
        }

        int[] sizes = args.length == 0 ? new int[] {1, 8, 16, 32, 64, 128, 256, 512, 1024, 2048} : Arrays.stream(args).mapToInt(Integer::parseInt).toArray();
        for (int channels : sizes) {
            run(channels);
        }
    }

    private static void run(int channels)
            throws Throwable
    {
        JoinCompiler compiler = atStage("BUILD_SHAPE", channels, () -> new JoinCompiler(new TypeOperators()));

        long start = System.nanoTime();
        JoinCompiler.PagesHashStrategyFactory factory = atStage("GENERATE_DEFINE", channels, () -> compiler.compilePagesHashStrategyFactory(bigintTypes(channels), channelIndexes(channels)));
        long generated = System.nanoTime();
        PagesHashStrategy strategy = atStage("CONSTRUCT", channels, () -> createStrategy(factory, channels, 1));
        long constructed = System.nanoTime();
        long hash = atStage("FIRST_EXECUTION", channels, () -> {
            Page page = page(channels, 1);
            long positionHash = strategy.hashPosition(0, 0);
            long rowHash = strategy.hashRow(0, page);
            if (positionHash != rowHash || !strategy.positionIdenticalToRow(0, 0, 0, page) || strategy.isPositionNull(0, 0)) {
                throw new AssertionError("generated strategy returned inconsistent results");
            }
            return positionHash;
        });
        long executed = System.nanoTime();

        System.out.printf(
                "channels=%d generate_define_ms=%.3f construct_ms=%.3f first_execution_ms=%.3f hash=%d class=%s hidden=%s loader=%s%n",
                channels,
                (generated - start) / 1_000_000.0,
                (constructed - generated) / 1_000_000.0,
                (executed - constructed) / 1_000_000.0,
                hash,
                strategy.getClass().getName(),
                strategy.getClass().isHidden(),
                strategy.getClass().getClassLoader().getClass().getName());
    }

    private static void verifyConstructorBoundary()
            throws Throwable
    {
        try {
            run(2_056);
        }
        catch (AssertionError failure) {
            Throwable rootCause = failure;
            while (rootCause.getCause() != null) {
                rootCause = rootCause.getCause();
            }
            if (failure.getMessage().equals("stage=GENERATE_DEFINE channels=2056") &&
                    rootCause.getMessage().contains("Code length 65541") &&
                    rootCause.getMessage().contains("<init>")) {
                System.out.printf("channels=2056 stage=GENERATE_DEFINE expected_failure=%s%n", rootCause.getMessage());
                return;
            }
            throw failure;
        }
        throw new AssertionError("channels=2056 unexpectedly succeeded");
    }

    private static <T> T atStage(String stage, int channels, CheckedSupplier<T> supplier)
            throws Throwable
    {
        try {
            return supplier.get();
        }
        catch (Throwable throwable) {
            throw new AssertionError("stage=" + stage + " channels=" + channels, throwable);
        }
    }

    @FunctionalInterface
    private interface CheckedSupplier<T>
    {
        T get()
                throws Throwable;
    }
}
