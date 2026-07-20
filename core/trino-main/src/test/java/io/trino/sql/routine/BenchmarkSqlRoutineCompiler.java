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

import io.trino.jmh.Benchmarks;
import io.trino.sql.routine.ir.IrRoutine;
import io.trino.util.Reflection;
import org.junit.jupiter.api.Test;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.lang.invoke.MethodHandle;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import static com.google.common.collect.MoreCollectors.onlyElement;
import static io.trino.sql.routine.SqlRoutineCompilerTestUtils.SESSION;
import static io.trino.sql.routine.SqlRoutineCompilerTestUtils.compiler;
import static io.trino.sql.routine.SqlRoutineCompilerTestUtils.incrementRoutine;
import static io.trino.sql.routine.SqlRoutineCompilerTestUtils.inputIncrementRoutine;
import static io.trino.sql.routine.SqlRoutineCompilerTestUtils.lambdaCachedRoutine;
import static io.trino.type.CharVarcharCoercion.SQL_STANDARD;
import static io.trino.util.Reflection.constructorMethodHandle;

@State(Scope.Thread)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@BenchmarkMode(Mode.AverageTime)
@Fork(2)
@Warmup(iterations = 10)
@Measurement(iterations = 10)
public class BenchmarkSqlRoutineCompiler
{
    @Param({"simple", "control64", "controlInput32", "controlInput48", "controlInput64", "lambdaCached"})
    private String shape;

    private IrRoutine routine;
    private SqlRoutineCompiler routineCompiler;
    private Class<?> generatedClass;
    private MethodHandle constructor;
    private MethodHandle execution;
    private boolean inputExecution;
    private long input;

    @Setup
    public void setup()
            throws Throwable
    {
        routine = switch (shape) {
            case "simple" -> incrementRoutine(1);
            case "control64" -> incrementRoutine(64);
            case "controlInput32" -> inputIncrementRoutine(32);
            case "controlInput48" -> inputIncrementRoutine(48);
            case "controlInput64" -> inputIncrementRoutine(64);
            case "lambdaCached" -> lambdaCachedRoutine();
            default -> throw new IllegalArgumentException(shape);
        };
        routineCompiler = compiler();
        generatedClass = routineCompiler.compileClass(SQL_STANDARD, routine);
        constructor = constructorMethodHandle(generatedClass);
        MethodHandle run = Reflection.methodHandle(Arrays.stream(generatedClass.getMethods())
                .filter(method -> method.getName().equals("run"))
                .collect(onlyElement()));
        Object instance = constructor.invoke();
        execution = run.bindTo(instance).bindTo(SESSION.toConnectorSession());
        inputExecution = shape.startsWith("controlInput") || shape.equals("lambdaCached");
        input = 1_000;
    }

    @Benchmark
    public Class<?> generateDefine()
    {
        return routineCompiler.compileClass(SQL_STANDARD, routine);
    }

    @Benchmark
    public Object construct()
            throws Throwable
    {
        return constructor.invoke();
    }

    @Benchmark
    public Object execution()
            throws Throwable
    {
        if (inputExecution) {
            return execution.invoke(input++);
        }
        return execution.invoke();
    }

    @Test
    void testBenchmark()
            throws Throwable
    {
        for (String shape : new String[] {"simple", "control64", "controlInput32", "controlInput48", "controlInput64", "lambdaCached"}) {
            this.shape = shape;
            setup();
            generateDefine();
            construct();
            execution();
        }
    }

    public static void main(String[] args)
            throws Exception
    {
        Benchmarks.benchmark(BenchmarkSqlRoutineCompiler.class).run();
    }
}
