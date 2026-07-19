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

import io.airlift.classfile.ClassCompiler;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.CompilationPolicy;
import io.airlift.classfile.CompiledUnit;
import io.airlift.classfile.HiddenClassDefiner;
import io.airlift.classfile.IfStatement;
import io.airlift.classfile.MethodDefinition;
import io.airlift.classfile.Parameter;
import io.airlift.classfile.Variable;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandles;
import java.util.function.IntPredicate;

import static io.airlift.classfile.BytecodeExpressions.constantBoolean;
import static io.airlift.classfile.BytecodeExpressions.constantFalse;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.CodeBlock.blockBuilder;
import static io.airlift.classfile.Parameter.arg;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static org.assertj.core.api.Assertions.assertThat;

class TestClassfileJoinScopedConditionSplitting
{
    @Test
    void testScopedEarlyReturnConditionsSplit()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestClassfileJoinScopedConditionSplitting.class)
                .access(PUBLIC, FINAL)
                .addInterface(IntPredicate.class);
        definition.defaultConstructor().access(PUBLIC);

        Parameter input = arg("input", int.class);
        MethodDefinition test = definition.method("test", boolean.class, input).access(PUBLIC);
        for (int index = 0; index < 100; index++) {
            CodeBlock.Builder condition = blockBuilder();
            Variable left = condition.declare("left", input.add(constantInt(index)));
            Variable right = condition.declare("right", input.add(constantInt(index)));
            condition.append(IfStatement.builder()
                    .condition(left.notEqual(right))
                    .then(block(constantFalse().ret()))
                    .build());
            test.body().append(condition.build());
        }
        test.body().ret(input.greaterThanOrEqual(constantInt(0)));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(CompilationPolicy.builder()
                        .targetMethodCodeLimit(100)
                        .hardMethodCodeLimit(1_000)
                        .build())
                .compileUnit(definition.build());
        IntPredicate predicate = definer.defineUnit(unit)
                .primaryClass(IntPredicate.class)
                .getConstructor()
                .newInstance();

        assertThat(predicate.test(1)).isTrue();
        assertThat(predicate.test(-1)).isFalse();
    }

    @Test
    void testScopedEarlyTrueConditionsSplit()
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestClassfileJoinScopedConditionSplitting.class)
                .access(PUBLIC, FINAL)
                .addInterface(IntPredicate.class);
        definition.defaultConstructor().access(PUBLIC);

        Parameter input = arg("input", int.class);
        MethodDefinition test = definition.method("test", boolean.class, input).access(PUBLIC);
        for (int index = 0; index < 100; index++) {
            test.body().append(block(IfStatement.builder()
                    .condition(input.equal(constantInt(index)))
                    .then(block(constantBoolean(true).ret()))
                    .build()));
        }
        test.body().ret(constantFalse());

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(CompilationPolicy.builder()
                        .targetMethodCodeLimit(100)
                        .hardMethodCodeLimit(1_000)
                        .build())
                .compileUnit(definition.build());
        IntPredicate predicate = definer.defineUnit(unit)
                .primaryClass(IntPredicate.class)
                .getConstructor()
                .newInstance();

        assertThat(predicate.test(37)).isTrue();
        assertThat(predicate.test(-1)).isFalse();
    }
}
