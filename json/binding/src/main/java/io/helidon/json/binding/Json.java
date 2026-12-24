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

import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import io.helidon.common.AccessorStyle;
import io.helidon.common.Api;

/**
 * Container class for JSON binding annotations.
 */
@Api.Preview
public final class Json {

    private Json() {
    }

    /**
     * Marks a class as a JSON entity that should have converter generated.
     */
    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.TYPE)
    public @interface Entity {

        /**
         * Defines the accessor method style.
         *
         * @return the accessor style to use
         */
        AccessorStyle accessorStyle() default AccessorStyle.AUTO;

    }

    /**
     * Specifies a custom deserializer class for a type, field, method, or parameter.
     * The class specified by this annotation must have a public or package-private no-arg constructor.
     * Helidon uses this constructor to instantiate the deserializer.
     */
    @Retention(RetentionPolicy.CLASS)
    @Target({ElementType.TYPE, ElementType.TYPE_USE, ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER})
    public @interface Deserializer {

        /**
         * The deserializer class to use.
         *
         * @return the deserializer class
         */
        Class<? extends JsonDeserializer<?>> value();

    }

    /**
     * Specifies a custom serializer class for a type, field, or method.
     * The class specified by this annotation must have a public or package-private no-arg constructor.
     * Helidon uses this constructor to instantiate the serializer.
     */
    @Retention(RetentionPolicy.CLASS)
    @Target({ElementType.TYPE, ElementType.TYPE_USE, ElementType.FIELD, ElementType.METHOD})
    public @interface Serializer {

        /**
         * The serializer class to use.
         *
         * @return the serializer class
         */
        Class<? extends JsonSerializer<?>> value();

    }

    /**
     * Specifies a custom converter class for a type, field, method, or parameter.
     * The class specified by this annotation must have a public or package-private no-arg constructor.
     * Helidon uses this constructor to instantiate the converter.
     */
    @Retention(RetentionPolicy.CLASS)
    @Target({ElementType.TYPE, ElementType.TYPE_USE, ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER})
    public @interface Converter {

        /**
         * The converter class to use.
         *
         * @return the converter class
         */
        Class<? extends JsonConverter<?>> value();

    }

    /**
     * Customizes the JSON property name for a field, method, or parameter.
     */
    @Retention(RetentionPolicy.CLASS)
    @Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER})
    public @interface Property {

        /**
         * The custom property name to use in JSON.
         *
         * @return the property name
         */
        String value();

    }

    /**
     * Excludes fields, methods, or creator parameters from JSON serialization/deserialization.
     */
    @Retention(RetentionPolicy.CLASS)
    @Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER})
    public @interface Ignore {

        /**
         * Whether to ignore this field/method/parameter.
         *
         * @return true to ignore, false to include
         */
        boolean value() default true;

    }

    /**
     * Marks properties as required during deserialization.
     * If a required property is missing, deserialization will fail.
     */
    @Retention(RetentionPolicy.CLASS)
    @Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER})
    public @interface Required {
    }

    /**
     * Controls whether null values are included in JSON output.
     * By default, null values are omitted from JSON output.
     */
    @Retention(RetentionPolicy.CLASS)
    @Target({ElementType.TYPE, ElementType.FIELD, ElementType.METHOD})
    public @interface SerializeNulls {

        /**
         * Whether to serialize null values.
         *
         * @return true to include nulls, false to omit them
         */
        boolean value() default true;

    }

    /**
     * Marks constructors or factory methods for object creation during deserialization.
     * Used for immutable objects or custom instantiation logic.
     */
    @Retention(RetentionPolicy.CLASS)
    @Target({ElementType.CONSTRUCTOR, ElementType.METHOD})
    public @interface Creator {
    }

    /**
     * Controls the order of properties in JSON output.
     */
    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.TYPE)
    public @interface PropertyOrder {

        /**
         * The property ordering strategy to use.
         *
         * @return the ordering strategy
         */
        Order value();

    }

    /**
     * Provide information about a builder class for object construction.
     */
    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.TYPE)
    public @interface BuilderInfo {

        /**
         * The builder class to use.
         *
         * @return the builder class
         */
        Class<?> value();

        /**
         * The method prefix for builder methods.
         *
         * @return the method prefix
         */
        String methodPrefix() default "";

        /**
         * The build method name.
         *
         * @return the build method name
         */
        String buildMethod() default "build";

    }

    /**
     * Controls behavior when unknown properties are encountered during deserialization.
     */
    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.TYPE)
    public @interface FailOnUnknown {

        /**
         * Whether to fail on unknown properties during deserialization.
         *
         * @return true to fail, false to ignore them
         */
        boolean value() default true;

    }

    /**
     * Polymorphism supporting annotation.
     * This annotation defines the default implementation of the as its {@link #value()}.
     * It is also possible to configure the JSON key name to be used for alias. See {@link #key()}.
     */
    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.TYPE)
    public @interface Polymorphic {

        /**
         * Key used for keeping the alias information. This key is used as a JSON property name.
         * The discriminator may appear anywhere in the object. Use a single occurrence
         * for consistent subtype selection across input forms.
         * <p>
         * When binding directly from JSON text or Smile input, the first occurrence
         * selects the subtype. That occurrence is consumed as type metadata. Any later
         * occurrences remain visible to the selected subtype deserializer.
         * When binding from a {@link io.helidon.json.JsonObject}, subtype selection uses
         * the value stored in the object. Parsing JSON text into a {@code JsonObject} retains
         * the last value for a repeated property name.
         * <p>
         * Serialization writes this property before the object's data properties.
         * Generated concrete subtype deserializers skip this optional metadata without validating its alias,
         * because the target type has already been selected. An ordinary deserializable property mapped to the same name
         * retains its normal binding behavior.
         * A level with only a default subtype has no discriminator. Its deserializer passes the complete object
         * directly to that subtype. A level that declares any named subtype needs a distinct key,
         * even when it also declares a default. A data property must have a different serialized name from every
         * discriminator the type writes, including inherited discriminators, and from any key used for its own named
         * subtype selection when it serializes itself. A collision is a compilation error. Use a distinct discriminator
         * key or rename the serialized property with {@link io.helidon.json.binding.Json.Property}.
         * A hierarchy must not assign different aliases to the same
         * emitted discriminator property.
         * Default value is {@code @type}.
         *
         * @return JSON property name
         */
        String key() default "@type";

        /**
         * The default implementation/extending class to be used when alias is not provided.
         * The default value {@link java.lang.Object} is intended as a "not specified"
         * marker. Specifying the annotated type itself is equivalent to leaving the default unspecified.
         * A final type (including a record) may omit the default or specify itself. A different default is a compilation error.
         * A concrete type with no named subtypes and no distinct default uses the regular converter for its declared type.
         * Without an explicit default, a concrete polymorphic type is deserialized as itself when the
         * discriminator is absent, including for an empty object. Its normal required-property checks still apply.
         * An abstract polymorphic type requires a discriminator when no default is configured.
         *
         * @return the default implementation/extending class of the annotated type.
         */
        Class<?> value() default Object.class;

    }

    /**
     * Registers a named subtype of the annotated type.
     * A final type (including a record) can be registered as a subtype of its parent.
     * Declaring a subtype on the final type itself is a compilation error.
     */
    @Repeatable(Subtypes.class)
    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.TYPE)
    public @interface Subtype {

        /**
         * Type alias which is used instead of a class name.
         * When empty (default) the simple name of the class in lowercase is used.
         *
         * @return alias value
         */
        String alias() default "";

        /**
         * Subtype of the annotated type.
         *
         * @return annotated type subtype
         */
        Class<?> value();

    }

    /**
     * A repeatable container for {@link io.helidon.json.binding.Json.Subtype}.
     */
    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.TYPE)
    public @interface Subtypes {

        /**
         * Get the contained annotations.
         *
         * @return annotations
         */
        Subtype[] value();

    }

}
