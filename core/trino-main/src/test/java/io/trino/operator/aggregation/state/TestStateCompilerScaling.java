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
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class TestStateCompilerScaling
{
    private static final int[] FIELD_COUNTS = {1, 8, 64, 256, 512};

    @Test
    public void testGeometricScalingFloor()
            throws ReflectiveOperationException
    {
        for (int fieldCount : FIELD_COUNTS) {
            verifyState(fieldCount);
        }
    }

    private static void verifyState(int fieldCount)
            throws ReflectiveOperationException
    {
        Class<? extends AccumulatorState> stateInterface = runStage(Stage.INTERFACE_DEFINE, fieldCount, () -> StateCompilerTestStateInterfaceGenerator.generateLongStateInterface(fieldCount));
        AccumulatorStateFactory<? extends AccumulatorState> factory = runStage(Stage.FACTORY_GENERATE, fieldCount, () -> StateCompiler.generateStateFactory(stateInterface));
        AccumulatorStateSerializer<? extends AccumulatorState> serializer = runStage(Stage.SERIALIZER_GENERATE, fieldCount, () -> StateCompiler.generateStateSerializer(stateInterface));
        AccumulatorState singleState = runStage(Stage.SINGLE_STATE_CREATE, fieldCount, factory::createSingleState);
        AccumulatorState groupedState = runStage(Stage.GROUPED_STATE_CREATE, fieldCount, factory::createGroupedState);

        runStage(Stage.FIRST_ACCESS, fieldCount, () -> {
            stateInterface.getMethod("setField00000", long.class).invoke(singleState, 101L);
            stateInterface.getMethod("setField00000", long.class).invoke(groupedState, 102L);
            assertThat(stateInterface.getMethod("getField00000").invoke(singleState)).isEqualTo(101L);
            assertThat(stateInterface.getMethod("getField00000").invoke(groupedState)).isEqualTo(102L);
            assertThat(serializer.getSerializedType()).isNotNull();
            return null;
        });
    }

    private static <T> T runStage(Stage stage, int fieldCount, CheckedSupplier<T> supplier)
    {
        try {
            return supplier.get();
        }
        catch (Throwable failure) {
            throw new AssertionError("StateCompiler scaling failure: stage=%s, fieldCount=%s, failure=%s, message=%s"
                    .formatted(stage, fieldCount, failure.getClass().getName(), failure.getMessage()), failure);
        }
    }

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
