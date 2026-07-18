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

import com.google.common.annotations.VisibleForTesting;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.collect.ImmutableList;
import com.google.inject.Inject;
import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.HiddenClassDefiner;
import io.airlift.classfile.IfStatement;
import io.airlift.classfile.MethodDefinition;
import io.airlift.classfile.Parameter;
import io.airlift.classfile.Variable;
import io.airlift.log.Logger;
import io.trino.cache.CacheStatsMBean;
import io.trino.cache.NonEvictableLoadingCache;
import io.trino.operator.PageWithPositionComparator;
import io.trino.operator.PagesIndex;
import io.trino.operator.PagesIndexComparator;
import io.trino.operator.PagesIndexOrdering;
import io.trino.operator.SimplePageWithPositionComparator;
import io.trino.operator.SimplePagesIndexComparator;
import io.trino.operator.SyntheticAddress;
import io.trino.spi.Page;
import io.trino.spi.block.Block;
import io.trino.spi.connector.SortOrder;
import io.trino.spi.type.Type;
import io.trino.spi.type.TypeOperators;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.weakref.jmx.Managed;
import org.weakref.jmx.Nested;

import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.List;
import java.util.Objects;

import static com.google.common.base.Preconditions.checkArgument;
import static io.airlift.classfile.BytecodeExpressions.boundMethodHandle;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.invokeStatic;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.CodeBlock.blockBuilder;
import static io.airlift.classfile.Parameter.arg;
import static io.trino.cache.SafeCaches.buildNonEvictableCache;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.BLOCK_POSITION;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.FAIL_ON_NULL;
import static io.trino.spi.function.InvocationConvention.simpleConvention;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.util.Objects.requireNonNull;

public class OrderingCompiler
{
    private static final Logger log = Logger.get(OrderingCompiler.class);
    private static final HiddenClassDefiner HIDDEN_CLASS_DEFINER = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
    private static final int MAX_SORT_KEYS_PER_METHOD = 256;

    private final NonEvictableLoadingCache<PagesIndexComparatorCacheKey, PagesIndexOrdering> pagesIndexOrderings = buildNonEvictableCache(
            CacheBuilder.newBuilder()
                    .recordStats()
                    .maximumSize(1000),
            CacheLoader.from(key -> internalCompilePagesIndexOrdering(key.getSortTypes(), key.getSortChannels(), key.getSortOrders())));

    private final NonEvictableLoadingCache<PagesIndexComparatorCacheKey, PageWithPositionComparator> pageWithPositionComparators = buildNonEvictableCache(
            CacheBuilder.newBuilder()
                    .recordStats()
                    .maximumSize(1000),
            CacheLoader.from(key -> internalCompilePageWithPositionComparator(key.getSortTypes(), key.getSortChannels(), key.getSortOrders())));

    private final TypeOperators typeOperators;

    @Inject
    public OrderingCompiler(TypeOperators typeOperators)
    {
        this.typeOperators = requireNonNull(typeOperators, "typeOperators is null");
    }

    @Managed
    @Nested
    public CacheStatsMBean getPagesIndexOrderingsStats()
    {
        return new CacheStatsMBean(pagesIndexOrderings);
    }

    @Managed
    @Nested
    public CacheStatsMBean getPageWithPositionsComparatorsStats()
    {
        return new CacheStatsMBean(pageWithPositionComparators);
    }

    public PagesIndexOrdering compilePagesIndexOrdering(List<Type> sortTypes, List<Integer> sortChannels, List<SortOrder> sortOrders)
    {
        requireNonNull(sortTypes, "sortTypes is null");
        requireNonNull(sortChannels, "sortChannels is null");
        requireNonNull(sortOrders, "sortOrders is null");
        checkArgument(sortTypes.size() == sortChannels.size(), "sortTypes and sortChannels must be the same size");
        checkArgument(sortTypes.size() == sortOrders.size(), "sortTypes and sortOrders must be the same size");

        return pagesIndexOrderings.getUnchecked(new PagesIndexComparatorCacheKey(sortTypes, sortChannels, sortOrders));
    }

    @VisibleForTesting
    public PagesIndexOrdering internalCompilePagesIndexOrdering(List<Type> sortTypes, List<Integer> sortChannels, List<SortOrder> sortOrders)
    {
        requireNonNull(sortChannels, "sortChannels is null");
        requireNonNull(sortOrders, "sortOrders is null");

        PagesIndexComparator comparator;
        try {
            Class<? extends PagesIndexComparator> pagesHashStrategyClass = compilePagesIndexComparator(sortTypes, sortChannels, sortOrders);
            comparator = pagesHashStrategyClass.getConstructor().newInstance();
        }
        catch (Throwable e) {
            log.error(e, "Error compiling comparator for channels %s with order %s", sortChannels, sortOrders);
            comparator = new SimplePagesIndexComparator(sortTypes, sortChannels, sortOrders, typeOperators);
        }

        // we may want to load a separate PagesIndexOrdering for each comparator
        return new PagesIndexOrdering(comparator);
    }

    private Class<? extends PagesIndexComparator> compilePagesIndexComparator(
            List<Type> sortTypes,
            List<Integer> sortChannels,
            List<SortOrder> sortOrders)
    {
        ClassDefinition classDefinition = ClassDefinition.define(ClassDesc.of(OrderingCompiler.class.getPackageName() + ".GeneratedPagesIndexComparator"))
                .access(PUBLIC, FINAL)
                .addInterface(PagesIndexComparator.class);

        classDefinition.defaultConstructor().access(PUBLIC);
        generatePageIndexCompareTo(classDefinition, sortTypes, sortChannels, sortOrders);

        return HIDDEN_CLASS_DEFINER.defineClass(classDefinition.build())
                .lookupClass()
                .asSubclass(PagesIndexComparator.class);
    }

    private void generatePageIndexCompareTo(ClassDefinition classDefinition, List<Type> sortTypes, List<Integer> sortChannels, List<SortOrder> sortOrders)
    {
        checkArgument(sortTypes.size() == sortChannels.size(), "sortTypes and sortChannels must be the same size");
        checkArgument(sortTypes.size() == sortOrders.size(), "sortTypes and sortOrders must be the same size");

        Parameter pagesIndex = arg("pagesIndex", PagesIndex.class);
        Parameter leftPosition = arg("leftPosition", int.class);
        Parameter rightPosition = arg("rightPosition", int.class);
        MethodDefinition compareToMethod = classDefinition.method("compareTo", int.class, pagesIndex, leftPosition, rightPosition)
                .access(PUBLIC);
        CodeBlock.Builder body = compareToMethod.body();

        Variable valueAddresses = body.declare("valueAddresses", pagesIndex.invoke("getValueAddresses", LongArrayList.class));

        Variable leftPageAddress = body.declare("leftPageAddress", valueAddresses.invoke("getLong", long.class, leftPosition));

        Variable leftBlockIndex = body.declare("leftBlockIndex", invokeStatic(SyntheticAddress.class, "decodeSliceIndex", int.class, leftPageAddress));

        Variable leftBlockPosition = body.declare("leftBlockPosition", invokeStatic(SyntheticAddress.class, "decodePosition", int.class, leftPageAddress));

        Variable rightPageAddress = body.declare("rightPageAddress", valueAddresses.invoke("getLong", long.class, rightPosition));

        Variable rightBlockIndex = body.declare("rightBlockIndex", invokeStatic(SyntheticAddress.class, "decodeSliceIndex", int.class, rightPageAddress));

        Variable rightBlockPosition = body.declare("rightBlockPosition", invokeStatic(SyntheticAddress.class, "decodePosition", int.class, rightPageAddress));

        if (sortChannels.size() <= MAX_SORT_KEYS_PER_METHOD) {
            generatePageIndexComparisons(
                    body,
                    pagesIndex,
                    leftBlockIndex,
                    leftBlockPosition,
                    rightBlockIndex,
                    rightBlockPosition,
                    sortTypes,
                    sortChannels,
                    sortOrders,
                    0,
                    sortChannels.size());
        }
        else {
            for (int start = 0; start < sortChannels.size(); start += MAX_SORT_KEYS_PER_METHOD) {
                int end = Math.min(start + MAX_SORT_KEYS_PER_METHOD, sortChannels.size());
                Parameter helperPagesIndex = arg("pagesIndex", PagesIndex.class);
                Parameter helperLeftBlockIndex = arg("leftBlockIndex", int.class);
                Parameter helperLeftBlockPosition = arg("leftBlockPosition", int.class);
                Parameter helperRightBlockIndex = arg("rightBlockIndex", int.class);
                Parameter helperRightBlockPosition = arg("rightBlockPosition", int.class);
                MethodDefinition helper = classDefinition.method(
                                "compareTo$" + start,
                                int.class,
                                helperPagesIndex,
                                helperLeftBlockIndex,
                                helperLeftBlockPosition,
                                helperRightBlockIndex,
                                helperRightBlockPosition)
                        .access(PRIVATE);
                generatePageIndexComparisons(
                        helper.body(),
                        helperPagesIndex,
                        helperLeftBlockIndex,
                        helperLeftBlockPosition,
                        helperRightBlockIndex,
                        helperRightBlockPosition,
                        sortTypes,
                        sortChannels,
                        sortOrders,
                        start,
                        end);
                helper.body().ret(constantInt(0));

                appendComparison(body, compareToMethod.thisVariable().invokeSpecial(
                        classDefinition.type(),
                        helper.name(),
                        helper.methodType(),
                        pagesIndex,
                        leftBlockIndex,
                        leftBlockPosition,
                        rightBlockIndex,
                        rightBlockPosition));
            }
        }

        // values are equal
        body.ret(constantInt(0));
    }

    private void generatePageIndexComparisons(
            CodeBlock.Builder body,
            BytecodeExpression pagesIndex,
            BytecodeExpression leftBlockIndex,
            BytecodeExpression leftBlockPosition,
            BytecodeExpression rightBlockIndex,
            BytecodeExpression rightBlockPosition,
            List<Type> sortTypes,
            List<Integer> sortChannels,
            List<SortOrder> sortOrders,
            int start,
            int end)
    {
        for (int i = start; i < end; i++) {
            int sortChannel = sortChannels.get(i);
            SortOrder sortOrder = sortOrders.get(i);
            Type sortType = sortTypes.get(i);
            MethodHandle compareBlockValue = getBlockPositionOrderingOperator(sortOrder, sortType);

            BytecodeExpression leftBlock = pagesIndex
                    .invoke("getChannel", ObjectArrayList.class, constantInt(sortChannel))
                    .invoke("get", Object.class, leftBlockIndex)
                    .cast(Block.class);

            BytecodeExpression rightBlock = pagesIndex
                    .invoke("getChannel", ObjectArrayList.class, constantInt(sortChannel))
                    .invoke("get", Object.class, rightBlockIndex)
                    .cast(Block.class);

            appendComparison(body, boundMethodHandle(compareBlockValue).invoke(
                    leftBlock,
                    leftBlockPosition,
                    rightBlock,
                    rightBlockPosition));
        }
    }

    private MethodHandle getBlockPositionOrderingOperator(SortOrder sortOrder, Type sortType)
    {
        return typeOperators.getOrderingOperator(sortType, sortOrder, simpleConvention(FAIL_ON_NULL, BLOCK_POSITION, BLOCK_POSITION));
    }

    public PageWithPositionComparator compilePageWithPositionComparator(List<Type> sortTypes, List<Integer> sortChannels, List<SortOrder> sortOrders)
    {
        requireNonNull(sortTypes, "sortTypes is null");
        requireNonNull(sortChannels, "sortChannels is null");
        requireNonNull(sortOrders, "sortOrders is null");
        checkArgument(sortTypes.size() == sortChannels.size(), "sortTypes and sortChannels must be the same size");
        checkArgument(sortTypes.size() == sortOrders.size(), "sortTypes and sortOrders must be the same size");

        return pageWithPositionComparators.getUnchecked(new PagesIndexComparatorCacheKey(sortTypes, sortChannels, sortOrders));
    }

    private PageWithPositionComparator internalCompilePageWithPositionComparator(List<Type> sortTypes, List<Integer> sortChannels, List<SortOrder> sortOrders)
    {
        PageWithPositionComparator comparator;
        try {
            Class<? extends PageWithPositionComparator> pageWithPositionsComparatorClass = generatePageWithPositionComparatorClass(sortTypes, sortChannels, sortOrders);
            comparator = pageWithPositionsComparatorClass.getConstructor().newInstance();
        }
        catch (Throwable t) {
            log.error(t, "Error compiling comparator for channels %s with order %s", sortChannels, sortOrders);
            comparator = new SimplePageWithPositionComparator(sortTypes, sortChannels, sortOrders, typeOperators);
        }
        return comparator;
    }

    private Class<? extends PageWithPositionComparator> generatePageWithPositionComparatorClass(List<Type> sortTypes, List<Integer> sortChannels, List<SortOrder> sortOrders)
    {
        ClassDefinition classDefinition = ClassDefinition.define(ClassDesc.of(OrderingCompiler.class.getPackageName() + ".GeneratedPageWithPositionComparator"))
                .access(PUBLIC, FINAL)
                .addInterface(PageWithPositionComparator.class);

        classDefinition.defaultConstructor().access(PUBLIC);

        generateMergeSortCompareTo(classDefinition, sortTypes, sortChannels, sortOrders);

        return HIDDEN_CLASS_DEFINER.defineClass(classDefinition.build())
                .lookupClass()
                .asSubclass(PageWithPositionComparator.class);
    }

    private void generateMergeSortCompareTo(ClassDefinition classDefinition, List<Type> sortTypes, List<Integer> sortChannels, List<SortOrder> sortOrders)
    {
        checkArgument(sortTypes.size() == sortChannels.size(), "sortTypes and sortChannels must be the same size");
        checkArgument(sortTypes.size() == sortOrders.size(), "sortTypes and sortOrders must be the same size");

        Parameter leftPage = arg("leftPage", Page.class);
        Parameter leftPosition = arg("leftPosition", int.class);
        Parameter rightPage = arg("rightPage", Page.class);
        Parameter rightPosition = arg("rightPosition", int.class);
        MethodDefinition compareToMethod = classDefinition.method("compareTo", int.class, leftPage, leftPosition, rightPage, rightPosition)
                .access(PUBLIC);
        CodeBlock.Builder body = compareToMethod.body();

        if (sortChannels.size() <= MAX_SORT_KEYS_PER_METHOD) {
            generatePageComparisons(
                    body,
                    leftPage,
                    leftPosition,
                    rightPage,
                    rightPosition,
                    sortTypes,
                    sortChannels,
                    sortOrders,
                    0,
                    sortChannels.size());
        }
        else {
            for (int start = 0; start < sortChannels.size(); start += MAX_SORT_KEYS_PER_METHOD) {
                int end = Math.min(start + MAX_SORT_KEYS_PER_METHOD, sortChannels.size());
                Parameter helperLeftPage = arg("leftPage", Page.class);
                Parameter helperLeftPosition = arg("leftPosition", int.class);
                Parameter helperRightPage = arg("rightPage", Page.class);
                Parameter helperRightPosition = arg("rightPosition", int.class);
                MethodDefinition helper = classDefinition.method(
                                "compareTo$" + start,
                                int.class,
                                helperLeftPage,
                                helperLeftPosition,
                                helperRightPage,
                                helperRightPosition)
                        .access(PRIVATE);
                generatePageComparisons(
                        helper.body(),
                        helperLeftPage,
                        helperLeftPosition,
                        helperRightPage,
                        helperRightPosition,
                        sortTypes,
                        sortChannels,
                        sortOrders,
                        start,
                        end);
                helper.body().ret(constantInt(0));

                appendComparison(body, compareToMethod.thisVariable().invokeSpecial(
                        classDefinition.type(),
                        helper.name(),
                        helper.methodType(),
                        leftPage,
                        leftPosition,
                        rightPage,
                        rightPosition));
            }
        }

        // values are equal
        body.ret(constantInt(0));
    }

    private void generatePageComparisons(
            CodeBlock.Builder body,
            BytecodeExpression leftPage,
            BytecodeExpression leftPosition,
            BytecodeExpression rightPage,
            BytecodeExpression rightPosition,
            List<Type> sortTypes,
            List<Integer> sortChannels,
            List<SortOrder> sortOrders,
            int start,
            int end)
    {
        for (int i = start; i < end; i++) {
            int sortChannel = sortChannels.get(i);
            SortOrder sortOrder = sortOrders.get(i);
            Type sortType = sortTypes.get(i);
            MethodHandle compareBlockValue = getBlockPositionOrderingOperator(sortOrder, sortType);

            BytecodeExpression leftBlock = leftPage
                    .invoke("getBlock", Block.class, constantInt(sortChannel));

            BytecodeExpression rightBlock = rightPage
                    .invoke("getBlock", Block.class, constantInt(sortChannel));

            appendComparison(body, boundMethodHandle(compareBlockValue).invoke(
                    leftBlock,
                    leftPosition,
                    rightBlock,
                    rightPosition));
        }
    }

    private static void appendComparison(CodeBlock.Builder body, BytecodeExpression comparisonExpression)
    {
        CodeBlock.Builder comparisonBlock = blockBuilder();
        Variable comparison = comparisonBlock.declare("comparison", comparisonExpression);
        comparisonBlock.append(IfStatement.builder()
                .condition(comparison.notEqual(constantInt(0)))
                .then(block(comparison.ret()))
                .build());
        body.append(comparisonBlock.build());
    }

    private static final class PagesIndexComparatorCacheKey
    {
        private final List<Type> sortTypes;
        private final List<Integer> sortChannels;
        private final List<SortOrder> sortOrders;

        private PagesIndexComparatorCacheKey(List<Type> sortTypes, List<Integer> sortChannels, List<SortOrder> sortOrders)
        {
            this.sortTypes = ImmutableList.copyOf(sortTypes);
            this.sortChannels = ImmutableList.copyOf(sortChannels);
            this.sortOrders = ImmutableList.copyOf(sortOrders);
            checkArgument(sortTypes.size() == sortChannels.size(), "sortTypes and sortChannels must be the same size");
            checkArgument(sortTypes.size() == sortOrders.size(), "sortTypes and sortOrders must be the same size");
        }

        public List<Type> getSortTypes()
        {
            return sortTypes;
        }

        public List<Integer> getSortChannels()
        {
            return sortChannels;
        }

        public List<SortOrder> getSortOrders()
        {
            return sortOrders;
        }

        @Override
        public int hashCode()
        {
            return Objects.hash(sortTypes, sortChannels, sortOrders);
        }

        @Override
        public boolean equals(Object obj)
        {
            if (this == obj) {
                return true;
            }
            if (obj == null || getClass() != obj.getClass()) {
                return false;
            }
            PagesIndexComparatorCacheKey other = (PagesIndexComparatorCacheKey) obj;
            return Objects.equals(this.sortTypes, other.sortTypes) &&
                    Objects.equals(this.sortChannels, other.sortChannels) &&
                    Objects.equals(this.sortOrders, other.sortOrders);
        }
    }
}
