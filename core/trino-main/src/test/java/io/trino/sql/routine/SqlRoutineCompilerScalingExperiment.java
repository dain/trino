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
package io.trino.sql.routine;

import io.airlift.classfile.CompiledUnit;
import io.airlift.classfile.DefinedUnit;
import io.trino.util.Reflection;

import java.lang.invoke.MethodHandle;
import java.util.Arrays;

import static com.google.common.collect.MoreCollectors.onlyElement;
import static io.trino.sql.routine.SqlRoutineCompilerTestUtils.SESSION;
import static io.trino.sql.routine.SqlRoutineCompilerTestUtils.compiler;
import static io.trino.sql.routine.SqlRoutineCompilerTestUtils.incrementRoutine;
import static io.trino.type.CharVarcharCoercion.SQL_STANDARD;
import static io.trino.util.Reflection.constructorMethodHandle;

public final class SqlRoutineCompilerScalingExperiment
{
    private SqlRoutineCompilerScalingExperiment() {}

    public static void main(String[] args)
            throws Throwable
    {
        int[] sizes = args.length == 0
                ? new int[] {1, 8, 64, 256, 512, 1024, 2048}
                : Arrays.stream(args).mapToInt(Integer::parseInt).toArray();
        for (int statements : sizes) {
            run(statements);
        }
    }

    private static void run(int statements)
            throws Throwable
    {
        long start = System.nanoTime();
        SqlRoutineCompiler compiler = compiler();
        CompiledUnit unit;
        try {
            unit = compiler.compileUnit(SQL_STANDARD, incrementRoutine(statements));
        }
        catch (Throwable throwable) {
            throw new AssertionError("statements=" + statements + " stage=COMPILE", throwable);
        }
        long compiled = System.nanoTime();

        DefinedUnit definedUnit;
        try {
            definedUnit = compiler.defineUnit(unit);
        }
        catch (Throwable throwable) {
            throw new AssertionError("statements=" + statements + " stage=DEFINE", throwable);
        }
        long defined = System.nanoTime();
        Class<?> generatedClass = definedUnit.primaryClass();

        Object instance;
        try {
            instance = constructorMethodHandle(generatedClass).invoke();
        }
        catch (Throwable throwable) {
            throw new AssertionError("statements=" + statements + " stage=CONSTRUCT", throwable);
        }
        long constructed = System.nanoTime();

        try {
            MethodHandle handle = Reflection.methodHandle(Arrays.stream(generatedClass.getMethods())
                            .filter(method -> method.getName().equals("run"))
                            .collect(onlyElement()))
                    .bindTo(instance)
                    .bindTo(SESSION.toConnectorSession());
            Object result = handle.invoke();
            if (!result.equals((long) statements)) {
                throw new AssertionError("expected=" + statements + " actual=" + result);
            }
        }
        catch (Throwable throwable) {
            throw new AssertionError("statements=" + statements + " stage=FIRST_EXECUTION", throwable);
        }
        long executed = System.nanoTime();

        System.out.printf(
                "statements=%d compile_ms=%.3f define_ms=%.3f construct_ms=%.3f first_execution_ms=%.3f physical_classes=%d warnings=%d%n",
                statements,
                (compiled - start) / 1_000_000.0,
                (defined - compiled) / 1_000_000.0,
                (constructed - defined) / 1_000_000.0,
                (executed - constructed) / 1_000_000.0,
                unit.report().classes().size(),
                unit.report().warnings().size());
        unit.report().classes().forEach(classInfo -> {
            System.out.println("  class=%s classfile_bytes=%d".formatted(classInfo.type().displayName(), classInfo.classfileBytes()));
            classInfo.methods().stream()
                    .filter(method -> method.codeBytes() > 1)
                    .forEach(method -> System.out.println(
                            "    method=%s code_bytes=%d max_stack=%d max_locals=%d".formatted(
                                    method.name(),
                                    method.codeBytes(),
                                    method.maxStack(),
                                    method.maxLocals())));
        });
        unit.report().warnings().forEach(warning -> System.out.println(
                "  warning=%s location=%s message=%s".formatted(
                        warning.category(),
                        warning.location(),
                        warning.message())));
    }
}
