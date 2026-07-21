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

import com.google.common.collect.ImmutableMap;
import io.airlift.slice.Slice;
import io.airlift.units.Duration;
import io.trino.server.PluginClassLoader;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.block.SqlRow;
import io.trino.spi.function.AccumulatorState;
import io.trino.spi.function.AccumulatorStateFactory;
import io.trino.spi.function.AccumulatorStateSerializer;
import io.trino.spi.function.GroupedAccumulatorState;
import io.trino.spi.function.InOut;
import io.trino.spi.function.InternalDataAccessor;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.RowType;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandles;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

import static io.airlift.slice.Slices.utf8Slice;
import static io.trino.block.BlockAssertions.createLongsBlock;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.testing.assertions.Assert.assertEventually;
import static io.trino.type.UnknownType.UNKNOWN;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestStateCompilerGeneratedBehavior
{
    @Test
    public void testGeneratedNullableState()
    {
        AccumulatorStateFactory<GeneratedNullableLongState> factory = StateCompiler.generateStateFactory(GeneratedNullableLongState.class);
        AccumulatorStateSerializer<GeneratedNullableLongState> serializer = StateCompiler.generateStateSerializer(GeneratedNullableLongState.class);
        GeneratedNullableLongState state = factory.createSingleState();

        assertThat(state.isNull()).isTrue();
        assertThat(state.getValue()).isZero();

        state.setNull(false);
        state.setValue(37);
        BlockBuilder builder = serializer.getSerializedType().createBlockBuilder(null, 1);
        serializer.serialize(state, builder);

        state.setNull(true);
        state.setValue(99);
        serializer.deserialize(builder.build(), 0, state);
        assertThat(state.isNull()).isFalse();
        assertThat(state.getValue()).isEqualTo(37);
    }

    @Test
    public void testGroupedDefaultsCapacityAndIsolation()
    {
        AccumulatorStateFactory<InitialValueState> factory = StateCompiler.generateStateFactory(InitialValueState.class);
        InitialValueState state = factory.createGroupedState();
        GroupedAccumulatorState groupedState = (GroupedAccumulatorState) state;
        groupedState.ensureCapacity(2049);

        groupedState.setGroupId(0);
        assertInitialValues(state);
        state.setLong(11);
        state.setDouble(12.5);
        state.setSet(false);

        groupedState.setGroupId(1024);
        assertInitialValues(state);
        state.setLong(21);
        state.setDouble(22.5);
        state.setSet(true);

        groupedState.setGroupId(2048);
        assertInitialValues(state);

        groupedState.setGroupId(0);
        assertThat(state.getLong()).isEqualTo(11);
        assertThat(state.getDouble()).isEqualTo(12.5);
        assertThat(state.isSet()).isFalse();

        groupedState.setGroupId(1024);
        assertThat(state.getLong()).isEqualTo(21);
        assertThat(state.getDouble()).isEqualTo(22.5);
        assertThat(state.isSet()).isTrue();
    }

    @Test
    public void testSingleStateCopy()
    {
        ArrayType arrayType = new ArrayType(BIGINT);
        AccumulatorStateFactory<CopyState> factory = StateCompiler.generateStateFactory(CopyState.class, ImmutableMap.of("Block", arrayType));
        CopyState state = factory.createSingleState();
        state.setLong(41);
        state.setBlock(createLongsBlock(1L, 2L, 3L));

        CopyState copy = (CopyState) state.copy();
        assertThat(copy).isNotSameAs(state);
        assertThat(copy.getLong()).isEqualTo(41);
        assertThat(copy.getBlock()).isNotSameAs(state.getBlock());
        assertThat(BIGINT.getLong(copy.getBlock(), 1)).isEqualTo(2);

        state.setLong(42);
        state.setBlock(createLongsBlock(9L));
        assertThat(copy.getLong()).isEqualTo(41);
        assertThat(copy.getBlock().getPositionCount()).isEqualTo(3);
    }

    @Test
    public void testUnsupportedReferenceCopy()
    {
        UnsupportedCopyState state = StateCompiler.generateStateFactory(UnsupportedCopyState.class).createSingleState();
        state.setSlice(utf8Slice("value"));

        assertThatThrownBy(state::copy)
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("copy not supported")
                .hasMessageContaining(Slice.class.getName());
    }

    @Test
    public void testEmptyState()
    {
        AccumulatorStateFactory<EmptyState> factory = StateCompiler.generateStateFactory(EmptyState.class);
        AccumulatorStateSerializer<EmptyState> serializer = StateCompiler.generateStateSerializer(EmptyState.class);

        assertThat(serializer.getSerializedType()).isEqualTo(UNKNOWN);
        assertThat(factory.createSingleState().copy()).isInstanceOf(EmptyState.class);
        assertThat(factory.createGroupedState()).isInstanceOf(GroupedAccumulatorState.class);

        BlockBuilder builder = serializer.getSerializedType().createBlockBuilder(null, 1);
        serializer.serialize(factory.createSingleState(), builder);
        assertThat(builder.build().isNull(0)).isTrue();
    }

    @Test
    public void testSerializedFieldOrdering()
    {
        AccumulatorStateFactory<OutOfOrderState> factory = StateCompiler.generateStateFactory(OutOfOrderState.class);
        AccumulatorStateSerializer<OutOfOrderState> serializer = StateCompiler.generateStateSerializer(OutOfOrderState.class);
        OutOfOrderState state = factory.createSingleState();
        state.setZeta(30);
        state.setAlpha(10);
        state.setMiddle(20);

        assertThat(serializer.getSerializedType()).isEqualTo(RowType.anonymousRow(BIGINT, BIGINT, BIGINT));
        BlockBuilder builder = serializer.getSerializedType().createBlockBuilder(null, 1);
        serializer.serialize(state, builder);
        SqlRow row = ((RowType) serializer.getSerializedType()).getObject(builder.build(), 0);

        assertThat(BIGINT.getLong(row.getRawFieldBlock(0), row.getRawIndex())).isEqualTo(10);
        assertThat(BIGINT.getLong(row.getRawFieldBlock(1), row.getRawIndex())).isEqualTo(20);
        assertThat(BIGINT.getLong(row.getRawFieldBlock(2), row.getRawIndex())).isEqualTo(30);
    }

    @Test
    public void testInOutBehavior()
    {
        AccumulatorStateFactory<InOut> factory = StateCompiler.generateInOutStateFactory(BIGINT);
        InOut state = factory.createSingleState();
        assertThat(factory.getClass().isHidden()).isTrue();
        assertThat(state.getClass().isHidden()).isTrue();
        assertThat(state.isNull()).isTrue();

        state.set(createLongsBlock(11L), 0);
        assertThat(state.isNull()).isFalse();
        assertThat(((InternalDataAccessor) state).getLongValue()).isEqualTo(11);

        InOut copy = (InOut) state.copy();
        state.set(createLongsBlock(12L), 0);
        assertThat(((InternalDataAccessor) copy).getLongValue()).isEqualTo(11);
        state.set(copy);
        assertThat(((InternalDataAccessor) state).getLongValue()).isEqualTo(11);

        InOut grouped = factory.createGroupedState();
        assertThat(grouped.getClass().isHidden()).isTrue();
        GroupedAccumulatorState groupedState = (GroupedAccumulatorState) grouped;
        groupedState.ensureCapacity(1025);
        groupedState.setGroupId(0);
        assertThat(grouped.isNull()).isTrue();
        grouped.set(createLongsBlock(21L), 0);
        groupedState.setGroupId(1024);
        assertThat(grouped.isNull()).isTrue();
        grouped.set(createLongsBlock(22L), 0);
        groupedState.setGroupId(0);
        assertThat(((InternalDataAccessor) grouped).getLongValue()).isEqualTo(21);

        InOut groupedCopy = (InOut) grouped.copy();
        grouped.set(createLongsBlock(23L), 0);
        ((GroupedAccumulatorState) groupedCopy).setGroupId(0);
        assertThat(((InternalDataAccessor) groupedCopy).getLongValue()).isEqualTo(21);
    }

    @Test
    public void testGeneratedShape()
            throws ReflectiveOperationException
    {
        AccumulatorStateFactory<ShapeState> factory = StateCompiler.generateStateFactory(ShapeState.class);
        AccumulatorStateSerializer<ShapeState> serializer = StateCompiler.generateStateSerializer(ShapeState.class);
        ShapeState singleState = factory.createSingleState();
        ShapeState groupedState = factory.createGroupedState();

        assertGeneratedClass(factory.getClass(), AccumulatorStateFactory.class, Object.class);
        assertGeneratedClass(serializer.getClass(), AccumulatorStateSerializer.class, Object.class);
        assertGeneratedClass(singleState.getClass(), ShapeState.class, Object.class);
        assertGeneratedClass(groupedState.getClass(), ShapeState.class, AbstractGroupedAccumulatorState.class);
        assertThat(groupedState).isInstanceOf(GroupedAccumulatorState.class);
    }

    @Test
    public void testEngineGeneratedClassContextIsReused()
    {
        AccumulatorStateFactory<ShapeState> factory = StateCompiler.generateStateFactory(ShapeState.class);
        AccumulatorStateSerializer<ShapeState> serializer = StateCompiler.generateStateSerializer(ShapeState.class);
        AccumulatorStateFactory<EmptyState> otherFactory = StateCompiler.generateStateFactory(EmptyState.class);

        ClassLoader generatedClassLoader = factory.getClass().getClassLoader();
        assertThat(serializer.getClass().getClassLoader()).isSameAs(generatedClassLoader);
        assertThat(factory.createSingleState().getClass().getClassLoader()).isSameAs(generatedClassLoader);
        assertThat(factory.createGroupedState().getClass().getClassLoader()).isSameAs(generatedClassLoader);
        assertThat(otherFactory.getClass().getClassLoader()).isSameAs(generatedClassLoader);
        assertThat(generatedClassLoader).isNotSameAs(StateCompiler.class.getClassLoader());
    }

    @Test
    public void testPluginGeneratedClassContextIsPrivateAndReused()
            throws ReflectiveOperationException
    {
        Class<? extends AccumulatorState> stateInterface = StateCompilerTestStateInterfaceGenerator.generateLongStateInterface(1);
        PluginClassLoader pluginClassLoader = (PluginClassLoader) stateInterface.getClassLoader();

        MethodHandles.Lookup pluginLookup = StateCompilerTestStateInterfaceGenerator.generatePluginLookup(pluginClassLoader);
        assertThat(pluginLookup.hasFullPrivilegeAccess()).isTrue();
        assertThat(pluginLookup.lookupModes() & MethodHandles.Lookup.ORIGINAL).isNotZero();
        assertThat(pluginLookup.lookupClass().getClassLoader()).isSameAs(pluginClassLoader);
        assertThatThrownBy(() -> pluginClassLoader.getGeneratedClassDefiner(pluginLookup))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("original full-privilege engine lookup");
        assertThat(generatedClassAnchor(pluginClassLoader)).isNull();

        MethodHandles.Lookup teleportedLookup = MethodHandles.privateLookupIn(PluginClassLoader.class, pluginLookup);
        assertThat(teleportedLookup.lookupClass()).isEqualTo(PluginClassLoader.class);
        assertThat(teleportedLookup.lookupModes() & MethodHandles.Lookup.ORIGINAL).isZero();
        assertThatThrownBy(() -> pluginClassLoader.getGeneratedClassDefiner(teleportedLookup))
                .isInstanceOf(SecurityException.class);

        Field engineLookupField = StateCompiler.class.getDeclaredField("ENGINE_LOOKUP");
        assertThat(engineLookupField.trySetAccessible()).isTrue();
        MethodHandles.Lookup replayedEngineLookup = (MethodHandles.Lookup) engineLookupField.get(null);
        assertThat(replayedEngineLookup.hasFullPrivilegeAccess()).isTrue();
        assertThat(replayedEngineLookup.lookupModes() & MethodHandles.Lookup.ORIGINAL).isNotZero();
        assertThatThrownBy(() -> pluginClassLoader.getGeneratedClassDefiner(replayedEngineLookup))
                .isInstanceOf(SecurityException.class);
        assertThat(generatedClassAnchor(pluginClassLoader)).isNull();

        AccumulatorStateFactory<? extends AccumulatorState> factory = StateCompiler.generateStateFactory(stateInterface);
        Class<?> anchorClass = generatedClassAnchor(pluginClassLoader);
        AccumulatorStateSerializer<? extends AccumulatorState> serializer = StateCompiler.generateStateSerializer(stateInterface);
        Class<? extends AccumulatorState> otherStateInterface = StateCompilerTestStateInterfaceGenerator.generateLongStateInterface(pluginClassLoader, 2);
        AccumulatorStateFactory<? extends AccumulatorState> otherFactory = StateCompiler.generateStateFactory(otherStateInterface);
        assertThat(generatedClassAnchor(pluginClassLoader)).isSameAs(anchorClass);

        ClassLoader generatedClassLoader = factory.getClass().getClassLoader();
        assertThat(serializer.getClass().getClassLoader()).isSameAs(generatedClassLoader);
        assertThat(factory.createSingleState().getClass().getClassLoader()).isSameAs(generatedClassLoader);
        assertThat(factory.createGroupedState().getClass().getClassLoader()).isSameAs(generatedClassLoader);
        assertThat(otherFactory.getClass().getClassLoader()).isSameAs(generatedClassLoader);
        assertThat(generatedClassLoader).isNotSameAs(pluginClassLoader);

        Class<? extends AccumulatorState> separateStateInterface = StateCompilerTestStateInterfaceGenerator.generateLongStateInterface(1);
        AccumulatorStateFactory<? extends AccumulatorState> separateFactory = StateCompiler.generateStateFactory(separateStateInterface);
        assertThat(separateFactory.getClass().getClassLoader()).isNotSameAs(generatedClassLoader);

        assertThat(anchorClass).isNotNull();
        assertThat(anchorClass.isHidden()).isFalse();
        assertThat(anchorClass.getClassLoader()).isSameAs(generatedClassLoader);
        assertThat(anchorClass.getName()).matches("io\\.trino\\.\\$gen\\.[0-9a-f]{32}");
        assertThat(Modifier.isPrivate(anchorClass.getDeclaredMethod("lookup").getModifiers())).isTrue();
        assertThatThrownBy(() -> pluginClassLoader.loadClass(anchorClass.getName()))
                .isInstanceOf(ClassNotFoundException.class);
        assertThat(PluginClassLoader.class.getMethods())
                .noneMatch(method -> method.getReturnType() == MethodHandles.Lookup.class);
    }

    @Test
    public void testPluginGeneratedClassContextDoesNotExtendLoaderLifetime()
    {
        WeakReference<ClassLoader> pluginClassLoader = createCollectablePluginContext();
        assertEventually(new Duration(10, SECONDS), () -> {
            System.gc();
            assertThat(pluginClassLoader.get()).isNull();
        });
    }

    @Test
    public void testIsolatedStateInterfaceClassLoader()
            throws ReflectiveOperationException
    {
        Class<? extends AccumulatorState> stateInterface = StateCompilerTestStateInterfaceGenerator.generateLongStateInterface(1);
        AccumulatorStateFactory<? extends AccumulatorState> factory = StateCompiler.generateStateFactory(stateInterface);
        AccumulatorStateSerializer<? extends AccumulatorState> serializer = StateCompiler.generateStateSerializer(stateInterface);
        AccumulatorState state = factory.createSingleState();
        AccumulatorState groupedState = factory.createGroupedState();

        assertThat(factory.getClass().isHidden()).isTrue();
        assertThat(serializer.getClass().isHidden()).isTrue();
        assertThat(state.getClass().isHidden()).isTrue();
        assertThat(groupedState.getClass().isHidden()).isTrue();

        stateInterface.getMethod("setField00000", long.class).invoke(state, 91L);
        assertThat(stateInterface.getMethod("getField00000").invoke(state)).isEqualTo(91L);
        assertThat(serializer.getSerializedType()).isEqualTo(BIGINT);
    }

    private static void assertInitialValues(InitialValueState state)
    {
        assertThat(state.getLong()).isEqualTo(-1);
        assertThat(state.getDouble()).isEqualTo(-2.5);
        assertThat(state.isSet()).isTrue();
    }

    private static Class<?> generatedClassAnchor(PluginClassLoader pluginClassLoader)
            throws ReflectiveOperationException
    {
        Field field = PluginClassLoader.class.getDeclaredField("generatedClassAnchor");
        assertThat(field.trySetAccessible()).isTrue();
        return (Class<?>) field.get(pluginClassLoader);
    }

    private static WeakReference<ClassLoader> createCollectablePluginContext()
    {
        Class<? extends AccumulatorState> stateInterface = StateCompilerTestStateInterfaceGenerator.generateLongStateInterface(1);
        AccumulatorStateFactory<? extends AccumulatorState> factory = StateCompiler.generateStateFactory(stateInterface);
        StateCompiler.generateStateSerializer(stateInterface);
        factory.createSingleState();
        factory.createGroupedState();
        return new WeakReference<>(stateInterface.getClassLoader());
    }

    private static void assertGeneratedClass(Class<?> generatedClass, Class<?> implementedInterface, Class<?> superClass)
            throws ReflectiveOperationException
    {
        assertThat(generatedClass.isHidden()).isTrue();
        assertThat(Modifier.isPublic(generatedClass.getModifiers())).isTrue();
        assertThat(Modifier.isFinal(generatedClass.getModifiers())).isTrue();
        assertThat(implementedInterface).isAssignableFrom(generatedClass);
        assertThat(generatedClass.getSuperclass()).isEqualTo(superClass);
        assertThat(Modifier.isPublic(generatedClass.getConstructor().getModifiers())).isTrue();
    }

    public interface GeneratedNullableLongState
            extends AccumulatorState
    {
        long getValue();

        void setValue(long value);

        @InitialBooleanValue(true)
        boolean isNull();

        void setNull(boolean value);
    }

    public interface InitialValueState
            extends AccumulatorState
    {
        @InitialLongValue(-1)
        long getLong();

        void setLong(long value);

        @InitialDoubleValue(-2.5)
        double getDouble();

        void setDouble(double value);

        @InitialBooleanValue(true)
        boolean isSet();

        void setSet(boolean value);
    }

    public interface CopyState
            extends AccumulatorState
    {
        long getLong();

        void setLong(long value);

        Block getBlock();

        void setBlock(Block block);
    }

    public interface UnsupportedCopyState
            extends AccumulatorState
    {
        Slice getSlice();

        void setSlice(Slice value);
    }

    public interface EmptyState
            extends AccumulatorState {}

    public interface OutOfOrderState
            extends AccumulatorState
    {
        long getZeta();

        void setZeta(long value);

        long getAlpha();

        void setAlpha(long value);

        long getMiddle();

        void setMiddle(long value);
    }

    public interface ShapeState
            extends AccumulatorState
    {
        long getValue();

        void setValue(long value);
    }
}
