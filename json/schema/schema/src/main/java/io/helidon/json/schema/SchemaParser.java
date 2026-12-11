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

package io.helidon.json.schema;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.function.DoubleConsumer;
import java.util.function.LongConsumer;
import java.util.stream.Collectors;

import io.helidon.json.JsonArray;
import io.helidon.json.JsonBoolean;
import io.helidon.json.JsonObject;
import io.helidon.json.JsonString;
import io.helidon.json.JsonValue;

/**
 * Projects representable keywords into the typed API and retains remaining keywords verbatim.
 */
final class SchemaParser {
    private final JsonObject document;
    private final JsonObject.Builder remainder;
    private final String dialect;

    private SchemaParser(JsonObject document, String dialect) {
        this.document = document;
        this.dialect = dialect;
        this.remainder = JsonObject.builder().from(document).unset("type");
    }

    static SchemaItem parse(JsonValue value, boolean required, String enclosingDialect) {
        if (value instanceof JsonBoolean) {
            return new RawSchema(value, required);
        }
        JsonObject document = value.asObject();
        Optional<JsonValue> declaredType = document.value("type");
        if (declaredType.isEmpty()) {
            return new RawSchema(document, required);
        }
        if (declaredType.get() instanceof JsonArray types) {
            Set<SchemaType> members = new HashSet<>();
            for (JsonValue member : types.values()) {
                if (!(member instanceof JsonString name) || !members.add(SchemaType.fromType(name.value()))) {
                    throw new JsonSchemaException("A type array must contain unique JSON type names");
                }
            }
            if (members.isEmpty()) {
                throw new JsonSchemaException("A type array must contain at least one JSON type");
            }
            return new RawSchema(document, required);
        }
        if (!(declaredType.get() instanceof JsonString type)) {
            throw new JsonSchemaException("Expected a JSON type name or array of names");
        }
        var parser = new SchemaParser(document, document.stringValue("$schema", enclosingDialect));
        SchemaItem.BuilderBase<?, ?> builder = switch (SchemaType.fromType(type.value())) {
        case ARRAY -> parser.array();
        case OBJECT -> parser.object();
        case STRING -> parser.string();
        case INTEGER -> parser.integer();
        case NUMBER -> parser.number();
        case BOOLEAN -> SchemaBoolean.builder();
        case NULL -> SchemaNull.builder();
        case UNSPECIFIED -> throw new JsonSchemaException("Expected a single JSON type");
        };
        parser.take("title", JsonString.class).ifPresent(title -> builder.title(title.value()));
        parser.take("description", JsonString.class).ifPresent(description -> builder.description(description.value()));
        JsonObject remaining = parser.remainder.build();
        if (!remaining.keysAsStrings().isEmpty()) {
            builder.additionalKeywords(remaining);
        }
        return builder.required(required).buildPrototype();
    }

    static JsonValue value(SchemaItem item) {
        if (item instanceof RawSchema raw) {
            return raw.value();
        }
        var builder = JsonObject.builder();
        item.generate(builder);
        return builder.build();
    }

    private SchemaArray.Builder array() {
        var builder = SchemaArray.builder();
        if (ordered("minItems", "maxItems")) {
            integral("minItems", Integer.MAX_VALUE, n -> builder.minItems((int) n));
            integral("maxItems", Integer.MAX_VALUE, n -> builder.maxItems((int) n));
        }
        take("uniqueItems", JsonBoolean.class).ifPresent(flag -> builder.uniqueItems(flag.value()));
        take("items", JsonObject.class).ifPresent(items -> {
            SchemaItem item = parse(items, false, dialect);
            switch (item) {
            case SchemaArray array -> builder.itemsArray(array);
            case SchemaObject object -> builder.itemsObject(object);
            case SchemaString string -> builder.itemsString(string);
            case SchemaNumber number -> builder.itemsNumber(number);
            case SchemaInteger integer -> builder.itemsInteger(integer);
            case SchemaBoolean bool -> builder.itemsBoolean(bool);
            case SchemaNull nil -> builder.itemsNull(nil);
            default -> builder.items(item);
            }
        });
        return builder;
    }

    private SchemaObject.Builder object() {
        var builder = SchemaObject.builder();
        if (!SchemaSupport.DEFAULT_DIALECT.equals(dialect)) {
            builder.dialect(dialect);
        }
        integral("minProperties", Integer.MAX_VALUE, n -> builder.minProperties((int) n));
        integral("maxProperties", Integer.MAX_VALUE, n -> builder.maxProperties((int) n));
        take("additionalProperties", JsonBoolean.class).ifPresent(flag -> builder.additionalProperties(flag.value()));
        document.objectValue("properties").filter(props -> !props.keysAsStrings().isEmpty()).ifPresent(properties -> {
            remainder.unset("properties");
            Set<String> required = document.arrayValue("required").stream()
                    .flatMap(array -> array.values().stream())
                    .map(value -> value.asString().value())
                    .collect(Collectors.toSet());
            for (String name : properties.keysAsStrings()) {
                SchemaItem item = parse(properties.value(name).orElseThrow(), required.contains(name), dialect);
                SchemaSupport.SchemaObjectCustomMethods.addProperty(builder, name, item);
            }
        });
        return builder;
    }

    private SchemaString.Builder string() {
        var builder = SchemaString.builder();
        integral("minLength", Long.MAX_VALUE, builder::minLength);
        integral("maxLength", Long.MAX_VALUE, builder::maxLength);
        take("pattern", JsonString.class).ifPresent(value -> builder.pattern(value.value()));
        take("format", JsonString.class).ifPresent(value -> builder.format(value.value()));
        take("enum", JsonArray.class).ifPresent(array -> builder.enumValues(array.values()));
        return builder;
    }

    private SchemaInteger.Builder integer() {
        var builder = SchemaInteger.builder();
        if (compatibleBounds()) {
            integral("minimum", Long.MAX_VALUE, builder::minimum);
            integral("maximum", Long.MAX_VALUE, builder::maximum);
            integral("exclusiveMinimum", Long.MAX_VALUE, builder::exclusiveMinimum);
            integral("exclusiveMaximum", Long.MAX_VALUE, builder::exclusiveMaximum);
        }
        integral("multipleOf", Long.MAX_VALUE, builder::multipleOf);
        return builder;
    }

    private SchemaNumber.Builder number() {
        var builder = SchemaNumber.builder();
        if (compatibleBounds()) {
            decimal("minimum", builder::minimum);
            decimal("maximum", builder::maximum);
            decimal("exclusiveMinimum", builder::exclusiveMinimum);
            decimal("exclusiveMaximum", builder::exclusiveMaximum);
        }
        decimal("multipleOf", builder::multipleOf);
        return builder;
    }

    private boolean compatibleBounds() {
        if (document.containsKey("minimum") && document.containsKey("exclusiveMinimum")
                || document.containsKey("maximum") && document.containsKey("exclusiveMaximum")) {
            return false;
        }
        String lower = document.containsKey("minimum") ? "minimum" : "exclusiveMinimum";
        String upper = document.containsKey("maximum") ? "maximum" : "exclusiveMaximum";
        return ordered(lower, upper);
    }

    private boolean ordered(String lower, String upper) {
        return document.numberValue(lower)
                .flatMap(min -> document.numberValue(upper).map(max -> min.compareTo(max) <= 0))
                .orElse(true);
    }

    private void integral(String key, long maximum, LongConsumer setter) {
        document.numberValue(key).ifPresent(number -> {
            long value = number.longValue();
            if (value <= maximum && BigDecimal.valueOf(value).compareTo(number) == 0) {
                setter.accept(value);
                remainder.unset(key);
            }
        });
    }

    private void decimal(String key, DoubleConsumer setter) {
        document.numberValue(key).ifPresent(number -> {
            double value = number.doubleValue();
            if (Double.isFinite(value) && BigDecimal.valueOf(value).compareTo(number) == 0) {
                setter.accept(value);
                remainder.unset(key);
            }
        });
    }

    private <T extends JsonValue> Optional<T> take(String key, Class<T> type) {
        var value = document.value(key).filter(type::isInstance).map(type::cast);
        value.ifPresent(_ -> remainder.unset(key));
        return value;
    }

    private record RawSchema(JsonValue value, boolean required) implements SchemaItem {
        @Override
        public Optional<JsonObject> additionalKeywords() {
            return value instanceof JsonObject object ? Optional.of(object) : Optional.empty();
        }

        @Override
        public SchemaType schemaType() {
            return SchemaType.UNSPECIFIED;
        }

        @Override
        public Optional<String> title() {
            return value instanceof JsonObject object ? object.stringValue("title") : Optional.empty();
        }

        @Override
        public Optional<String> description() {
            return value instanceof JsonObject object ? object.stringValue("description") : Optional.empty();
        }

        @Override
        public void generate(JsonObject.Builder builder) {
            builder.from(value.asObject());
        }
    }
}
