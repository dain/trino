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
import io.trino.operator.UpdateMemory;
import io.trino.operator.aggregation.state.LongState;
import io.trino.operator.aggregation.state.StateCompiler;
import io.trino.operator.window.InternalWindowIndex;
import io.trino.spi.Page;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.block.ValueBlock;
import io.trino.spi.function.AccumulatorStateFactory;
import io.trino.spi.function.AccumulatorStateSerializer;
import io.trino.spi.function.AggregationImplementation;
import io.trino.spi.function.BoundSignature;
import io.trino.spi.function.FunctionNullability;
import io.trino.spi.type.FunctionType;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.List;
import java.util.function.LongUnaryOperator;

import static io.trino.metadata.GlobalFunctionCatalog.builtinFunctionName;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.util.Reflection.methodHandle;
import static java.util.Collections.nCopies;

public final class AccumulatorCompilerTestUtils
{
    private static final AccumulatorStateFactory<LongState> STATE_FACTORY = StateCompiler.generateStateFactory(LongState.class);
    private static final AccumulatorStateSerializer<LongState> STATE_SERIALIZER = StateCompiler.generateStateSerializer(LongState.class);

    private static final MethodHandle INPUT = methodHandle(AccumulatorCompilerTestUtils.class, "input", LongState.class, ValueBlock.class, int.class);
    private static final MethodHandle INPUT_WITH_LAMBDA = methodHandle(AccumulatorCompilerTestUtils.class, "inputWithLambda", LongState.class, ValueBlock.class, int.class, LongUnaryOperator.class);
    private static final MethodHandle INPUT_TWO_STATES = methodHandle(AccumulatorCompilerTestUtils.class, "inputTwoStates", LongState.class, LongState.class, ValueBlock.class, int.class);
    private static final MethodHandle COMBINE = methodHandle(AccumulatorCompilerTestUtils.class, "combine", LongState.class, LongState.class);
    private static final MethodHandle COMBINE_WITH_LAMBDA = methodHandle(AccumulatorCompilerTestUtils.class, "combineWithLambda", LongState.class, LongState.class, LongUnaryOperator.class);
    private static final MethodHandle COMBINE_TWO_STATES = methodHandle(AccumulatorCompilerTestUtils.class, "combineTwoStates", LongState.class, LongState.class, LongState.class, LongState.class);
    private static final MethodHandle OUTPUT = methodHandle(AccumulatorCompilerTestUtils.class, "output", LongState.class, BlockBuilder.class);
    private static final MethodHandle OUTPUT_TWO_STATES = methodHandle(AccumulatorCompilerTestUtils.class, "outputTwoStates", LongState.class, LongState.class, BlockBuilder.class);

    private AccumulatorCompilerTestUtils() {}

    public static TestAggregation aggregation(int argumentCount)
    {
        if (argumentCount < 1) {
            throw new IllegalArgumentException("argumentCount must be at least one");
        }

        MethodHandle input = INPUT;
        if (argumentCount > 1) {
            Class<?>[] additionalParameters = new Class<?>[(argumentCount - 1) * 2];
            for (int index = 0; index < additionalParameters.length; index += 2) {
                additionalParameters[index] = ValueBlock.class;
                additionalParameters[index + 1] = int.class;
            }
            input = MethodHandles.dropArguments(input, input.type().parameterCount(), additionalParameters);
        }

        AggregationImplementation implementation = AggregationImplementation.builder()
                .inputFunction(input)
                .combineFunction(COMBINE)
                .outputFunction(OUTPUT)
                .accumulatorStateDescriptor(LongState.class, STATE_SERIALIZER, STATE_FACTORY)
                .build();
        return new TestAggregation(signature(argumentCount, false), implementation, nullability(argumentCount, false));
    }

    public static TestAggregation aggregationWithLambda()
    {
        AggregationImplementation implementation = AggregationImplementation.builder()
                .inputFunction(INPUT_WITH_LAMBDA)
                .combineFunction(COMBINE_WITH_LAMBDA)
                .outputFunction(OUTPUT)
                .accumulatorStateDescriptor(LongState.class, STATE_SERIALIZER, STATE_FACTORY)
                .lambdaInterfaces(LongUnaryOperator.class)
                .build();
        return new TestAggregation(signature(1, true), implementation, nullability(1, true));
    }

    public static TestAggregation twoStateAggregation()
    {
        AggregationImplementation implementation = AggregationImplementation.builder()
                .inputFunction(INPUT_TWO_STATES)
                .combineFunction(COMBINE_TWO_STATES)
                .outputFunction(OUTPUT_TWO_STATES)
                .accumulatorStateDescriptor(LongState.class, STATE_SERIALIZER, STATE_FACTORY)
                .accumulatorStateDescriptor(LongState.class, STATE_SERIALIZER, STATE_FACTORY)
                .build();
        return new TestAggregation(signature(1, false), implementation, nullability(1, false));
    }

    public static TestAggregation wideStateAggregation(int stateCount)
    {
        if (stateCount < 1) {
            throw new IllegalArgumentException("stateCount must be at least one");
        }

        MethodHandle input = MethodHandles.dropArguments(INPUT, 1, nCopies(stateCount - 1, LongState.class));
        MethodHandle combine = MethodHandles.dropArguments(COMBINE, 1, nCopies(stateCount - 1, LongState.class));
        combine = MethodHandles.dropArguments(combine, combine.type().parameterCount(), nCopies(stateCount - 1, LongState.class));
        MethodHandle output = MethodHandles.dropArguments(OUTPUT, 1, nCopies(stateCount - 1, LongState.class));

        AggregationImplementation.Builder implementation = AggregationImplementation.builder()
                .inputFunction(input)
                .combineFunction(combine)
                .outputFunction(output);
        for (int index = 0; index < stateCount; index++) {
            implementation.accumulatorStateDescriptor(LongState.class, STATE_SERIALIZER, STATE_FACTORY);
        }
        return new TestAggregation(signature(1, false), implementation.build(), nullability(1, false));
    }

    private static BoundSignature signature(int argumentCount, boolean lambda)
    {
        ImmutableList.Builder<io.trino.spi.type.Type> arguments = ImmutableList.builder();
        arguments.addAll(nCopies(argumentCount, BIGINT));
        if (lambda) {
            arguments.add(new FunctionType(ImmutableList.of(BIGINT), BIGINT));
        }
        return new BoundSignature(builtinFunctionName("test_accumulator_" + argumentCount), BIGINT, arguments.build());
    }

    private static FunctionNullability nullability(int argumentCount, boolean lambda)
    {
        return new FunctionNullability(false, nCopies(argumentCount + (lambda ? 1 : 0), false));
    }

    public static Page page(int argumentCount, long... values)
    {
        Block block = block(values);
        return new Page(values.length, nCopies(argumentCount, block).toArray(Block[]::new));
    }

    public static Block block(long... values)
    {
        BlockBuilder builder = BIGINT.createFixedSizeBlockBuilder(values.length);
        for (long value : values) {
            BIGINT.writeLong(builder, value);
        }
        return builder.build();
    }

    public static long evaluate(Accumulator accumulator)
    {
        BlockBuilder output = BIGINT.createFixedSizeBlockBuilder(1);
        accumulator.evaluateFinal(output, UpdateMemory.NOOP);
        return BIGINT.getLong(output.build(), 0);
    }

    public static long evaluate(GroupedAccumulator accumulator, int groupId)
    {
        BlockBuilder output = BIGINT.createFixedSizeBlockBuilder(1);
        accumulator.evaluateFinal(groupId, output);
        return BIGINT.getLong(output.build(), 0);
    }

    public static long evaluate(io.trino.spi.function.WindowAccumulator accumulator)
    {
        BlockBuilder output = BIGINT.createFixedSizeBlockBuilder(1);
        accumulator.output(output);
        return BIGINT.getLong(output.build(), 0);
    }

    public static void input(LongState state, ValueBlock block, int position)
    {
        long value = BIGINT.getLong(block, position);
        if (value < 0) {
            throw new IllegalArgumentException("negative input: " + value);
        }
        state.setValue(state.getValue() + value);
    }

    public static void inputWithLambda(LongState state, ValueBlock block, int position, LongUnaryOperator lambda)
    {
        state.setValue(state.getValue() + lambda.applyAsLong(BIGINT.getLong(block, position)));
    }

    public static void inputTwoStates(LongState first, LongState second, ValueBlock block, int position)
    {
        long value = BIGINT.getLong(block, position);
        first.setValue(first.getValue() + value);
        second.setValue(second.getValue() + (value * 2));
    }

    public static void combine(LongState state, LongState other)
    {
        state.setValue(state.getValue() + other.getValue());
    }

    public static void combineWithLambda(LongState state, LongState other, LongUnaryOperator lambda)
    {
        combine(state, other);
    }

    public static void combineTwoStates(LongState first, LongState second, LongState otherFirst, LongState otherSecond)
    {
        combine(first, otherFirst);
        combine(second, otherSecond);
    }

    public static void output(LongState state, BlockBuilder output)
    {
        BIGINT.writeLong(output, state.getValue());
    }

    public static void outputTwoStates(LongState first, LongState second, BlockBuilder output)
    {
        BIGINT.writeLong(output, first.getValue() + second.getValue());
    }

    public record TestAggregation(BoundSignature signature, AggregationImplementation implementation, FunctionNullability nullability)
    {
        public AccumulatorFactory compile(boolean specializedLoops)
        {
            return AccumulatorCompiler.generateAccumulatorFactory(signature, implementation, nullability, specializedLoops);
        }

        public java.util.function.Function<List<java.util.function.Supplier<Object>>, io.trino.spi.function.WindowAccumulator> compileWindow()
        {
            return AccumulatorCompiler.generateWindowAccumulatorClass(signature, implementation, nullability);
        }
    }

    public static final class TestWindowIndex
            implements InternalWindowIndex
    {
        private final Block block;

        public TestWindowIndex(Block block)
        {
            this.block = block;
        }

        @Override
        public int size()
        {
            return block.getPositionCount();
        }

        @Override
        public boolean isNull(int channel, int position)
        {
            return block.isNull(position);
        }

        @Override
        public boolean getBoolean(int channel, int position)
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public long getLong(int channel, int position)
        {
            return BIGINT.getLong(block, position);
        }

        @Override
        public double getDouble(int channel, int position)
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public io.airlift.slice.Slice getSlice(int channel, int position)
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public Block getSingleValueBlock(int channel, int position)
        {
            return block.getSingleValueBlock(position);
        }

        @Override
        public Object getObject(int channel, int position)
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public void appendTo(int channel, int position, BlockBuilder output)
        {
            BIGINT.writeLong(output, BIGINT.getLong(block, position));
        }

        @Override
        public Block getRawBlock(int channel, int position)
        {
            return block;
        }

        @Override
        public int getRawBlockPosition(int position)
        {
            return position;
        }
    }
}
