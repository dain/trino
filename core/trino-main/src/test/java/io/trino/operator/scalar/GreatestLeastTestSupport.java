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

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;

import static java.lang.invoke.MethodType.methodType;
import static java.util.Objects.requireNonNull;

public final class GreatestLeastTestSupport
{
    private static final Method GENERATE;

    static {
        try {
            GENERATE = AbstractGreatestLeast.class.getDeclaredMethod("generate", String.class, List.class, MethodHandle.class);
            GENERATE.setAccessible(true);
        }
        catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private GreatestLeastTestSupport() {}

    public static GeneratedFunction generate(boolean min, int arity, Class<?> javaType, MethodHandle comparison)
    {
        MethodHandle method = generateMethodHandle(min, arity, javaType, comparison);
        Class<?> generatedClass = MethodHandles.lookup().revealDirect(method).getDeclaringClass();
        return new GeneratedFunction(min, method, method.asSpreader(Object[].class, arity), generatedClass);
    }

    public static MethodHandle generateMethodHandle(boolean min, int arity, Class<?> javaType, MethodHandle comparison)
    {
        requireNonNull(javaType, "javaType is null");
        requireNonNull(comparison, "comparison is null");
        try {
            AbstractGreatestLeast function = min ? Least.LEAST : Greatest.GREATEST;
            return (MethodHandle) GENERATE.invoke(function, min ? "least" : "greatest", Collections.nCopies(arity, javaType), comparison);
        }
        catch (ReflectiveOperationException e) {
            if (e.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (e.getCause() instanceof Error error) {
                throw error;
            }
            throw new RuntimeException(e.getCause() == null ? e : e.getCause());
        }
    }

    public static MethodHandle longComparison(boolean min)
    {
        try {
            String methodName = min ? "lessThan" : "greaterThan";
            return MethodHandles.lookup().findStatic(GreatestLeastTestSupport.class, methodName, methodType(boolean.class, Long.class, Long.class));
        }
        catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static boolean lessThan(Long left, Long right)
    {
        return left < right;
    }

    private static boolean greaterThan(Long left, Long right)
    {
        return left > right;
    }

    public record GeneratedFunction(boolean min, MethodHandle method, MethodHandle spreader, Class<?> generatedClass)
    {
        public GeneratedFunction
        {
            requireNonNull(method, "method is null");
            requireNonNull(spreader, "spreader is null");
            requireNonNull(generatedClass, "generatedClass is null");
        }

        public Object execute(Object[] arguments)
                throws Throwable
        {
            return spreader.invoke(arguments);
        }
    }
}
