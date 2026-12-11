/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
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
package io.helidon.data.jdbc.codegen;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import io.helidon.codegen.CodegenContext;
import io.helidon.codegen.CodegenUtil;
import io.helidon.codegen.RoundContext;
import io.helidon.codegen.classmodel.Annotation;
import io.helidon.codegen.classmodel.ClassModel;
import io.helidon.codegen.classmodel.Method;
import io.helidon.codegen.classmodel.Parameter;
import io.helidon.codegen.classmodel.TypeArgument;
import io.helidon.common.types.AccessModifier;
import io.helidon.common.types.ElementKind;
import io.helidon.common.types.ResolvedType;
import io.helidon.common.types.TypeInfo;
import io.helidon.common.types.TypeName;
import io.helidon.common.types.TypeNames;
import io.helidon.common.types.TypedElementInfo;
import io.helidon.data.codegen.common.RepositoryInfo;

/**
 * Emits repository implementations as direct calls to the JDBC client.
 */
final class JdbcMethodGenerator {

    /**
     * Prevents construction of the generator utility.
     */
    private JdbcMethodGenerator() {
    }

    /**
     * Plans every abstract repository method before emitting fields or methods.
     *
     * @param codegenContext current code generation context
     * @param roundContext current generation round
     * @param repositoryInfo repository metadata
     * @param className The name identifies the generated repository implementation.
     * @param classModel generated implementation
     */
    static void generate(CodegenContext codegenContext,
                         RoundContext roundContext,
                         RepositoryInfo repositoryInfo,
                         TypeName className,
                         ClassModel.Builder classModel) {
        // Validate and name every method first so constructor dependencies and fields are complete before emission.
        List<TypedElementInfo> methods = JdbcTypeHierarchy.abstractMethods(repositoryInfo.interfaceInfo(), roundContext);
        Set<String> generatedNames = new HashSet<>();
        List<JdbcMethodPlan> plans = new ArrayList<>(methods.size());
        for (TypedElementInfo method : methods) {
            JdbcMethodPlan plan = JdbcMethodPlan.create(method, roundContext);
            String baseSuffix = CodegenUtil.toConstantName(
                    codegenContext.uniqueName(repositoryInfo.interfaceInfo(), method));
            String suffix = baseSuffix;
            // Constant conversion is lossy: distinct Java names such as findValue and find_Value normalize to the
            // same suffix. Reserve the final identifier as well as relying on signature-aware overload naming.
            for (int index = 2; !generatedNames.add(suffix); index++) {
                suffix = baseSuffix + "_" + index;
            }
            plan.sqlFieldName(JdbcCodegenConstants.SQL_FIELD_PREFIX + suffix);
            plan.mapperFieldName(JdbcCodegenConstants.MAPPER_FIELD_PREFIX + suffix);
            plans.add(plan);
        }

        Set<String> qualifiedPackagePrefixes = new HashSet<>();
        final JdbcBatchSupport support;
        List<JdbcMethodPlan> batchPlans = plans.stream()
                .filter(plan -> plan.operation() == JdbcMethodPlan.Operation.BATCH)
                .toList();
        if (!batchPlans.isEmpty()) {
            JdbcTypeHierarchy.MemberNames members = JdbcTypeHierarchy.visibleMemberNames(repositoryInfo.interfaceInfo());
            Set<TypeName> hiddenOwners = new HashSet<>();
            Set<TypeName> staticQualifiers = new HashSet<>(JdbcBatchGenerator.STATIC_QUALIFIER_TYPES);
            if (batchPlans.stream().anyMatch(JdbcMethodPlan::configured)) {
                staticQualifiers.addAll(JdbcRepositoryClassGenerator.CONFIGURATION_QUALIFIER_TYPES);
            }
            Set<TypeName> referencedTypes = new HashSet<>(JdbcBatchGenerator.ADAPTER_TYPES);
            referencedTypes.addAll(staticQualifiers);
            boolean hasArraySource = false;
            for (JdbcMethodPlan plan : batchPlans) {
                for (JdbcBatchPlan.Source source : plan.batchPlan().sources()) {
                    JdbcTypeHierarchy.collectReferencedTypes(source.element().boxed(), referencedTypes);
                    hasArraySource |= source.array();
                }
            }
            if (!hasArraySource) {
                staticQualifiers.remove(JdbcCodegenTypes.INT_STREAM);
            }
            if (plans.stream().flatMap(plan -> plan.parameterPlan().binds().stream())
                    .noneMatch(JdbcSqlParameterPlan.Bind::nullable)) {
                staticQualifiers.remove(JdbcCodegenTypes.JDBC_TYPE);
            }
            for (TypeName type : referencedTypes) {
                String leadingName = type.enclosingNames().isEmpty() ? type.className() : type.enclosingNames().getFirst();
                boolean staticQualifier = staticQualifiers.contains(type);
                if (members.types().contains(leadingName) || (staticQualifier && members.fields().contains(leadingName))) {
                    classModel.qualifyType(type);
                    if (staticQualifier) {
                        String prefix = type.packageName().split("\\.", 2)[0];
                        if (members.fields().contains(prefix) || members.types().contains(prefix)) {
                            hiddenOwners.add(type);
                        } else {
                            qualifiedPackagePrefixes.add(prefix);
                        }
                    }
                }
            }
            if (hiddenOwners.isEmpty()) {
                support = JdbcBatchSupport.DIRECT;
            } else {
                support = JdbcBatchSupport.generate(roundContext, repositoryInfo.interfaceInfo(), className,
                                                    members, referencedTypes, hiddenOwners, plans);
            }
        } else {
            support = JdbcBatchSupport.DIRECT;
        }

        int nullableBindCount = 0;
        for (JdbcMethodPlan plan : plans) {
            if (plan.operation() == JdbcMethodPlan.Operation.BATCH) {
                continue;
            }
            for (JdbcSqlParameterPlan.Bind bind : plan.parameterPlan().binds()) {
                if (bind.nullable() && !plan.configured()) {
                    nullableBindCount++;
                }
            }
        }
        final String bindParameterMethodName;
        if (nullableBindCount > 1) {
            Set<String> repositoryMethodNames = new HashSet<>();
            collectMethodNames(repositoryInfo.interfaceInfo(), new HashSet<>(), repositoryMethodNames);
            String candidate = JdbcCodegenConstants.BIND_PARAMETER_METHOD_NAME;
            int suffix = 2;
            // The helper is private but it still participates in Java member lookup, so inherited repository names
            // are reserved before generating a reusable nullable bind method.
            while (repositoryMethodNames.contains(candidate)) {
                candidate = JdbcCodegenConstants.BIND_PARAMETER_METHOD_NAME + suffix++;
            }
            bindParameterMethodName = candidate;
        } else {
            bindParameterMethodName = null;
        }

        List<MapperDependency> mapperDependencies = mapperDependencies(plans, classModel);
        JdbcRepositoryClassGenerator.generateConstructor(classModel, repositoryInfo, mapperDependencies, plans, support);
        Map<ResolvedType, JdbcMethodPlan> recordMappers = new LinkedHashMap<>();
        for (JdbcMethodPlan plan : plans) {
            if (plan.reference() == null) {
                classModel.addField(field -> field.name(plan.sqlFieldName())
                        .type(TypeNames.STRING)
                        .isStatic(true)
                        .isFinal(true)
                        .addContentLiteral(plan.jdbcSql()));
            } else {
                classModel.addField(field -> field.name(plan.sqlFieldName())
                        .type(TypeName.builder(TypeName.create(Supplier.class))
                                      .addTypeArgument(JdbcCodegenTypes.JDBC_CLIENT_STATEMENT).build())
                        .isFinal(true));
            }
            if (plan.mappingKind() == JdbcMethodPlan.MappingKind.RECORD) {
                // Avoid duplicate record mappers by reusing the first mapper planned for each exact mapped type.
                // The shared field keeps the variable name derived from that first repository method. ResolvedType
                // retains nested generic arguments that TypeName equality deliberately omits.
                JdbcMethodPlan firstPlan = recordMappers.putIfAbsent(ResolvedType.create(plan.mappedType()), plan);
                if (firstPlan == null) {
                    JdbcRecordMapperGenerator.generate(plan, plan.mapperFieldName(), classModel);
                } else {
                    plan.mapperFieldName(firstPlan.mapperFieldName());
                }
            }
            classModel.addMethod(method -> generateMethod(plan, method, bindParameterMethodName,
                                                           qualifiedPackagePrefixes, support));
        }
        if (bindParameterMethodName != null) {
            classModel.addMethod(method -> generateBindParameter(method, bindParameterMethodName, support));
        }
    }

    /**
     * Creates the statically typed mapper-service dependencies used by generated repository methods.
     *
     * @param plans repository method plans
     * @param classModel generated repository class
     * @return mapper dependencies in stable declaration order
     */
    private static List<MapperDependency> mapperDependencies(List<JdbcMethodPlan> plans,
                                                             ClassModel.Builder classModel) {
        // Share one injected dependency between methods with the same mapper selection.
        // LinkedHashMap preserves first-use order for stable generated source.
        Map<MapperDependencyKey, List<JdbcMethodPlan>> groupedPlans = new LinkedHashMap<>();
        for (JdbcMethodPlan plan : plans) {
            if (plan.mappingKind() == JdbcMethodPlan.MappingKind.EXPLICIT) {
                MapperDependencyKey key = new MapperDependencyKey(ResolvedType.create(plan.explicitMapper()),
                                                                  ResolvedType.create(plan.mappedType()),
                                                                  true);
                groupedPlans.computeIfAbsent(key, _ -> new ArrayList<>()).add(plan);
            } else if (plan.mappingKind() == JdbcMethodPlan.MappingKind.SERVICE) {
                ResolvedType mappedType = ResolvedType.create(plan.mappedType());
                MapperDependencyKey key = new MapperDependencyKey(mappedType, mappedType, false);
                groupedPlans.computeIfAbsent(key, _ -> new ArrayList<>()).add(plan);
            }
        }

        Set<String> dependencyNames = new HashSet<>();
        // Mapper fields and their constructor parameters intentionally share one name. Reserve the client
        // parameter name so a mapper can never replace client selection infrastructure.
        dependencyNames.add(JdbcCodegenConstants.JDBC_CLIENT_NAME);
        dependencyNames.add("config");
        List<MapperDependency> dependencies = new ArrayList<>(groupedPlans.size());
        for (Map.Entry<MapperDependencyKey, List<JdbcMethodPlan>> entry : groupedPlans.entrySet()) {
            MapperDependencyKey key = entry.getKey();
            List<JdbcMethodPlan> mappedPlans = entry.getValue();
            TypeName mapperContract = TypeName.builder(JdbcCodegenTypes.ROW_MAPPER)
                    .addTypeArgument(key.mappedType().type())
                    .build();
            // An explicit mapper type already describes its role when its simple name ends in Mapper. For service
            // selection, the name is derived from the mapped result type, so append RowMapper to distinguish the
            // dependency from a mapped value. The suffix also prevents a type such as Class from producing a Java
            // keyword after its first character is converted to lowercase.
            String className = key.explicit()
                    ? key.serviceType().type().className()
                    : key.mappedType().type().className();
            String variableName = Character.toLowerCase(className.charAt(0)) + className.substring(1);
            String baseName = key.explicit() && className.endsWith("Mapper")
                    ? variableName
                    : variableName + JdbcCodegenConstants.ROW_MAPPER_SUFFIX;
            // Keep the natural name for the first dependency and add a number only when that name is already used.
            String candidate = baseName;
            for (int index = 2; !dependencyNames.add(candidate); index++) {
                candidate = baseName + index;
            }
            String fieldName = candidate;
            classModel.addField(field -> field.name(fieldName)
                    .type(mapperContract)
                    .isFinal(true));
            mappedPlans.forEach(plan -> plan.mapperFieldName(fieldName));

            // Inject an explicit mapper by its concrete service type, then retain it through RowMapper<T>.
            TypeName parameterType = key.explicit() ? key.serviceType().type() : mapperContract;
            dependencies.add(new MapperDependency(parameterType, fieldName, fieldName));
        }
        return dependencies;
    }

    /**
     * Emits one repository method.
     * Transaction annotations remain on the repository contract. Common service
     * code generation merges those annotations into the generated method metadata used
     * for interception.
     *
     * @param plan method plan
     * @param method generated method
     * @param bindParameterMethodName shared nullable-bind helper, or {@code null} to emit the branch inline
     * @param qualifiedPackagePrefixes package prefixes used to qualify types hidden by repository members
     * @param support The support resolves calls and constants hidden by inherited names.
     */
    private static void generateMethod(JdbcMethodPlan plan,
                                       Method.Builder method,
                                       String bindParameterMethodName,
                                       Set<String> qualifiedPackagePrefixes,
                                       JdbcBatchSupport support) {
        method.name(plan.method().elementName())
                .returnType(plan.method().typeName())
                .addAnnotation(Annotation.create(Override.class));
        plan.method().typeParameters()
                .forEach(typeParameter -> method.addGenericArgument(TypeArgument.create(typeParameter)));
        // Repository parameters can obscure generated fields and type qualifiers. Override parameter names are not part of
        // the Java method signature, so rename only colliding implementation parameters and retain their bind mapping.
        Set<String> reservedParameterNames = new HashSet<>(qualifiedPackagePrefixes);
        reservedParameterNames.add(JdbcCodegenConstants.JDBC_CLIENT_NAME);
        reservedParameterNames.add(plan.sqlFieldName());
        reservedParameterNames.add(JdbcCodegenConstants.OPTIONAL_VALUE_PARAMETER_NAME);
        reservedParameterNames.add(JdbcCodegenConstants.ROW_PARAMETER_NAME);
        if (plan.mappingKind() != JdbcMethodPlan.MappingKind.SCALAR) {
            reservedParameterNames.add(plan.mapperFieldName());
        }
        if (plan.operation() == JdbcMethodPlan.Operation.BATCH) {
            reservedParameterNames.add(JdbcCodegenTypes.OBJECTS.className());
            reservedParameterNames.add(JdbcCodegenTypes.INT_STREAM.className());
            reservedParameterNames.add(JdbcCodegenTypes.JDBC_TYPE.className());
            reservedParameterNames.add(JdbcCodegenTypes.GENERATED_JDBC_DATA.className());
        }
        Map<String, String> parameterNames = new LinkedHashMap<>();
        Set<String> generatedParameterNames = new HashSet<>();
        for (TypedElementInfo parameter : plan.method().parameterArguments()) {
            String parameterName = parameter.elementName();
            // Repeat the prefix when an application parameter already occupies the first generated name.
            while (reservedParameterNames.contains(parameterName) || generatedParameterNames.contains(parameterName)) {
                parameterName = JdbcCodegenConstants.GENERATED_VARIABLE_PREFIX + parameterName;
            }
            generatedParameterNames.add(parameterName);
            parameterNames.put(parameter.elementName(), parameterName);
            method.addParameter(Parameter.builder()
                                        .name(parameterName)
                                        .type(parameter.typeName())
                                        .build());
        }
        plan.method().throwsChecked().forEach(method::addThrows);
        String statementName = JdbcCodegenConstants.JDBC_STATEMENT_NAME;
        int statementNameSuffix = 2;
        // Repository parameter names are in method scope, so the generated statement variable must avoid them.
        while (generatedParameterNames.contains(statementName)) {
            statementName = JdbcCodegenConstants.JDBC_STATEMENT_NAME + statementNameSuffix++;
        }
        if (plan.operation() == JdbcMethodPlan.Operation.BATCH) {
            JdbcBatchGenerator.generate(plan, method, parameterNames, generatedParameterNames, statementName, support);
            return;
        }
        method.addContent(JdbcCodegenTypes.JDBC_CLIENT_STATEMENT)
                .addContent(" ")
                .addContent(statementName)
                .addContent(" = ");
        if (plan.reference() != null) {
            method.addContent("this.").addContent(plan.sqlFieldName()).addContentLine(".get();");
        } else {
            method.addContent(support.owner(JdbcCodegenTypes.GENERATED_JDBC_DATA))
                    .addContent(".createGenerated(")
                    .addContent(JdbcCodegenConstants.JDBC_CLIENT_NAME)
                    .addContent(", ")
                    .addContent(plan.sqlFieldName())
                    .addContent(", ")
                    .addContent(String.valueOf(plan.parameterPlan().parameterCount()))
                    .addContentLine(");");
        }
        for (JdbcSqlParameterPlan.Bind bind : plan.parameterPlan().binds()) {
            addBind(method, statementName, parameterNames, bind, plan.configured() ? null : bindParameterMethodName, support);
        }
        addTerminal(plan, method, statementName);
    }

    /**
     * Emits an ordinary bind or a nullable typed-null branch.
     *
     * @param method generated method
     * @param statementName local statement variable
     * @param parameterNames source-to-generated parameter names
     * @param bind physical bind
     * @param bindParameterMethodName shared nullable-bind helper, or {@code null} to emit the branch inline
     * @param support The support resolves calls and constants hidden by inherited names.
     */
    private static void addBind(Method.Builder method,
                                String statementName,
                                Map<String, String> parameterNames,
                                JdbcSqlParameterPlan.Bind bind,
                                String bindParameterMethodName,
                                JdbcBatchSupport support) {
        String parameterName = parameterNames.get(bind.parameter().elementName());
        String destination = bind.position() == 0
                ? "\"" + JdbcSqlParameterPlan.effectiveName(bind.parameter()) + "\""
                : String.valueOf(bind.position());
        if (!bind.nullable()) {
            method.addContent(statementName)
                    .addContent(".bind(")
                    .addContent(destination)
                    .addContent(", ")
                    .addContent(parameterName)
                    .addContentLine(");");
            return;
        }
        if (bindParameterMethodName != null) {
            // Multiple nullable binds share one generated branch to keep repeated named markers from expanding the
            // same typed null decision at every physical JDBC position.
            method.addContent(bindParameterMethodName)
                    .addContent("(")
                    .addContent(statementName)
                    .addContent(", ")
                    .addContent(destination)
                    .addContent(", ")
                    .addContent(parameterName)
                    .addContent(", ")
                    .addContent(support.owner(JdbcCodegenTypes.JDBC_TYPE))
                    .addContent(".")
                    .addContent(bind.nullJdbcTypeConstant())
                    .addContentLine(");");
            return;
        }
        method.addContent("if (")
                .addContent(parameterName)
                .addContentLine(" == null) {")
                .addContent(support.owner(JdbcCodegenTypes.GENERATED_JDBC_DATA))
                .addContent(".bindNull(")
                .addContent(statementName)
                .addContent(", ")
                .addContent(destination)
                .addContent(", ")
                .addContent(support.owner(JdbcCodegenTypes.JDBC_TYPE))
                .addContent(".")
                .addContent(bind.nullJdbcTypeConstant())
                .addContentLine(");")
                .decreaseContentPadding()
                .addContentLine("} else {")
                .addContent(statementName)
                .addContent(".bind(")
                .addContent(destination)
                .addContent(", ")
                .addContent(parameterName)
                .addContentLine(");")
                .addContentLine("}");
    }

    /**
     * Emits the shared branch that binds a reference parameter as a scalar
     * value or a typed SQL null.
     *
     * @param method generated helper method
     * @param methodName collision-safe helper name
     * @param support The support resolves the typed null binding call.
     */
    private static void generateBindParameter(Method.Builder method, String methodName, JdbcBatchSupport support) {
        method.name(methodName)
                .accessModifier(AccessModifier.PRIVATE)
                .addParameter(parameter -> parameter.name("statement")
                        .type(JdbcCodegenTypes.JDBC_CLIENT_STATEMENT))
                .addParameter(parameter -> parameter.name("index")
                        .type(TypeNames.PRIMITIVE_INT))
                .addParameter(parameter -> parameter.name("value")
                        .type(TypeNames.OBJECT))
                .addParameter(parameter -> parameter.name("nullType")
                        .type(JdbcCodegenTypes.JDBC_TYPE))
                .addContentLine("if (value == null) {")
                .addContent(support.owner(JdbcCodegenTypes.GENERATED_JDBC_DATA))
                .addContentLine(".bindNull(statement, index, nullType);")
                .decreaseContentPadding()
                .addContentLine("} else {")
                .addContentLine("statement.bind(index, value);")
                .addContentLine("}");
    }

    /**
     * Emits the update or mapped result terminal.
     * <p>
     * An optional scalar query delegates the documented no-row and SQL NULL
     * collapse to the client's scalar rows stage. An optional scalar
     * generated-key mapper produces an inner optional for SQL nullability, so
     * the emitted terminal flattens it with the outer row-presence optional to
     * preserve the same declarative result contract.
     *
     * @param plan method plan
     * @param method generated method
     * @param statementName local statement variable
     */
    private static void addTerminal(JdbcMethodPlan plan,
                                    Method.Builder method,
                                    String statementName) {
        // Use only terminals that finish JDBC work and materialize results before the repository method returns.
        if (plan.operation() == JdbcMethodPlan.Operation.UPDATE) {
            if (plan.method().typeName().equals(TypeNames.PRIMITIVE_VOID)) {
                method.addContent(statementName).addContentLine(".execute();");
            } else if (plan.method().typeName().equals(TypeNames.PRIMITIVE_INT)) {
                method.addContent("return ")
                        .addContent(Math.class)
                        .addContent(".toIntExact(")
                        .addContent(statementName)
                        .addContentLine(".execute());");
            } else {
                method.addContent("return ").addContent(statementName).addContentLine(".execute();");
            }
            return;
        }

        method.addContent("return ").addContent(statementName);
        addMapping(plan, method);
        switch (plan.returnShape()) {
        case ITEM -> method.addContentLine(".one();");
        case OPTIONAL -> {
            method.addContent(".optional()");
            if (plan.mappingKind() == JdbcMethodPlan.MappingKind.SCALAR
                    && plan.operation() == JdbcMethodPlan.Operation.GENERATED_KEYS) {
                // The scalar mapper returns Optional<T> so SQL NULL and no row both become Optional.empty().
                // Its generator-owned lambda name also avoids shadowing an application parameter named value.
                method.addContent(".flatMap(")
                        .addContent(JdbcCodegenConstants.OPTIONAL_VALUE_PARAMETER_NAME)
                        .addContent(" -> ")
                        .addContent(JdbcCodegenConstants.OPTIONAL_VALUE_PARAMETER_NAME)
                        .addContent(")");
            }
            method.addContentLine(";");
        }
        case LIST -> method.addContentLine(".list();");
        default -> throw new AssertionError("The JDBC return shape '" + plan.returnShape() + "' is not recognized.");
        }
    }

    /**
     * Emits scalar, generated record, or explicit mapper selection.
     *
     * @param plan method plan
     * @param method generated method
     */
    private static void addMapping(JdbcMethodPlan plan, Method.Builder method) {
        if (plan.operation() == JdbcMethodPlan.Operation.GENERATED_KEYS) {
            if (plan.mappingKind() == JdbcMethodPlan.MappingKind.SCALAR) {
                JdbcScalarMapperGenerator.addGeneratedKeyMapping(method,
                                                                 plan.mappedType(),
                                                                 plan.generatedColumns(),
                                                                 plan.returnShape()
                                                                         == JdbcMethodPlan.ReturnShape.OPTIONAL);
            } else {
                method.addContent(".generatedKeys()");
                JdbcScalarMapperGenerator.addGeneratedKeyColumns(method, plan.generatedColumns());
                method.addContent(".map(");
                addMapper(plan, method);
                method.addContent(")");
            }
        } else if (plan.mappingKind() == JdbcMethodPlan.MappingKind.SCALAR) {
            JdbcScalarMapperGenerator.addQueryMapping(method, plan.mappedType());
        } else {
            method.addContent(".map(");
            addMapper(plan, method);
            method.addContent(")");
        }
    }

    /**
     * Emits a generated mapper field or an injected mapper service field.
     *
     * @param plan method plan
     * @param method generated method
     */
    private static void addMapper(JdbcMethodPlan plan, Method.Builder method) {
        switch (plan.mappingKind()) {
        case RECORD, SERVICE, EXPLICIT -> method.addContent(plan.mapperFieldName());
        default -> throw new AssertionError("The JDBC mapping kind '" + plan.mappingKind()
                                                     + "' does not use a mapper instance.");
        }
    }

    /**
     * Collects every declared repository method name so a generated private
     * helper cannot conflict with an inherited instance method.
     *
     * @param typeInfo current repository interface
     * @param visited visited interface declarations
     * @param methodNames collected method names
     */
    private static void collectMethodNames(TypeInfo typeInfo,
                                           Set<String> visited,
                                           Set<String> methodNames) {
        if (!visited.add(typeInfo.typeName().genericTypeName().resolvedName())) {
            return;
        }
        typeInfo.elementInfo()
                .stream()
                .filter(element -> element.kind() == ElementKind.METHOD)
                .map(TypedElementInfo::elementName)
                .forEach(methodNames::add);
        for (TypeInfo interfaceInfo : typeInfo.interfaceTypeInfo()) {
            collectMethodNames(interfaceInfo, visited, methodNames);
        }
    }

    /**
     * One statically typed mapper injection point and its repository field.
     *
     * @param parameterType injected service type
     * @param parameterName generated constructor parameter name
     * @param fieldName generated mapper field name
     */
    record MapperDependency(TypeName parameterType,
                            String parameterName,
                            String fieldName) {
    }

    /**
     * Groups repository methods that share one exact mapper-service resolution.
     *
     * @param serviceType explicit mapper service type, or mapped type for generic selection
     * @param mappedType mapper result type
     * @param explicit whether the annotation selected a concrete service type
     */
    private record MapperDependencyKey(ResolvedType serviceType, ResolvedType mappedType, boolean explicit) {
    }
}
