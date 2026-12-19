/*
 * Copyright (c) 2025, 2026 Oracle and/or its affiliates.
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

package io.helidon.common.types;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Objects;

import io.helidon.common.Api;

/**
 * A property of an annotation.
 * A property has a value. It may also contain a reference to a constant that defines its value, for example
 * when generating the annotation into source code.
 * <p>
 * Support types are defined on {@link io.helidon.common.types.Annotation}.
 */
@Api.Stable
public interface AnnotationProperty {
    /**
     * Creates an annotation property.
     *
     * @param value The value uses a type supported by {@link Annotation}.
     *              An existing property retains its value and explicit status.
     * @return The annotation property retains the supplied value.
     * @throws NullPointerException The value is null.
     * @see io.helidon.common.types.Annotation.BuilderBase#property(String, Object)
     */
    static AnnotationProperty create(Object value) {
        Objects.requireNonNull(value);
        return new AnnotationPropertyImpl(value(value), !(value instanceof AnnotationProperty property) || property.explicit());
    }

    /**
     * Creates an annotation property with its declaration provenance.
     * The explicit status does not affect value equality, hash codes, or rendering.
     *
     * @param value The value uses a type supported by {@link Annotation}.
     * @param explicit Set to {@code true} when the annotation declaration supplies the value instead of using its default.
     * @return The annotation property retains the supplied value and explicit status.
     * @throws NullPointerException The value is null.
     */
    static AnnotationProperty create(Object value, boolean explicit) {
        Objects.requireNonNull(value);
        return new AnnotationPropertyImpl(value(value), explicit);
    }

    /**
     * Create a new annotation property with a constant value. Constant value can be used when generating code.
     *
     * @param value        value of the property, must be one of the supported types, see
     *                     {@link Annotation}; must not be an instance of this class
     * @param constantType type of the class that holds the referenced constant
     * @param constantName name of the constant (i.e. an accessible static final field)
     * @return a new annotation property
     * @see io.helidon.common.types.Annotation.BuilderBase#property(String, Object)
     */
    static AnnotationProperty create(Object value, TypeName constantType, String constantName) {
        Objects.requireNonNull(value);
        Objects.requireNonNull(constantType);
        Objects.requireNonNull(constantName);

        if (value instanceof AnnotationProperty) {
            throw new IllegalArgumentException("Cannot use an existing annotation property to create a new one."
                                                       + " Value: " + value);
        }
        if (value instanceof EnumValue ev) {
            if (!ev.type().equals(constantType) || !ev.name().equals(constantName)) {
                throw new IllegalArgumentException("Inconsistent annotation value vs. its constant value, an enum"
                                                           + " must use an enum constant. Enum: " + ev + ","
                                                           + " Constant: " + constantType.fqName() + "." + constantName);
            }
        }
        return new AnnotationPropertyImpl(new ConstantValueImpl(constantType, constantName, value));
    }

    /**
     * Create a new enum property.
     *
     * @param type  enum type
     * @param value enum value constant
     * @param <T>   type of the enum
     * @return new enum value
     */
    static <T extends Enum<T>> AnnotationProperty create(Class<T> type, T value) {
        Objects.requireNonNull(type);
        Objects.requireNonNull(value);

        return create(EnumValue.create(type, value));
    }

    /**
     * Value of the property, never {@code null}.
     *
     * @return value of the property
     */
    Object value();

    /**
     * Returns whether the annotation declaration explicitly supplies this property.
     * Annotation processors can distinguish an omitted default from an explicitly
     * supplied value even when their values are equal. Properties created without
     * declaration provenance, including existing implementations, are explicit.
     *
     * @return The result is {@code true} when the annotation declaration explicitly supplies this property.
     */
    default boolean explicit() {
        return true;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Object value(Object value) {
        return switch (value) {
            case ConstantValue cv -> cv;
            case Enum en -> EnumValue.create(en.getDeclaringClass(), en);
            case AnnotationProperty ap -> ap.value();
            case Collection<?> values -> {
                var list = new ArrayList<>();
                for (var e : values) {
                    list.add(value(e));
                }
                yield list;
            }
            default -> value;
        };
    }

    /**
     * A reference to a constant, that can be used in generated annotation code.
     */
    interface ConstantValue {
        /**
         * Type name that declares the constant.
         *
         * @return type name
         */
        TypeName type();

        /**
         * Name of the constant.
         *
         * @return constant name
         */
        String name();

        /**
         * Value of the constant.
         *
         * @return constant value
         */
        Object value();
    }
}
