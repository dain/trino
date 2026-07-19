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
package io.trino.sql.gen.columnar;

import com.google.common.cache.CacheBuilder;
import com.google.common.util.concurrent.UncheckedExecutionException;
import com.google.inject.Inject;
import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.CompilationException;
import io.airlift.classfile.FieldDefinition;
import io.airlift.classfile.HiddenClassDefiner;
import io.airlift.classfile.MethodDefinition;
import io.airlift.classfile.Parameter;
import io.airlift.classfile.Variable;
import io.airlift.log.Logger;
import io.trino.cache.CacheStatsMBean;
import io.trino.cache.NonEvictableCache;
import io.trino.metadata.FunctionManager;
import io.trino.metadata.Metadata;
import io.trino.operator.project.InputChannels;
import io.trino.operator.project.PageFieldsToInputParametersRewriter;
import io.trino.spi.TrinoException;
import io.trino.spi.block.Block;
import io.trino.spi.type.Type;
import io.trino.sql.PlannerContext;
import io.trino.sql.gen.ClassfileClassTemplateCache;
import io.trino.sql.ir.Call;
import io.trino.sql.ir.Expression;
import io.trino.sql.ir.In;
import io.trino.sql.ir.IsNull;
import io.trino.sql.ir.Reference;
import io.trino.sql.planner.CompilerConfig;
import io.trino.sql.planner.Symbol;
import io.trino.type.CharVarcharCoercion;
import it.unimi.dsi.fastutil.longs.LongSet;
import jakarta.annotation.Nullable;
import org.weakref.jmx.Managed;
import org.weakref.jmx.Nested;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;
import static io.airlift.classfile.BytecodeExpressions.constantFalse;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantTrue;
import static io.airlift.classfile.BytecodeExpressions.inlineIf;
import static io.airlift.classfile.CodeBlock.block;
import static io.trino.cache.SafeCaches.buildNonEvictableCache;
import static io.trino.operator.project.PageFieldsToInputParametersRewriter.rewritePageFieldsToInputParameters;
import static io.trino.spi.StandardErrorCode.COMPILER_ERROR;
import static io.trino.spi.StandardErrorCode.QUERY_EXCEEDED_COMPILER_LIMIT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.sql.gen.columnar.FilterEvaluator.isNotExpression;
import static io.trino.sql.gen.columnar.IsNotNullColumnarFilter.createIsNotNullColumnarFilter;
import static io.trino.sql.gen.columnar.IsNullColumnarFilter.createIsNullColumnarFilter;
import static io.trino.util.Reflection.constructorMethodHandle;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.util.Collections.nCopies;
import static java.util.Objects.requireNonNull;

public class ColumnarFilterCompiler
{
    private static final Logger log = Logger.get(ColumnarFilterCompiler.class);
    private static final HiddenClassDefiner HIDDEN_CLASS_DEFINER = HiddenClassDefiner.builder(MethodHandles.lookup()).build();

    private final PlannerContext plannerContext;
    private final FunctionManager functionManager;
    private final Metadata metadata;
    // Optional is used to cache failure to generate filter for unsupported cases
    private final NonEvictableCache<CacheKey, Optional<Class<? extends ColumnarFilter>>> filterCache;
    private final CacheStatsMBean filterCacheStats;
    // One generated IN class per (value type, set class), shared across dynamic filters.
    private final NonEvictableCache<InSetDynamicFilterKey, Class<? extends ColumnarFilter>> inSetDynamicFilterCache;
    private final ClassfileClassTemplateCache<ColumnarFilter> filterTemplates;

    @Inject
    public ColumnarFilterCompiler(PlannerContext plannerContext, CompilerConfig config)
    {
        this(plannerContext, config.getExpressionCacheSize());
    }

    public ColumnarFilterCompiler(PlannerContext plannerContext, int expressionCacheSize)
    {
        this.plannerContext = requireNonNull(plannerContext, "plannerContext is null");
        this.functionManager = plannerContext.getFunctionManager();
        this.metadata = plannerContext.getMetadata();
        filterTemplates = new ClassfileClassTemplateCache<>(ColumnarFilter.class, expressionCacheSize, MethodHandles.lookup());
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
        inSetDynamicFilterCache = buildNonEvictableCache(CacheBuilder.newBuilder().maximumSize(64));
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
    public CacheStatsMBean getFilterTemplateCache()
    {
        return filterTemplates.getStats();
    }

    Metadata getMetadata()
    {
        return metadata;
    }

    PlannerContext getPlannerContext()
    {
        return plannerContext;
    }

    public Optional<Supplier<ColumnarFilter>> generateFilter(CharVarcharCoercion charVarcharCoercion, Expression filter, Map<Symbol, Integer> layout)
    {
        return generateFilter(charVarcharCoercion, filter, layout, false);
    }

    // dynamicFilter=true routes IN predicates to a separate per-type class, bypassing filterCache so
    // their large value lists are not retained in the cache.
    public Optional<Supplier<ColumnarFilter>> generateFilter(CharVarcharCoercion charVarcharCoercion, Expression filter, Map<Symbol, Integer> layout, boolean dynamicFilter)
    {
        // Compact the layout to consecutive indices (0, 1, 2, ...). The compiled filter uses these
        // compact indices to access blocks from the InputChannelsSourcePage, which translates
        // compact index back to the original page channel. This must be done before compilation
        // because operators like GREATER_THAN reorder arguments (e.g., to LESS_THAN with swapped args),
        // and the compiled filter must use indices consistent with the InputChannelsSourcePage.
        PageFieldsToInputParametersRewriter.Result result = rewritePageFieldsToInputParameters(filter, layout);
        Map<Symbol, Integer> compactLayout = result.compactLayout();
        InputChannels inputChannels = result.inputChannels();

        if (dynamicFilter && filter instanceof In in) {
            Optional<InSetDynamicFilterGenerator> generator = InSetDynamicFilterGenerator.tryCreate(in, compactLayout, metadata, charVarcharCoercion, functionManager);
            if (generator.isPresent()) {
                return Optional.of(compileInSetDynamicFilter(generator.get(), inputChannels));
            }
        }

        Optional<Class<? extends ColumnarFilter>> filterClass;
        if (filterCache == null) {
            filterClass = generateFilterInternal(charVarcharCoercion, filter, compactLayout);
        }
        else {
            try {
                filterClass = filterCache.get(new CacheKey(filter, charVarcharCoercion), () -> generateFilterInternal(charVarcharCoercion, filter, compactLayout));
            }
            catch (ExecutionException e) {
                throw new UncheckedExecutionException(e);
            }
        }

        if (filterClass.isEmpty()) {
            return Optional.empty();
        }
        MethodHandle constructor = filterConstructor(filterClass.get(), InputChannels.class);
        return Optional.of(() -> {
            try {
                return (ColumnarFilter) constructor.invoke(inputChannels);
            }
            catch (Throwable throwable) {
                throw new TrinoException(COMPILER_ERROR, throwable);
            }
        });
    }

    // Caches the value-independent IN filter class per (value type, set class) and binds the value set
    // for the current filter. The generator decides eligibility; this only handles reuse and instantiation.
    private Supplier<ColumnarFilter> compileInSetDynamicFilter(InSetDynamicFilterGenerator generator, InputChannels inputChannels)
    {
        Class<? extends LongSet> setClass = generator.setClass();
        Class<? extends ColumnarFilter> clazz;
        try {
            clazz = inSetDynamicFilterCache.get(new InSetDynamicFilterKey(generator.valueType(), setClass), generator::generateColumnarFilter);
        }
        catch (ExecutionException e) {
            throw new UncheckedExecutionException(e);
        }
        LongSet valueSet = generator.valueSet();
        MethodHandle constructor = filterConstructor(clazz, InputChannels.class, setClass);
        return () -> {
            try {
                return (ColumnarFilter) constructor.invoke(inputChannels, valueSet);
            }
            catch (Throwable throwable) {
                throw new TrinoException(COMPILER_ERROR, throwable);
            }
        };
    }

    private static MethodHandle filterConstructor(Class<? extends ColumnarFilter> filterClass, Class<?>... parameterTypes)
    {
        return constructorMethodHandle(COMPILER_ERROR, filterClass, parameterTypes);
    }

    private record InSetDynamicFilterKey(Type valueType, Class<? extends LongSet> setClass) {}

    private record CacheKey(Expression expression, CharVarcharCoercion charVarcharCoercion) {}

    private Optional<Class<? extends ColumnarFilter>> generateFilterInternal(CharVarcharCoercion charVarcharCoercion, Expression filter, Map<Symbol, Integer> layout)
    {
        try {
            return switch (filter) {
                case Call call -> {
                    if (isNotExpression(call)) {
                        // "not(is_null(reference))" is handled explicitly as it is easy.
                        // more generic cases like "not(equal(reference, constant))" are not handled yet
                        if (call.arguments().getFirst() instanceof IsNull isNull) {
                            yield Optional.of(createIsNotNullColumnarFilter(isNull));
                        }
                        if (call.arguments().getFirst() instanceof Reference reference && reference.type().equals(BOOLEAN)) {
                            yield Optional.of(BooleanColumnarFilter.Negated.class);
                        }
                        yield Optional.empty();
                    }
                    yield Optional.of(new CallColumnarFilterGenerator(call.function(), call.arguments(), layout, functionManager).generateColumnarFilter(filterTemplates, call));
                }
                case IsNull isNull -> Optional.of(createIsNullColumnarFilter(isNull));
                case In in -> Optional.of(new InColumnarFilterGenerator(in, layout, metadata, charVarcharCoercion, functionManager).generateColumnarFilter(filterTemplates, in));
                case Reference reference when reference.type().equals(BOOLEAN) -> Optional.of(BooleanColumnarFilter.class);
                default -> Optional.empty();
            };
        }
        catch (Throwable t) {
            if (t instanceof UnsupportedOperationException || t.getCause() instanceof UnsupportedOperationException) {
                log.debug("Unsupported filter for columnar evaluation %s, %s", filter, t);
            }
            else {
                log.warn("Failed to compile filter %s for columnar evaluation, %s", filter, t);
            }
            return Optional.empty();
        }
    }

    static FieldDefinition generateGetInputChannels(ClassDefinition classDefinition)
    {
        FieldDefinition inputChannelsField = classDefinition.field("inputChannels", InputChannels.class).access(PRIVATE, FINAL).build();

        MethodDefinition getInputChannelsMethod = classDefinition.method("getInputChannels", InputChannels.class).access(PUBLIC);
        getInputChannelsMethod.body().ret(getInputChannelsMethod.thisVariable().getField(inputChannelsField));

        return inputChannelsField;
    }

    static Class<? extends ColumnarFilter> createClassInstance(ClassDefinition classDefinition)
    {
        try {
            return HIDDEN_CLASS_DEFINER.defineClass(classDefinition.build()).lookupClass().asSubclass(ColumnarFilter.class);
        }
        catch (CompilationException e) {
            if (e.getMessage().contains("above the configured hard limit")) {
                throw new TrinoException(
                        QUERY_EXCEEDED_COMPILER_LIMIT,
                        "Query exceeded maximum filters. Please reduce the number of filters referenced and re-run the query.",
                        e);
            }
            throw new TrinoException(COMPILER_ERROR, e);
        }
    }

    static Class<? extends ColumnarFilter> createClassInstance(
            ClassfileClassTemplateCache<ColumnarFilter> templates,
            Expression filter,
            ClassfileClassTemplateCache.Generator generator)
    {
        return templates.defineClass(filter, List.of(), generator);
    }

    static Class<? extends ColumnarFilter> createClassInstanceWithoutTemplate(
            ClassfileClassTemplateCache<ColumnarFilter> templates,
            Expression filter,
            ClassfileClassTemplateCache.Generator generator)
    {
        return templates.defineClassWithoutTemplate(filter, List.of(), generator);
    }

    static Map<Integer, Variable> declareBlockVariables(List<? extends Expression> expressions, Map<Symbol, Integer> layout, Parameter page, CodeBlock.Builder body)
    {
        Set<Integer> inputFields = new HashSet<>(); // There may be multiple References on the same input block
        Map<Integer, Variable> blocks = new HashMap<>();
        for (Expression expression : expressions) {
            if (!(expression instanceof Reference reference)) {
                continue;
            }
            Integer field = layout.get(Symbol.from(reference));
            checkState(field != null, "Reference not in layout: %s", reference.name());
            if (inputFields.contains(field)) {
                continue;
            }
            blocks.put(field, body.declare("block_" + field, page.invoke("getBlock", Block.class, constantInt(field))));
            inputFields.add(field);
        }
        return blocks;
    }

    static BytecodeExpression generateBlockMayHaveNull(List<? extends Expression> expressions, Map<Symbol, Integer> layout, Map<Integer, Variable> blocks)
    {
        return generateBlockMayHaveNull(expressions, layout, nCopies(expressions.size(), false), blocks);
    }

    static BytecodeExpression generateBlockMayHaveNull(List<? extends Expression> expressions, Map<Symbol, Integer> layout, List<Boolean> isNullableArgument, Map<Integer, Variable> blocks)
    {
        checkArgument(
                expressions.size() == isNullableArgument.size(),
                "expressions size %s does not match isNullableArgument size %s",
                expressions.size(),
                isNullableArgument.size());
        BytecodeExpression mayHaveNull = constantFalse();
        for (int i = 0; i < expressions.size(); i++) {
            Expression expression = expressions.get(i);
            // Function with nullable argument should get adapted to a MethodHandle which returns false on NULL, so explicit isNull check isn't needed
            if (expression instanceof Reference reference && !isNullableArgument.get(i)) {
                Integer field = layout.get(Symbol.from(reference));
                checkState(field != null, "Reference not in layout: %s", reference.name());
                mayHaveNull = mayHaveNull.or(blocks.get(field).invoke("mayHaveNull", boolean.class));
            }
        }
        return mayHaveNull;
    }

    static BytecodeExpression generateBlockPositionNotNull(List<? extends Expression> expressions, Map<Symbol, Integer> layout, Map<Integer, Variable> blocks, BytecodeExpression position)
    {
        return generateBlockPositionNotNull(expressions, layout, nCopies(expressions.size(), false), blocks, position);
    }

    static BytecodeExpression generateBlockPositionNotNull(List<? extends Expression> expressions, Map<Symbol, Integer> layout, List<Boolean> isNullableArgument, Map<Integer, Variable> blocks, BytecodeExpression position)
    {
        checkArgument(
                expressions.size() == isNullableArgument.size(),
                "expressions size %s does not match isNullableArgument size %s",
                expressions.size(),
                isNullableArgument.size());
        BytecodeExpression isNotNull = constantTrue();
        for (int i = 0; i < expressions.size(); i++) {
            Expression expression = expressions.get(i);
            // Function with nullable argument should get adapted to a MethodHandle which returns false on NULL, so explicit isNull check isn't needed
            if (expression instanceof Reference reference && !isNullableArgument.get(i)) {
                Integer field = layout.get(Symbol.from(reference));
                checkState(field != null, "Reference not in layout: %s", reference.name());
                isNotNull = isNotNull.and(blocks.get(field).invoke("isNull", boolean.class, position).not());
            }
        }
        return isNotNull;
    }

    static CodeBlock updateOutputPositions(Variable result, BytecodeExpression position, Parameter outputPositions, Variable outputPositionsCount)
    {
        return block(
                outputPositions.setElement(outputPositionsCount, position),
                outputPositionsCount.set(outputPositionsCount.add(inlineIf(result, constantInt(1), constantInt(0)))));
    }
}
