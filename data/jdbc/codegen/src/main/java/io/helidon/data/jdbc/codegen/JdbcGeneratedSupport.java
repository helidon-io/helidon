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

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeSet;
import java.util.function.Consumer;

import io.helidon.codegen.CodegenUtil;
import io.helidon.codegen.RoundContext;
import io.helidon.codegen.classmodel.ClassModel;
import io.helidon.codegen.classmodel.Parameter;
import io.helidon.codegen.classmodel.TypeArgument;
import io.helidon.common.types.AccessModifier;
import io.helidon.common.types.ElementKind;
import io.helidon.common.types.TypeInfo;
import io.helidon.common.types.TypeName;
import io.helidon.common.types.TypeNames;
import io.helidon.common.types.TypedElementInfo;
import io.helidon.data.codegen.common.RepositoryInfo;

/**
 * Identifies the types used to resolve generated static references outside inherited repository scope.
 *
 * @param nullChecks The type provides null checks.
 * @param jdbcTypes The type provides JDBC type constants.
 * @param callResultKinds The type provides callable result kind constants.
 * @param jdbcBridge The type provides the generated JDBC bridge methods.
 * @param parameterLists The type creates the configured statement parameter lists.
 */
record JdbcGeneratedSupport(TypeName nullChecks,
                            TypeName jdbcTypes,
                            TypeName callResultKinds,
                            TypeName jdbcBridge,
                            TypeName parameterLists) {
    private static final JdbcGeneratedSupport STANDARD = new JdbcGeneratedSupport(JdbcCodegenTypes.OBJECTS,
                                                                                JdbcCodegenTypes.JDBC_TYPE,
                                                                                JdbcCodegenTypes.CALL_RESULT_KIND,
                                                                                JdbcCodegenTypes.GENERATED_JDBC_DATA,
                                                                                TypeNames.LIST);
    private static final TypeName PARAMETER_LIST = TypeName.builder(TypeNames.LIST).addTypeArgument(TypeNames.STRING).build();
    private static final Map<String, TypeName> EXPRESSION_OWNERS = Map.of(
            TypeNames.LIST.className(), TypeNames.LIST,
            JdbcCodegenTypes.OBJECTS.className(), JdbcCodegenTypes.OBJECTS,
            JdbcCodegenTypes.JDBC_TYPE.className(), JdbcCodegenTypes.JDBC_TYPE,
            JdbcCodegenTypes.JDBC_CLIENT.className(), JdbcCodegenTypes.JDBC_CLIENT,
            JdbcCodegenTypes.GENERATED_JDBC_DATA.className(), JdbcCodegenTypes.GENERATED_JDBC_DATA);

    /**
     * Generates a peer when inherited names can capture static references in the repository implementation.
     *
     * @param roundContext The context owns generated types in the current round.
     * @param repositoryInfo The metadata describes the repository contract.
     * @param className The name identifies the generated implementation.
     * @param memberNames The names identify inherited and generated members.
     * @param plans The plans describe the repository methods.
     * @param mappingPlans The plans include aggregate component mappers.
     * @param mapperDependencies The dependencies identify injected row mappers.
     * @return The types provide the static members used by the generated implementation.
     */
    static JdbcGeneratedSupport generate(RoundContext roundContext,
                                         RepositoryInfo repositoryInfo,
                                         TypeName className,
                                         Set<String> memberNames,
                                         List<JdbcMethodPlan> plans,
                                         List<JdbcMethodPlan> mappingPlans,
                                         List<JdbcMethodGenerator.MapperDependency> mapperDependencies) {
        boolean inheritedJava = memberNames.contains("java");
        boolean inheritedIo = memberNames.contains("io");
        Set<String> obscuredOwners = inheritedJava || inheritedIo ? new HashSet<>(memberNames) : Set.of();
        if (inheritedJava || inheritedIo) {
            // Competing imports can force qualification even when the owner name is not inherited.
            Consumer<TypeName> collect = type -> visitTypeReferences(type, reference -> {
                List<String> enclosing = reference.enclosingNames();
                String name = enclosing.isEmpty() ? reference.className() : enclosing.getFirst();
                TypeName owner = EXPRESSION_OWNERS.get(name);
                if (owner != null && !reference.packageName().equals(owner.packageName())) {
                    obscuredOwners.add(name);
                }
            });
            collect.accept(repositoryInfo.interfaceInfo().typeName());
            mapperDependencies.forEach(dependency -> collect.accept(dependency.parameterType()));
            mappingPlans.forEach(plan -> visitPlanTypes(plan, collect));
        }
        boolean supportParameterLists = inheritedJava && obscuredOwners.contains(TypeNames.LIST.className())
                && plans.stream().anyMatch(JdbcMethodPlan::configured);
        boolean supportNullChecks = inheritedJava && obscuredOwners.contains(JdbcCodegenTypes.OBJECTS.className())
                && (mappingPlans.stream().anyMatch(plan -> plan.mappingKind() == JdbcMethodPlan.MappingKind.RECORD)
                || plans.stream().anyMatch(plan -> plan.callable() != null
                        && (plan.callable().control() != null || !plan.callable().snapshot()
                        && !plan.method().typeName().equals(TypeNames.PRIMITIVE_VOID))));
        boolean supportJdbcTypes = inheritedJava && obscuredOwners.contains(JdbcCodegenTypes.JDBC_TYPE.className());
        boolean supportResultKinds = inheritedIo && obscuredOwners.contains(JdbcCodegenTypes.JDBC_CLIENT.className())
                && plans.stream().anyMatch(plan -> plan.callable() != null
                        && plan.callable().outputs().isEmpty() && plan.callable().control() == null
                        && !plan.callable().snapshot() && !plan.method().typeName().equals(TypeNames.PRIMITIVE_VOID));
        boolean supportJdbcBridge = inheritedIo
                && obscuredOwners.contains(JdbcCodegenTypes.GENERATED_JDBC_DATA.className())
                && !plans.isEmpty();
        Set<String> jdbcConstants = supportJdbcTypes ? new TreeSet<>() : Set.of();
        if (supportJdbcTypes) {
            for (JdbcMethodPlan plan : plans) {
                plan.parameterPlan().binds().stream().filter(JdbcSqlParameterPlan.Bind::nullable)
                        .map(JdbcSqlParameterPlan.Bind::nullJdbcTypeConstant).forEach(jdbcConstants::add);
                if (plan.callable() != null) {
                    plan.callable().outputs().stream().map(JdbcCallablePlan.Output::type).forEach(jdbcConstants::add);
                }
            }
        }
        TypeName supportType = null;
        if (supportNullChecks || !jdbcConstants.isEmpty() || supportResultKinds || supportJdbcBridge || supportParameterLists) {
            Set<String> occupied = new HashSet<>(memberNames);
            collectMethodNames(repositoryInfo.interfaceInfo(), new HashSet<>(), occupied);
            mapperDependencies.forEach(dependency -> {
                occupied.add(dependency.fieldName());
                occupied.add(dependency.parameterName());
                addTypeNames(dependency.parameterType(), occupied);
            });
            for (JdbcMethodPlan plan : mappingPlans) {
                occupied.add(plan.sqlFieldName());
                occupied.add(plan.mapperFieldName());
                occupied.add(plan.method().elementName());
                visitPlanTypes(plan, type -> addTypeNames(type, occupied));
                plan.method().typeParameters().forEach(type -> occupied.add(type.className()));
                plan.method().parameterArguments().forEach(parameter -> {
                    occupied.add(parameter.elementName());
                    occupied.add(JdbcSqlParameterPlan.effectiveName(parameter));
                });
            }
            String baseName = className.className() + "Support";
            supportType = TypeName.builder(className).className(baseName).build();
            for (int index = 2; occupied.contains(supportType.className())
                    || roundContext.typeInfo(supportType).isPresent(); index++) {
                supportType = TypeName.builder(className).className(baseName + index).build();
            }
            TypeName repositoryType = repositoryInfo.interfaceInfo().typeName();
            ClassModel.Builder support = ClassModel.builder().type(supportType)
                    .copyright(CodegenUtil.copyright(JdbcRepositoryGenerator.GENERATOR, repositoryType, supportType))
                    .accessModifier(AccessModifier.PACKAGE_PRIVATE)
                    .addConstructor(constructor -> constructor.accessModifier(AccessModifier.PRIVATE));
            if (supportParameterLists || supportNullChecks || supportJdbcBridge) {
                // A type in the same package can hide the implicit import of String.
                TypeName packageString = TypeName.builder(supportType).className(TypeNames.STRING.className()).build();
                if (roundContext.typeInfo(packageString).isPresent()) {
                    support.reserveTypeName(TypeNames.STRING.className());
                }
            }
            for (String constant : jdbcConstants) {
                support.addField(field -> field.name(constant).accessModifier(AccessModifier.PACKAGE_PRIVATE)
                        .isStatic(true).isFinal(true).type(JdbcCodegenTypes.JDBC_TYPE)
                        .addContent(JdbcCodegenTypes.JDBC_TYPE).addContent(".").addContent(constant));
            }
            if (supportResultKinds) {
                for (String constant : List.of("UPDATE_COUNT", "ROWS")) {
                    support.addField(field -> field.name(constant).accessModifier(AccessModifier.PACKAGE_PRIVATE)
                            .isStatic(true).isFinal(true).type(JdbcCodegenTypes.CALL_RESULT_KIND)
                            .addContent(JdbcCodegenTypes.CALL_RESULT_KIND).addContent(".").addContent(constant));
                }
            }
            if (supportNullChecks) {
                TypeName valueType = TypeName.createFromGenericDeclaration("T");
                support.addMethod(method -> method.name("requireNonNull").isStatic(true)
                        .accessModifier(AccessModifier.PACKAGE_PRIVATE)
                        .addGenericArgument(TypeArgument.create(valueType)).returnType(valueType)
                        .addParameter(parameter -> parameter.name("value").type(valueType))
                        .addParameter(parameter -> parameter.name("message").type(TypeNames.STRING))
                        .addContent("return ").addContent(JdbcCodegenTypes.OBJECTS)
                        .addContentLine(".requireNonNull(value, message);"));
            }
            if (supportParameterLists) {
                support.addMethod(method -> method.name("of").isStatic(true)
                        .accessModifier(AccessModifier.PACKAGE_PRIVATE)
                        .returnType(PARAMETER_LIST)
                        .addParameter(Parameter.builder().name("names").type(TypeNames.STRING).vararg(true).build())
                        .addContent("return ").addContent(TypeNames.LIST).addContentLine(".of(names);"));
            }
            if (supportJdbcBridge) {
                TypeName statement = JdbcCodegenTypes.JDBC_CLIENT_STATEMENT;
                TypeName definition = TypeName.builder(TypeNames.SUPPLIER).addTypeArgument(statement).build();
                Parameter client = parameter(JdbcCodegenTypes.JDBC_CLIENT, "client");
                Parameter sql = parameter(TypeNames.STRING, "sql");
                Parameter logicalNames = parameter(PARAMETER_LIST, "logicalNames");
                Parameter namedOnly = parameter(TypeNames.PRIMITIVE_BOOLEAN, "namedOnly");
                if (plans.stream().anyMatch(plan -> plan.configured() && plan.callable() != null)) {
                    addBridge(support, "prepareCall", definition, client, sql, logicalNames, namedOnly,
                              parameter(TypeNames.PRIMITIVE_BOOLEAN, "leadingReturn"));
                }
                if (plans.stream().anyMatch(plan -> plan.configured() && plan.callable() == null)) {
                    addBridge(support, "prepareStatement", definition, client, sql, logicalNames, namedOnly);
                }
                if (plans.stream().anyMatch(plan -> !plan.configured())) {
                    addBridge(support, "createGenerated", statement, client, sql,
                              parameter(TypeNames.PRIMITIVE_INT, "parameterCount"));
                }
                for (boolean configured : List.of(false, true)) {
                    if (plans.stream().filter(plan -> plan.configured() == configured)
                            .flatMap(plan -> plan.parameterPlan().binds().stream())
                            .anyMatch(JdbcSqlParameterPlan.Bind::nullable)) {
                        Parameter destination = configured ? parameter(TypeNames.STRING, "name")
                                : parameter(TypeNames.PRIMITIVE_INT, "index");
                        addBridge(support, "bindNull", statement, parameter(statement, "statement"), destination,
                                  parameter(JdbcCodegenTypes.JDBC_TYPE, "type"));
                    }
                }
            }
            roundContext.addGeneratedType(supportType, support, repositoryType,
                                          repositoryInfo.interfaceInfo().originatingElementValue());
        }
        return supportType == null ? STANDARD : new JdbcGeneratedSupport(
                supportNullChecks ? supportType : JdbcCodegenTypes.OBJECTS,
                jdbcConstants.isEmpty() ? JdbcCodegenTypes.JDBC_TYPE : supportType,
                supportResultKinds ? supportType : JdbcCodegenTypes.CALL_RESULT_KIND,
                supportJdbcBridge ? supportType : JdbcCodegenTypes.GENERATED_JDBC_DATA,
                supportParameterLists ? supportType : TypeNames.LIST);
    }

    /**
     * Collects type and package names that can shadow generated references.
     *
     * @param type The type supplies nested and bounded references.
     * @param names The set receives the referenced names.
     */
    static void addTypeNames(TypeName type, Set<String> names) {
        visitTypeReferences(type, reference -> {
            names.add(reference.className());
            names.addAll(reference.enclosingNames());
            String packageName = reference.packageName();
            if (!packageName.isEmpty()) {
                int separator = packageName.indexOf('.');
                names.add(separator < 0 ? packageName : packageName.substring(0, separator));
            }
        });
    }

    /**
     * Collects inherited method names before naming generated helpers.
     *
     * @param typeInfo The metadata describes the current interface.
     * @param visited The set prevents repeated traversal of the same interface.
     * @param methodNames The set receives declared and inherited method names.
     */
    static void collectMethodNames(TypeInfo typeInfo,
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
     * Visits the declared and mapped types used by a repository method.
     *
     * @param plan The plan supplies the referenced types.
     * @param consumer The consumer receives each type.
     */
    static void visitPlanTypes(JdbcMethodPlan plan, Consumer<TypeName> consumer) {
        TypedElementInfo method = plan.method();
        consumer.accept(method.typeName());
        method.throwsChecked().forEach(consumer);
        method.typeParameters().forEach(consumer);
        method.parameterArguments().forEach(parameter -> consumer.accept(parameter.typeName()));
        if (plan.mappingKind() != JdbcMethodPlan.MappingKind.NONE) {
            consumer.accept(plan.mappedType());
        }
        plan.recordComponents().forEach(component -> consumer.accept(component.typeName()));
        if (plan.callable() != null) {
            plan.callable().components().forEach(output -> consumer.accept(output.valueType()));
        }
    }

    /**
     * Visits concrete type references, including generic arguments and bounds.
     *
     * @param type The type supplies nested references.
     * @param consumer The consumer receives each concrete reference.
     */
    static void visitTypeReferences(TypeName type, Consumer<TypeName> consumer) {
        if (!type.generic() && !type.wildcard()) {
            consumer.accept(type.boxed());
        }
        type.typeArguments().forEach(argument -> visitTypeReferences(argument, consumer));
        type.upperBounds().forEach(bound -> visitTypeReferences(bound, consumer));
        type.lowerBounds().forEach(bound -> visitTypeReferences(bound, consumer));
        type.componentType().ifPresent(component -> visitTypeReferences(component, consumer));
        type.enclosingType().ifPresent(owner -> visitTypeReferences(owner, consumer));
    }

    private static Parameter parameter(TypeName type, String name) {
        return Parameter.builder().type(type).name(name).build();
    }

    private static void addBridge(ClassModel.Builder support, String name, TypeName returnType, Parameter... parameters) {
        support.addMethod(method -> {
            method.name(name).isStatic(true).accessModifier(AccessModifier.PACKAGE_PRIVATE).returnType(returnType);
            StringJoiner arguments = new StringJoiner(", ");
            for (Parameter parameter : parameters) {
                method.addParameter(parameter);
                arguments.add(parameter.name());
            }
            method.addContent("return ").addContent(JdbcCodegenTypes.GENERATED_JDBC_DATA)
                    .addContent(".").addContent(name).addContent("(").addContent(arguments.toString()).addContentLine(");");
        });
    }

}
