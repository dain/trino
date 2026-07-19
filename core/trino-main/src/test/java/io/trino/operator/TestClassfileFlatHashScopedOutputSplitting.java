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

import io.airlift.classfile.ClassCompiler;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.CompilationPolicy;
import io.airlift.classfile.CompiledUnit;
import io.airlift.classfile.DefinedUnit;
import io.airlift.classfile.HiddenClassDefiner;
import io.airlift.classfile.IfStatement;
import io.airlift.classfile.MethodDefinition;
import io.airlift.classfile.Parameter;
import io.airlift.classfile.Variable;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandles;
import java.util.function.IntUnaryOperator;

import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.CodeBlock.block;
import static io.airlift.classfile.CodeBlock.blockBuilder;
import static io.airlift.classfile.Parameter.arg;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static org.assertj.core.api.Assertions.assertThat;

class TestClassfileFlatHashScopedOutputSplitting
{
    @Test
    void testScopedBlocksWithOneOutputSplit()
            throws ReflectiveOperationException
    {
        assertScopedBlocksSplit(false);
    }

    @Test
    void testScopedBlocksWithTwoOutputsSplit()
            throws ReflectiveOperationException
    {
        assertScopedBlocksSplit(true);
    }

    private static void assertScopedBlocksSplit(boolean twoOutputs)
            throws ReflectiveOperationException
    {
        ClassDefinition definition = ClassDefinition.define(TestClassfileFlatHashScopedOutputSplitting.class)
                .access(PUBLIC, FINAL)
                .addInterface(IntUnaryOperator.class);
        definition.defaultConstructor().access(PUBLIC);

        Parameter input = arg("input", int.class);
        MethodDefinition apply = definition.method("applyAsInt", int.class, input).access(PUBLIC);
        Variable result = apply.body().declare("result", input);
        Variable offset = apply.body().declare("offset", constantInt(0));
        for (int index = 0; index < 100; index++) {
            CodeBlock.Builder field = blockBuilder()
                    .append(IfStatement.builder()
                            .condition(input.greaterThanOrEqual(constantInt(0)))
                            .then(block(result.set(result.add(constantInt(1)))))
                            .build());
            if (twoOutputs) {
                field.append(offset.set(offset.add(constantInt(1))));
            }
            apply.body().append(field.build());
        }
        apply.body().ret(result.add(offset));

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(CompilationPolicy.builder()
                        .targetMethodCodeLimit(100)
                        .hardMethodCodeLimit(1_000)
                        .build())
                .compileUnit(definition.build());
        DefinedUnit definedUnit = definer.defineUnit(unit);
        IntUnaryOperator operator = definedUnit.primaryClass(IntUnaryOperator.class)
                .getConstructor()
                .newInstance();

        assertThat(operator.applyAsInt(0)).isEqualTo(twoOutputs ? 200 : 100);
        assertThat(operator.applyAsInt(-1)).isEqualTo(twoOutputs ? 99 : -1);
    }
}
