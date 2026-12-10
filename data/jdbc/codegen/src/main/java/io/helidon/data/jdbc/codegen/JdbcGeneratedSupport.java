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
import java.util.Set;
import java.util.TreeSet;

import io.helidon.codegen.CodegenUtil;
import io.helidon.codegen.RoundContext;
import io.helidon.codegen.classmodel.ClassModel;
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
 */
record JdbcGeneratedSupport(TypeName nullChecks, TypeName jdbcTypes, TypeName callResultKinds) {
    private static final JdbcGeneratedSupport STANDARD = new JdbcGeneratedSupport(JdbcCodegenTypes.OBJECTS,
                                                                                JdbcCodegenTypes.JDBC_TYPE,
                                                                                JdbcCodegenTypes.CALL_RESULT_KIND);

    /**
     * Generates a peer only when inherited names hide both a type and its package prefix.
     *
     * @param roundContext The context owns generated types in the current round.
     * @param repositoryInfo The metadata describes the repository contract.
     * @param className The name identifies the generated implementation.
     * @param memberNames The names identify inherited and generated members.
     * @param plans The plans describe the repository methods.
     * @param mappingPlans The plans include aggregate component mappers.
     * @param mapperDependencies The dependencies identify injected row mappers.
     * @return The types provide the null checks and constants used by the generated implementation.
     */
    static JdbcGeneratedSupport generate(RoundContext roundContext,
                                         RepositoryInfo repositoryInfo,
                                         TypeName className,
                                         Set<String> memberNames,
                                         List<JdbcMethodPlan> plans,
                                         List<JdbcMethodPlan> mappingPlans,
                                         List<JdbcMethodGenerator.MapperDependency> mapperDependencies) {
        boolean supportNullChecks = memberNames.contains("java") && memberNames.contains("Objects")
                && (mappingPlans.stream().anyMatch(plan -> plan.mappingKind() == JdbcMethodPlan.MappingKind.RECORD)
                || plans.stream().anyMatch(plan -> plan.callable() != null
                        && (plan.callable().control() != null || !plan.callable().snapshot()
                        && !plan.method().typeName().equals(TypeNames.PRIMITIVE_VOID))));
        boolean supportJdbcTypes = memberNames.contains("java") && memberNames.contains("JDBCType");
        boolean supportResultKinds = memberNames.contains("io") && memberNames.contains("JdbcClient")
                && plans.stream().anyMatch(plan -> plan.callable() != null
                        && plan.callable().outputs().isEmpty() && plan.callable().control() == null
                        && !plan.callable().snapshot() && !plan.method().typeName().equals(TypeNames.PRIMITIVE_VOID));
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
        if (supportNullChecks || !jdbcConstants.isEmpty() || supportResultKinds) {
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
                addTypeNames(plan.method().typeName(), occupied);
                plan.method().throwsChecked().forEach(type -> addTypeNames(type, occupied));
                plan.method().typeParameters().forEach(type -> {
                    occupied.add(type.className());
                    addTypeNames(type, occupied);
                });
                if (plan.mappingKind() != JdbcMethodPlan.MappingKind.NONE) {
                    addTypeNames(plan.mappedType(), occupied);
                }
                if (plan.callable() != null) {
                    plan.callable().components().forEach(output -> addTypeNames(output.valueType(), occupied));
                }
                plan.method().parameterArguments().forEach(parameter -> {
                    occupied.add(parameter.elementName());
                    occupied.add(JdbcSqlParameterPlan.effectiveName(parameter));
                    addTypeNames(parameter.typeName(), occupied);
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
            roundContext.addGeneratedType(supportType, support, repositoryType,
                                          repositoryInfo.interfaceInfo().originatingElementValue());
        }
        return supportType == null ? STANDARD : new JdbcGeneratedSupport(
                supportNullChecks ? supportType : JdbcCodegenTypes.OBJECTS,
                jdbcConstants.isEmpty() ? JdbcCodegenTypes.JDBC_TYPE : supportType,
                supportResultKinds ? supportType : JdbcCodegenTypes.CALL_RESULT_KIND);
    }

    /**
     * Collects type and package names that can shadow generated references.
     *
     * @param type The type supplies nested and bounded references.
     * @param names The set receives the referenced names.
     */
    static void addTypeNames(TypeName type, Set<String> names) {
        if (!type.generic() && !type.wildcard()) {
            TypeName boxed = type.boxed();
            names.add(boxed.className());
            names.addAll(boxed.enclosingNames());
            String packageName = boxed.packageName();
            if (!packageName.isEmpty()) {
                int separator = packageName.indexOf('.');
                names.add(separator < 0 ? packageName : packageName.substring(0, separator));
            }
        }
        type.typeArguments().forEach(argument -> addTypeNames(argument, names));
        type.upperBounds().forEach(bound -> addTypeNames(bound, names));
        type.lowerBounds().forEach(bound -> addTypeNames(bound, names));
        type.componentType().ifPresent(component -> addTypeNames(component, names));
        type.enclosingType().ifPresent(owner -> addTypeNames(owner, names));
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

}
