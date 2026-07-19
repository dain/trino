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
package io.trino.util;

import io.trino.jmh.Benchmarks;
import org.junit.jupiter.api.Test;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(2)
@Warmup(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@BenchmarkMode(Mode.AverageTime)
public class BenchmarkEmbedVersion
{
    @Benchmark
    public EmbedVersion generateDefine(GenerationData data)
    {
        return new EmbedVersion("benchmark-" + data.next++);
    }

    @Benchmark
    public Runnable constructRunnable(ExecutionData data)
    {
        return data.embedVersion.embedVersion(data.runnableDelegate);
    }

    @Benchmark
    public Callable<Long> constructCallable(ExecutionData data)
    {
        return data.embedVersion.embedVersion(data.callableDelegate);
    }

    @Benchmark
    public void hotRunnable(ExecutionData data)
    {
        data.runnable.run();
    }

    @Benchmark
    public long hotCallable(ExecutionData data)
            throws Exception
    {
        return data.callable.call();
    }

    @State(Scope.Thread)
    public static class GenerationData
    {
        private long next;
    }

    @State(Scope.Thread)
    public static class ExecutionData
    {
        private EmbedVersion embedVersion;
        private Runnable runnableDelegate;
        private Callable<Long> callableDelegate;
        private Runnable runnable;
        private Callable<Long> callable;
        private long value;

        @Setup
        public void setup()
        {
            embedVersion = new EmbedVersion("benchmark-hot");
            runnableDelegate = this::increment;
            callableDelegate = this::increment;
            runnable = embedVersion.embedVersion(runnableDelegate);
            callable = embedVersion.embedVersion(callableDelegate);
        }

        private long increment()
        {
            return ++value;
        }
    }

    @Test
    void testBenchmark()
            throws Exception
    {
        GenerationData generation = new GenerationData();
        assertThat(generateDefine(generation)).isNotNull();

        ExecutionData execution = new ExecutionData();
        execution.setup();
        assertThat(constructRunnable(execution)).isNotNull();
        assertThat(constructCallable(execution)).isNotNull();
        hotRunnable(execution);
        assertThat(hotCallable(execution)).isPositive();
    }

    public static void main(String[] args)
            throws Exception
    {
        Benchmarks.benchmark(BenchmarkEmbedVersion.class).run();
    }
}
