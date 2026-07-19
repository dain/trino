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

import com.google.common.base.CharMatcher;
import com.google.common.primitives.Primitives;
import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.ExpansionContext;
import io.airlift.classfile.ExpressionPlan;
import io.airlift.classfile.IfStatement;
import io.airlift.classfile.SyntheticExpression;
import io.airlift.classfile.Variable;
import io.airlift.slice.Slice;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.type.Type;

import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodType;
import java.util.function.Function;

import static io.airlift.classfile.BytecodeExpressions.boundConstant;
import static io.airlift.classfile.BytecodeExpressions.constantBoolean;
import static io.airlift.classfile.BytecodeExpressions.constantDouble;
import static io.airlift.classfile.BytecodeExpressions.constantLong;
import static io.airlift.classfile.BytecodeExpressions.constantNull;
import static io.airlift.classfile.BytecodeExpressions.constantString;
import static io.airlift.classfile.BytecodeExpressions.defaultValue;
import static io.airlift.classfile.BytecodeExpressions.invokeStatic;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.DescriptorUtils.classDesc;
import static java.util.Objects.requireNonNull;

public final class ClassfileExpressionUtils
{
    private static final CharMatcher DISALLOWED_IDENTIFIER_CHARS = CharMatcher.inRange('a', 'z')
            .or(CharMatcher.inRange('A', 'Z'))
            .or(CharMatcher.inRange('0', '9'))
            .or(CharMatcher.is('_'))
            .or(CharMatcher.is('$'))
            .negate()
            .precomputed();

    private ClassfileExpressionUtils() {}

    public static BytecodeExpression syntheticExpression(Class<?> type, Function<ExpansionContext, ExpressionPlan> expansion)
    {
        return syntheticExpression(classDesc(type), expansion);
    }

    static BytecodeExpression syntheticExpression(ClassDesc type, Function<ExpansionContext, ExpressionPlan> expansion)
    {
        return new TrinoSyntheticExpression(type, expansion);
    }

    static BytecodeExpression constant(Object value, Class<?> type, Variable wasNull)
    {
        Class<?> accessibleType = accessibleType(type);
        if (value == null) {
            return syntheticExpression(accessibleType, _ -> new ExpressionPlan(
                    block(wasNull.set(constantBoolean(true))),
                    defaultValue(accessibleType)));
        }
        if (accessibleType == boolean.class) {
            return constantBoolean((Boolean) value);
        }
        if (accessibleType == long.class) {
            return constantLong((Long) value);
        }
        if (accessibleType == double.class) {
            return constantDouble((Double) value);
        }
        if (accessibleType == String.class) {
            return constantString((String) value);
        }
        return boundConstant(value, accessibleType);
    }

    public static BytecodeExpression sqlType(Type type)
    {
        return boundConstant(type, Type.class);
    }

    public static BytecodeExpression readValue(Type type, BytecodeExpression block, BytecodeExpression position)
    {
        Class<?> javaType = type.getJavaType();
        BytecodeExpression sqlType = sqlType(type);
        if (javaType == boolean.class) {
            return sqlType.invoke("getBoolean", boolean.class, block.cast(Block.class), position);
        }
        if (javaType == long.class) {
            return sqlType.invoke("getLong", long.class, block.cast(Block.class), position);
        }
        if (javaType == double.class) {
            return sqlType.invoke("getDouble", double.class, block.cast(Block.class), position);
        }
        if (javaType == Slice.class) {
            return sqlType.invoke("getSlice", Slice.class, block.cast(Block.class), position);
        }
        return sqlType.invoke("getObject", Object.class, block.cast(Block.class), position).cast(accessibleType(javaType));
    }

    public static BytecodeExpression writeValue(Type type, BytecodeExpression blockBuilder, BytecodeExpression value)
    {
        Class<?> javaType = type.getJavaType();
        BytecodeExpression sqlType = sqlType(type);
        if (javaType == boolean.class) {
            return sqlType.invoke("writeBoolean", void.class, blockBuilder.cast(BlockBuilder.class), value.cast(boolean.class));
        }
        if (javaType == long.class) {
            return sqlType.invoke("writeLong", void.class, blockBuilder.cast(BlockBuilder.class), value.cast(long.class));
        }
        if (javaType == double.class) {
            return sqlType.invoke("writeDouble", void.class, blockBuilder.cast(BlockBuilder.class), value.cast(double.class));
        }
        if (javaType == Slice.class) {
            return sqlType.invoke("writeSlice", void.class, blockBuilder.cast(BlockBuilder.class), value.cast(Slice.class));
        }
        return sqlType.invoke("writeObject", void.class, blockBuilder.cast(BlockBuilder.class), value.cast(Object.class));
    }

    public static BytecodeExpression boxIfNecessary(BytecodeExpression value, Class<?> targetType, Variable wasNull)
    {
        if (!Primitives.isWrapperType(targetType)) {
            return value.cast(targetType);
        }
        Class<?> primitiveType = Primitives.unwrap(targetType);
        return syntheticExpression(targetType, _ -> {
            CodeBlock.Builder setup = CodeBlock.blockBuilder();
            Variable primitiveValue = setup.declare("primitiveValue", value.cast(primitiveType));
            Variable result = setup.declare(targetType, "boxed");
            setup.append(IfStatement.builder()
                    .condition(wasNull)
                    .then(block(result.set(constantNull(targetType))))
                    .otherwise(block(result.set(invokeStatic(targetType, "valueOf", targetType, primitiveValue))))
                    .build());
            return new ExpressionPlan(setup.build(), result);
        });
    }

    public static BytecodeExpression unboxIfNecessary(BytecodeExpression value, Class<?> declaredType, Variable wasNull)
    {
        Class<?> primitiveType = Primitives.unwrap(declaredType);
        if (!primitiveType.isPrimitive()) {
            return syntheticExpression(declaredType, _ -> {
                CodeBlock.Builder setup = CodeBlock.blockBuilder();
                Variable result = setup.declare("nullableResult", value);
                setup.append(IfStatement.builder()
                        .condition(result.isNull())
                        .then(block(wasNull.set(constantBoolean(true))))
                        .build());
                return new ExpressionPlan(setup.build(), result);
            });
        }

        String methodName;
        if (primitiveType == long.class) {
            methodName = "longValue";
        }
        else if (primitiveType == double.class) {
            methodName = "doubleValue";
        }
        else if (primitiveType == boolean.class) {
            methodName = "booleanValue";
        }
        else {
            throw new UnsupportedOperationException("Unsupported primitive wrapper: " + declaredType);
        }

        return syntheticExpression(primitiveType, _ -> {
            CodeBlock.Builder setup = CodeBlock.blockBuilder();
            Variable boxed = setup.declare("boxedResult", value);
            Variable result = setup.declare(primitiveType, "unboxedResult");
            setup.append(IfStatement.builder()
                    .condition(boxed.isNull())
                    .then(block(wasNull.set(constantBoolean(true)), result.set(defaultValue(primitiveType))))
                    .otherwise(block(result.set(boxed.invoke(methodName, primitiveType))))
                    .build());
            return new ExpressionPlan(setup.build(), result);
        });
    }

    static MethodType accessibleType(MethodType type)
    {
        MethodType accessibleType = type.changeReturnType(accessibleType(type.returnType()));
        for (int index = 0; index < type.parameterCount(); index++) {
            accessibleType = accessibleType.changeParameterType(index, accessibleType(type.parameterType(index)));
        }
        return accessibleType;
    }

    public static Class<?> accessibleType(Class<?> type)
    {
        if (isAccessible(type)) {
            return type;
        }
        return Object.class;
    }

    private static boolean isAccessible(Class<?> type)
    {
        if (type.isPrimitive()) {
            return true;
        }
        try {
            return Class.forName(type.getName(), false, ClassfileExpressionUtils.class.getClassLoader()) == type;
        }
        catch (ClassNotFoundException | LinkageError _) {
            return false;
        }
    }

    static String sanitizeName(String name)
    {
        return DISALLOWED_IDENTIFIER_CHARS.replaceFrom(name, '_');
    }

    private record TrinoSyntheticExpression(ClassDesc type, Function<ExpansionContext, ExpressionPlan> expansion)
            implements SyntheticExpression
    {
        private TrinoSyntheticExpression
        {
            requireNonNull(type, "type is null");
            requireNonNull(expansion, "expansion is null");
        }

        @Override
        public ExpressionPlan expansion(ExpansionContext context)
        {
            return requireNonNull(expansion.apply(context), "expansion returned null");
        }
    }
}
