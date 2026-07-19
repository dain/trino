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
import java.util.concurrent.TimeUnit;

import static io.trino.jmh.Benchmarks.benchmark;
import static io.trino.sql.gen.VarArgsToArrayAdapterGenerator.generateVarArgsToArrayAdapter;
import static io.trino.util.Reflection.methodHandle;
import static java.lang.Math.toIntExact;

@State(Scope.Thread)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(2)
@Warmup(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@BenchmarkMode(Mode.AverageTime)
public class BenchmarkVarArgsToArrayAdapterGenerator
{
    private static final MethodHandle LONG_FUNCTION = methodHandle(BenchmarkVarArgsToArrayAdapterGenerator.class, "sum", Object.class, long[].class);
    private static final MethodHandle REFERENCE_FUNCTION = methodHandle(BenchmarkVarArgsToArrayAdapterGenerator.class, "countReferences", Object.class, Object[].class);
    private static final MethodHandle STATE_FACTORY = methodHandle(BenchmarkVarArgsToArrayAdapterGenerator.class, "createState");

    @Param({"LONG_0", "LONG_1", "LONG_8", "LONG_126", "REFERENCE_253"})
    private String shape = "LONG_8";

    private VarArgsToArrayAdapterGenerator.MethodHandleAndConstructor generated;
    private VarArgsToArrayAdapterGenerator.VarArgsToArrayAdapterState state;
    private MethodHandle spreader;
    private long[] longInputs;
    private Object[] referenceInputs;
    private Object firstReference;
    private Object secondReference;
    private boolean referenceShape;
    private int arity;
    private long invocation;

    @Setup
    public void setup()
            throws Throwable
    {
        referenceShape = shape.startsWith("REFERENCE_");
        arity = Integer.parseInt(shape.substring(shape.indexOf('_') + 1));
        generated = generate();
        state = (VarArgsToArrayAdapterGenerator.VarArgsToArrayAdapterState) generated.getConstructor().invokeWithArguments();
        if (referenceShape) {
            spreader = generated.getMethodHandle().asSpreader(1, Object[].class, arity);
            referenceInputs = new Object[arity];
            firstReference = new Object();
            secondReference = new Object();
            for (int index = 0; index < arity; index++) {
                referenceInputs[index] = firstReference;
            }
            return;
        }

        spreader = generated.getMethodHandle().asSpreader(1, long[].class, arity);
        longInputs = new long[arity];
        for (int index = 0; index < arity; index++) {
            longInputs[index] = index;
        }
    }

    @Benchmark
    public VarArgsToArrayAdapterGenerator.MethodHandleAndConstructor generateDefine()
    {
        return generate();
    }

    @Benchmark
    public Object construct()
            throws Throwable
    {
        return generated.getConstructor().invokeWithArguments();
    }

    @Benchmark
    public int hotInvoke()
            throws Throwable
    {
        if (referenceShape) {
            referenceInputs[(int) (invocation++ % arity)] = ((invocation & 1) == 0) ? firstReference : secondReference;
            return (int) spreader.invokeExact(state, referenceInputs);
        }
        if (arity > 0) {
            longInputs[(int) (invocation % arity)] = ++invocation;
        }
        return toIntExact((long) spreader.invokeExact(state, longInputs));
    }

    private VarArgsToArrayAdapterGenerator.MethodHandleAndConstructor generate()
    {
        if (referenceShape) {
            return generateVarArgsToArrayAdapter(int.class, Object.class, arity, REFERENCE_FUNCTION, STATE_FACTORY);
        }
        return generateVarArgsToArrayAdapter(long.class, long.class, arity, LONG_FUNCTION, STATE_FACTORY);
    }

    public static Object createState()
    {
        return new Object();
    }

    public static long sum(Object state, long[] values)
    {
        long sum = 0;
        for (long value : values) {
            sum += value;
        }
        return sum;
    }

    public static int countReferences(Object state, Object[] values)
    {
        int count = 0;
        for (Object value : values) {
            if (value != null) {
                count++;
            }
        }
        return count;
    }

    @Test
    public void benchmarkSmokeTest()
            throws Throwable
    {
        setup();
        generateDefine();
        construct();
        hotInvoke();
    }

    public static void main()
            throws Exception
    {
        benchmark(BenchmarkVarArgsToArrayAdapterGenerator.class).run();
    }
}
