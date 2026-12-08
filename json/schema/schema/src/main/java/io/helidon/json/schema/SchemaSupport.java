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
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import io.helidon.builder.api.Prototype;
import io.helidon.json.JsonArray;
import io.helidon.json.JsonGenerator;
import io.helidon.json.JsonObject;
import io.helidon.json.JsonParser;
import io.helidon.json.JsonString;
import io.helidon.json.JsonValue;
import io.helidon.json.schema.spi.JsonSchemaProvider;
import io.helidon.service.registry.Qualifier;
import io.helidon.service.registry.Services;

final class SchemaSupport {
    private static final String DEFAULT_DIALECT = "https://json-schema.org/draft/2020-12/schema";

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
            SchemaItem root = schema.root();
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
         * Keywords like {@code $schema} or {@code $id} will not be included.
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
            builder.set("$schema", DEFAULT_DIALECT);
            schema.id().ifPresent(id -> builder.set("$id", id.toString()));
            schema.root().generate(builder);
            return builder.build();
        }

        /**
         * Generate the {@link io.helidon.json.JsonObject} object of this schema without schema keywords.
         * Keywords like {@code $schema} or {@code $id} will not be included.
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
            JsonObject struct = JsonParser.create(jsonSchema).readJsonObject();
            struct.stringValue("$id").map(URI::create).ifPresent(builder::id);
            SchemaType type = type(struct);
            switch (type) {
            case UNSPECIFIED -> {
                // The root identifier is managed by Schema.id().
                JsonObject keywords = JsonObject.builder().from(struct).unset("$id").build();
                builder.root(new UntypedSchema(keywords, false));
            }
            case STRING -> builder.rootString(stringBuilder -> parseString(stringBuilder, struct));
            case INTEGER -> builder.rootInteger(integerBuilder -> parseInteger(integerBuilder, struct));
            case NUMBER -> builder.rootNumber(numberBuilder -> parseNumber(numberBuilder, struct));
            case BOOLEAN -> builder.rootBoolean(booleanBuilder -> parseCommon(booleanBuilder, struct));
            case OBJECT -> builder.rootObject(objectBuilder -> parseObject(objectBuilder, struct));
            case ARRAY -> builder.rootArray(arrayBuilder -> parseArray(arrayBuilder, struct));
            case NULL -> builder.rootNull(nullBuilder -> parseCommon(nullBuilder, struct));
            default -> throw new JsonSchemaException("Unsupported root type: " + type);
            }
            return builder.build();
        }

        private static void parseCommon(SchemaItem.BuilderBase<?, ?> itemBuilder, JsonObject jsonObject) {
            jsonObject.stringValue("description").ifPresent(itemBuilder::description);
            jsonObject.stringValue("title").ifPresent(itemBuilder::title);
        }

        private static void parseString(SchemaString.Builder stringBuilder, JsonObject jsonObject) {
            parseCommon(stringBuilder, jsonObject);
            jsonObject.numberValue("maxLength").ifPresent(it -> stringBuilder.maxLength(it.longValue()));
            jsonObject.numberValue("minLength").ifPresent(it -> stringBuilder.minLength(it.longValue()));
            jsonObject.stringValue("pattern").ifPresent(stringBuilder::pattern);
            jsonObject.stringValue("format").ifPresent(stringBuilder::format);
            jsonObject.arrayValue("enum").map(JsonArray::values).ifPresent(stringBuilder::enumValues);
        }

        private static void parseInteger(SchemaInteger.Builder integerBuilder, JsonObject jsonObject) {
            parseCommon(integerBuilder, jsonObject);
            jsonObject.numberValue("multipleOf").ifPresent(it -> integerBuilder.multipleOf(it.longValue()));
            jsonObject.numberValue("minimum").ifPresent(it -> integerBuilder.minimum(it.longValue()));
            jsonObject.numberValue("maximum").ifPresent(it -> integerBuilder.maximum(it.longValue()));
            jsonObject.numberValue("exclusiveMaximum").ifPresent(it -> integerBuilder.exclusiveMaximum(it.longValue()));
            jsonObject.numberValue("exclusiveMinimum").ifPresent(it -> integerBuilder.exclusiveMinimum(it.longValue()));
        }

        private static void parseNumber(SchemaNumber.Builder numberBuilder, JsonObject jsonObject) {
            parseCommon(numberBuilder, jsonObject);
            jsonObject.doubleValue("multipleOf").ifPresent(numberBuilder::multipleOf);
            jsonObject.doubleValue("minimum").ifPresent(numberBuilder::minimum);
            jsonObject.doubleValue("maximum").ifPresent(numberBuilder::maximum);
            jsonObject.doubleValue("exclusiveMinimum").ifPresent(numberBuilder::exclusiveMinimum);
            jsonObject.doubleValue("exclusiveMaximum").ifPresent(numberBuilder::exclusiveMaximum);
        }

        private static void parseArray(SchemaArray.Builder arrayBuilder, JsonObject jsonObject) {
            parseCommon(arrayBuilder, jsonObject);
            jsonObject.intValue("maxItems").ifPresent(arrayBuilder::maxItems);
            jsonObject.intValue("minItems").ifPresent(arrayBuilder::minItems);
            jsonObject.booleanValue("uniqueItems").ifPresent(arrayBuilder::uniqueItems);

            jsonObject.objectValue("items")
                    .ifPresent(items -> {
                        SchemaType type = type(items);
                        switch (type) {
                        case UNSPECIFIED -> arrayBuilder.items(new UntypedSchema(items, false));
                        case STRING -> arrayBuilder.itemsString(stringBuilder -> parseString(stringBuilder, items));
                        case INTEGER -> arrayBuilder.itemsInteger(integerBuilder -> parseInteger(integerBuilder, items));
                        case NUMBER -> arrayBuilder.itemsNumber(numberBuilder -> parseNumber(numberBuilder, items));
                        case BOOLEAN -> arrayBuilder.itemsBoolean(booleanBuilder -> parseCommon(booleanBuilder, items));
                        case OBJECT -> arrayBuilder.itemsObject(objectBuilder -> parseObject(objectBuilder, items));
                        case ARRAY -> arrayBuilder.itemsArray(arrayBuilder2 -> parseArray(arrayBuilder2, items));
                        case NULL -> arrayBuilder.itemsNull(nullBuilder -> parseCommon(nullBuilder, items));
                        default -> throw new JsonSchemaException("Unsupported type: " + type);
                        }
                    });
        }

        private static void parseObject(SchemaObject.Builder objectBuilder, JsonObject jsonObject) {
            parseCommon(objectBuilder, jsonObject);
            jsonObject.intValue("maxProperties").ifPresent(objectBuilder::maxProperties);
            jsonObject.intValue("minProperties").ifPresent(objectBuilder::minProperties);
            jsonObject.booleanValue("additionalProperties").ifPresent(objectBuilder::additionalProperties);
            jsonObject.objectValue("properties")
                    .ifPresent(properties -> {
                        List<String> requiredProperties = jsonObject.arrayValue("required")
                                .map(SchemaCustomMethods::stringArray)
                                .orElse(List.of());
                        properties.keysAsStrings()
                                .forEach(key -> {
                                    JsonObject object = properties.objectValue(key)
                                            .orElseThrow(() -> new JsonSchemaException(
                                                    "Missing required property '" + key + "'"));
                                    SchemaType type = type(object);
                                    switch (type) {
                                    case UNSPECIFIED -> {
                                        var property = new UntypedSchema(object, requiredProperties.contains(key));
                                        objectBuilder.putProperty(key, property);
                                    }
                                    case OBJECT -> objectBuilder.addObjectProperty(key, objectBuilder2 -> {
                                        parseObject(objectBuilder2, object);
                                        objectBuilder2.required(requiredProperties.contains(key));
                                    });
                                    case ARRAY -> objectBuilder.addArrayProperty(key, arrayBuilder -> {
                                        parseArray(arrayBuilder, object);
                                        arrayBuilder.required(requiredProperties.contains(key));
                                    });
                                    case STRING -> objectBuilder.addStringProperty(key, stringBuilder -> {
                                        parseString(stringBuilder, object);
                                        stringBuilder.required(requiredProperties.contains(key));
                                    });
                                    case NUMBER -> objectBuilder.addNumberProperty(key, numberBuilder -> {
                                        parseNumber(numberBuilder, object);
                                        numberBuilder.required(requiredProperties.contains(key));
                                    });
                                    case INTEGER -> objectBuilder.addIntegerProperty(key, integerBuilder -> {
                                        parseInteger(integerBuilder, object);
                                        integerBuilder.required(requiredProperties.contains(key));
                                    });
                                    case BOOLEAN -> objectBuilder.addBooleanProperty(key, booleanBuilder -> {
                                        parseCommon(booleanBuilder, object);
                                        booleanBuilder.required(requiredProperties.contains(key));
                                    });
                                    case NULL -> objectBuilder.addNullProperty(key, nullBuilder -> {
                                        parseCommon(nullBuilder, object);
                                        nullBuilder.required(requiredProperties.contains(key));
                                    });
                                    default -> throw new JsonSchemaException("Unsupported type: " + type);
                                    }
                                });
                    });
        }

        private static List<String> stringArray(JsonArray jsonArray) {
            return jsonArray.values().stream()
                    .map(JsonValue::asString)
                    .map(it -> it.value())
                    .toList();
        }

        private static String toJsonString(JsonObject jsonObject) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            JsonGenerator.create(baos, true)
                    .write(jsonObject)
                    .close();
            return baos.toString(StandardCharsets.UTF_8);
        }

        private static SchemaType type(JsonObject struct) {
            return struct.stringValue("type")
                    .map(SchemaType::fromType)
                    .orElse(SchemaType.UNSPECIFIED);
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
        }

    }

    static class SchemaArrayDecorator implements Prototype.BuilderDecorator<SchemaArray.BuilderBase<?, ?>> {

        @Override
        public void decorate(SchemaArray.BuilderBase<?, ?> target) {
            target.schemaType(SchemaType.ARRAY);
            target.itemsObject().ifPresent(target::items);
            addRoot(target, target.itemsArray());
            addRoot(target, target.itemsInteger());
            addRoot(target, target.itemsNumber());
            addRoot(target, target.itemsString());
            addRoot(target, target.itemsBoolean());
            addRoot(target, target.itemsNull());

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

        @SuppressWarnings("OptionalUsedAsFieldOrParameterType")
        private static void addRoot(SchemaArray.BuilderBase<?, ?> target, Optional<? extends SchemaItem> item) {
            item.ifPresent(schemaItem -> {
                if (target.items().isPresent()) {
                    throw new JsonSchemaException("Only one array items type is supported");
                }
                target.items(schemaItem);
            });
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
         * Add JSON schema property based on the provided schema root type.
         *
         * @param target builder
         * @param name   property name
         * @param schema schema
         */
        @Prototype.BuilderMethod
        static void addSchema(SchemaObject.BuilderBase<?, ?> target, String name, Schema schema) {
            SchemaItem root = schema.root();
            switch (root.schemaType()) {
            case UNSPECIFIED -> {
                JsonObject.Builder keywords = JsonObject.builder();
                root.generate(keywords);
                if (schema.id().isPresent()) {
                    keywords.set("$id", schema.id().get().toString());
                } else {
                    // A nested dialect declaration requires a schema resource boundary.
                    if (!DEFAULT_DIALECT.equals(keywords.build().stringValue("$schema", DEFAULT_DIALECT))) {
                        throw new JsonSchemaException("Embedding a schema with a different dialect requires an $id");
                    }
                    keywords.unset("$schema");
                }
                target.putProperty(name, new UntypedSchema(keywords.build(), root.required()));
            }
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
            target.integerProperties().forEach(target.properties()::putIfAbsent);
            target.numberProperties().forEach(target.properties()::putIfAbsent);
            target.stringProperties().forEach(target.properties()::putIfAbsent);
            target.booleanProperties().forEach(target.properties()::putIfAbsent);
            target.objectProperties().forEach(target.properties()::putIfAbsent);
            target.arrayProperties().forEach(target.properties()::putIfAbsent);
            target.nullProperties().forEach(target.properties()::putIfAbsent);
        }

    }

    private record UntypedSchema(JsonObject keywords, boolean required) implements SchemaItem {
        @Override
        public SchemaType schemaType() {
            return SchemaType.UNSPECIFIED;
        }

        @Override
        public Optional<String> title() {
            return keywords.stringValue("title");
        }

        @Override
        public Optional<String> description() {
            return keywords.stringValue("description");
        }

        @Override
        public void generate(JsonObject.Builder builder) {
            builder.from(keywords);
        }
    }
}
