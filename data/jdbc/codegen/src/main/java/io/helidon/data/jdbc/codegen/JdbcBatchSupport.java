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

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import io.helidon.codegen.CodegenUtil;
import io.helidon.codegen.RoundContext;
import io.helidon.codegen.classmodel.ClassModel;
import io.helidon.codegen.classmodel.Parameter;
import io.helidon.codegen.classmodel.TypeArgument;
import io.helidon.common.types.AccessModifier;
import io.helidon.common.types.TypeInfo;
import io.helidon.common.types.TypeName;
import io.helidon.common.types.TypeNames;
import io.helidon.common.types.TypedElementInfo;

/**
 * Routes static expressions through a peer when repository members hide both names for their owner.
 */
record JdbcBatchSupport(Map<TypeName, TypeName> owners) {
    static final JdbcBatchSupport DIRECT = new JdbcBatchSupport(Map.of());

    static JdbcBatchSupport generate(RoundContext context,
                                     TypeInfo repository,
                                     TypeName implementation,
                                     JdbcTypeHierarchy.MemberNames members,
                                     Set<TypeName> batchTypes,
                                     Set<TypeName> hiddenOwners,
                                     List<JdbcMethodPlan> plans) {
        Set<String> occupied = new HashSet<>(members.types());
        occupied.addAll(members.fields());
        Set<TypeName> referencedTypes = new HashSet<>(batchTypes);
        for (JdbcMethodPlan plan : plans) {
            occupied.add(plan.sqlFieldName());
            occupied.add(plan.mapperFieldName());
            JdbcTypeHierarchy.collectReferencedTypes(plan.method().typeName(), referencedTypes);
            plan.method().typeParameters().forEach(type -> occupied.add(type.className()));
            plan.method().throwsChecked().forEach(type -> JdbcTypeHierarchy.collectReferencedTypes(type, referencedTypes));
            for (TypedElementInfo parameter : plan.method().parameterArguments()) {
                occupied.add(parameter.elementName());
                JdbcTypeHierarchy.collectReferencedTypes(parameter.typeName(), referencedTypes);
            }
        }
        referencedTypes.forEach(type -> {
            occupied.add(type.className());
            occupied.addAll(type.enclosingNames());
        });
        String baseName = implementation.className() + "Support";
        TypeName supportType = TypeName.builder(implementation).className(baseName).build();
        for (int suffix = 2; occupied.contains(supportType.className())
                || context.typeInfo(supportType).isPresent() || context.generatedType(supportType).isPresent(); suffix++) {
            supportType = TypeName.builder(implementation).className(baseName + suffix).build();
        }
        ClassModel.Builder peer = ClassModel.builder()
                .type(supportType)
                .accessModifier(AccessModifier.PACKAGE_PRIVATE)
                .copyright(CodegenUtil.copyright(JdbcRepositoryGenerator.GENERATOR, repository.typeName(), supportType))
                .addConstructor(constructor -> constructor.accessModifier(AccessModifier.PRIVATE));
        if (hiddenOwners.contains(JdbcCodegenTypes.OBJECTS)) {
            TypeName valueType = TypeName.createFromGenericDeclaration("T");
            peer.addMethod(method -> method.name("requireNonNull")
                    .accessModifier(AccessModifier.PACKAGE_PRIVATE)
                    .isStatic(true)
                    .addGenericArgument(TypeArgument.create(valueType))
                    .returnType(valueType)
                    .addParameter(parameter("value", valueType))
                    .addParameter(parameter("message", TypeNames.STRING))
                    .addContent("return ").addContent(JdbcCodegenTypes.OBJECTS)
                    .addContentLine(".requireNonNull(value, message);"));
        }
        if (hiddenOwners.contains(JdbcCodegenTypes.INT_STREAM)) {
            forward(peer, JdbcCodegenTypes.INT_STREAM, JdbcCodegenTypes.INT_STREAM, "range",
                    parameter("start", TypeNames.PRIMITIVE_INT), parameter("end", TypeNames.PRIMITIVE_INT));
        }
        if (hiddenOwners.contains(JdbcCodegenTypes.JDBC_TYPE)) {
            Set<String> constants = plans.stream().flatMap(plan -> plan.parameterPlan().binds().stream())
                    .filter(JdbcSqlParameterPlan.Bind::nullable)
                    .map(JdbcSqlParameterPlan.Bind::nullJdbcTypeConstant)
                    .collect(Collectors.toCollection(TreeSet::new));
            for (String constant : constants) {
                peer.addField(field -> field.name(constant).accessModifier(AccessModifier.PACKAGE_PRIVATE)
                        .isStatic(true).isFinal(true).type(JdbcCodegenTypes.JDBC_TYPE)
                        .addContent(JdbcCodegenTypes.JDBC_TYPE).addContent("." + constant));
            }
        }
        if (hiddenOwners.contains(JdbcCodegenTypes.CONFIG)) {
            peer.addField(field -> field.name("CONFIG_VALUE").accessModifier(AccessModifier.PACKAGE_PRIVATE)
                    .isStatic(true).isFinal(true).type(JdbcCodegenTypes.CONFIG_TYPE)
                    .addContent(JdbcCodegenTypes.CONFIG).addContent(".Type.VALUE"));
        }
        TypeName inputNames = TypeName.builder(TypeNames.LIST).addTypeArgument(TypeNames.STRING).build();
        if (hiddenOwners.contains(TypeNames.LIST)) {
            forward(peer, TypeNames.LIST, inputNames, "of",
                    Parameter.builder().name("names").type(TypeNames.STRING).vararg(true).build());
        }
        if (hiddenOwners.contains(JdbcCodegenTypes.GENERATED_JDBC_DATA)) {
            TypeName bridge = JdbcCodegenTypes.GENERATED_JDBC_DATA;
            TypeName statement = JdbcCodegenTypes.JDBC_CLIENT_STATEMENT;
            TypeName supplier = TypeName.builder(TypeNames.SUPPLIER).addTypeArgument(statement).build();
            Parameter client = parameter("client", JdbcCodegenTypes.JDBC_CLIENT);
            Parameter sql = parameter("sql", TypeNames.STRING);
            if (plans.stream().anyMatch(plan -> !plan.configured())) {
                forward(peer, bridge, statement, "createGenerated", client, sql, parameter("count", TypeNames.PRIMITIVE_INT));
            }
            if (plans.stream().anyMatch(plan -> plan.configured() && plan.operation() == JdbcMethodPlan.Operation.BATCH)) {
                forward(peer, bridge, supplier, "prepareBatch", client, sql, parameter("count", TypeNames.PRIMITIVE_INT),
                        parameter("names", inputNames), parameter("namedOnly", TypeNames.PRIMITIVE_BOOLEAN));
            }
            if (plans.stream().anyMatch(plan -> plan.configured() && plan.operation() != JdbcMethodPlan.Operation.BATCH
                    && plan.method().parameterArguments().stream().anyMatch(p -> p.hasAnnotation(JdbcCodegenTypes.DATA_PARAM)))) {
                forward(peer, bridge, supplier, "prepareNamed", client, sql, parameter("names", inputNames));
            }
            for (boolean configured : List.of(false, true)) {
                if (plans.stream().anyMatch(plan -> plan.configured() == configured
                        && plan.operation() != JdbcMethodPlan.Operation.BATCH
                        && plan.parameterPlan().binds().stream().anyMatch(JdbcSqlParameterPlan.Bind::nullable))) {
                    forward(peer, bridge, statement, "bindNull", parameter("statement", statement),
                            parameter("input", configured ? TypeNames.STRING : TypeNames.PRIMITIVE_INT),
                            parameter("type", JdbcCodegenTypes.JDBC_TYPE));
                }
            }
        }
        context.addGeneratedType(supportType, peer, repository.typeName(), repository.originatingElementValue());
        Map<TypeName, TypeName> owners = new HashMap<>();
        for (TypeName owner : hiddenOwners) {
            owners.put(owner, supportType);
        }
        return new JdbcBatchSupport(Map.copyOf(owners));
    }

    TypeName owner(TypeName type) {
        return owners.getOrDefault(type, type);
    }

    private static Parameter parameter(String name, TypeName type) {
        return Parameter.builder().name(name).type(type).build();
    }

    private static void forward(ClassModel.Builder peer, TypeName owner, TypeName result, String name, Parameter... parameters) {
        String arguments = Arrays.stream(parameters).map(Parameter::name).collect(Collectors.joining(", "));
        peer.addMethod(method -> {
            method.name(name).returnType(result).accessModifier(AccessModifier.PACKAGE_PRIVATE).isStatic(true);
            for (Parameter parameter : parameters) {
                method.addParameter(parameter);
            }
            method.addContent("return ").addContent(owner).addContentLine("." + name + "(" + arguments + ");");
        });
    }
}
