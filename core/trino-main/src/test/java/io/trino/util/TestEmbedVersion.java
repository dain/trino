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

import io.airlift.bytecode.DynamicClassLoader;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestEmbedVersion
{
    private static final String VERSION = "123-some-test-version";

    @Test
    void testRunnableLifecycleAndGeneratedTopology()
    {
        EmbedVersion embedVersion = atStage("GENERATE_DEFINE", () -> new EmbedVersion(VERSION));
        AtomicInteger counter = new AtomicInteger();
        AtomicReference<StackWalker.StackFrame> frame = new AtomicReference<>();
        String threadName = Thread.currentThread().getName();
        Runnable wrapped = atStage("CONSTRUCT", () -> embedVersion.embedVersion((Runnable) () -> {
            counter.incrementAndGet();
            frame.set(generatedFrame("run"));
            assertThat(Thread.currentThread().getName()).isEqualTo(threadName);
        }));

        assertGeneratedClass(wrapped.getClass(), VERSION, Runnable.class);
        atStage("FIRST_EXECUTION", () -> {
            wrapped.run();
            return null;
        });
        atStage("SECOND_EXECUTION", () -> {
            wrapped.run();
            return null;
        });
        assertThat(counter).hasValue(2);
        assertThat(frame.get().getClassName()).isEqualTo(wrapped.getClass().getName());
        assertThat(frame.get().getMethodName()).isEqualTo("run");

        Runnable second = embedVersion.embedVersion((Runnable) () -> {});
        assertThat(second).isNotSameAs(wrapped);
        assertThat(second.getClass()).isSameAs(wrapped.getClass());
        assertThat(wrapped.toString()).startsWith(wrapped.getClass().getName() + "@");
    }

    @Test
    void testCallableLifecycleAndResults()
            throws Exception
    {
        EmbedVersion embedVersion = new EmbedVersion(VERSION);
        AtomicInteger counter = new AtomicInteger();
        AtomicReference<StackWalker.StackFrame> frame = new AtomicReference<>();
        Callable<String> wrapped = embedVersion.embedVersion(() -> {
            frame.set(generatedFrame("call"));
            return counter.getAndIncrement() == 0 ? "first" : null;
        });

        assertGeneratedClass(wrapped.getClass(), VERSION, Callable.class);
        assertThat(wrapped.call()).isEqualTo("first");
        assertThat(wrapped.call()).isNull();
        assertThat(frame.get().getClassName()).isEqualTo(wrapped.getClass().getName());
        assertThat(frame.get().getMethodName()).isEqualTo("call");
    }

    @Test
    void testExceptionIdentityAndStackFrames()
    {
        EmbedVersion embedVersion = new EmbedVersion(VERSION);
        AtomicReference<RuntimeException> runtimeException = new AtomicReference<>();
        AtomicReference<Error> error = new AtomicReference<>();
        AtomicReference<IOException> checkedException = new AtomicReference<>();

        assertThatThrownBy(() -> embedVersion.embedVersion((Runnable) () -> {
            runtimeException.set(new RuntimeException("runtime"));
            throw runtimeException.get();
        }).run())
                .isSameAs(runtimeException.get())
                .hasStackTraceContaining("at io.trino.$gen.Trino_123_some_test_version___");
        assertThatThrownBy(() -> embedVersion.embedVersion((Runnable) () -> {
            error.set(new AssertionError("error"));
            throw error.get();
        }).run())
                .isSameAs(error.get())
                .hasStackTraceContaining("at io.trino.$gen.Trino_123_some_test_version___");
        assertThatThrownBy(() -> embedVersion.embedVersion((Callable<String>) () -> {
            checkedException.set(new IOException("checked"));
            throw checkedException.get();
        }).call())
                .isSameAs(checkedException.get())
                .hasStackTraceContaining("at io.trino.$gen.Trino_123_some_test_version___");
    }

    @Test
    void testInputContractsAndVersionEncoding()
    {
        EmbedVersion embedVersion = new EmbedVersion("a-b.c+d /?");
        Runnable wrapped = embedVersion.embedVersion((Runnable) () -> {});
        assertThat(wrapped.getClass().getName()).startsWith("io.trino.$gen.Trino_a_b_c_d_____");

        assertThatThrownBy(() -> embedVersion.embedVersion((Runnable) null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("runnable is null");
        assertThatThrownBy(() -> embedVersion.embedVersion((Callable<Object>) null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("callable is null");

        assertThat(new EmbedVersion((String) null).embedVersion((Runnable) () -> {}).getClass().getName())
                .startsWith("io.trino.$gen.Trino_null___");
        assertThat(new EmbedVersion("").embedVersion((Runnable) () -> {}).getClass().getName())
                .startsWith("io.trino.$gen.Trino____");

        Class<?> longVersionClass = new EmbedVersion("v".repeat(70_000)).embedVersion((Runnable) () -> {}).getClass();
        assertThat(longVersionClass.getName()).startsWith("io.trino.$gen.Trino_vvvv");
        assertThat(longVersionClass.getName()).hasSizeLessThanOrEqualTo(57_343);
    }

    @Test
    void testDuplicateGenerationUsesCachedClass()
    {
        EmbedVersion firstEmbedder = new EmbedVersion(VERSION);
        EmbedVersion secondEmbedder = new EmbedVersion(VERSION);
        Runnable first = firstEmbedder.embedVersion((Runnable) () -> {});
        Runnable second = secondEmbedder.embedVersion((Runnable) () -> {});
        assertThat(first.getClass()).isSameAs(second.getClass());
        assertThat(first.getClass().getClassLoader()).isSameAs(second.getClass().getClassLoader());
    }

    @Test
    void testCollidingVersionNamesShareClasses()
    {
        EmbedVersion first = new EmbedVersion("collision-1-0");
        EmbedVersion second = new EmbedVersion("collision-1_0");

        AtomicInteger counter = new AtomicInteger();
        Runnable firstWrapped = first.embedVersion((Runnable) counter::incrementAndGet);
        Runnable secondWrapped = second.embedVersion((Runnable) counter::incrementAndGet);

        assertThat(secondWrapped.getClass()).isSameAs(firstWrapped.getClass());
        firstWrapped.run();
        secondWrapped.run();
        assertThat(counter).hasValue(2);
    }

    private static void assertGeneratedClass(Class<?> generatedClass, String version, Class<?> interfaceType)
    {
        assertThat(generatedClass.isHidden()).isFalse();
        assertThat(generatedClass.getName()).startsWith("io.trino.$gen.Trino_" + version.replace('-', '_') + "___");
        assertThat(generatedClass.getInterfaces()).containsExactly(interfaceType);
        assertThat(generatedClass.getClassLoader()).isInstanceOf(DynamicClassLoader.class);
        assertThat(generatedClass.getClassLoader().getParent()).isSameAs(EmbedVersion.class.getClassLoader());
    }

    private static StackWalker.StackFrame generatedFrame(String methodName)
    {
        return StackWalker.getInstance().walk(frames -> frames
                .filter(frame -> frame.getClassName().startsWith("io.trino.$gen.Trino_"))
                .filter(frame -> frame.getMethodName().equals(methodName))
                .findFirst()
                .orElseThrow());
    }

    private static <T> T atStage(String stage, ThrowingSupplier<T> supplier)
    {
        try {
            return supplier.get();
        }
        catch (Throwable throwable) {
            throw new AssertionError("stage=" + stage, throwable);
        }
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T>
    {
        T get()
                throws Throwable;
    }
}
