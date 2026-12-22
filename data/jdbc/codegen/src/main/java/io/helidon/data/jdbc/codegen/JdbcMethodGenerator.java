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
import java.util.function.Consumer;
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
import io.helidon.common.types.ResolvedType;
import io.helidon.common.types.TypeName;
import io.helidon.common.types.TypeNames;
import io.helidon.common.types.TypedElementInfo;
import io.helidon.data.codegen.common.RepositoryInfo;

/**
 * Emits repository implementations as direct calls to the JDBC client.
 */
final class JdbcMethodGenerator {

    private static final List<TypeName> GENERATED_TYPES = List.of(JdbcCodegenTypes.JDBC_CLIENT,
                                                                  JdbcCodegenTypes.JDBC_CLIENT_STATEMENT,
                                                                  JdbcCodegenTypes.CALL,
                                                                  JdbcCodegenTypes.GENERATED_JDBC_DATA,
                                                                  JdbcCodegenTypes.JDBC_TYPE,
                                                                  JdbcCodegenTypes.DATA_EXCEPTION,
                                                                  JdbcCodegenTypes.OBJECTS,
                                                                  TypeName.create(Override.class));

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
     * @param classModel generated implementation
     * @param className The name identifies the generated implementation.
     * @param memberNames The names identify repository members visible to the implementation.
     */
    static void generate(CodegenContext codegenContext,
                         RoundContext roundContext,
                         RepositoryInfo repositoryInfo,
                         ClassModel.Builder classModel,
                         TypeName className,
                         Set<String> memberNames) {
        // Validate and name every method first so constructor dependencies and fields are complete before emission.
        List<TypedElementInfo> methods = JdbcTypeHierarchy.abstractMethods(repositoryInfo.interfaceInfo(), roundContext);
        Set<String> generatedNames = new HashSet<>();
        Set<String> mapperFieldNames = new HashSet<>();
        List<JdbcMethodPlan> plans = new ArrayList<>(methods.size());
        for (TypedElementInfo method : methods) {
            JdbcMethodPlan plan = JdbcMethodPlan.create(method, roundContext);
            String baseSuffix = CodegenUtil.toConstantName(
                    codegenContext.uniqueName(repositoryInfo.interfaceInfo(), method));
            // Constant conversion is lossy: distinct Java names such as findValue and find_Value normalize to the
            // same suffix. Reserve the final identifier as well as relying on signature-aware overload naming.
            String suffix = uniqueName(baseSuffix, generatedNames);
            plan.sqlFieldName(JdbcCodegenConstants.SQL_FIELD_PREFIX + suffix);
            plan.mapperFieldName(JdbcCodegenConstants.MAPPER_FIELD_PREFIX + suffix);
            mapperFieldNames.add(plan.mapperFieldName());
            plans.add(plan);
        }

        TypeName updateCountOwner = JdbcCodegenTypes.MATH;
        if (memberNames.contains("Math") && memberNames.contains("java") && plans.stream().anyMatch(
                plan -> plan.operation() == JdbcMethodPlan.Operation.UPDATE
                        && plan.method().typeName().equals(TypeNames.PRIMITIVE_INT))) {
            String baseName = className.className() + "UpdateCount";
            updateCountOwner = TypeName.builder(className).className(baseName).build();
            for (int index = 2; memberNames.contains(updateCountOwner.className())
                    || roundContext.typeInfo(updateCountOwner).isPresent(); index++) {
                updateCountOwner = TypeName.builder(className).className(baseName + index).build();
            }
            // A peer class can use Math when inherited names hide both Math and its package prefix here.
            TypeName repositoryType = repositoryInfo.interfaceInfo().typeName();
            ClassModel.Builder support = ClassModel.builder()
                    .type(updateCountOwner)
                    .copyright(CodegenUtil.copyright(JdbcRepositoryGenerator.GENERATOR, repositoryType, updateCountOwner))
                    .accessModifier(AccessModifier.PACKAGE_PRIVATE)
                    .addMethod(method -> method.name("toIntExact")
                            .isStatic(true)
                            .accessModifier(AccessModifier.PACKAGE_PRIVATE)
                            .returnType(TypeNames.PRIMITIVE_INT)
                            .addParameter(Parameter.builder().name("count").type(TypeNames.PRIMITIVE_LONG).build())
                            .addContent("return ").addContent(JdbcCodegenTypes.MATH).addContentLine(".toIntExact(count);"));
            roundContext.addGeneratedType(updateCountOwner, support, repositoryType,
                                          repositoryInfo.interfaceInfo().originatingElementValue());
        }
        TypeName countOwner = updateCountOwner;

        int nullableBindCount = 0;
        for (JdbcMethodPlan plan : plans) {
            for (JdbcSqlParameterPlan.Bind bind : plan.parameterPlan().binds()) {
                if (bind.nullable() && !plan.configured()) {
                    nullableBindCount++;
                }
            }
        }
        final String bindParameterMethodName;
        if (nullableBindCount > 1) {
            Set<String> repositoryMethodNames = new HashSet<>();
            JdbcGeneratedSupport.collectMethodNames(repositoryInfo.interfaceInfo(), new HashSet<>(), repositoryMethodNames);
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

        List<JdbcMethodPlan> mappingPlans = new ArrayList<>();
        for (JdbcMethodPlan plan : plans) {
            mappingPlans.add(plan);
            if (plan.callable() != null && plan.callable().aggregate()) {
                int index = 0;
                for (JdbcCallablePlan.Output output : plan.callable().components()) {
                    if (output.mapping() != null) {
                        output.mapping().mapperFieldName(uniqueName(plan.mapperFieldName() + "_OUTPUT_" + index++,
                                                                    mapperFieldNames));
                        mappingPlans.add(output.mapping());
                    }
                }
            }
        }
        if (plans.stream().anyMatch(plan -> plan.callable() != null)) {
            Set<String> inspected = new HashSet<>();
            Consumer<TypeName> reserve = type -> JdbcGeneratedSupport.visitTypeReferences(type, reference -> {
                if (reference.packageName().equals("java.lang") && JdbcScalarTypes.isScalar(reference)
                        && inspected.add(reference.className())) {
                    TypeName sibling = TypeName.builder(reference).packageName(className.packageName()).build();
                    if (roundContext.typeInfo(sibling).isPresent()) {
                        // A sibling type takes precedence over an implicit java.lang import in generated source.
                        classModel.reserveTypeName(reference.className());
                    }
                }
            });
            reserve.accept(TypeNames.STRING);
            mappingPlans.forEach(plan -> JdbcGeneratedSupport.visitPlanTypes(plan, reserve));
        }
        List<MapperDependency> mapperDependencies = mapperDependencies(mappingPlans, classModel);
        if (bindParameterMethodName != null) {
            memberNames.add(bindParameterMethodName);
        }
        JdbcGeneratedSupport support = JdbcGeneratedSupport.generate(roundContext, repositoryInfo, className, memberNames,
                                                                      plans, mappingPlans, mapperDependencies);
        TypeName nullCheckOwner = support.nullChecks();
        JdbcRepositoryClassGenerator.generateConstructor(classModel, repositoryInfo, mapperDependencies, plans, support);
        Map<ResolvedType, JdbcMethodPlan> recordMappers = new LinkedHashMap<>();
        for (JdbcMethodPlan mappingPlan : mappingPlans) {
            if (mappingPlan.mappingKind() == JdbcMethodPlan.MappingKind.RECORD) {
                JdbcMethodPlan first = recordMappers.putIfAbsent(ResolvedType.create(mappingPlan.mappedType()), mappingPlan);
                if (first == null) {
                    JdbcRecordMapperGenerator.generate(mappingPlan, mappingPlan.mapperFieldName(), classModel, nullCheckOwner);
                } else {
                    mappingPlan.mapperFieldName(first.mapperFieldName());
                }
            }
        }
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
            classModel.addMethod(method -> generateMethod(plan, method, bindParameterMethodName, countOwner,
                                                               support));
        }
        if (bindParameterMethodName != null) {
            classModel.addMethod(method -> generateBindParameter(method, bindParameterMethodName, support.jdbcBridge()));
        }
    }

    private static String uniqueName(String base, Set<String> names) {
        String candidate = base;
        for (int index = 2; !names.add(candidate); index++) {
            candidate = base + "_" + index;
        }
        return candidate;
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
     * @param countOwner The type provides exact update count conversion.
     * @param support The owners resolve generated static expressions outside inherited scope when necessary.
     */
    private static void generateMethod(JdbcMethodPlan plan,
                                       Method.Builder method,
                                       String bindParameterMethodName,
                                       TypeName countOwner,
                                       JdbcGeneratedSupport support) {
        TypeName nullCheckOwner = support.nullChecks();
        TypeName jdbcTypeOwner = support.jdbcTypes();
        TypedElementInfo declaration = plan.method();
        boolean intUpdate = plan.operation() == JdbcMethodPlan.Operation.UPDATE
                && declaration.typeName().equals(TypeNames.PRIMITIVE_INT);
        Map<String, String> typeNames = new LinkedHashMap<>();
        if (!declaration.typeParameters().isEmpty()) {
            Set<String> referencedNames = new HashSet<>();
            GENERATED_TYPES.forEach(type -> JdbcGeneratedSupport.addTypeNames(type, referencedNames));
            JdbcGeneratedSupport.addTypeNames(nullCheckOwner, referencedNames);
            JdbcGeneratedSupport.addTypeNames(jdbcTypeOwner, referencedNames);
            JdbcGeneratedSupport.addTypeNames(support.callResultKinds(), referencedNames);
            JdbcGeneratedSupport.addTypeNames(support.jdbcBridge(), referencedNames);
            JdbcGeneratedSupport.addTypeNames(declaration.typeName(), referencedNames);
            declaration.parameterArguments().forEach(parameter ->
                    JdbcGeneratedSupport.addTypeNames(parameter.typeName(), referencedNames));
            declaration.throwsChecked().forEach(type -> JdbcGeneratedSupport.addTypeNames(type, referencedNames));
            declaration.typeParameters().forEach(type -> JdbcGeneratedSupport.addTypeNames(type, referencedNames));
            if (intUpdate) {
                JdbcGeneratedSupport.addTypeNames(countOwner, referencedNames);
            }
            if (plan.callable() != null) {
                // Aggregate mapping uses component types and their boxed class literals only in the method body.
                for (JdbcCallablePlan.Output output : plan.callable().components()) {
                    JdbcGeneratedSupport.addTypeNames(output.valueType(), referencedNames);
                }
            }
            Set<String> occupied = new HashSet<>(referencedNames);
            declaration.typeParameters().forEach(type -> occupied.add(type.className()));
            // Rename declarations and uses together so concrete types and package prefixes remain visible in the override.
            for (TypeName type : declaration.typeParameters()) {
                String name = type.className();
                if (referencedNames.contains(name)) {
                    String replacement = JdbcCodegenConstants.GENERATED_VARIABLE_PREFIX + name;
                    while (!occupied.add(replacement)) {
                        replacement = JdbcCodegenConstants.GENERATED_VARIABLE_PREFIX + replacement;
                    }
                    typeNames.put(name, replacement);
                }
            }
        }
        method.name(declaration.elementName())
                .returnType(renameTypeVariables(declaration.typeName(), typeNames))
                .addAnnotation(Annotation.create(Override.class));
        declaration.typeParameters().forEach(type ->
                method.addGenericArgument(TypeArgument.create(renameTypeVariables(type, typeNames))));
        // Parameter names do not affect Java method signatures. Rename colliding implementation parameters
        // while preserving their SQL bindings.
        Set<String> generatedFieldNames = new HashSet<>();
        generatedFieldNames.add(nullCheckOwner.className());
        generatedFieldNames.add(jdbcTypeOwner.className());
        generatedFieldNames.add(support.callResultKinds().className());
        JdbcGeneratedSupport.addTypeNames(support.jdbcBridge(), generatedFieldNames);
        generatedFieldNames.add(JdbcCodegenConstants.JDBC_CLIENT_NAME);
        generatedFieldNames.add(plan.sqlFieldName());
        generatedFieldNames.add(JdbcCodegenConstants.OPTIONAL_VALUE_PARAMETER_NAME);
        generatedFieldNames.add(JdbcCodegenConstants.ROW_PARAMETER_NAME);
        if (plan.mappingKind() != JdbcMethodPlan.MappingKind.SCALAR) {
            generatedFieldNames.add(plan.mapperFieldName());
        }
        // The class model can qualify a type to resolve an import collision. Reserve the package prefix as well.
        for (TypeName qualifier : List.of(JdbcCodegenTypes.JDBC_TYPE, JdbcCodegenTypes.GENERATED_JDBC_DATA)) {
            generatedFieldNames.add(qualifier.className());
            String packageName = qualifier.packageName();
            int separator = packageName.indexOf('.');
            generatedFieldNames.add(separator < 0 ? packageName : packageName.substring(0, separator));
        }
        // Reserve Objects across execution types so generated null checks resolve to java.util.Objects.
        generatedFieldNames.add(JdbcCodegenTypes.OBJECTS.className());
        if (intUpdate) {
            generatedFieldNames.add(JdbcCodegenTypes.MATH.className());
            generatedFieldNames.add(countOwner.className());
        }
        if (plan.callable() != null) {
            generatedFieldNames.add(JdbcCodegenTypes.JDBC_CLIENT.className());
            // Component mapper names are final after service resolution and record mapper reuse.
            for (JdbcCallablePlan.Output output : plan.callable().components()) {
                if (output.mapping() != null) {
                    generatedFieldNames.add(output.mapping().mapperFieldName());
                }
            }
        }
        Map<String, String> parameterNames = new LinkedHashMap<>();
        Set<String> generatedParameterNames = new HashSet<>();
        for (TypedElementInfo parameter : plan.method().parameterArguments()) {
            String parameterName = parameter.elementName();
            // Repeat the prefix when an application parameter already occupies the first generated name.
            while (generatedFieldNames.contains(parameterName) || generatedParameterNames.contains(parameterName)) {
                parameterName = JdbcCodegenConstants.GENERATED_VARIABLE_PREFIX + parameterName;
            }
            generatedParameterNames.add(parameterName);
            parameterNames.put(parameter.elementName(), parameterName);
            method.addParameter(Parameter.builder()
                                        .name(parameterName)
                                        .type(renameTypeVariables(parameter.typeName(), typeNames))
                                        .build());
        }
        declaration.throwsChecked().forEach(type -> method.addThrows(renameTypeVariables(type, typeNames)));
        String statementName = JdbcCodegenConstants.JDBC_STATEMENT_NAME;
        int statementNameSuffix = 2;
        // Repository parameter names are in method scope, so the generated statement variable must avoid them.
        while (generatedParameterNames.contains(statementName)) {
            statementName = JdbcCodegenConstants.JDBC_STATEMENT_NAME + statementNameSuffix++;
        }
        if (plan.callable() != null && plan.callable().control() != null) {
            method.addContent(nullCheckOwner).addContent(".requireNonNull(")
                    .addContent(parameterNames.get(plan.callable().control().elementName()))
                    .addContentLine(", \"The callable callback must not be null.\");");
        }
        method.addContent(JdbcCodegenTypes.JDBC_CLIENT_STATEMENT)
                .addContent(" ")
                .addContent(statementName)
                .addContent(" = ");
        if (plan.reference() != null) {
            method.addContent("this.").addContent(plan.sqlFieldName()).addContentLine(".get();");
        } else {
            method.addContent(support.jdbcBridge())
                    .addContent(".createGenerated(")
                    .addContent(JdbcCodegenConstants.JDBC_CLIENT_NAME)
                    .addContent(", ")
                    .addContent(plan.sqlFieldName())
                    .addContent(", ")
                    .addContent(String.valueOf(plan.parameterPlan().parameterCount()))
                    .addContentLine(");");
        }
        for (JdbcSqlParameterPlan.Bind bind : plan.parameterPlan().binds()) {
            addBind(method, statementName, parameterNames, bind, plan.configured() ? null : bindParameterMethodName,
                    support);
        }
        if (plan.callable() == null) {
            addTerminal(plan, method, statementName, countOwner);
        } else {
            JdbcCallableGenerator.terminal(plan, method, statementName, parameterNames,
                                           type -> renameTypeVariables(type, typeNames), support);
        }
    }

    private static TypeName renameTypeVariables(TypeName type, Map<String, String> names) {
        if (names.isEmpty()) {
            return type;
        }
        TypeName.Builder result = TypeName.builder(type);
        if (type.generic() && !type.wildcard() && type.packageName().isEmpty()) {
            result.className(names.getOrDefault(type.className(), type.className()));
        }
        result.typeArguments(type.typeArguments().stream().map(argument -> renameTypeVariables(argument, names)).toList())
                .upperBounds(type.upperBounds().stream().map(bound -> renameTypeVariables(bound, names)).toList())
                .lowerBounds(type.lowerBounds().stream().map(bound -> renameTypeVariables(bound, names)).toList());
        type.componentType().ifPresent(component -> result.componentType(renameTypeVariables(component, names)));
        type.enclosingType().ifPresent(owner -> result.enclosingType(renameTypeVariables(owner, names)));
        return result.build();
    }

    /**
     * Emits an ordinary bind or a nullable typed-null branch.
     *
     * @param method generated method
     * @param statementName local statement variable
     * @param parameterNames source-to-generated parameter names
     * @param bind physical bind
     * @param bindParameterMethodName shared nullable-bind helper, or {@code null} to emit the branch inline
     * @param support The types provide the JDBC constants and bridge methods.
     */
    private static void addBind(Method.Builder method,
                                String statementName,
                                Map<String, String> parameterNames,
                                JdbcSqlParameterPlan.Bind bind,
                                String bindParameterMethodName,
                                JdbcGeneratedSupport support) {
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
                    .addContent(support.jdbcTypes())
                    .addContent(".")
                    .addContent(bind.nullJdbcTypeConstant())
                    .addContentLine(");");
            return;
        }
        method.addContent("if (")
                .addContent(parameterName)
                .addContentLine(" == null) {")
                .addContent(support.jdbcBridge())
                .addContent(".bindNull(")
                .addContent(statementName)
                .addContent(", ")
                .addContent(destination)
                .addContent(", ")
                .addContent(support.jdbcTypes())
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
     * @param jdbcBridge The type provides the typed SQL null binding method.
     */
    private static void generateBindParameter(Method.Builder method, String methodName, TypeName jdbcBridge) {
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
                .addContent(jdbcBridge)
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
     * @param countOwner The type provides exact update count conversion.
     */
    private static void addTerminal(JdbcMethodPlan plan,
                                    Method.Builder method,
                                    String statementName,
                                    TypeName countOwner) {
        // Use terminals that finish JDBC work before the repository method returns.
        if (plan.operation() == JdbcMethodPlan.Operation.UPDATE) {
            if (plan.method().typeName().equals(TypeNames.PRIMITIVE_VOID)) {
                method.addContent(statementName).addContentLine(".execute();");
            } else if (plan.method().typeName().equals(TypeNames.PRIMITIVE_INT)) {
                method.addContent("return ")
                        .addContent(countOwner)
                        .addContent(".toIntExact(")
                        .addContent(statementName)
                        .addContentLine(".execute());");
            } else {
                method.addContent("return ").addContent(statementName).addContentLine(".execute();");
            }
            return;
        }

        method.addContent("return ")
                .addContent(statementName);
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
