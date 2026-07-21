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

import io.airlift.classfile.ClassCompiler;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CompilationPolicy;
import io.airlift.classfile.CompiledClass;
import io.airlift.classfile.FieldDefinition;
import io.airlift.classfile.HiddenClassDefiner;
import io.airlift.classfile.MethodDefinition;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandles;

import static io.airlift.classfile.BytecodeExpressions.constantLong;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static org.assertj.core.api.Assertions.assertThatCode;

class TestClassfileHiddenClassSplitting
{
    @Test
    void testSameClassHelperInHiddenClass()
    {
        ClassDefinition definition = ClassDefinition.define(TestClassfileHiddenClassSplitting.class)
                .access(PUBLIC, FINAL)
                .addInterface(Runnable.class);
        definition.defaultConstructor().access(PUBLIC);

        FieldDefinition field = definition.field("field", long.class).access(PRIVATE).build();
        MethodDefinition run = definition.method("run", void.class).access(PUBLIC);
        for (int i = 0; i < 1_000; i++) {
            run.body().append(run.thisVariable().getField(field).add(constantLong(i)).pop());
        }
        run.body().ret();

        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledClass compiledClass = ClassCompiler.forTarget(definer.compilationTarget())
                .policy(CompilationPolicy.builder()
                        .targetMethodCodeLimit(100)
                        .build())
                .compileClass(definition.build());

        assertThatCode(() -> definer.defineCompiledClass(compiledClass))
                .doesNotThrowAnyException();
    }
}
