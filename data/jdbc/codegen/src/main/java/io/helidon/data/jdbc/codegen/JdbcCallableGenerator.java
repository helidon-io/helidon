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
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

import io.helidon.codegen.classmodel.Method;
import io.helidon.common.types.TypeName;
import io.helidon.common.types.TypeNames;

final class JdbcCallableGenerator {
    private JdbcCallableGenerator() {
    }

    static void terminal(JdbcMethodPlan plan, Method.Builder method, String statement, Map<String, String> parameters,
                         UnaryOperator<TypeName> renderType, JdbcGeneratedSupport support) {
        JdbcCallablePlan call = plan.callable();
        TypeName nullCheckOwner = support.nullChecks();
        TypeName jdbcTypeOwner = support.jdbcTypes();
        TypeName callResultKindOwner = support.callResultKinds();
        Set<String> names = new HashSet<>(parameters.values());
        names.add(statement);
        String callName = unique("__helidonCall", names);
        String result = unique("__helidonResult", names);
        String row = unique("__helidonRow", names);
        method.addContent(JdbcCodegenTypes.CALL).addContent(" ").addContent(callName)
                .addContent(" = ").addContent(statement).addContentLine(".call();");
        for (JdbcCallablePlan.Output output : call.outputs()) {
            method.addContent(callName);
            if (output.marker().isEmpty()) {
                method.addContent(".returns(");
            } else {
                method.addContent(".out(").addContentLiteral(output.name()).addContent(", ");
                if (!plan.configured()) {
                    method.addContent(String.valueOf(output.index())).addContent(", ");
                }
            }
            method.addContent(jdbcTypeOwner).addContent(".").addContent(output.type());
            if (!output.typeName().isEmpty()) {
                method.addContent(", ").addContentLiteral(output.typeName());
            } else if (output.scale() >= 0) {
                method.addContent(", ").addContent(String.valueOf(output.scale()));
            }
            method.addContentLine(");");
        }
        if (call.control() != null) {
            if (!call.consumer()) {
                method.addContent("return ");
            }
            method.addContent(callName).addContent(call.consumer() ? ".consume(" : ".map(")
                    .addContent(parameters.get(call.control().elementName())).addContentLine(");");
        } else if (plan.method().typeName().equals(TypeNames.PRIMITIVE_VOID)) {
            method.addContent(callName).addContentLine(".execute();");
        } else if (call.snapshot()) {
            method.addContent("return ").addContent(callName).addContentLine(".outputs();");
        } else {
            method.addContent("return ").addContent(callName).addContent(".map(").addContent(result)
                    .addContentLine(" -> {");
            method.addContent(nullCheckOwner).addContent(".requireNonNull(").addContent(result)
                    .addContentLine(", \"The callable result must not be null.\");");
            if (!call.outputs().isEmpty()) {
                method.addContent(result).addContentLine(".skipRemainingResults();");
                if (call.aggregate()) {
                    Map<JdbcCallablePlan.Output, String> locals = new LinkedHashMap<>();
                    // Read scalars before cursors. Locals preserve record constructor order.
                    List<JdbcCallablePlan.Output> ordered = new ArrayList<>(call.components());
                    ordered.sort(Comparator.comparing(output -> output.type().equals("REF_CURSOR")));
                    int nextOutputIndex = 1;
                    for (JdbcCallablePlan.Output output : ordered) {
                        String local;
                        // Continue after each attempt so earlier occupied names are checked only once.
                        do {
                            local = nextOutputIndex == 1 ? "__helidonOutput" : "__helidonOutput" + nextOutputIndex;
                            nextOutputIndex++;
                        } while (!names.add(local));
                        locals.put(output, local);
                        method.addContent(renderType.apply(output.valueType())).addContent(" ").addContent(local)
                                .addContent(" = ");
                        output(method, output, output.valueType(), result, row, nullCheckOwner);
                        method.addContentLine(";");
                    }
                    JdbcRecordMapperGenerator.addConstructor(method, plan.method().typeName());
                    for (int index = 0; index < call.components().size(); index++) {
                        if (index > 0) {
                            method.addContent(", ");
                        }
                        method.addContent(locals.get(call.components().get(index)));
                    }
                    method.addContentLine(");");
                } else {
                    method.addContent("return ");
                    output(method, call.outputs().getFirst(), plan.method().typeName(), result, row, nullCheckOwner);
                    method.addContentLine(";");
                }
            } else {
                method.addContent("while (").addContent(result).addContent(".resultKind() == ")
                        .addContent(callResultKindOwner).addContentLine(".UPDATE_COUNT) {")
                        .addContent(result).addContentLine(".next();").addContentLine("}");
                method.addContent("if (").addContent(result).addContent(".resultKind() != ")
                        .addContent(callResultKindOwner).addContentLine(".ROWS) {")
                        .addContent("throw new ").addContent(JdbcCodegenTypes.DATA_EXCEPTION)
                        .addContentLine("(\"The callable statement returned no direct rows.\");")
                        .addContentLine("}").addContent("return ").addContent(result).addContent(".rows(");
                boolean nullable = plan.returnShape() == JdbcMethodPlan.ReturnShape.OPTIONAL
                        && plan.mappingKind() == JdbcMethodPlan.MappingKind.SCALAR;
                mapper(method, plan, row, nullable, nullCheckOwner);
                method.addContent(")");
                cardinality(method, plan.method().typeName());
                if (nullable) {
                    method.addContent(".flatMap(").addContent(row).addContent(" -> ").addContent(row).addContent(")");
                }
                method.addContentLine(";");
            }
            method.decreaseContentPadding().addContentLine("});");
        }
    }

    private static void output(Method.Builder method, JdbcCallablePlan.Output output, TypeName type,
                               String result, String row, TypeName nullCheckOwner) {
        if (!output.type().equals("REF_CURSOR")) {
            boolean optional = type.isOptional();
            TypeName scalar = optional ? type.typeArguments().getFirst() : type;
            method.addContent(result).addContent(optional ? ".optional(" : ".get(")
                    .addContentLiteral(output.name()).addContent(", ").addContent(scalar.boxed()).addContent(".class)");
            return;
        }
        // Optional<List<T>> describes cursor presence. Optional scalar mapping permits a SQL NULL column.
        boolean optionalList = type.isOptional() && type.typeArguments().getFirst().isList();
        boolean nullable = type.isOptional() && !optionalList
                && output.mapping().mappingKind() == JdbcMethodPlan.MappingKind.SCALAR;
        method.addContent(result).addContent(optionalList ? ".optionalCursor(" : ".cursor(")
                .addContentLiteral(output.name()).addContent(", ");
        mapper(method, output.mapping(), row, nullable, nullCheckOwner);
        method.addContent(")");
        if (optionalList) {
            method.addContent(".map(").addContent(row).addContent(" -> ").addContent(row).addContent(".list())");
        } else {
            cardinality(method, type);
            if (nullable) {
                // Flatten after checking cardinality so a SQL NULL value cannot hide extra rows.
                method.addContent(".flatMap(").addContent(row).addContent(" -> ").addContent(row).addContent(")");
            }
        }
    }

    private static void mapper(Method.Builder method, JdbcMethodPlan plan, String row, boolean nullable,
                               TypeName nullCheckOwner) {
        if (plan.mappingKind() == JdbcMethodPlan.MappingKind.SCALAR) {
            method.addContent(row).addContent(" -> ").addContent(nullCheckOwner).addContent(".requireNonNull(")
                    .addContent(row).addContent(", \"The current row must not be null.\")")
                    .addContent(nullable ? ".optional(1, " : ".get(1, ")
                    .addContent(plan.mappedType().boxed()).addContent(".class)");
            return;
        }
        method.addContent(switch (plan.mappingKind()) {
        case RECORD -> plan.mapperFieldName();
        case SERVICE, EXPLICIT -> "this." + plan.mapperFieldName();
        case NONE, SCALAR -> throw new IllegalStateException("A callable row source requires a mapper.");
        });
    }

    private static void cardinality(Method.Builder method, TypeName type) {
        method.addContent(type.isOptional() ? ".optional()" : type.isList() ? ".list()" : ".one()");
    }

    private static String unique(String base, Set<String> names) {
        String candidate = base;
        for (int index = 2; !names.add(candidate); index++) {
            candidate = base + index;
        }
        return candidate;
    }
}
