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

package io.helidon.json.schema;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import io.helidon.builder.api.Prototype;
import io.helidon.json.JsonGenerator;
import io.helidon.json.JsonObject;
import io.helidon.json.JsonParser;
import io.helidon.json.JsonString;
import io.helidon.json.JsonValue;
import io.helidon.json.schema.spi.JsonSchemaProvider;
import io.helidon.service.registry.Qualifier;
import io.helidon.service.registry.Services;

final class SchemaSupport {
    static final String DEFAULT_DIALECT = "https://json-schema.org/draft/2020-12/schema";

    private SchemaSupport() {
    }

    @SuppressWarnings("removal")
    static // until we have a full JSON implementation
    class SchemaCustomMethods {

        private SchemaCustomMethods() {
        }

        /**
         * Take the root type of the provided schema and add it to the current builder.
         *
         * @param target builder
         * @param schema schema
         */
        @Prototype.BuilderMethod
        static void rootFromSchema(Schema.BuilderBase<?, ?> target, Schema schema) {
            setRoot(target, Objects.requireNonNull(schema).root());
        }

        /**
         * Generate the String representation of the schema.
         *
         * @param schema schema
         * @return Json schema in a String format
         */
        @Prototype.PrototypeMethod
        static String generate(Schema schema) {
            return toJsonString(generateObject(schema));
        }

        /**
         * Generate the String representation of the schema without schema keywords.
         * Only the document-root {@code $schema} and {@code $id} are omitted. Embedded resources retain their metadata.
         *
         * @param schema schema
         * @return Json schema in a String format
         */
        @Prototype.PrototypeMethod
        static String generateNoKeywords(Schema schema) {
            return toJsonString(generateObjectNoKeywords(schema));
        }

        /**
         * Generate the {@link io.helidon.json.JsonObject} object of this schema.
         *
         * @param schema schema
         * @return json object
         */
        @Prototype.PrototypeMethod
        static JsonObject generateObject(Schema schema) {
            JsonObject.Builder builder = JsonObject.builder();
            builder.set("$schema", schema.rootObject().flatMap(SchemaObject::dialect).orElse(DEFAULT_DIALECT));
            schema.id().ifPresent(id -> builder.set("$id", id.toString()));
            schema.root().generate(builder);
            return builder.build();
        }

        /**
         * Generate the {@link io.helidon.json.JsonObject} object of this schema without schema keywords.
         * Only the document-root {@code $schema} and {@code $id} are omitted. Embedded resources retain their metadata.
         *
         * @param schema schema
         * @return json object
         */
        @Prototype.PrototypeMethod
        static JsonObject generateObjectNoKeywords(Schema schema) {
            JsonObject.Builder builder = JsonObject.builder();
            schema.root().generate(builder);
            return builder.unset("$schema").unset("$id").build();
        }

        /**
         * Return a Schema related to the given class.
         * This schema is obtained from the service registry via {@link io.helidon.json.schema.spi.JsonSchemaProvider} instance.
         * One has to either put {@link io.helidon.json.schema.JsonSchema.Schema} annotation on the requested type or
         * implement {@link io.helidon.json.schema.spi.JsonSchemaProvider} class manually.
         * If no schema was found for the given class, empty optional is returned.
         *
         * @param clazz schema class
         * @return schema related to the provided class or empty
         */
        @Prototype.PrototypeFactoryMethod
        static Optional<Schema> find(Class<?> clazz) {
            return Services.first(JsonSchemaProvider.class, Qualifier.createNamed(clazz))
                    .or(() -> Optional.of(clazz).filter(Class::isMemberClass).map(Class::getCanonicalName)
                            .flatMap(name -> Services.first(JsonSchemaProvider.class, Qualifier.createNamed(name))))
                    .map(JsonSchemaProvider::schema);
        }

        /**
         * Parse a schema object from the String format of the Json schema.
         *
         * @param jsonSchema source json schema
         * @return parsed schema object
         */
        @Prototype.PrototypeFactoryMethod
        static Schema parse(String jsonSchema) {
            Schema.Builder builder = Schema.builder();
            JsonValue input = JsonParser.create(jsonSchema).readJsonValue();
            if (!(input instanceof JsonObject document)) {
                throw new JsonSchemaException("Schema.parse requires an object-form schema");
            }
            document.stringValue("$id").map(URI::create).ifPresent(builder::id);
            JsonObject body = document.containsKey("$id") ? JsonObject.builder().from(document).unset("$id").build() : document;
            setRoot(builder, SchemaParser.parse(body, false, DEFAULT_DIALECT));
            return builder.build();
        }

        private static void setRoot(Schema.BuilderBase<?, ?> target, SchemaItem root) {
            switch (root.schemaType()) {
            case UNSPECIFIED -> target.root(root);
            case OBJECT -> target.rootObject((SchemaObject) root);
            case ARRAY -> target.rootArray((SchemaArray) root);
            case NUMBER -> target.rootNumber((SchemaNumber) root);
            case INTEGER -> target.rootInteger((SchemaInteger) root);
            case BOOLEAN -> target.rootBoolean((SchemaBoolean) root);
            case STRING -> target.rootString((SchemaString) root);
            case NULL -> target.rootNull((SchemaNull) root);
            default -> throw new JsonSchemaException("Unsupported schema type: " + root.schemaType());
            }
        }

        private static String toJsonString(JsonObject jsonObject) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            JsonGenerator.create(baos, true)
                    .write(jsonObject)
                    .close();
            return baos.toString(StandardCharsets.UTF_8);
        }
    }

    static class SchemaDecorator implements Prototype.BuilderDecorator<Schema.BuilderBase<?, ?>> {

        @Override
        public void decorate(Schema.BuilderBase<?, ?> target) {
            Optional<? extends SchemaItem> root = target.root().filter(item -> item.schemaType() == SchemaType.UNSPECIFIED);
            for (var candidate : List.of(target.rootObject(), target.rootArray(), target.rootInteger(), target.rootNumber(),
                                         target.rootString(), target.rootBoolean(), target.rootNull())) {
                if (candidate.isPresent()) {
                    if (root.isPresent()) {
                        throw new JsonSchemaException("Only one root type is supported");
                    }
                    root = candidate;
                }
            }
            root.ifPresent(target::root);
            if (target.id().isPresent() && root.isPresent() && SchemaParser.value(root.get()) instanceof JsonObject document) {
                var resource = JsonObject.builder().from(document).set("$id", target.id().get().toString()).build();
                SchemaEmbedding.collect(resource, new HashSet<>());
            }
        }

    }

    static class SchemaArrayDecorator implements Prototype.BuilderDecorator<SchemaArray.BuilderBase<?, ?>> {

        @Override
        public void decorate(SchemaArray.BuilderBase<?, ?> target) {
            target.schemaType(SchemaType.ARRAY);
            Optional<? extends SchemaItem> item = target.items().filter(value -> value.schemaType() == SchemaType.UNSPECIFIED);
            for (var candidate : List.of(target.itemsObject(), target.itemsArray(), target.itemsInteger(), target.itemsNumber(),
                                         target.itemsString(), target.itemsBoolean(), target.itemsNull())) {
                if (candidate.isPresent()) {
                    if (item.isPresent()) {
                        throw new JsonSchemaException("Only one array items type is supported");
                    }
                    item = candidate;
                }
            }
            if (item.isPresent()) {
                target.items(item.get());
            } else {
                target.clearItems();
            }

            Optional<Integer> minItems = target.minItems();
            Optional<Integer> maxItems = target.maxItems();
            if (minItems.isPresent() && maxItems.isPresent()) {
                if (minItems.get() > maxItems.get()) {
                    throw new JsonSchemaException("Minimum items value cannot be greater than the maximum value");
                }
            }
            if (minItems.isPresent() && minItems.get() < 0) {
                throw new JsonSchemaException("Minimum items cannot be lower than 0");
            }
            if (maxItems.isPresent() && maxItems.get() < 0) {
                throw new JsonSchemaException("Maximum items cannot be lower than 0");
            }
        }

    }

    static class SchemaStringCustomMethods {

        private SchemaStringCustomMethods() {
        }

        /**
         * Add a string enum value.
         *
         * @param value string value to add
         * @since 28.0.0
         */
        @Prototype.BuilderMethod
        static void addEnumValue(SchemaString.BuilderBase<?, ?> builder, String value) {
            builder.addEnumValue(JsonString.create(Objects.requireNonNull(value)));
        }
    }

    static class SchemaIntegerCustomMethods {

        private SchemaIntegerCustomMethods() {
        }

        /**
         * Value restriction to be a multiple of a given integer number.
         *
         * @param value multiple value restriction
         * @see io.helidon.json.schema.SchemaInteger.BuilderBase#multipleOf()
         */
        @Prototype.BuilderMethod
        static void multipleOf(SchemaInteger.BuilderBase<?, ?> builder, int value) {
            builder.multipleOf((long) value);
        }

        /**
         * Minimal value of the integer number.
         * Cannot be higher than maximal configured value.
         * Mutually exclusive to {@link io.helidon.json.schema.SchemaInteger.BuilderBase#exclusiveMinimum()}.
         *
         * @param value minimal value
         * @see io.helidon.json.schema.SchemaInteger.BuilderBase#minimum()
         */
        @Prototype.BuilderMethod
        static void minimum(SchemaInteger.BuilderBase<?, ?> builder, int value) {
            builder.minimum((long) value);
        }

        /**
         * Maximal value of the integer number.
         * Cannot be lower than minimal configured value.
         * Mutually exclusive to {@link io.helidon.json.schema.SchemaInteger.BuilderBase#exclusiveMaximum()}.
         *
         * @param value maximal value
         * @see io.helidon.json.schema.SchemaInteger.BuilderBase#maximum()
         */
        @Prototype.BuilderMethod
        static void maximum(SchemaInteger.BuilderBase<?, ?> builder, int value) {
            builder.maximum((long) value);
        }

        /**
         * Maximal exclusive value of the integer number.
         * Cannot be lower than minimal configured value.
         * Mutually exclusive to {@link io.helidon.json.schema.SchemaInteger.BuilderBase#maximum()}.
         *
         * @param value maximal exclusive value
         * @see io.helidon.json.schema.SchemaInteger.BuilderBase#exclusiveMaximum()
         */
        @Prototype.BuilderMethod
        static void exclusiveMaximum(SchemaInteger.BuilderBase<?, ?> builder, int value) {
            builder.exclusiveMaximum((long) value);
        }

        /**
         * Minimal exclusive value of the integer number.
         * Cannot be lower than maximal configured value.
         * Mutually exclusive to {@link io.helidon.json.schema.SchemaInteger.BuilderBase#minimum()}.
         *
         * @param value minimal exclusive value
         * @see io.helidon.json.schema.SchemaInteger.BuilderBase#exclusiveMinimum()
         */
        @Prototype.BuilderMethod
        static void exclusiveMinimum(SchemaInteger.BuilderBase<?, ?> builder, int value) {
            builder.exclusiveMinimum((long) value);
        }

    }

    static class SchemaIntegerDecorator implements Prototype.BuilderDecorator<SchemaInteger.BuilderBase<?, ?>> {

        @Override
        public void decorate(SchemaInteger.BuilderBase<?, ?> target) {
            Optional<Long> minimum = target.minimum();
            Optional<Long> exclusiveMinimum = target.exclusiveMinimum();
            Optional<Long> maximum = target.maximum();
            Optional<Long> exclusiveMaximum = target.exclusiveMaximum();
            if (minimum.isPresent() && exclusiveMinimum.isPresent()) {
                throw new JsonSchemaException("Both minimum and exclusive minimum cannot be set at the same time");
            }
            if (maximum.isPresent() && exclusiveMaximum.isPresent()) {
                throw new JsonSchemaException("Both maximum and exclusive maximum cannot be set at the same time");
            }
            Optional<Long> minimumNumber = minimum.or(() -> exclusiveMinimum);
            Optional<Long> maximumNumber = maximum.or(() -> exclusiveMaximum);
            if (minimumNumber.isPresent() && maximumNumber.isPresent()) {
                if (minimumNumber.get() > maximumNumber.get()) {
                    throw new JsonSchemaException("Minimum value cannot be greater than the maximum value");
                }
            }
        }

    }

    static class SchemaNumberDecorator implements Prototype.BuilderDecorator<SchemaNumber.BuilderBase<?, ?>> {

        @Override
        public void decorate(SchemaNumber.BuilderBase<?, ?> target) {
            Optional<Double> minimum = target.minimum();
            Optional<Double> exclusiveMinimum = target.exclusiveMinimum();
            Optional<Double> maximum = target.maximum();
            Optional<Double> exclusiveMaximum = target.exclusiveMaximum();
            if (minimum.isPresent() && exclusiveMinimum.isPresent()) {
                throw new JsonSchemaException("Both minimum and exclusive minimum cannot be set at the same time");
            }
            if (maximum.isPresent() && exclusiveMaximum.isPresent()) {
                throw new JsonSchemaException("Both maximum and exclusive maximum cannot be set at the same time");
            }
            Optional<Double> minimumNumber = minimum.or(() -> exclusiveMinimum);
            Optional<Double> maximumNumber = maximum.or(() -> exclusiveMaximum);
            if (minimumNumber.isPresent() && maximumNumber.isPresent()) {
                if (minimumNumber.get() > maximumNumber.get()) {
                    throw new JsonSchemaException("Minimum value cannot be greater than the maximum value");
                }
            }
        }

    }

    static class SchemaObjectCustomMethods {

        private SchemaObjectCustomMethods() {
        }

        /**
         * Add a standalone schema as a property of this object. A different dialect
         * or a reference relative to the child resource requires an absolute resource identifier.
         * Anonymous schemas must be independent of their location.
         *
         * @param target builder
         * @param name   property name
         * @param schema schema
         * @throws io.helidon.json.schema.JsonSchemaException if embedding cannot preserve the resource context
         */
        @Prototype.BuilderMethod
        static void addSchema(SchemaObject.BuilderBase<?, ?> target, String name, Schema schema) {
            Objects.requireNonNull(name);
            SchemaItem root = Objects.requireNonNull(schema).root();
            JsonObject document = schema.generateObject();
            String dialect = target.dialect().orElse(DEFAULT_DIALECT);
            Set<URI> resources = SchemaEmbedding.check(document, dialect);
            if (!resources.isEmpty()) {
                var existing = SchemaParser.value(SchemaObject.builder().from(target).build()).asObject();
                var siblings = JsonObject.builder().from(existing);
                existing.objectValue("properties").ifPresent(props ->
                        siblings.set("properties", JsonObject.builder().from(props).unset(name).build()));
                SchemaEmbedding.collect(siblings.build(), resources);
            }
            if (schema.id().isPresent() || root.schemaType() == SchemaType.UNSPECIFIED
                    || root.additionalKeywords().filter(keywords -> keywords.containsKey("$schema")).isPresent()) {
                JsonObject nested = schema.id().isPresent() ? document : schema.generateObjectNoKeywords();
                root = SchemaParser.parse(nested, root.required(), dialect);
            }
            for (var properties : List.of(target.properties(), target.objectProperties(), target.arrayProperties(),
                                          target.stringProperties(), target.integerProperties(), target.numberProperties(),
                                          target.booleanProperties(), target.nullProperties())) {
                properties.remove(name);
            }
            addProperty(target, name, root);
        }

        static void addProperty(SchemaObject.BuilderBase<?, ?> target, String name, SchemaItem root) {
            switch (root.schemaType()) {
            case UNSPECIFIED -> target.putProperty(name, root);
            case OBJECT -> target.addObjectProperty(name, (SchemaObject) root);
            case ARRAY -> target.addArrayProperty(name, (SchemaArray) root);
            case NUMBER -> target.addNumberProperty(name, (SchemaNumber) root);
            case INTEGER -> target.addIntegerProperty(name, (SchemaInteger) root);
            case BOOLEAN -> target.addBooleanProperty(name, (SchemaBoolean) root);
            case STRING -> target.addStringProperty(name, (SchemaString) root);
            case NULL -> target.addNullProperty(name, (SchemaNull) root);
            default -> throw new JsonSchemaException("Unsupported schema type: " + root.schemaType());
            }
        }

    }

    static class SchemaObjectDecorator implements Prototype.BuilderDecorator<SchemaObject.BuilderBase<?, ?>> {

        @Override
        public void decorate(SchemaObject.BuilderBase<?, ?> target) {
            target.properties().values().removeIf(property -> property.schemaType() != SchemaType.UNSPECIFIED);
            target.integerProperties().forEach(target.properties()::putIfAbsent);
            target.numberProperties().forEach(target.properties()::putIfAbsent);
            target.stringProperties().forEach(target.properties()::putIfAbsent);
            target.booleanProperties().forEach(target.properties()::putIfAbsent);
            target.objectProperties().forEach(target.properties()::putIfAbsent);
            target.arrayProperties().forEach(target.properties()::putIfAbsent);
            target.nullProperties().forEach(target.properties()::putIfAbsent);
        }

    }

}
