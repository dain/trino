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

import com.google.common.base.Suppliers;
import com.google.common.cache.CacheBuilder;
import com.google.common.collect.ImmutableList;
import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.ClassCompiler;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CompiledUnit;
import io.airlift.classfile.HiddenClassDefiner;
import io.airlift.classfile.RuntimeData;
import io.trino.cache.CacheStatsMBean;
import io.trino.cache.NonEvictableCache;
import io.trino.sql.ir.Constant;
import io.trino.sql.ir.Expression;
import io.trino.sql.ir.ExpressionRewriter;
import io.trino.sql.ir.ExpressionTreeRewriter;
import io.trino.sql.ir.In;
import jakarta.annotation.Nullable;

import java.lang.invoke.MethodHandles;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static io.airlift.classfile.BytecodeExpressions.classData;
import static io.airlift.classfile.BytecodeExpressions.constantBoolean;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantNull;
import static io.trino.cache.SafeCaches.buildNonEvictableCache;
import static io.trino.sql.ir.IrUtils.preOrder;
import static io.trino.util.CompilerUtils.isClassDumpEnabled;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.util.Objects.requireNonNull;

/**
 * Caches compiled Classfile units by expression structure. Literal values are read from caller-owned
 * class data, so structurally identical expressions can reuse one compiled unit while each hidden
 * class receives its own values.
 */
public final class ClassfileClassTemplateCache<T>
{
    private final Class<T> superType;
    private final MethodHandles.Lookup hostLookup;
    private final HiddenClassDefiner compilationDefiner;
    @Nullable
    private final NonEvictableCache<TemplateKey, CompiledUnit> cache;
    @Nullable
    private final CacheStatsMBean cacheStats;

    private record TemplateKey(Expression normalized, List<Boolean> nonNullLiterals, List<?> extra) {}

    private record LiteralAnalysis(Expression normalized, List<Boolean> nonNullLiterals, List<Constant> literals) {}

    @FunctionalInterface
    public interface Generator
    {
        ClassDefinition generate(Bindings bindings);
    }

    public static final class Bindings
    {
        private final Map<Constant, Integer> literalOrdinals = new IdentityHashMap<>();

        private Bindings(List<Constant> literals)
        {
            for (int ordinal = 0; ordinal < literals.size(); ordinal++) {
                literalOrdinals.putIfAbsent(literals.get(ordinal), ordinal);
            }
        }

        public BytecodeExpression constant(Constant constant)
        {
            requireNonNull(constant, "constant is null");
            Class<?> javaType = constant.type().getJavaType();
            if (constant.value() == null) {
                return constantNull(javaType);
            }
            if (javaType == boolean.class) {
                return constantBoolean((Boolean) constant.value());
            }
            Integer ordinal = literalOrdinals.get(constant);
            if (ordinal == null) {
                throw new IllegalArgumentException("Constant is not part of the template expression: " + constant);
            }
            return classData(TemplateData.class)
                    .invoke("literal", Object.class, constantInt(ordinal))
                    .cast(javaType);
        }
    }

    public static final class TemplateData
    {
        private final List<Object> literals;
        private final Supplier<String> description;

        private TemplateData(Class<?> superType, Expression expression, List<?> extra, List<Constant> literals)
        {
            this.literals = literals.stream()
                    .map(Constant::value)
                    .collect(toImmutableList());
            description = Suppliers.memoize(() -> {
                String value = expression.toString();
                if (value.length() > 1000) {
                    value = value.substring(0, 1000) + "...";
                }
                return superType.getSimpleName() + "{" + value + (extra.isEmpty() ? "" : ", " + extra) + "}";
            });
        }

        public Object literal(int index)
        {
            return literals.get(index);
        }

        public String description()
        {
            return description.get();
        }
    }

    public ClassfileClassTemplateCache(Class<T> superType, int cacheSize, MethodHandles.Lookup hostLookup)
    {
        this.superType = requireNonNull(superType, "superType is null");
        this.hostLookup = requireNonNull(hostLookup, "hostLookup is null");
        compilationDefiner = HiddenClassDefiner.builder(hostLookup).build();
        if (cacheSize > 0) {
            cache = buildNonEvictableCache(CacheBuilder.newBuilder()
                    .recordStats()
                    .maximumSize(cacheSize));
            cacheStats = new CacheStatsMBean(cache);
        }
        else {
            cache = null;
            cacheStats = null;
        }
    }

    @Nullable
    public CacheStatsMBean getStats()
    {
        return cacheStats;
    }

    public Class<? extends T> defineClass(Expression expression, List<?> extraKey, Generator generator)
    {
        requireNonNull(expression, "expression is null");
        requireNonNull(extraKey, "extraKey is null");
        requireNonNull(generator, "generator is null");

        LiteralAnalysis analysis = analyzeLiterals(expression);
        TemplateData data = new TemplateData(superType, expression, extraKey, analysis.literals());
        // IN lowering derives retained sets and switch labels from literal values. Those objects
        // are compiler bindings rather than caller class data, so compile each such expression
        // until the template plan can describe derived bindings as well as individual literals.
        if (cache == null || isClassDumpEnabled() || preOrder(expression).anyMatch(In.class::isInstance)) {
            return compileAndDefine(generator, analysis, data);
        }

        TemplateKey key = new TemplateKey(analysis.normalized(), analysis.nonNullLiterals(), List.copyOf(extraKey));
        CompiledUnit unit = cache.getIfPresent(key);
        if (unit == null) {
            ClassDefinition definition = generator.generate(new Bindings(analysis.literals()));
            generateToString(definition);
            unit = ClassCompiler.forTarget(compilationDefiner.compilationTarget()).compileUnit(definition.build());
            cache.put(key, unit);
        }
        return define(unit, data);
    }

    public Class<? extends T> defineClassWithoutTemplate(Expression expression, List<?> extraKey, Generator generator)
    {
        LiteralAnalysis analysis = analyzeLiterals(requireNonNull(expression, "expression is null"));
        TemplateData data = new TemplateData(superType, expression, List.copyOf(requireNonNull(extraKey, "extraKey is null")), analysis.literals());
        return compileAndDefine(requireNonNull(generator, "generator is null"), analysis, data);
    }

    private Class<? extends T> compileAndDefine(Generator generator, LiteralAnalysis analysis, TemplateData data)
    {
        ClassDefinition definition = generator.generate(new Bindings(analysis.literals()));
        generateToString(definition);
        CompiledUnit unit = ClassCompiler.forTarget(compilationDefiner.compilationTarget()).compileUnit(definition.build());
        return define(unit, data);
    }

    private Class<? extends T> define(CompiledUnit unit, TemplateData data)
    {
        HiddenClassDefiner definer = HiddenClassDefiner.builder(hostLookup)
                .runtimeData(RuntimeData.ofClassData(data))
                .build();
        return definer.defineUnit(unit).primaryClass().asSubclass(superType);
    }

    private static void generateToString(ClassDefinition definition)
    {
        definition.method("toString", String.class)
                .access(PUBLIC)
                .body()
                .ret(classData(TemplateData.class).invoke("description", String.class));
    }

    private static LiteralAnalysis analyzeLiterals(Expression expression)
    {
        ImmutableList.Builder<Boolean> nonNullLiterals = ImmutableList.builder();
        ImmutableList.Builder<Constant> literals = ImmutableList.builder();
        Expression normalized = ExpressionTreeRewriter.rewriteWith(new ExpressionRewriter<Void>()
        {
            @Override
            public Expression rewriteConstant(Constant node, Void context, ExpressionTreeRewriter<Void> treeRewriter)
            {
                if (node.type().getJavaType() == boolean.class) {
                    return node;
                }
                boolean nonNull = node.value() != null;
                nonNullLiterals.add(nonNull);
                if (!nonNull) {
                    return node;
                }
                literals.add(node);
                return new Constant(node.type(), null);
            }
        }, expression);
        return new LiteralAnalysis(normalized, nonNullLiterals.build(), literals.build());
    }
}
