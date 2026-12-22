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
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import io.helidon.codegen.classmodel.Method;
import io.helidon.common.types.TypeName;
import io.helidon.common.types.TypeNames;
import io.helidon.common.types.TypedElementInfo;

/**
 * Generates adapters that advance batch sources together and pass their values to {@code executeBatch}.
 */
final class JdbcBatchGenerator {
    static final List<TypeName> ADAPTER_TYPES = List.of(
            TypeNames.OBJECT,
            JdbcCodegenTypes.ITERABLE,
            JdbcCodegenTypes.ITERATOR,
            JdbcCodegenTypes.IDENTITY_HASH_MAP,
            JdbcCodegenTypes.ILLEGAL_ARGUMENT_EXCEPTION,
            JdbcCodegenTypes.NO_SUCH_ELEMENT_EXCEPTION,
            JdbcCodegenTypes.JDBC_CLIENT);
    static final Set<TypeName> STATIC_QUALIFIER_TYPES = Set.of(
            JdbcCodegenTypes.INT_STREAM,
            JdbcCodegenTypes.OBJECTS,
            JdbcCodegenTypes.GENERATED_JDBC_DATA,
            JdbcCodegenTypes.JDBC_TYPE);

    private JdbcBatchGenerator() {
    }

    static void generate(JdbcMethodPlan plan, Method.Builder method, Map<String, String> parameterNames,
                         Set<String> names, String statement, JdbcBatchSupport support) {
        JdbcBatchPlan batch = plan.batchPlan();
        names.add(statement);
        String rows = unique(names, "rows");
        String bindings = unique(names, "bindings");
        String row = unique(names, "row");
        String index = unique(names, "index");
        Set<String> typeParameterNames = plan.method().typeParameters().stream()
                .map(TypeName::className)
                .collect(Collectors.toSet());
        TypeName nullChecks = support.owner(JdbcCodegenTypes.OBJECTS);
        List<String> iterators = new ArrayList<>();
        List<String> elements = new ArrayList<>();
        List<String> available = new ArrayList<>();
        for (JdbcBatchPlan.Source source : batch.sources()) {
            method.addContent(nullChecks).addContent(".requireNonNull(")
                    .addContent(parameterNames.get(source.parameter().elementName()))
                    .addContentLine(", \"The batch source must not be null.\");");
            iterators.add(unique(names, "iterator"));
            elements.add(unique(names, "element"));
            available.add(unique(names, "available"));
        }
        method.addContent(JdbcCodegenTypes.JDBC_CLIENT_STATEMENT).addContent(" " + statement + " = ");
        if (plan.configured()) {
            method.addContent("this.").addContent(plan.sqlFieldName()).addContentLine(".get();");
        } else {
            method.addContent(support.owner(JdbcCodegenTypes.GENERATED_JDBC_DATA)).addContent(".createGenerated(")
                    .addContent(JdbcCodegenConstants.JDBC_CLIENT_NAME).addContent(", " + plan.sqlFieldName() + ", ")
                    .addContent(String.valueOf(plan.parameterPlan().parameterCount())).addContentLine(");");
        }
        // Open the iterators inside the adapter so a failure consumes the statement like any other capture failure.
        method.addContent(JdbcCodegenTypes.ITERABLE).addContent("<");
        addTypeReference(method, TypeNames.OBJECT, typeParameterNames).addContent("[]> " + rows + " = () -> {\n");
        for (int i = 0; i < batch.sources().size(); i++) {
            JdbcBatchPlan.Source source = batch.sources().get(i);
            String parameter = parameterNames.get(source.parameter().elementName());
            // Modeled references let import handling avoid an inherited type named java.
            addTypeReference(method, JdbcCodegenTypes.ITERATOR, typeParameterNames).addContent("<");
            if (source.element().primitive()) {
                addTypeReference(method, source.element().boxed(), typeParameterNames);
            } else {
                method.addContent(source.element());
            }
            method.addContent("> " + iterators.get(i) + " = ");
            if (source.array()) {
                method.addContent(support.owner(JdbcCodegenTypes.INT_STREAM)).addContent(".range(0, " + parameter + ".length)")
                        .addContent(".mapToObj(" + index + " -> " + parameter + "[" + index + "]).iterator()");
            } else {
                method.addContent(parameter + (source.iterable() ? ".iterator()" : ""));
            }
            method.addContentLine(";");
            if (source.iterable()) {
                method.addContent(nullChecks).addContent(".requireNonNull(" + iterators.get(i))
                        .addContentLine(", \"The batch iterator must not be null.\");");
            }
        }
        if (iterators.size() < 4) {
            for (int first = 0; first < iterators.size(); first++) {
                for (int second = first + 1; second < iterators.size(); second++) {
                    generateCursorValidation(method, List.of(iterators.get(first), iterators.get(second)),
                                             names, typeParameterNames);
                }
            }
        } else {
            generateCursorValidation(method, iterators, names, typeParameterNames);
        }
        method.addContent("return new ");
        addTypeReference(method, JdbcCodegenTypes.ITERATOR, typeParameterNames).addContent("<");
        addTypeReference(method, TypeNames.OBJECT, typeParameterNames).addContentLine("[]>() {")
                .addContentLine("public boolean hasNext() {");
        for (int i = 0; i < iterators.size(); i++) {
            method.addContentLine("boolean " + available.get(i) + " = " + iterators.get(i) + ".hasNext();");
        }
        for (int i = 1; i < iterators.size(); i++) {
            method.addContentLine("if (" + available.getFirst() + " != " + available.get(i) + ") {")
                    .addContent("throw new ").addContent(JdbcCodegenTypes.ILLEGAL_ARGUMENT_EXCEPTION)
                    .addContentLine("(\"Batch sources must have equal lengths.\");")
                    .addContentLine("}");
        }
        method.addContentLine("return " + available.getFirst() + ";")
                .addContentLine("}")
                .addContent("public ");
        addTypeReference(method, TypeNames.OBJECT, typeParameterNames).addContentLine("[] next() {")
                .addContentLine("if (!hasNext()) {")
                .addContent("throw new ").addContent(JdbcCodegenTypes.NO_SUCH_ELEMENT_EXCEPTION).addContentLine("();")
                .addContentLine("}");
        for (int i = 0; i < iterators.size(); i++) {
            boolean record = !JdbcScalarTypes.isScalar(batch.sources().get(i).element());
            method.addContent("var " + elements.get(i) + " = ");
            if (record) {
                method.addContent(nullChecks).addContent(".requireNonNull(");
            }
            method.addContent(iterators.get(i) + ".next()");
            if (record) {
                method.addContent(", \"The batch record element must not be null.\")");
            }
            method.addContentLine(";");
        }
        method.addContent("return new ");
        addTypeReference(method, TypeNames.OBJECT, typeParameterNames).addContentLine("[] {");
        for (JdbcBatchPlan.Value value : batch.values()) {
            String expression = value.sourceIndex() < 0 ? parameterNames.get(value.parameter().elementName())
                    : elements.get(value.sourceIndex()) + (value.component() == null ? "" : "." + value.component() + "()");
            method.addContentLine(expression + ",");
        }
        method.decreaseContentPadding().addContentLine("};").addContentLine("}")
                .decreaseContentPadding().addContentLine("};")
                .decreaseContentPadding().addContentLine("};");
        if (!plan.method().typeName().equals(TypeNames.PRIMITIVE_VOID)) {
            method.addContent("return ");
        }
        method.addContentLine(statement + ".executeBatch(" + rows + ", "
                + (batch.batchSize() == 0 ? "" : batch.batchSize() + ", ")
                + "(" + bindings + ", " + row + ") -> {");
        method.addContent(nullChecks).addContent(".requireNonNull(" + bindings)
                .addContentLine(", \"The batch bindings must not be null.\");")
                .addContent(nullChecks).addContent(".requireNonNull(" + row)
                .addContentLine(", \"The batch item must not be null.\");");
        Map<TypedElementInfo, Integer> slots = new IdentityHashMap<>();
        for (int i = 0; i < batch.values().size(); i++) {
            slots.put(batch.values().get(i).parameter(), i);
        }
        for (JdbcSqlParameterPlan.Bind bind : plan.parameterPlan().binds()) {
            String value = row + "[" + slots.get(bind.parameter()) + "]";
            if (bind.nullable()) {
                method.addContentLine("if (" + value + " == null) {")
                        .addContent(bindings + ".bindNull(");
                if (plan.configured() && !batch.inputNames().isEmpty()) {
                    method.addContentLiteral(JdbcSqlParameterPlan.effectiveName(bind.parameter()));
                } else {
                    method.addContent(String.valueOf(bind.position()));
                }
                method.addContent(", ")
                        .addContent(support.owner(JdbcCodegenTypes.JDBC_TYPE))
                        .addContentLine("." + bind.nullJdbcTypeConstant() + ");")
                        .decreaseContentPadding().addContentLine("} else {");
            }
            method.addContent(bindings + ".bind(");
            if (plan.configured() && !batch.inputNames().isEmpty()) {
                method.addContentLiteral(JdbcSqlParameterPlan.effectiveName(bind.parameter()));
            } else {
                method.addContent(String.valueOf(bind.position()));
            }
            method.addContentLine(", " + value + ");");
            if (bind.nullable()) {
                method.addContentLine("}");
            }
        }
        method.decreaseContentPadding().addContentLine("});");
    }

    private static void generateCursorValidation(Method.Builder method, List<String> iterators,
                                                 Set<String> names, Set<String> typeParameterNames) {
        // The caller opens every source before sharing checks so a later opening failure takes precedence.
        // For two or three sources, emit direct comparisons instead of allocating a validation table.
        if (iterators.size() == 2) {
            method.addContentLine("// Shared exhausted cursors remain valid.")
                    .addContentLine("// Reject a shared non-empty cursor before consuming any items.")
                    .addContent("if ((");
            addTypeReference(method, TypeNames.OBJECT, typeParameterNames)
                    .addContent(") " + iterators.getFirst() + " == " + iterators.getLast()
                                        + " && " + iterators.getFirst() + ".hasNext()) {\n")
                    .addContent("throw new ").addContent(JdbcCodegenTypes.ILLEGAL_ARGUMENT_EXCEPTION)
                    .addContentLine("(\"Nonempty batch sources must use independent iterators.\");")
                    .addContentLine("}");
        } else {
            String sourceCursors = unique(names, "sourceCursors");
            String seen = unique(names, "seen");
            String cursor = unique(names, "cursor");
            method.addContentLine("// Use one loop to avoid generating a separate guard for every pair of sources.");
            addTypeReference(method, JdbcCodegenTypes.ITERATOR, typeParameterNames)
                    .addContentLine("<?>[] " + sourceCursors + " = {" + String.join(", ", iterators) + "};")
                    .addContentLine("// Compare identities without calling application equals() or hashCode() methods.")
                    .addContent("var " + seen + " = new ");
            addTypeReference(method, JdbcCodegenTypes.IDENTITY_HASH_MAP, typeParameterNames).addContent("<");
            addTypeReference(method, JdbcCodegenTypes.ITERATOR, typeParameterNames).addContent("<?>, ");
            addTypeReference(method, JdbcCodegenTypes.ITERATOR, typeParameterNames)
                    .addContentLine("<?>>(" + sourceCursors + ".length);")
                    .addContent("for (");
            addTypeReference(method, JdbcCodegenTypes.ITERATOR, typeParameterNames)
                    .addContentLine("<?> " + cursor + " : " + sourceCursors + ") {")
                    .addContentLine("// Store the non-null cursor as the marker so put() can identify a previous occurrence.")
                    .addContentLine("// Shared exhausted cursors remain valid.")
                    .addContentLine("if (" + seen + ".put(" + cursor + ", " + cursor + ") != null && " + cursor + ".hasNext()) {")
                    .addContent("throw new ").addContent(JdbcCodegenTypes.ILLEGAL_ARGUMENT_EXCEPTION)
                    .addContentLine("(\"Nonempty batch sources must use independent iterators.\");")
                    .addContentLine("}")
                    .addContentLine("}");
        }
    }

    private static Method.Builder addTypeReference(Method.Builder method, TypeName type, Set<String> typeParameterNames) {
        // Keep method type parameter qualification local so other methods retain their own import resolution.
        if (typeParameterNames.contains(type.className())) {
            return method.addContent(type.resolvedName());
        }
        return method.addContent(type);
    }

    private static String unique(Set<String> names, String candidate) {
        while (!names.add(candidate)) {
            candidate = "_" + candidate;
        }
        return candidate;
    }
}
