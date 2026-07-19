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

import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.ExpansionContext;
import io.airlift.classfile.ExpressionPlan;
import io.airlift.classfile.IfStatement;
import io.airlift.classfile.SyntheticExpression;
import io.airlift.classfile.Variable;
import io.trino.spi.type.Type;

import java.lang.constant.ClassDesc;

import static io.airlift.classfile.BytecodeExpressions.defaultValue;
import static io.airlift.classfile.DescriptorUtils.classDesc;
import static java.util.Objects.requireNonNull;

record ClassfileInputReferenceExpression(Type sqlType, BytecodeExpression block, BytecodeExpression position, Variable wasNull)
        implements SyntheticExpression
{
    ClassfileInputReferenceExpression
    {
        requireNonNull(sqlType, "sqlType is null");
        requireNonNull(block, "block is null");
        requireNonNull(position, "position is null");
        requireNonNull(wasNull, "wasNull is null");
    }

    @Override
    public ClassDesc type()
    {
        return classDesc(ClassfileExpressionUtils.accessibleType(sqlType.getJavaType()));
    }

    BytecodeExpression blockIsNull()
    {
        return block.invoke("isNull", boolean.class, position);
    }

    @Override
    public ExpressionPlan expansion(ExpansionContext context)
    {
        CodeBlock.Builder setup = CodeBlock.blockBuilder();
        Variable result = setup.declare(type(), "inputValue");
        setup.append(IfStatement.builder()
                .condition(blockIsNull())
                .then(CodeBlock.block(wasNull.set(io.airlift.classfile.BytecodeExpressions.constantTrue()), result.set(defaultValue(type()))))
                .otherwise(CodeBlock.block(result.set(readValue())))
                .build());
        return new ExpressionPlan(setup.build(), result);
    }

    private BytecodeExpression readValue()
    {
        return ClassfileExpressionUtils.readValue(sqlType, block, position);
    }
}
