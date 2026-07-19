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

import com.google.common.cache.CacheBuilder;
import com.google.common.util.concurrent.UncheckedExecutionException;
import com.google.inject.Inject;
import io.airlift.bytecode.DynamicClassLoader;
import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.ClassCompiler;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.CompiledUnit;
import io.airlift.classfile.FieldDefinition;
import io.airlift.classfile.HiddenClassDefiner;
import io.airlift.classfile.MethodDefinition;
import io.airlift.classfile.Parameter;
import io.airlift.classfile.Variable;
import io.trino.cache.CacheStatsMBean;
import io.trino.cache.NonEvictableCache;
import io.trino.metadata.FunctionManager;
import io.trino.metadata.Metadata;
import io.trino.operator.join.InternalJoinFilterFunction;
import io.trino.operator.join.JoinFilterFunction;
import io.trino.operator.join.StandardJoinFilterFunction;
import io.trino.spi.Page;
import io.trino.spi.block.Block;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.type.TypeManager;
import io.trino.sql.gen.ClassfileLambdaGenerator.CompiledLambda;
import io.trino.sql.ir.Expression;
import io.trino.sql.ir.ExpressionRewriter;
import io.trino.sql.ir.ExpressionTreeRewriter;
import io.trino.sql.ir.Lambda;
import io.trino.sql.ir.Reference;
import io.trino.sql.planner.Symbol;
import io.trino.type.CharVarcharCoercion;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import org.objectweb.asm.MethodTooLargeException;
import org.weakref.jmx.Managed;
import org.weakref.jmx.Nested;

import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Constructor;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.function.BiFunction;

import static com.google.common.base.MoreObjects.toStringHelper;
import static io.airlift.classfile.BytecodeExpressions.boundConstant;
import static io.airlift.classfile.BytecodeExpressions.constantFalse;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.Parameter.arg;
import static io.trino.cache.SafeCaches.buildNonEvictableCache;
import static io.trino.spi.StandardErrorCode.QUERY_EXCEEDED_COMPILER_LIMIT;
import static io.trino.sql.gen.ClassfileLambdaGenerator.generateMethodsForLambda;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.util.Objects.requireNonNull;

public class JoinFilterFunctionCompiler
{
    private static final HiddenClassDefiner HIDDEN_CLASS_DEFINER = HiddenClassDefiner.builder(MethodHandles.lookup()).build();

    private final FunctionManager functionManager;
    private final Metadata metadata;
    private final TypeManager typeManager;
    private final NonEvictableCache<JoinFilterCacheKey, JoinFilterFunctionFactory> joinFilterFunctionFactories;
    private final ClassfileClassTemplateCache<InternalJoinFilterFunction> filterTemplates;

    @Inject
    public JoinFilterFunctionCompiler(FunctionManager functionManager, Metadata metadata, TypeManager typeManager)
    {
        this.functionManager = requireNonNull(functionManager, "functionManager is null");
        this.metadata = requireNonNull(metadata, "metadata is null");
        this.typeManager = requireNonNull(typeManager, "typeManager is null");
        this.joinFilterFunctionFactories = buildNonEvictableCache(
                CacheBuilder.newBuilder()
                        .recordStats()
                        .maximumSize(1000));
        filterTemplates = new ClassfileClassTemplateCache<>(InternalJoinFilterFunction.class, 1000, MethodHandles.lookup());
    }

    @Managed
    @Nested
    public CacheStatsMBean getJoinFilterFunctionFactoryStats()
    {
        return new CacheStatsMBean(joinFilterFunctionFactories);
    }

    @Managed
    @Nested
    public CacheStatsMBean getJoinFilterTemplateCache()
    {
        return filterTemplates.getStats();
    }

    public JoinFilterFunctionFactory compileJoinFilterFunction(Expression filter, Map<Symbol, Integer> layout, int leftBlocksSize, CharVarcharCoercion charVarcharCoercion)
    {
        Expression canonicalFilter = canonicalizeReferences(filter, layout);
        try {
            return joinFilterFunctionFactories.get(
                    new JoinFilterCacheKey(canonicalFilter, leftBlocksSize, charVarcharCoercion),
                    () -> internalCompileFilterFunctionFactory(filter, canonicalFilter, layout, leftBlocksSize, charVarcharCoercion));
        }
        catch (ExecutionException e) {
            throw new UncheckedExecutionException(e);
        }
    }

    private JoinFilterFunctionFactory internalCompileFilterFunctionFactory(Expression filterExpression, Expression canonicalFilter, Map<Symbol, Integer> layout, int leftBlocksSize, CharVarcharCoercion charVarcharCoercion)
    {
        Class<? extends InternalJoinFilterFunction> internalJoinFilterFunction = compileInternalJoinFilterFunction(filterExpression, canonicalFilter, layout, leftBlocksSize, charVarcharCoercion);
        return new IsolatedJoinFilterFunctionFactory(internalJoinFilterFunction);
    }

    private Class<? extends InternalJoinFilterFunction> compileInternalJoinFilterFunction(Expression filterExpression, Expression canonicalFilter, Map<Symbol, Integer> layout, int leftBlocksSize, CharVarcharCoercion charVarcharCoercion)
    {
        try {
            return filterTemplates.defineClass(
                    canonicalFilter,
                    List.of(leftBlocksSize, charVarcharCoercion),
                    bindings -> defineInternalJoinFilterFunction(filterExpression, layout, leftBlocksSize, charVarcharCoercion, bindings));
        }
        catch (RuntimeException e) {
            Throwable rootCause = com.google.common.base.Throwables.getRootCause(e);
            String message = rootCause.getMessage();
            if (rootCause instanceof MethodTooLargeException ||
                    (rootCause instanceof IllegalArgumentException && message != null && message.startsWith("Code length "))) {
                throw new io.trino.spi.TrinoException(
                        QUERY_EXCEEDED_COMPILER_LIMIT,
                        "Failed to execute query; the join condition may be too complex",
                        e);
            }
            throw e;
        }
    }

    CompiledUnit compileInternalJoinFilterFunctionUnit(Expression filterExpression, Map<Symbol, Integer> layout, int leftBlocksSize, CharVarcharCoercion charVarcharCoercion)
    {
        ClassDefinition definition = defineInternalJoinFilterFunction(filterExpression, layout, leftBlocksSize, charVarcharCoercion, null);
        String toString = toStringHelper(definition.type().displayName())
                .add("filter", filterExpression)
                .add("leftBlocksSize", leftBlocksSize)
                .toString();
        definition.method("toString", String.class).access(PUBLIC).body().ret(boundConstant(toString, String.class));

        return ClassCompiler.forTarget(HIDDEN_CLASS_DEFINER.compilationTarget()).compileUnit(definition.build());
    }

    private ClassDefinition defineInternalJoinFilterFunction(
            Expression filter,
            Map<Symbol, Integer> layout,
            int leftBlocksSize,
            CharVarcharCoercion charVarcharCoercion,
            ClassfileClassTemplateCache.Bindings templateBindings)
    {
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(JoinFilterFunctionCompiler.class.getPackageName() + ".JoinFilterFunction"))
                .access(PUBLIC, FINAL)
                .addInterface(InternalJoinFilterFunction.class)
                .sourceFile("JoinFilterFunction.java");
        generateMethods(definition, filter, layout, leftBlocksSize, charVarcharCoercion, templateBindings);
        return definition;
    }

    private void generateMethods(ClassDefinition definition, Expression filter, Map<Symbol, Integer> layout, int leftBlocksSize, CharVarcharCoercion charVarcharCoercion, ClassfileClassTemplateCache.Bindings templateBindings)
    {
        ClassfileCachedInstanceBinder cachedInstances = new ClassfileCachedInstanceBinder(definition);
        FieldDefinition sessionField = definition.field("session", ConnectorSession.class).access(PRIVATE, FINAL).build();
        Map<Lambda, CompiledLambda> compiledLambdas = generateMethodsForLambda(
                definition,
                cachedInstances,
                filter,
                functionManager,
                metadata,
                typeManager,
                charVarcharCoercion,
                templateBindings);
        generateFilterMethod(definition, cachedInstances, compiledLambdas, filter, layout, leftBlocksSize, charVarcharCoercion, templateBindings, sessionField);
        generateConstructor(definition, sessionField, cachedInstances);
    }

    private static void generateConstructor(
            ClassDefinition definition,
            FieldDefinition sessionField,
            ClassfileCachedInstanceBinder cachedInstances)
    {
        Parameter sessionParameter = arg("session", ConnectorSession.class);
        MethodDefinition constructor = definition.constructor(sessionParameter).access(PUBLIC);
        CodeBlock.Builder body = constructor.body();
        Variable thisVariable = constructor.thisVariable();
        body.invokeSuperConstructor()
                .append(thisVariable.setField(sessionField, sessionParameter));
        cachedInstances.generateInitializations(thisVariable, body);
        body.ret();
    }

    private void generateFilterMethod(
            ClassDefinition definition,
            ClassfileCachedInstanceBinder cachedInstances,
            Map<Lambda, CompiledLambda> compiledLambdas,
            Expression filter,
            Map<Symbol, Integer> layout,
            int leftBlocksSize,
            CharVarcharCoercion charVarcharCoercion,
            ClassfileClassTemplateCache.Bindings templateBindings,
            FieldDefinition sessionField)
    {
        Parameter leftPosition = arg("leftPosition", int.class);
        Parameter leftPage = arg("leftPage", Page.class);
        Parameter rightPosition = arg("rightPosition", int.class);
        Parameter rightPage = arg("rightPage", Page.class);
        MethodDefinition method = definition.method("filter", boolean.class, leftPosition, leftPage, rightPosition, rightPage)
                .access(PUBLIC)
                .comment("Filter: " + filter);
        CodeBlock.Builder body = method.body();
        Variable wasNull = body.declare("wasNull", constantFalse());
        BiFunction<Reference, Variable, BytecodeExpression> referenceCompiler = fieldReferenceCompiler(
                layout,
                leftPosition,
                leftPage,
                rightPosition,
                rightPage,
                leftBlocksSize);
        ClassfileExpressionCompiler compiler = new ClassfileExpressionCompiler(
                definition,
                cachedInstances,
                referenceCompiler,
                functionManager,
                metadata,
                typeManager,
                charVarcharCoercion,
                templateBindings,
                compiledLambdas,
                method.thisVariable(),
                method.thisVariable().getField(sessionField),
                wasNull,
                List.of(leftPage, leftPosition, rightPage, rightPosition));
        Variable result = body.declare("result", compiler.compile(filter));
        body.ret(wasNull.not().and(result));
    }

    public interface JoinFilterFunctionFactory
    {
        JoinFilterFunction create(ConnectorSession session, LongArrayList addresses, List<Page> pages);
    }

    private static BiFunction<Reference, Variable, BytecodeExpression> fieldReferenceCompiler(
            Map<Symbol, Integer> layout,
            Parameter leftPosition,
            Parameter leftPage,
            Parameter rightPosition,
            Parameter rightPage,
            int leftBlocksSize)
    {
        return (reference, wasNull) -> {
            Integer field = layout.get(Symbol.from(reference));
            if (field == null) {
                throw new UnsupportedOperationException("Reference not found in join layout: " + reference.name());
            }
            if (field < leftBlocksSize) {
                return new ClassfileInputReferenceExpression(
                        reference.type(),
                        leftPage.invoke("getBlock", Block.class, constantInt(field)),
                        leftPosition,
                        wasNull);
            }
            return new ClassfileInputReferenceExpression(
                    reference.type(),
                    rightPage.invoke("getBlock", Block.class, constantInt(field - leftBlocksSize)),
                    rightPosition,
                    wasNull);
        };
    }

    /**
     * Replaces Reference names with their layout field positions so that expressions
     * with different symbol names but identical field positions share a cache entry.
     * This matches the old RowExpression behavior where InputReferenceExpression
     * used field indices, not names.
     */
    private static Expression canonicalizeReferences(Expression expression, Map<Symbol, Integer> layout)
    {
        return ExpressionTreeRewriter.rewriteWith(new ExpressionRewriter<>()
        {
            @Override
            public Expression rewriteReference(Reference node, Void context, ExpressionTreeRewriter<Void> treeRewriter)
            {
                Integer field = layout.get(Symbol.from(node));
                if (field != null) {
                    return new Reference(node.type(), String.valueOf(field));
                }
                return node;
            }
        }, expression);
    }

    private record JoinFilterCacheKey(Expression filter, int leftBlocksSize, CharVarcharCoercion charVarcharCoercion)
    {
        JoinFilterCacheKey
        {
            requireNonNull(filter, "filter is null");
        }
    }

    private static class IsolatedJoinFilterFunctionFactory
            implements JoinFilterFunctionFactory
    {
        private final Constructor<? extends InternalJoinFilterFunction> internalJoinFilterFunctionConstructor;
        private final Constructor<? extends JoinFilterFunction> isolatedJoinFilterFunctionConstructor;

        public IsolatedJoinFilterFunctionFactory(Class<? extends InternalJoinFilterFunction> internalJoinFilterFunction)
        {
            try {
                internalJoinFilterFunctionConstructor = internalJoinFilterFunction
                        .getConstructor(ConnectorSession.class);

                Class<? extends JoinFilterFunction> isolatedJoinFilterFunction = IsolatedClass.isolateClass(
                        new DynamicClassLoader(getClass().getClassLoader()),
                        JoinFilterFunction.class,
                        StandardJoinFilterFunction.class);
                isolatedJoinFilterFunctionConstructor = isolatedJoinFilterFunction.getConstructor(InternalJoinFilterFunction.class, LongArrayList.class, List.class);
            }
            catch (NoSuchMethodException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public JoinFilterFunction create(ConnectorSession session, LongArrayList addresses, List<Page> pages)
        {
            try {
                InternalJoinFilterFunction internalJoinFilterFunction = internalJoinFilterFunctionConstructor.newInstance(session);
                return isolatedJoinFilterFunctionConstructor.newInstance(internalJoinFilterFunction, addresses, pages);
            }
            catch (ReflectiveOperationException e) {
                throw new RuntimeException(e);
            }
        }
    }
}
