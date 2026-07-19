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

import com.google.common.base.VerifyException;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.primitives.Primitives;
import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.ClassCompiler;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.CompiledUnit;
import io.airlift.classfile.FieldDefinition;
import io.airlift.classfile.HiddenClassDefiner;
import io.airlift.classfile.MethodDefinition;
import io.airlift.classfile.Parameter;
import io.airlift.classfile.Variable;
import io.trino.metadata.FunctionManager;
import io.trino.metadata.Metadata;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.type.TypeManager;
import io.trino.sql.ir.Expression;
import io.trino.sql.ir.Lambda;
import io.trino.sql.ir.Reference;
import io.trino.sql.planner.Symbol;
import io.trino.type.CharVarcharCoercion;

import java.lang.constant.ClassDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.DynamicCallSiteDesc;
import java.lang.constant.MethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static io.airlift.classfile.BytecodeExpressions.constantFalse;
import static io.airlift.classfile.BytecodeExpressions.invokeDynamic;
import static io.airlift.classfile.DescriptorUtils.classDesc;
import static io.airlift.classfile.DescriptorUtils.methodType;
import static io.airlift.classfile.Parameter.arg;
import static io.trino.spi.StandardErrorCode.COMPILER_ERROR;
import static io.trino.spi.StandardErrorCode.NOT_SUPPORTED;
import static io.trino.sql.gen.LambdaExpressionExtractor.extractLambdaExpressions;
import static io.trino.util.Failures.checkCondition;
import static java.lang.constant.ConstantDescs.CD_CallSite;
import static java.lang.constant.ConstantDescs.CD_MethodHandle;
import static java.lang.constant.ConstantDescs.CD_MethodHandles_Lookup;
import static java.lang.constant.ConstantDescs.CD_MethodType;
import static java.lang.constant.ConstantDescs.CD_String;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.util.Objects.requireNonNull;

public final class ClassfileLambdaGenerator
{
    private static final HiddenClassDefiner HIDDEN_CLASS_DEFINER = HiddenClassDefiner.builder(MethodHandles.lookup()).build();

    private ClassfileLambdaGenerator() {}

    public static Map<Lambda, CompiledLambda> generateMethodsForLambda(
            ClassDefinition definition,
            ClassfileCachedInstanceBinder cachedInstances,
            Expression expression,
            FunctionManager functionManager,
            Metadata metadata,
            TypeManager typeManager,
            CharVarcharCoercion charVarcharCoercion,
            ClassfileClassTemplateCache.Bindings templateBindings)
    {
        Set<Lambda> lambdas = ImmutableSet.copyOf(extractLambdaExpressions(expression));
        return generateMethodsForLambda(definition, cachedInstances, lambdas, functionManager, metadata, typeManager, charVarcharCoercion, templateBindings);
    }

    public static Map<Lambda, CompiledLambda> generateMethodsForLambda(
            ClassDefinition definition,
            ClassfileCachedInstanceBinder cachedInstances,
            Set<Lambda> lambdas,
            FunctionManager functionManager,
            Metadata metadata,
            TypeManager typeManager,
            CharVarcharCoercion charVarcharCoercion,
            ClassfileClassTemplateCache.Bindings templateBindings)
    {
        Map<Lambda, CompiledLambda> compiled = new LinkedHashMap<>();
        int counter = 0;
        for (Lambda lambda : lambdas) {
            compiled.put(lambda, defineLambdaMethod(
                    definition,
                    cachedInstances,
                    lambda,
                    "lambda_" + counter,
                    compiled,
                    functionManager,
                    metadata,
                    typeManager,
                    charVarcharCoercion,
                    templateBindings));
            counter++;
        }
        return ImmutableMap.copyOf(compiled);
    }

    private static CompiledLambda defineLambdaMethod(
            ClassDefinition definition,
            ClassfileCachedInstanceBinder cachedInstances,
            Lambda lambda,
            String methodName,
            Map<Lambda, CompiledLambda> compiledLambdas,
            FunctionManager functionManager,
            Metadata metadata,
            TypeManager typeManager,
            CharVarcharCoercion charVarcharCoercion,
            ClassfileClassTemplateCache.Bindings templateBindings)
    {
        List<Parameter> parameters = new ArrayList<>();
        parameters.add(arg("session", ConnectorSession.class));
        Map<String, Parameter> parameterMap = new LinkedHashMap<>();
        Map<String, Class<?>> parameterTypes = new LinkedHashMap<>();
        for (int index = 0; index < lambda.arguments().size(); index++) {
            Symbol argument = lambda.arguments().get(index);
            Class<?> type = ClassfileExpressionUtils.accessibleType(Primitives.wrap(argument.type().getJavaType()));
            Parameter parameter = arg("lambda_" + index + "_" + ClassfileExpressionUtils.sanitizeName(argument.name()), type);
            parameters.add(parameter);
            parameterMap.put(argument.name(), parameter);
            parameterTypes.put(argument.name(), type);
        }
        checkCondition(parameters.size() <= 254, NOT_SUPPORTED, "Too many arguments for lambda expression");

        Class<?> returnType = ClassfileExpressionUtils.accessibleType(Primitives.wrap(lambda.body().type().getJavaType()));
        MethodDefinition method = definition.method(methodName, returnType, parameters.toArray(Parameter[]::new)).access(PRIVATE);
        CodeBlock.Builder body = method.body();
        Variable wasNull = body.declare("wasNull", constantFalse());
        java.util.function.BiFunction<Reference, Variable, BytecodeExpression> referenceCompiler = (reference, referenceWasNull) -> {
            Parameter parameter = parameterMap.get(reference.name());
            if (parameter == null) {
                throw new UnsupportedOperationException("Reference not found in lambda parameters: " + reference.name());
            }
            return ClassfileExpressionUtils.unboxIfNecessary(parameter, parameterTypes.get(reference.name()), referenceWasNull);
        };
        ClassfileExpressionCompiler compiler = new ClassfileExpressionCompiler(
                definition,
                cachedInstances,
                referenceCompiler,
                functionManager,
                metadata,
                typeManager,
                charVarcharCoercion,
                templateBindings,
                compiledLambdas,
                method.thisVariable(),
                parameters.getFirst(),
                wasNull,
                parameters);
        Variable value = body.declare("lambdaResult", compiler.compile(lambda.body()));
        body.ret(ClassfileExpressionUtils.boxIfNecessary(value, returnType, wasNull));
        return new CompiledLambda(method);
    }

    static BytecodeExpression generateLambda(
            ClassfileGeneratorContext context,
            List<Expression> captures,
            CompiledLambda compiledLambda,
            Class<?> lambdaInterface)
    {
        if (!lambdaInterface.isAnnotationPresent(FunctionalInterface.class)) {
            throw new VerifyException("lambda should be generated as class annotated with FunctionalInterface");
        }
        CodeBlock.Builder setup = CodeBlock.blockBuilder().description("Partial apply");
        List<BytecodeExpression> capturedValues = new ArrayList<>();
        capturedValues.add(context.thisVariable());
        capturedValues.add(context.session());
        for (int index = 0; index < captures.size(); index++) {
            Expression capture = captures.get(index);
            Class<?> captureType = ClassfileExpressionUtils.accessibleType(Primitives.wrap(capture.type().getJavaType()));
            Variable value = setup.declare("capture" + index, ClassfileExpressionUtils.boxIfNecessary(context.generate(capture), captureType, context.wasNull()));
            setup.append(context.wasNull().set(constantFalse()));
            capturedValues.add(value);
        }
        BytecodeExpression lambda = lambdaMetafactory(
                context.classDefinition(),
                compiledLambda.method(),
                captures.size(),
                lambdaInterface,
                capturedValues);
        if (captures.isEmpty()) {
            ClassfileCachedInstanceBinder.LambdaCacheFields cache = context.getCaptureFreeLambdaFields(compiledLambda.method().name(), lambdaInterface);
            setup.append(io.airlift.classfile.IfStatement.builder()
                    .condition(context.thisVariable().getField(cache.sessionField()).notEqual(context.session()))
                    .then(io.airlift.classfile.CodeBlock.block(
                            context.thisVariable().setField(cache.instanceField(), lambda),
                            context.thisVariable().setField(cache.sessionField(), context.session())))
                    .build());
            lambda = context.thisVariable().getField(cache.instanceField());
        }
        io.airlift.classfile.ExpressionPlan plan = new io.airlift.classfile.ExpressionPlan(setup.build(), lambda);
        return ClassfileExpressionUtils.syntheticExpression(lambdaInterface, _ -> plan);
    }

    private static BytecodeExpression lambdaMetafactory(
            ClassDefinition definition,
            MethodDefinition target,
            int captureCount,
            Class<?> lambdaInterface,
            List<BytecodeExpression> captures)
    {
        Method apply = singleApplyMethod(lambdaInterface);
        MethodTypeDesc samMethodType = methodType(apply);
        MethodTypeDesc instantiatedMethodType = MethodTypeDesc.of(
                target.returnType(),
                target.methodType().parameterList().subList(captureCount + 1, target.methodType().parameterCount()));
        MethodHandleDesc targetHandle = MethodHandleDesc.ofMethod(
                DirectMethodHandleDesc.Kind.VIRTUAL,
                definition.type(),
                target.name(),
                target.methodType());
        MethodTypeDesc bootstrapType = MethodTypeDesc.of(
                CD_CallSite,
                CD_MethodHandles_Lookup,
                CD_String,
                CD_MethodType,
                CD_MethodType,
                CD_MethodHandle,
                CD_MethodType);
        DirectMethodHandleDesc bootstrap = MethodHandleDesc.ofMethod(
                DirectMethodHandleDesc.Kind.STATIC,
                classDesc(LambdaMetafactory.class),
                "metafactory",
                bootstrapType);
        DynamicCallSiteDesc callSite = DynamicCallSiteDesc.of(
                bootstrap,
                "apply",
                MethodTypeDesc.of(classDesc(lambdaInterface), captures.stream().map(BytecodeExpression::type).toList()),
                samMethodType,
                targetHandle,
                instantiatedMethodType);
        return invokeDynamic(callSite, captures.toArray(BytecodeExpression[]::new));
    }

    public static Class<? extends Supplier<Object>> compileLambdaProvider(
            Lambda lambda,
            FunctionManager functionManager,
            Metadata metadata,
            TypeManager typeManager,
            CharVarcharCoercion charVarcharCoercion,
            Class<?> lambdaInterface)
    {
        ClassDefinition definition = ClassDefinition.define(ClassDesc.of(ClassfileLambdaGenerator.class.getPackageName() + ".LambdaProvider"))
                .access(PUBLIC, FINAL)
                .addInterface(Supplier.class)
                .sourceFile("LambdaProvider.java");
        FieldDefinition lambdaField = definition.field("lambda", lambdaInterface).access(PRIVATE, FINAL).build();
        ClassfileCachedInstanceBinder cachedInstances = new ClassfileCachedInstanceBinder(definition);
        Map<Lambda, CompiledLambda> compiled = generateMethodsForLambda(definition, cachedInstances, lambda, functionManager, metadata, typeManager, charVarcharCoercion, null);

        MethodDefinition get = definition.method("get", Object.class).access(PUBLIC);
        get.body().ret(get.thisVariable().getField(lambdaField).cast(Object.class));

        Parameter session = arg("session", ConnectorSession.class);
        MethodDefinition constructor = definition.constructor(session).access(PUBLIC);
        constructor.body().invokeSuperConstructor();
        cachedInstances.generateInitializations(constructor.thisVariable(), constructor.body());
        BytecodeExpression lambdaInstance = lambdaMetafactory(
                definition,
                compiled.get(lambda).method(),
                0,
                lambdaInterface,
                List.of(constructor.thisVariable(), session));
        constructor.body().append(constructor.thisVariable().setField(lambdaField, lambdaInstance));
        constructor.body().ret();

        CompiledUnit unit = ClassCompiler.forTarget(HIDDEN_CLASS_DEFINER.compilationTarget()).compileUnit(definition.build());
        //noinspection unchecked
        return (Class<? extends Supplier<Object>>) (Class<?>) HIDDEN_CLASS_DEFINER.defineUnit(unit).primaryClass(Supplier.class);
    }

    private static Method singleApplyMethod(Class<?> lambdaInterface)
    {
        checkCondition(lambdaInterface.isAnnotationPresent(FunctionalInterface.class), COMPILER_ERROR, "Lambda function interface is required to be annotated with FunctionalInterface");
        List<Method> methods = Arrays.stream(lambdaInterface.getMethods()).filter(method -> method.getName().equals("apply")).toList();
        checkCondition(methods.size() == 1, COMPILER_ERROR, "Expect to have exactly 1 method with name 'apply' in interface %s", lambdaInterface.getName());
        return methods.getFirst();
    }

    public record CompiledLambda(MethodDefinition method)
    {
        public CompiledLambda
        {
            requireNonNull(method, "method is null");
        }
    }
}
