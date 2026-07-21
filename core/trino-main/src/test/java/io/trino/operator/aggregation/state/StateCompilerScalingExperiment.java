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
package io.trino.operator.aggregation.state;

import io.trino.spi.function.AccumulatorState;
import io.trino.spi.function.AccumulatorStateFactory;
import io.trino.spi.function.AccumulatorStateSerializer;

import java.util.ArrayList;
import java.util.List;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

public final class StateCompilerScalingExperiment
{
    private StateCompilerScalingExperiment() {}

    public static void main(String[] args)
            throws ReflectiveOperationException
    {
        int maximumFieldCount = args.length == 0 ? 4096 : Integer.parseInt(args[0]);
        if (maximumFieldCount < 1) {
            throw new IllegalArgumentException("maximumFieldCount must be positive");
        }

        int fieldCount = 1;
        while (true) {
            run(fieldCount);
            if (fieldCount > maximumFieldCount / 2) {
                break;
            }
            fieldCount *= 2;
        }
    }

    private static void run(int fieldCount)
            throws ReflectiveOperationException
    {
        List<Measurement> measurements = new ArrayList<>();
        Class<? extends AccumulatorState> stateInterface = measure(Stage.INTERFACE_DEFINE, fieldCount, measurements, () -> StateCompilerTestStateInterfaceGenerator.generateLongStateInterface(fieldCount));
        AccumulatorStateFactory<? extends AccumulatorState> factory = measure(Stage.FACTORY_GENERATE, fieldCount, measurements, () -> StateCompiler.generateStateFactory(stateInterface));
        AccumulatorStateSerializer<? extends AccumulatorState> serializer = measure(Stage.SERIALIZER_GENERATE, fieldCount, measurements, () -> StateCompiler.generateStateSerializer(stateInterface));
        AccumulatorState singleState = measure(Stage.SINGLE_STATE_CREATE, fieldCount, measurements, factory::createSingleState);
        AccumulatorState groupedState = measure(Stage.GROUPED_STATE_CREATE, fieldCount, measurements, factory::createGroupedState);

        measure(Stage.FIRST_ACCESS, fieldCount, measurements, () -> {
            stateInterface.getMethod("setField00000", long.class).invoke(singleState, 101L);
            stateInterface.getMethod("setField00000", long.class).invoke(groupedState, 102L);
            stateInterface.getMethod("getField00000").invoke(singleState);
            stateInterface.getMethod("getField00000").invoke(groupedState);
            serializer.getSerializedType();
            return null;
        });

        System.out.printf("PASS fieldCount=%s %s%n", fieldCount, measurements);
    }

    private static <T> T measure(Stage stage, int fieldCount, List<Measurement> measurements, CheckedSupplier<T> supplier)
    {
        long start = System.nanoTime();
        try {
            T result = supplier.get();
            measurements.add(new Measurement(stage, NANOSECONDS.toMicros(System.nanoTime() - start)));
            return result;
        }
        catch (Throwable failure) {
            long elapsedMicros = NANOSECONDS.toMicros(System.nanoTime() - start);
            throw new AssertionError("FAIL stage=%s fieldCount=%s elapsedMicros=%s failure=%s message=%s"
                    .formatted(stage, fieldCount, elapsedMicros, failure.getClass().getName(), failure.getMessage()), failure);
        }
    }

    private record Measurement(Stage stage, long elapsedMicros) {}

    private enum Stage
    {
        INTERFACE_DEFINE,
        FACTORY_GENERATE,
        SERIALIZER_GENERATE,
        SINGLE_STATE_CREATE,
        GROUPED_STATE_CREATE,
        FIRST_ACCESS,
    }

    @FunctionalInterface
    private interface CheckedSupplier<T>
    {
        T get()
                throws Throwable;
    }
}
