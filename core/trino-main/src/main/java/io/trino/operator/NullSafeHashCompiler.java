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

import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.google.inject.Inject;
import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.ForLoop;
import io.airlift.classfile.HiddenClassDefiner;
import io.airlift.classfile.IfStatement;
import io.airlift.classfile.MethodDefinition;
import io.airlift.classfile.Parameter;
import io.airlift.classfile.Variable;
import io.trino.operator.scalar.CombineHashFunction;
import io.trino.spi.block.DictionaryBlock;
import io.trino.spi.block.ValueBlock;
import io.trino.spi.type.Type;
import io.trino.spi.type.TypeOperators;
import org.assertj.core.util.VisibleForTesting;

import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.Objects;

import static io.airlift.classfile.BytecodeExpressions.boundMethodHandle;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantLong;
import static io.airlift.classfile.BytecodeExpressions.invokeStatic;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.CodeBlock.blockBuilder;
import static io.airlift.classfile.Parameter.arg;
import static io.trino.cache.SafeCaches.buildNonEvictableCache;
import static io.trino.spi.function.InvocationConvention.InvocationArgumentConvention.VALUE_BLOCK_POSITION_NOT_NULL;
import static io.trino.spi.function.InvocationConvention.InvocationReturnConvention.FAIL_ON_NULL;
import static io.trino.spi.function.InvocationConvention.simpleConvention;
import static io.trino.spi.type.TypeUtils.NULL_HASH_CODE;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PUBLIC;

public final class NullSafeHashCompiler
{
    private static final HiddenClassDefiner HIDDEN_CLASS_DEFINER = HiddenClassDefiner.builder(MethodHandles.lookup()).build();

    private final LoadingCache<Type, NullSafeHash> nullSafeHashes;

    @Inject
    public NullSafeHashCompiler(TypeOperators typeOperators)
    {
        this.nullSafeHashes = buildNonEvictableCache(
                CacheBuilder.newBuilder()
                        .maximumSize(1000),
                CacheLoader.from(key -> compileNullSafeHash(key, typeOperators)));
    }

    public NullSafeHash compileHash(Type type)
    {
        return nullSafeHashes.getUnchecked(type);
    }

    @VisibleForTesting
    public static NullSafeHash compileNullSafeHash(Type type, TypeOperators typeOperators)
    {
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(NullSafeHashCompiler.class.getPackageName() + ".GeneratedNullSafeHash"))
                .access(PUBLIC, FINAL)
                .addInterface(NullSafeHash.class);

        definition.defaultConstructor().access(PUBLIC);

        MethodHandle hashMethod = typeOperators.getHashCodeOperator(type, simpleConvention(FAIL_ON_NULL, VALUE_BLOCK_POSITION_NOT_NULL));
        generateHashBlock(definition, hashMethod);
        generateHashBlocksBatched("hashBatched", definition, hashMethod, false);
        generateHashBlocksBatched("hashBatchedWithCombine", definition, hashMethod, true);
        generateHashBlocksDictionary("hashBatchedDictionary", definition, hashMethod, false);
        generateHashBlocksDictionary("hashBatchedDictionaryWithCombine", definition, hashMethod, true);

        Class<? extends NullSafeHash> hashClass = HIDDEN_CLASS_DEFINER.defineClass(definition.build())
                .lookupClass()
                .asSubclass(NullSafeHash.class);
        try {
            return hashClass.getConstructor().newInstance();
        }
        catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static void generateHashBlock(ClassDefinition definition, MethodHandle hashMethod)
    {
        Parameter block = arg("block", ValueBlock.class);
        Parameter position = arg("position", int.class);
        MethodDefinition method = definition.method("hash", long.class, block, position)
                .access(PUBLIC);
        CodeBlock.Builder body = method.body();

        Variable hash = body.declare(long.class, "hash");
        body.append(IfStatement.builder()
                .condition(block.invoke("isNull", boolean.class, position))
                .then(block(hash.set(constantLong(NULL_HASH_CODE))))
                .otherwise(block(hash.set(computeHashNonNull(block, position, hashMethod))))
                .build());
        body.ret(hash);
    }

    private static void generateHashBlocksBatched(String methodName, ClassDefinition definition, MethodHandle hashMethod, boolean combineHash)
    {
        Parameter block = arg("block", ValueBlock.class);
        Parameter hashes = arg("hashes", long[].class);
        Parameter offset = arg("offset", int.class);
        Parameter length = arg("length", int.class);

        MethodDefinition method = definition.method(methodName, void.class, block, hashes, offset, length)
                .access(PUBLIC);
        CodeBlock.Builder body = method.body();

        Variable index = body.declare(int.class, "index");
        Variable position = body.declare(int.class, "position");
        Variable mayHaveNull = body.declare(boolean.class, "mayHaveNull");
        Variable hash = body.declare(long.class, "hash");

        body.append(position.set(invokeStatic(
                Objects.class,
                "checkFromToIndex",
                int.class,
                offset,
                offset.add(length),
                block.invoke("getPositionCount", int.class))));
        body.append(invokeStatic(Objects.class, "checkFromIndexSize", int.class, constantInt(0), length, hashes.length()));
        body.append(mayHaveNull.set(block.invoke("mayHaveNull", boolean.class)));
        body.append(ForLoop.builder()
                .initialize(index.set(constantInt(0)))
                .condition(index.lessThan(length))
                .update(index.increment())
                .body(blockBuilder()
                        .append(IfStatement.builder()
                                .condition(mayHaveNull.and(block.invoke("isNull", boolean.class, position)))
                                .then(block(hash.set(constantLong(NULL_HASH_CODE))))
                                .otherwise(block(hash.set(computeHashNonNull(block, position, hashMethod))))
                                .build())
                        .append(setHashExpression(hashes, index, hash, combineHash))
                        .append(position.increment())
                        .build())
                .build());
        body.ret();
    }

    private static void generateHashBlocksDictionary(String methodName, ClassDefinition definition, MethodHandle hashMethod, boolean combineHash)
    {
        Parameter dictionaryBlock = arg("dictionaryBlock", DictionaryBlock.class);
        Parameter hashes = arg("hashes", long[].class);
        Parameter offset = arg("offset", int.class);
        Parameter length = arg("length", int.class);

        MethodDefinition method = definition.method(methodName, void.class, dictionaryBlock, hashes, offset, length)
                .access(PUBLIC);
        CodeBlock.Builder body = method.body();

        Variable position = body.declare(int.class, "position");
        body.append(invokeStatic(
                Objects.class,
                "checkFromToIndex",
                int.class,
                offset,
                offset.add(length),
                dictionaryBlock.invoke("getPositionCount", int.class)));
        body.append(invokeStatic(Objects.class, "checkFromIndexSize", int.class, constantInt(0), length, hashes.length()));

        Variable mayHaveNull = body.declare(boolean.class, "mayHaveNull");
        Variable hash = body.declare(long.class, "hash");
        Variable valueBlock = body.declare("valueBlock", dictionaryBlock.invoke("getUnderlyingValueBlock", ValueBlock.class));
        Variable index = body.declare(int.class, "index");
        Variable rawIds = body.declare("rawIds", dictionaryBlock.invoke("getRawIds", int[].class));
        Variable rawIdsOffset = body.declare("rawIdsOffset", dictionaryBlock.invoke("getRawIdsOffset", int.class));

        body.append(mayHaveNull.set(valueBlock.invoke("mayHaveNull", boolean.class)));
        body.append(ForLoop.builder()
                .initialize(index.set(constantInt(0)))
                .condition(index.lessThan(length))
                .update(index.increment())
                .body(blockBuilder()
                        .append(position.set(rawIds.getElement(rawIdsOffset.add(offset).add(index))))
                        .append(IfStatement.builder()
                                .condition(mayHaveNull.and(valueBlock.invoke("isNull", boolean.class, position)))
                                .then(block(hash.set(constantLong(NULL_HASH_CODE))))
                                .otherwise(block(hash.set(computeHashNonNull(valueBlock, position, hashMethod))))
                                .build())
                        .append(setHashExpression(hashes, index, hash, combineHash))
                        .build())
                .build());
        body.ret();
    }

    private static BytecodeExpression computeHashNonNull(BytecodeExpression block, BytecodeExpression position, MethodHandle hashMethod)
    {
        return boundMethodHandle(hashMethod).invoke(block, position);
    }

    private static BytecodeExpression setHashExpression(Parameter hashes, Variable index, Variable hash, boolean combineHash)
    {
        if (combineHash) {
            return hashes.setElement(index, invokeStatic(CombineHashFunction.class, "getHash", long.class, hashes.getElement(index), hash));
        }
        return hashes.setElement(index, hash);
    }
}
