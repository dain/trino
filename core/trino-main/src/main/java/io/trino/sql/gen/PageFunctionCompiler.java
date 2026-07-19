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

import com.google.common.base.Throwables;
import com.google.common.cache.CacheBuilder;
import com.google.common.util.concurrent.UncheckedExecutionException;
import com.google.inject.Inject;
import io.trino.cache.CacheStatsMBean;
import io.trino.cache.NonEvictableCache;
import io.trino.metadata.FunctionManager;
import io.trino.metadata.Metadata;
import io.trino.operator.project.ConstantPageProjection;
import io.trino.operator.project.GeneratedPageProjection;
import io.trino.operator.project.InputChannels;
import io.trino.operator.project.InputPageProjection;
import io.trino.operator.project.PageFieldsToInputParametersRewriter;
import io.trino.operator.project.PageFilter;
import io.trino.operator.project.PageProjection;
import io.trino.spi.TrinoException;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.connector.SourcePage;
import io.trino.spi.type.TypeManager;
import io.trino.sql.ir.Constant;
import io.trino.sql.ir.Expression;
import io.trino.sql.ir.Reference;
import io.trino.sql.planner.CompilerConfig;
import io.trino.sql.planner.Symbol;
import io.trino.type.CharVarcharCoercion;
import jakarta.annotation.Nullable;
import org.objectweb.asm.MethodTooLargeException;
import org.weakref.jmx.Managed;
import org.weakref.jmx.Nested;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

import static com.google.common.base.Throwables.throwIfInstanceOf;
import static io.trino.cache.SafeCaches.buildNonEvictableCache;
import static io.trino.operator.project.PageFieldsToInputParametersRewriter.rewritePageFieldsToInputParameters;
import static io.trino.spi.StandardErrorCode.COMPILER_ERROR;
import static io.trino.spi.StandardErrorCode.QUERY_EXCEEDED_COMPILER_LIMIT;
import static io.trino.sql.planner.DeterminismEvaluator.isDeterministic;
import static io.trino.util.Reflection.constructorMethodHandle;
import static java.util.Objects.requireNonNull;

public class PageFunctionCompiler
{
    private final ClassfilePageFunctionCompiler classfileCompiler;

    private record CompiledProjection(MethodHandle constructor, boolean deterministic) {}

    private record CacheKey(Expression expression, CharVarcharCoercion charVarcharCoercion) {}

    private final NonEvictableCache<CacheKey, CompiledProjection> projectionCache;
    private final NonEvictableCache<CacheKey, Class<? extends PageFilter>> filterCache;
    private final ClassfileClassTemplateCache<PageProjectionWork> projectionTemplates;
    private final ClassfileClassTemplateCache<PageFilter> filterTemplates;

    private final CacheStatsMBean projectionCacheStats;
    private final CacheStatsMBean filterCacheStats;

    @Inject
    public PageFunctionCompiler(FunctionManager functionManager, Metadata metadata, TypeManager typeManager, CompilerConfig config)
    {
        this(functionManager, metadata, typeManager, config.getExpressionCacheSize());
    }

    public PageFunctionCompiler(FunctionManager functionManager, Metadata metadata, TypeManager typeManager, int expressionCacheSize)
    {
        classfileCompiler = new ClassfilePageFunctionCompiler(functionManager, metadata, typeManager);
        projectionTemplates = new ClassfileClassTemplateCache<>(PageProjectionWork.class, expressionCacheSize, MethodHandles.lookup());
        filterTemplates = new ClassfileClassTemplateCache<>(PageFilter.class, expressionCacheSize, MethodHandles.lookup());

        if (expressionCacheSize > 0) {
            projectionCache = buildNonEvictableCache(
                    CacheBuilder.newBuilder()
                            .recordStats()
                            .maximumSize(expressionCacheSize));
            projectionCacheStats = new CacheStatsMBean(projectionCache);
        }
        else {
            projectionCache = null;
            projectionCacheStats = null;
        }

        if (expressionCacheSize > 0) {
            filterCache = buildNonEvictableCache(
                    CacheBuilder.newBuilder()
                            .recordStats()
                            .maximumSize(expressionCacheSize));
            filterCacheStats = new CacheStatsMBean(filterCache);
        }
        else {
            filterCache = null;
            filterCacheStats = null;
        }
    }

    @Nullable
    @Managed
    @Nested
    public CacheStatsMBean getProjectionCache()
    {
        return projectionCacheStats;
    }

    @Nullable
    @Managed
    @Nested
    public CacheStatsMBean getFilterCache()
    {
        return filterCacheStats;
    }

    @Nullable
    @Managed
    @Nested
    public CacheStatsMBean getProjectionTemplateCache()
    {
        return projectionTemplates.getStats();
    }

    @Nullable
    @Managed
    @Nested
    public CacheStatsMBean getFilterTemplateCache()
    {
        return filterTemplates.getStats();
    }

    public Supplier<PageProjection> compileProjection(Expression projection, Map<Symbol, Integer> layout, CharVarcharCoercion charVarcharCoercion, Optional<String> classNameSuffix)
    {
        requireNonNull(projection, "projection is null");

        if (projection instanceof Reference reference) {
            Integer channel = layout.get(Symbol.from(reference));
            if (channel != null) {
                InputPageProjection projectionFunction = new InputPageProjection(channel);
                return () -> projectionFunction;
            }
        }

        if (projection instanceof Constant constant) {
            ConstantPageProjection projectionFunction = new ConstantPageProjection(constant.value(), constant.type());
            return () -> projectionFunction;
        }

        CompiledProjection compiled;
        try {
            if (projectionCache == null) {
                compiled = compileProjectionClass(projection, layout, charVarcharCoercion, classNameSuffix);
            }
            else {
                compiled = projectionCache.get(new CacheKey(projection, charVarcharCoercion), () -> compileProjectionClass(projection, layout, charVarcharCoercion, Optional.empty()));
            }
        }
        catch (UncheckedExecutionException e) {
            throwIfInstanceOf(e.getCause(), TrinoException.class);
            throw e;
        }
        catch (ExecutionException e) {
            throwIfInstanceOf(e.getCause(), TrinoException.class);
            throw new UncheckedExecutionException(e);
        }

        // Always compute InputChannels from the caller's layout
        PageFieldsToInputParametersRewriter.Result result = rewritePageFieldsToInputParameters(projection, layout);
        MethodHandle constructor = compiled.constructor();
        boolean deterministic = compiled.deterministic();
        return () -> new GeneratedPageProjection(projection, deterministic, result.inputChannels(), constructor);
    }

    private CompiledProjection compileProjectionClass(Expression projection, Map<Symbol, Integer> layout, CharVarcharCoercion charVarcharCoercion, Optional<String> classNameSuffix)
    {
        PageFieldsToInputParametersRewriter.Result result = rewritePageFieldsToInputParameters(projection, layout);

        MethodHandle constructor;
        try {
            Class<? extends PageProjectionWork> projectionClass = projectionTemplates.defineClass(
                    projection,
                    java.util.List.of(charVarcharCoercion),
                    bindings -> classfileCompiler.defineProjection(projection, result.compactLayout(), charVarcharCoercion, classNameSuffix, bindings));
            constructor = constructorMethodHandle(projectionClass, BlockBuilder.class, ConnectorSession.class, SourcePage.class, io.trino.operator.project.SelectedPositions.class);
        }
        catch (TrinoException e) {
            throw e;
        }
        catch (Exception e) {
            if (isCompilerLimit(e)) {
                throw new TrinoException(
                        QUERY_EXCEEDED_COMPILER_LIMIT,
                        "Failed to execute query; there may be too many columns used or expressions are too complex",
                        e);
            }
            throw new TrinoException(COMPILER_ERROR, e);
        }

        return new CompiledProjection(
                constructor,
                isDeterministic(projection));
    }

    public Supplier<PageFilter> compileFilter(Expression filter, Map<Symbol, Integer> layout, CharVarcharCoercion charVarcharCoercion, Optional<String> classNameSuffix)
    {
        requireNonNull(filter, "filter is null");

        Class<? extends PageFilter> filterClass;
        try {
            if (filterCache == null) {
                filterClass = compileFilterClass(filter, layout, charVarcharCoercion, classNameSuffix);
            }
            else {
                filterClass = filterCache.get(new CacheKey(filter, charVarcharCoercion), () -> compileFilterClass(filter, layout, charVarcharCoercion, Optional.empty()));
            }
        }
        catch (UncheckedExecutionException e) {
            throwIfInstanceOf(e.getCause(), TrinoException.class);
            throw e;
        }
        catch (ExecutionException e) {
            throwIfInstanceOf(e.getCause(), TrinoException.class);
            throw new UncheckedExecutionException(e);
        }

        // Always compute InputChannels from the caller's layout
        PageFieldsToInputParametersRewriter.Result result = rewritePageFieldsToInputParameters(filter, layout);
        InputChannels inputChannels = result.inputChannels();
        MethodHandle constructor = constructorMethodHandle(filterClass, InputChannels.class);
        return () -> {
            try {
                return (PageFilter) constructor.invoke(inputChannels);
            }
            catch (Throwable throwable) {
                throw new TrinoException(COMPILER_ERROR, throwable);
            }
        };
    }

    private Class<? extends PageFilter> compileFilterClass(Expression filter, Map<Symbol, Integer> layout, CharVarcharCoercion charVarcharCoercion, Optional<String> classNameSuffix)
    {
        PageFieldsToInputParametersRewriter.Result result = rewritePageFieldsToInputParameters(filter, layout);

        try {
            return filterTemplates.defineClass(
                    filter,
                    java.util.List.of(charVarcharCoercion),
                    bindings -> classfileCompiler.defineFilter(filter, result.compactLayout(), charVarcharCoercion, classNameSuffix, bindings));
        }
        catch (TrinoException e) {
            throw e;
        }
        catch (Exception e) {
            if (isCompilerLimit(e)) {
                throw new TrinoException(
                        QUERY_EXCEEDED_COMPILER_LIMIT,
                        "Query exceeded maximum filters. Please reduce the number of filters referenced and re-run the query.",
                        e);
            }
            throw new TrinoException(COMPILER_ERROR, filter.toString(), e.getCause());
        }
    }

    private static boolean isCompilerLimit(Exception failure)
    {
        Throwable rootCause = Throwables.getRootCause(failure);
        if (rootCause instanceof MethodTooLargeException) {
            return true;
        }
        String message = rootCause.getMessage();
        return (rootCause instanceof IllegalArgumentException && message != null && message.startsWith("Code length ")) ||
                (failure.getMessage() != null && failure.getMessage().contains("above the configured hard limit"));
    }
}
