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

import java.lang.reflect.Type;
import java.util.List;
import java.util.Objects;

import io.helidon.common.Api;
import io.helidon.common.GenericType;

/**
 * Interface for configuring JSON binding components.
 */
@Api.Preview
public interface JsonBindingConfigurator {
    /*
     * This type is used from generated code
     */

    /**
     * Resolve an array type for a component supplied to a generated converter.
     *
     * @param componentType the resolved component type
     * @return the array class or generic array type
     */
    @Api.Internal
    static Type arrayType(Type componentType) {
        Objects.requireNonNull(componentType);
        return componentType instanceof Class<?> clazz ? clazz.arrayType() : new JsonBindingTypes.ArrayType(componentType);
    }

    /**
     * Preserves wildcard bounds when a generated converter checks a declared property type.
     *
     * @param upper upper bounds, including any bounds declared on the type parameter
     * @param lower lower bounds
     * @return the bounded wildcard
     */
    @Api.Internal
    static Type wildcardType(List<Type> upper, List<Type> lower) {
        Objects.requireNonNull(upper);
        Objects.requireNonNull(lower);
        if (upper.isEmpty() || lower.size() > 1) {
            throw new IllegalArgumentException("Expected at least one upper bound and at most one lower bound");
        }
        return new JsonBindingTypes.Wildcard(List.copyOf(upper), List.copyOf(lower));
    }

    /**
     * Checks an annotated deserializer against a property type resolved by a generated converter.
     *
     * @param expected resolved property type
     * @param deserializer annotated deserializer
     * @param property JSON property name
     * @param <T> resolved property type
     * @return the checked deserializer
     * @throws JsonBindingException if the deserializer cannot supply values of the resolved type
     */
    @Api.Internal
    @SuppressWarnings("unchecked")
    static <T> JsonDeserializer<T> checkedDeserializer(Type expected, JsonDeserializer<?> deserializer, String property) {
        Objects.requireNonNull(expected);
        Objects.requireNonNull(deserializer);
        Objects.requireNonNull(property);
        Type actual = deserializer.type().type();
        if (!JsonBindingTypes.isAssignable(expected, actual)) {
            throw new JsonBindingException("Deserializer " + deserializer.getClass().getName() + " for property '" + property
                                                   + "' produces " + actual.getTypeName()
                                                   + ", expected " + expected.getTypeName());
        }
        return (JsonDeserializer<T>) deserializer;
    }

    /**
     * Return a deserializer for the specified type.
     *
     * @param type the type to get a deserializer for
     * @return the deserializer for the type
     * @param <T> the deserialized type
     */
    <T> JsonDeserializer<T> deserializer(Type type);

    /**
     * Return a deserializer for the specified class.
     *
     * @param type the class to get a deserializer for
     * @return the deserializer for the class
     * @param <T> the deserialized type
     */
    <T> JsonDeserializer<T> deserializer(Class<T> type);

    /**
     * Return a deserializer for the specified generic type.
     *
     * @param type the generic type to get a deserializer for
     * @return the deserializer for the generic type
     * @param <T> the deserialized type
     */
    <T> JsonDeserializer<T> deserializer(GenericType<T> type);

    /**
     * Return a serializer for the specified type.
     *
     * @param type the type to get a serializer for
     * @return the serializer for the type
     * @param <T> the serialized type
     */
    <T> JsonSerializer<T> serializer(Type type);

    /**
     * Return a serializer for the specified class.
     *
     * @param type the class to get a serializer for
     * @return the serializer for the class
     * @param <T> the serialized type
     */
    <T> JsonSerializer<T> serializer(Class<T> type);

    /**
     * Return a serializer for the specified generic type.
     *
     * @param type the generic type to get a serializer for
     * @return the serializer for the generic type
     * @param <T> the serialized type
     */
    <T> JsonSerializer<T> serializer(GenericType<T> type);

}
