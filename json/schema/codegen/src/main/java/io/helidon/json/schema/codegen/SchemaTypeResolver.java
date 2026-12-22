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

package io.helidon.json.schema.codegen;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import io.helidon.codegen.RoundContext;
import io.helidon.common.types.Modifier;
import io.helidon.common.types.TypeInfo;
import io.helidon.common.types.TypeName;
import io.helidon.common.types.TypeNames;
import io.helidon.common.types.TypedElementInfo;

/**
 * Resolves the lexical type parameters of a schema property at its point of use.
 */
final class SchemaTypeResolver {
    private SchemaTypeResolver() {
    }

    static TypeName resolve(RoundContext ctx, TypeInfo owner, TypeName site, SchemaObjectProperty property) {
        Map<String, TypeName> bindings = new HashMap<>();
        if (property.creator().isPresent()) {
            var creator = property.creator().get();
            Set<String> variables = new HashSet<>();
            creator.typeParameters().forEach(type -> variables.add(type.className()));
            bindReturn(creator.typeName(), site, variables, bindings);
            for (TypeName formal : creator.typeParameters()) {
                TypeName actual = bindings.get(formal.className());
                if (actual == null || unbounded(actual)) {
                    bindings.put(formal.className(), bound(formal, bindings));
                }
            }
        } else {
            bindOwner(ctx, owner, site, bindings);
            if (property.annotated() instanceof TypedElementInfo element) {
                element.typeParameters().forEach(type -> bindings.remove(type.className()));
            }
        }
        return bindings.isEmpty() ? property.typeName() : substitute(property.typeName(), bindings);
    }

    static TypeName upperBound(TypeName type) {
        while (!type.array() && (type.wildcard() || variable(type))) {
            type = type.upperBounds().stream().findFirst().orElse(TypeNames.OBJECT);
        }
        return type;
    }

    private static boolean unbounded(TypeName type) {
        return type.wildcard() && type.upperBounds().isEmpty();
    }

    private static boolean variable(TypeName type) {
        return type.generic() && !type.wildcard() && !type.array() && type.packageName().isEmpty()
                && type.enclosingNames().isEmpty() && type.typeArguments().isEmpty();
    }

    private static void bindOwner(RoundContext ctx, TypeInfo owner, TypeName site, Map<String, TypeName> bindings) {
        if (!owner.elementModifiers().contains(Modifier.STATIC)) {
            site.enclosingType().ifPresent(enclosing -> ctx.typeInfo(enclosing.genericTypeName())
                    .ifPresent(declaration -> bindOwner(ctx, declaration, enclosing, bindings)));
        }
        List<TypeName> formals = owner.declaredType().typeArguments();
        List<TypeName> actuals = site.typeArguments();
        for (int i = 0; i < formals.size(); i++) {
            TypeName formal = formals.get(i);
            TypeName actual = i < actuals.size() ? actuals.get(i) : formal;
            if (unbounded(actual)) {
                actual = bound(formal, bindings);
            }
            bindings.put(formal.className(), actual);
        }
    }

    private static TypeName bound(TypeName formal, Map<String, TypeName> bindings) {
        return formal.upperBounds().stream()
                .findFirst()
                .map(type -> substitute(type, bindings))
                .orElse(TypeNames.OBJECT);
    }

    private static void bindReturn(TypeName formal, TypeName actual, Set<String> variables, Map<String, TypeName> bindings) {
        if (variable(formal) && variables.contains(formal.className())) {
            bindings.merge(formal.className(), actual, (previous, next) -> {
                if (unbounded(previous)) {
                    return next;
                }
                if (unbounded(next) || previous.resolvedName().equals(next.resolvedName())) {
                    return previous;
                }
                return TypeNames.OBJECT;
            });
        } else if (formal.array() && actual.array()) {
            bindReturn(formal.componentType().orElseThrow(), actual.componentType().orElseThrow(), variables, bindings);
        } else if (formal.name().equals(actual.name()) && formal.typeArguments().size() == actual.typeArguments().size()) {
            for (int i = 0; i < formal.typeArguments().size(); i++) {
                bindReturn(formal.typeArguments().get(i), actual.typeArguments().get(i), variables, bindings);
            }
        }
    }

    private static TypeName substitute(TypeName type, Map<String, TypeName> bindings) {
        if (variable(type)) {
            TypeName replacement = bindings.get(type.className());
            if (replacement != null) {
                if (type.annotations().isEmpty() && type.inheritedAnnotations().isEmpty()) {
                    return replacement;
                }
                return TypeName.builder(replacement)
                        .annotations(Stream.concat(replacement.annotations().stream(), type.annotations().stream())
                                             .distinct().toList())
                        .inheritedAnnotations(Stream.concat(replacement.inheritedAnnotations().stream(),
                                                            type.inheritedAnnotations().stream()).distinct().toList())
                        .build();
            }
        }
        if (type.array() && type.componentType().isPresent()) {
            TypeName component = substitute(type.componentType().get(), bindings);
            return TypeName.builder(component).array(true).componentType(component).vararg(type.vararg())
                    .annotations(type.annotations()).inheritedAnnotations(type.inheritedAnnotations()).build();
        }
        var result = TypeName.builder(type);
        result.typeArguments(type.typeArguments().stream().map(t -> substitute(t, bindings)).toList());
        result.upperBounds(type.upperBounds().stream().map(t -> substitute(t, bindings)).toList());
        result.lowerBounds(type.lowerBounds().stream().map(t -> substitute(t, bindings)).toList());
        type.enclosingType().ifPresent(enclosing -> result.enclosingType(substitute(enclosing, bindings)));
        return result.build();
    }
}
