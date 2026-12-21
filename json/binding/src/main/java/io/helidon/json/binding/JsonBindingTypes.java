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

package io.helidon.json.binding;

import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import io.helidon.common.GenericType;

final class JsonBindingTypes {
    private static final ClassValue<GenericType<?>> LIST_TYPES = new ClassValue<>() {
        @Override
        protected GenericType<?> computeValue(Class<?> type) {
            return GenericType.builder()
                    .baseType(List.class)
                    .addGenericParameter(type)
                    .build();
        }
    };

    private JsonBindingTypes() {
    }

    @SuppressWarnings("unchecked")
    static <T> GenericType<List<T>> listType(Class<? super T> itemType) {
        return (GenericType<List<T>>) LIST_TYPES.get(itemType);
    }

    static boolean isAssignable(Type expected, Type actual) {
        return matches(expected, actual, Map.of(), false);
    }

    private static boolean matches(Type expected, Type actual, Map<TypeVariable<?>, Type> variables, boolean exact) {
        expected = unwrap(expected);
        actual = unwrap(actual);
        if (actual instanceof TypeVariable<?> variable) {
            actual = variables.getOrDefault(variable, variable);
        }
        if (expected instanceof WildcardType wildcard && !exact) {
            return contains(wildcard, actual, variables);
        }
        if (expected instanceof GenericArrayType || expected instanceof Class<?> clazz && clazz.isArray()) {
            Type component = componentType(actual);
            return component != null && matches(componentType(expected), component, variables, exact);
        }
        if (actual instanceof TypeVariable<?> || actual instanceof WildcardType) {
            return expected.equals(actual);
        }
        // An array is also assignable to Object, Cloneable and Serializable, even if its component is a type variable.
        if (actual instanceof GenericArrayType) {
            return !exact && expected instanceof Class<?> clazz && clazz.isAssignableFrom(Object[].class);
        }
        Class<?> raw = GenericType.create(actual).rawType();
        if (expected instanceof Class<?> clazz) {
            return exact ? clazz.equals(actual) : clazz.isAssignableFrom(raw);
        }
        if (!(expected instanceof ParameterizedType target)
                || !(target.getRawType() instanceof Class<?> targetClass)
                || !targetClass.isAssignableFrom(raw)) {
            return false;
        }
        if (targetClass == raw) {
            return actual instanceof ParameterizedType source && matchesArguments(target, source, variables, exact);
        }
        if (exact || (actual instanceof Class<?> && raw.getTypeParameters().length != 0)) {
            return false;
        }
        // Follow generic supertypes with their substitutions, e.g. ArrayList<String> implements List<E> with E = String.
        if (actual instanceof ParameterizedType parameterized) {
            TypeVariable<?>[] names = raw.getTypeParameters();
            Type[] arguments = parameterized.getActualTypeArguments();
            if (names.length != arguments.length) {
                return false;
            }
            variables = new HashMap<>(variables);
            for (int i = 0; i < names.length; i++) {
                Type argument = unwrap(arguments[i]);
                variables.put(names[i], argument instanceof TypeVariable<?> v ? variables.getOrDefault(v, v) : argument);
            }
        }
        for (Type parent : raw.getGenericInterfaces()) {
            if (matches(target, parent, variables, false)) {
                return true;
            }
        }
        Type parent = raw.getGenericSuperclass();
        return parent != null && matches(target, parent, variables, false);
    }

    private static Type componentType(Type type) {
        if (type instanceof GenericArrayType array) {
            return array.getGenericComponentType();
        }
        return type instanceof Class<?> clazz ? clazz.componentType() : null;
    }

    private static boolean matchesArguments(ParameterizedType expected,
                                            ParameterizedType actual,
                                            Map<TypeVariable<?>, Type> variables,
                                            boolean exact) {
        if (expected.getOwnerType() instanceof ParameterizedType || actual.getOwnerType() instanceof ParameterizedType) {
            if (expected.getOwnerType() == null || actual.getOwnerType() == null
                    || !matches(expected.getOwnerType(), actual.getOwnerType(), variables, exact)) {
                return false;
            }
        }
        Type[] required = expected.getActualTypeArguments();
        Type[] supplied = actual.getActualTypeArguments();
        if (required.length != supplied.length) {
            return false;
        }
        for (int i = 0; i < required.length; i++) {
            // Generic arguments are invariant unless the target explicitly uses a wildcard.
            boolean invariant = exact || !(required[i] instanceof WildcardType);
            if (!matches(required[i], supplied[i], variables, invariant)) {
                return false;
            }
        }
        return true;
    }

    private static boolean contains(WildcardType expected, Type actual, Map<TypeVariable<?>, Type> variables) {
        Type[] lower = expected.getLowerBounds();
        if (lower.length != 0) {
            if (actual instanceof WildcardType wildcard) {
                Type[] bounds = wildcard.getLowerBounds();
                if (bounds.length == 0 || !matches(bounds[0], lower[0], variables, false)) {
                    return false;
                }
            } else if (!matches(actual, lower[0], variables, false)) {
                return false;
            }
        }
        Type upper = actual instanceof WildcardType wildcard ? wildcard.getUpperBounds()[0] : actual;
        for (Type bound : expected.getUpperBounds()) {
            if (!matches(bound, upper, variables, false)) {
                return false;
            }
        }
        return true;
    }

    private static Type unwrap(Type type) {
        return type instanceof GenericType<?> generic ? generic.type() : type;
    }

    record Wildcard(List<Type> upper, List<Type> lower) implements WildcardType {
        @Override
        public Type[] getUpperBounds() {
            return upper.toArray(Type[]::new);
        }

        @Override
        public Type[] getLowerBounds() {
            return lower.toArray(Type[]::new);
        }

        @Override
        public String getTypeName() {
            String bounds = upper.stream()
                    .filter(type -> type != Object.class)
                    .map(Type::getTypeName)
                    .distinct()
                    .collect(Collectors.joining(" & "));
            if (lower.isEmpty()) {
                return bounds.isEmpty() ? "?" : "? extends " + bounds;
            }
            String name = "? super " + lower.getFirst().getTypeName();
            return bounds.isEmpty() ? name : name + " (bounded by " + bounds + ")";
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof WildcardType other
                    && Arrays.equals(getUpperBounds(), other.getUpperBounds())
                    && Arrays.equals(getLowerBounds(), other.getLowerBounds());
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(getUpperBounds()) ^ Arrays.hashCode(getLowerBounds());
        }
    }

    record ArrayType(Type componentType) implements GenericArrayType {
        @Override
        public Type getGenericComponentType() {
            return componentType;
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof GenericArrayType other && componentType.equals(other.getGenericComponentType());
        }

        @Override
        public int hashCode() {
            return componentType.hashCode();
        }

        @Override
        public String getTypeName() {
            return componentType.getTypeName() + "[]";
        }
    }
}
