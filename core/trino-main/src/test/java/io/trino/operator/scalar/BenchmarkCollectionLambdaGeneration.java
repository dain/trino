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
package io.trino.operator.scalar;

import io.trino.jmh.Benchmarks;
import io.trino.operator.scalar.CollectionLambdaTestSupport.Family;
import io.trino.operator.scalar.CollectionLambdaTestSupport.GeneratedFunction;
import io.trino.operator.scalar.CollectionLambdaTestSupport.GeneratedSpecialization;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.util.concurrent.TimeUnit;

import static io.trino.operator.scalar.CollectionLambdaTestSupport.generate;
import static io.trino.operator.scalar.CollectionLambdaTestSupport.specialize;

@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(2)
@Warmup(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@BenchmarkMode(Mode.AverageTime)
public class BenchmarkCollectionLambdaGeneration
{
    @Benchmark
    public GeneratedSpecialization generateDefine(GenerationData data)
    {
        return specialize(data.family);
    }

    @Benchmark
    public Object construct(ExecutionData data)
            throws Throwable
    {
        return data.generated.newState();
    }

    @Benchmark
    public Object firstExecution(FirstExecutionData data)
            throws Throwable
    {
        return data.generated.execute(data.state, data.function);
    }

    @Benchmark
    public Object hotExecution(ExecutionData data)
            throws Throwable
    {
        return data.generated.execute(data.state, data.function);
    }

    @State(Scope.Thread)
    public static class GenerationData
    {
        @Param
        public Family family;
    }

    @State(Scope.Thread)
    public static class InputData
            extends GenerationData
    {
        @Param({"8", "512"})
        public int size;
    }

    @State(Scope.Thread)
    public static class ExecutionData
            extends InputData
    {
        private GeneratedFunction generated;
        private Object state;
        private Object function;

        @Setup
        public void setup()
                throws Throwable
        {
            generated = generate(family, size);
            state = generated.newState();
            function = generated.identityFunction();
            generated.execute(state, function);
        }
    }

    @State(Scope.Thread)
    public static class FirstExecutionData
            extends InputData
    {
        private GeneratedFunction generated;
        private Object state;
        private Object function;

        @Setup(Level.Invocation)
        public void setup()
                throws Throwable
        {
            generated = generate(family, size);
            state = generated.newState();
            function = generated.identityFunction();
        }
    }

    public static void main(String[] args)
            throws Exception
    {
        Benchmarks.benchmark(BenchmarkCollectionLambdaGeneration.class).run();
    }
}
