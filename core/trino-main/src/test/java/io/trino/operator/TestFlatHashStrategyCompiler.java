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
package io.trino.operator;

import io.airlift.classfile.CompiledUnit;
import io.airlift.classfile.DefinedUnit;
import io.airlift.units.Duration;
import io.trino.spi.block.Block;
import io.trino.spi.function.InvocationConvention;
import io.trino.spi.type.Type;
import io.trino.spi.type.TypeOperators;
import org.junit.jupiter.api.Test;

import java.lang.classfile.ClassFile;
import java.lang.classfile.Instruction;
import java.lang.classfile.Opcode;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

import static io.trino.block.BlockAssertions.createLongsBlock;
import static io.trino.block.BlockAssertions.createStringsBlock;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.VarcharType.VARCHAR;
import static io.trino.testing.assertions.Assert.assertEventually;
import static java.lang.invoke.MethodHandles.filterReturnValue;
import static java.lang.invoke.MethodHandles.insertArguments;
import static java.lang.invoke.MethodType.methodType;
import static java.util.Collections.nCopies;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

class TestFlatHashStrategyCompiler
{
    private static final TypeOperators TYPE_OPERATORS = new TypeOperators();

    @Test
    void testGeneratedClassShapeAndCacheOwnership()
    {
        FlatHashStrategy generated = FlatHashStrategyCompiler.compileFlatHashStrategy(nCopies(2, BIGINT), TYPE_OPERATORS);
        assertThat(generated.getClass().getPackageName()).isEqualTo(FlatHashStrategyCompiler.class.getPackageName());
        assertThat(generated.getClass().isHidden()).isTrue();
        assertThat(generated.getClass().getClassLoader()).isSameAs(FlatHashStrategyCompiler.class.getClassLoader());
        assertThat(generated).isInstanceOf(FlatHashStrategy.class);

        FlatHashStrategyCompiler firstCompiler = new FlatHashStrategyCompiler(TYPE_OPERATORS, new NullSafeHashCompiler(TYPE_OPERATORS));
        FlatHashStrategyCompiler secondCompiler = new FlatHashStrategyCompiler(TYPE_OPERATORS, new NullSafeHashCompiler(TYPE_OPERATORS));
        assertThat(firstCompiler.getFlatHashStrategy(nCopies(2, BIGINT)))
                .isSameAs(firstCompiler.getFlatHashStrategy(nCopies(2, BIGINT)))
                .isNotSameAs(secondCompiler.getFlatHashStrategy(nCopies(2, BIGINT)));
    }

    @Test
    void testDirectCompilationDoesNotRetainGeneratedClasses()
    {
        WeakReference<Class<?>> generatedClass = compileCollectableClass();
        assertEventually(new Duration(10, SECONDS), () -> {
            System.gc();
            assertThat(generatedClass.get()).isNull();
        });
    }

    private static WeakReference<Class<?>> compileCollectableClass()
    {
        FlatHashStrategy strategy = FlatHashStrategyCompiler.compileFlatHashStrategy(nCopies(2, BIGINT), TYPE_OPERATORS);
        return new WeakReference<>(strategy.getClass());
    }

    @Test
    void testCompilerOwnsPhysicalSplitting()
    {
        CompiledUnit smallUnit = FlatHashStrategyCompiler.compileFlatHashStrategyUnit(nCopies(2, BIGINT), TYPE_OPERATORS);
        assertThat(smallUnit.report().classes()).hasSize(1);
        int smallMethodCount = smallUnit.report().classes().stream()
                .mapToInt(classInfo -> classInfo.methods().size())
                .sum();

        List<Type> wideTypes = new ArrayList<>();
        for (int index = 0; index < 2_001; index++) {
            wideTypes.add(index % 2 == 0 ? BIGINT : VARCHAR);
        }
        CompiledUnit wideUnit = FlatHashStrategyCompiler.compileFlatHashStrategyUnit(wideTypes, TYPE_OPERATORS);
        assertThat(wideUnit.report().classes()).isNotEmpty();
        assertThat(wideUnit.report().classes().stream()
                .mapToInt(classInfo -> classInfo.methods().size())
                .sum())
                .isGreaterThan(smallMethodCount);
        assertThat(wideUnit.types())
                .allSatisfy(type -> assertThat(type.displayName()).doesNotContain("Chunk"));

        DefinedUnit definedUnit = FlatHashStrategyCompiler.defineFlatHashStrategyUnit(wideUnit);
        assertThat(definedUnit.types()).isEqualTo(wideUnit.types());
        assertThat(definedUnit.types())
                .allSatisfy(type -> {
                    Class<?> generatedClass = definedUnit.definedClass(type);
                    assertThat(generatedClass.isHidden()).isTrue();
                    assertThat(generatedClass.getPackageName()).isEqualTo(FlatHashStrategyCompiler.class.getPackageName());
                    assertThat(generatedClass.getClassLoader()).isSameAs(FlatHashStrategyCompiler.class.getClassLoader());
                });
    }

    @Test
    void testPhysicalSplittingBoundaries()
    {
        int[] testColumns = {499, 500, 501, 999, 1_000, 1_001, 1_999, 2_000, 2_001};
        for (int columns : testColumns) {
            testMixedWidthColumns(columns);
            testFixedWidthColumns(columns);
        }
    }

    @Test
    void testValueIdenticalEvaluationOrderAndShortCircuit()
    {
        TrackingTypeOperators typeOperators = new TrackingTypeOperators();
        FlatHashStrategy strategy = FlatHashStrategyCompiler.compileFlatHashStrategy(nCopies(3, BIGINT), typeOperators);
        Block equalValue = createLongsBlock(37L);
        Block differentValue = createLongsBlock(38L);
        Block nullValue = BIGINT.createBlockBuilder(null, 1).appendNull().buildValueBlock();
        Block[] leftBlocks = {equalValue, equalValue, equalValue};
        byte[] fixedChunk = new byte[strategy.getTotalFlatFixedLength()];
        strategy.writeFlat(leftBlocks, 0, fixedChunk, 0, null, 0);

        assertThat(strategy.valueIdentical(fixedChunk, 0, null, 0, new Block[] {differentValue, equalValue, equalValue}, 0)).isFalse();
        assertThat(typeOperators.calls()).containsExactly(0);

        typeOperators.calls().clear();
        assertThat(strategy.valueIdentical(fixedChunk, 0, null, 0, new Block[] {nullValue, equalValue, equalValue}, 0)).isFalse();
        assertThat(typeOperators.calls()).isEmpty();

        typeOperators.calls().clear();
        assertThat(strategy.valueIdentical(fixedChunk, 0, null, 0, leftBlocks, 0)).isTrue();
        assertThat(typeOperators.calls()).containsExactly(0, 1, 2);
    }

    @Test
    void testValueIdenticalLoopEvaluationAndShortCircuit()
    {
        TrackingTypeOperators typeOperators = new TrackingTypeOperators();
        FlatHashStrategy strategy = FlatHashStrategyCompiler.compileFlatHashStrategy(nCopies(4, BIGINT), typeOperators);
        Block equalValue = createLongsBlock(37L);
        Block differentValue = createLongsBlock(38L);
        Block zeroValue = createLongsBlock(0L);
        Block nullValue = BIGINT.createBlockBuilder(null, 1).appendNull().buildValueBlock();
        Block[] leftBlocks = {equalValue, equalValue, equalValue, equalValue};
        byte[] fixedChunk = new byte[strategy.getTotalFlatFixedLength()];
        strategy.writeFlat(leftBlocks, 0, fixedChunk, 0, null, 0);

        assertThat(strategy.valueIdentical(fixedChunk, 0, null, 0, new Block[] {differentValue, equalValue, equalValue, equalValue}, 0)).isFalse();
        assertThat(typeOperators.calls()).containsExactly(0);

        typeOperators.calls().clear();
        assertThat(strategy.valueIdentical(fixedChunk, 0, null, 0, new Block[] {nullValue, equalValue, equalValue, equalValue}, 0)).isFalse();
        assertThat(typeOperators.calls()).isEmpty();

        typeOperators.calls().clear();
        assertThat(strategy.valueIdentical(fixedChunk, 0, null, 0, leftBlocks, 0)).isTrue();
        assertThat(typeOperators.calls()).containsExactly(0, 0, 0, 0);

        typeOperators.calls().clear();
        Block[] nullAndZeros = {nullValue, zeroValue, zeroValue, zeroValue};
        strategy.writeFlat(nullAndZeros, 0, fixedChunk, 0, null, 0);
        assertThat(strategy.valueIdentical(fixedChunk, 0, null, 0, new Block[] {zeroValue, zeroValue, zeroValue, zeroValue}, 0)).isFalse();
        assertThat(typeOperators.calls()).isEmpty();
    }

    @Test
    void testValueIdenticalLoopConditionStopsAfterMismatch()
    {
        CompiledUnit unit = FlatHashStrategyCompiler.compileFlatHashStrategyUnit(nCopies(4, BIGINT), TYPE_OPERATORS);
        long negativeOffsetBranches = ClassFile.of()
                .parse(unit.classfile(unit.primaryType()))
                .methods().stream()
                .filter(method -> method.methodName().stringValue().equals("valueIdentical"))
                .flatMap(method -> method.code().orElseThrow().elementStream())
                .filter(Instruction.class::isInstance)
                .map(Instruction.class::cast)
                .filter(instruction -> instruction.opcode() == Opcode.IF_ICMPLT)
                .count();

        // One branch guards the field comparison body and one stops the loop backedge.
        assertThat(negativeOffsetBranches).isEqualTo(2);
    }

    private static void testMixedWidthColumns(int columns)
    {
        Block longValue = createLongsBlock((long) Integer.MAX_VALUE + 1);
        Block longNull = BIGINT.createBlockBuilder(null, 1).appendNull().buildValueBlock();
        Block stringValue = createStringsBlock("test string");
        Block stringNull = VARCHAR.createBlockBuilder(null, 1).appendNull().buildValueBlock();
        List<Type> types = new ArrayList<>(columns);
        Block[] blocks = new Block[columns];
        for (int i = 0; i < columns; i++) {
            boolean variableWidth = i % 2 == 0;
            boolean isNull = i % 4 < 2;
            types.add(variableWidth ? VARCHAR : BIGINT);
            blocks[i] = variableWidth ? (isNull ? stringNull : stringValue) : (isNull ? longNull : longValue);
        }

        assertStrategyWorks(types, blocks);
    }

    private static void testFixedWidthColumns(int columns)
    {
        Block longValue = createLongsBlock((long) Integer.MAX_VALUE + 1);
        Block longNull = BIGINT.createBlockBuilder(null, 1).appendNull().buildValueBlock();
        Block[] blocks = new Block[columns];
        for (int i = 0; i < columns; i++) {
            blocks[i] = i % 2 == 0 ? longNull : longValue;
        }
        assertStrategyWorks(nCopies(columns, BIGINT), blocks);
    }

    private static void assertStrategyWorks(List<Type> types, Block[] blocks)
    {
        FlatHashStrategy hashStrategy = FlatHashStrategyCompiler.compileFlatHashStrategy(types, TYPE_OPERATORS);
        byte[] fixedChunk = new byte[hashStrategy.getTotalFlatFixedLength()];
        byte[] variableChunk = new byte[hashStrategy.getTotalVariableWidth(blocks, 0)];
        hashStrategy.writeFlat(blocks, 0, fixedChunk, 0, variableChunk, 0);
        assertThat(hashStrategy.valueIdentical(fixedChunk, 0, variableChunk, 0, blocks, 0)).isTrue();

        long blocksHash = hashStrategy.hash(blocks, 0);
        assertThat(hashStrategy.hash(fixedChunk, 0, variableChunk, 0)).isEqualTo(blocksHash);
    }

    private static boolean recordIdenticalCall(List<Integer> calls, int index, boolean result)
    {
        calls.add(index);
        return result;
    }

    private static final class TrackingTypeOperators
            extends TypeOperators
    {
        private final List<Integer> calls = new ArrayList<>();
        private int nextIndex;

        @Override
        public MethodHandle getIdenticalOperator(Type type, InvocationConvention callingConvention)
        {
            MethodHandle operator = super.getIdenticalOperator(type, callingConvention);
            try {
                MethodHandle recorder = MethodHandles.lookup().findStatic(
                        TestFlatHashStrategyCompiler.class,
                        "recordIdenticalCall",
                        methodType(boolean.class, List.class, int.class, boolean.class));
                recorder = insertArguments(recorder, 0, calls, nextIndex++);
                return filterReturnValue(operator, recorder);
            }
            catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        public List<Integer> calls()
        {
            return calls;
        }
    }
}
