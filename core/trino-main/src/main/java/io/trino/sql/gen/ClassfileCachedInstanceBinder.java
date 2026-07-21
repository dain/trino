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

import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.FieldDefinition;
import io.airlift.classfile.Variable;

import java.lang.invoke.MethodHandle;
import java.util.LinkedHashMap;
import java.util.Map;

import static com.google.common.base.Preconditions.checkState;
import static io.airlift.classfile.BytecodeExpressions.boundMethodHandle;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.util.Objects.requireNonNull;

public final class ClassfileCachedInstanceBinder
{
    private final ClassDefinition definition;
    private final Map<FieldDefinition, MethodHandle> initializers = new LinkedHashMap<>();
    private final Map<LambdaCacheKey, LambdaCacheFields> lambdaCaches = new LinkedHashMap<>();
    private int nextId;
    private boolean frozen;

    public ClassfileCachedInstanceBinder(ClassDefinition definition)
    {
        this.definition = requireNonNull(definition, "definition is null");
    }

    FieldDefinition getCachedInstance(MethodHandle factory)
    {
        checkState(!frozen, "Cached instance requested after constructor initialization was generated");
        var accessibleType = ClassfileExpressionUtils.accessibleType(factory.type());
        if (!factory.type().equals(accessibleType)) {
            factory = factory.asType(accessibleType);
        }
        Class<?> fieldType = accessibleType.returnType();
        FieldDefinition field = definition.field("__cachedInstance" + nextId + "_instance", fieldType).access(PRIVATE, FINAL).build();
        initializers.put(field, factory);
        nextId++;
        return field;
    }

    LambdaCacheFields getCaptureFreeLambdaFields(String methodName, Class<?> lambdaInterface)
    {
        checkState(!frozen, "Lambda cache requested after constructor initialization was generated");
        return lambdaCaches.computeIfAbsent(new LambdaCacheKey(methodName, lambdaInterface), _ -> {
            int id = lambdaCaches.size();
            FieldDefinition instanceField = definition.field(methodName + "_lambda" + id + "_instance", lambdaInterface).access(PRIVATE).build();
            FieldDefinition sessionField = definition.field(methodName + "_lambda" + id + "_session", io.trino.spi.connector.ConnectorSession.class).access(PRIVATE).build();
            return new LambdaCacheFields(instanceField, sessionField);
        });
    }

    public void generateInitializations(Variable thisVariable, CodeBlock.Builder body)
    {
        checkState(!frozen, "Cached instance initializations already generated");
        initializers.forEach((field, factory) -> body.append(thisVariable.setField(field, boundMethodHandle(factory).invoke())));
        frozen = true;
    }

    private record LambdaCacheKey(String methodName, Class<?> lambdaInterface) {}

    record LambdaCacheFields(FieldDefinition instanceField, FieldDefinition sessionField) {}
}
