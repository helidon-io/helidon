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

import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import io.helidon.json.JsonParser;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SchemaParseTest {

    @Test
    void copiedObjectAndArrayRetainUnmodeledKeywordsAfterEdits() {
        var parsed = Schema.parse("""
                {"type":"object","$defs":{"color":{"const":"blue"}},
                 "properties":{"name":{"type":"string","maxLength":1},"tags":{"type":"array","items":{"type":"string"}}}}
                """).rootObject().orElseThrow();
        var copy = SchemaObject.builder(parsed).addStringProperty("name", name -> name.maxLength(7)).build();
        var document = Schema.builder().rootObject(copy).build().generateObjectNoKeywords();
        assertThat(document.objectValue("$defs").orElseThrow().keysAsStrings(), is(Set.of("color")));
        var name = document.objectValue("properties").orElseThrow().objectValue("name").orElseThrow();
        assertThat(name.intValue("maxLength").orElseThrow(), is(7));
        var tags = SchemaArray.builder(parsed.arrayProperties().get("tags")).build();
        assertThat(tags.itemsString(), is(parsed.arrayProperties().get("tags").itemsString()));
    }

    @Test
    void embeddingCanReplaceAnExistingPropertyOfADifferentType() {
        var builder = SchemaObject.builder().addIntegerProperty("value", number -> number.maximum(7));
        builder.addSchema("value", Schema.parse("{\"type\":\"string\"}"));
        var result = builder.build();
        assertThat(result.properties().get("value").schemaType(), is(SchemaType.STRING));
        assertThat(result.integerProperties().keySet(), is(Set.of()));
    }

    @Test
    void embeddingUsesTheDestinationDialectAndRejectsDuplicateIdentifiers() {
        var parsed = Schema.parse("""
                {"$schema":"http://json-schema.org/draft-07/schema#","type":"object","properties":{"nested":{"type":"object"}}}
                """).rootObject().orElseThrow();
        var positional = Schema.parse("""
                {"prefixItems":[{"type":"integer"}]}
                """);
        for (var destination : List.of(parsed, parsed.objectProperties().get("nested"))) {
            var builder = SchemaObject.builder(destination);
            assertThrows(JsonSchemaException.class, () -> builder.addSchema("array", positional));
        }
        var parent = Schema.parse("""
                {"type":"object","$defs":{"original":{"$id":"https://example.test/child","type":"number"}}}
                """).rootObject().orElseThrow();
        var child = Schema.parse("""
                {"$id":"https://example.test/child","type":"string"}
                """);
        assertThrows(JsonSchemaException.class, () -> SchemaObject.builder(parent).addSchema("child", child));
        assertThrows(JsonSchemaException.class, () -> Schema.builder().id(URI.create("https://example.test/child"))
                .rootObject(object -> object.addSchema("child", child)).build());
    }

    @Test
    void rejectsMalformedTypeDeclarations() {
        for (String type : List.of("42", "null", "[]", "[false]", "[\"string\",\"string\"]")) {
            assertThrows(JsonSchemaException.class, () -> Schema.parse("{\"type\":" + type + "}"));
        }
    }

    @Test
    void preservesDialectDefinitionsAndNestedKeywordValues() {
        var document = JsonParser.create("""
                {"$schema":"http://json-schema.org/draft-07/schema#","$id":"https://example.test/root",
                 "type":"object","definitions":{"label":{"type":"string"}},"required":["other","label"],
                 "properties":{"label":{"$ref":"#/definitions/label"},
                               "tuple":{"type":"array","items":[{"type":"string"},false],"additionalItems":false},
                               "disabled":false,"union":{"type":["string","null"]}},
                 "default":{"$ref":"an annotation"}}
                """).readJsonObject();
        var parsed = Schema.parse(document.toString());
        assertThat(parsed.generateObject(), is(document));
        assertThat(Schema.parse(parsed.generate()).generateObject(), is(document));
        assertThat(Schema.builder(parsed).id(URI.create("urn:changed")).build().generateObject().stringValue("$id").orElseThrow(),
                   is("urn:changed"));
        assertThat(Schema.builder(parsed).clearId().build().generateObject().value("$id"), is(Optional.empty()));
        var copied = Schema.builder().rootFromSchema(parsed).build();
        assertThat(copied.generateObjectNoKeywords(), is(parsed.generateObjectNoKeywords()));
    }

    @Test
    void failedEmbeddingLeavesPropertyAndReferenceContextIntact() {
        var builder = SchemaObject.builder().addStringProperty("child", child -> child.description("original"));
        var before = Schema.builder().rootObject(builder.build()).build().generateObject();
        for (String child : List.of("""
                {"$defs":{"label":{"type":"string"}},"$ref":"#/$defs/label"}
                """, """
                {"type":"object","properties":{"label":{"$ref":"#/$defs/label"}}}
                """, """
                {"type":"array","items":{"$id":"relative","$ref":"other"}}
                """, """
                {"type":"object","$dynamicRef":"#label"}
                """)) {
            assertThrows(JsonSchemaException.class, () -> builder.addSchema("child", Schema.parse(child)));
            assertThat(Schema.builder().rootObject(builder.build()).build().generateObject(), is(before));
        }
    }

    @Test
    void identifiedChildPreservesItsOwnLocalPointer() {
        var resource = JsonParser.create("""
                {"$schema":"https://json-schema.org/draft/2020-12/schema","$id":"https://example.test/child",
                 "type":"object","$defs":{"a/b~c":{"type":"string"}},"properties":{"value":{"$ref":"#/$defs/a~1b~0c"}}}
                """).readJsonObject();
        var child = Schema.parse(resource.toString());
        var parent = Schema.builder().id(URI.create("https://example.test/parent"))
                .rootObject(object -> object.addSchema("child", child)).build();
        var body = parent.generateObjectNoKeywords();
        assertThat(body.objectValue("properties").orElseThrow().objectValue("child").orElseThrow(), is(resource));
        assertThat(JsonParser.create(parent.generateNoKeywords()).readJsonObject(), is(body));
        var annotation = Schema.parse("""
                {"default":{"$ref":"#/$defs/missing"}}
                """);
        assertThat(SchemaObject.builder().addSchema("example", annotation).build().properties().keySet(), is(Set.of("example")));
    }

    @Test
    void rootWithoutType() {
        var document = JsonParser.create("""
                {"$schema":"https://json-schema.org/draft/2020-12/schema","$id":"urn:test:payload","minLength":1}
                """).readJsonObject();
        Schema schema = Schema.parse(document.toString());
        var keywords = JsonParser.create("""
                {"minLength":1}
                """).readJsonObject();

        assertThat(schema.root().schemaType(), is(SchemaType.UNSPECIFIED));
        assertThat(schema.generateObject(), is(document));
        assertThat(schema.generateObjectNoKeywords(), is(keywords));
        assertThat(Schema.builder().rootFromSchema(schema).build().generateObjectNoKeywords(), is(keywords));
    }

    @Test
    void preservesUntypedDialectAndEmbeddedBaseUri() {
        var resource = JsonParser.create("""
                {"$schema":"http://json-schema.org/draft-07/schema#","$id":"https://example.org/defs/child",
                 "allOf":[{"$ref":"item"}]}
                """).readJsonObject();
        Schema child = Schema.parse(resource.toString());
        assertThat(child.generateObject(), is(resource));
        assertThat(child.generateObjectNoKeywords(), is(JsonParser.create("""
                {"allOf":[{"$ref":"item"}]}
                """).readJsonObject()));
        var parent = Schema.builder().rootObject(object -> object.addSchema("child", child)).build();
        var properties = parent.generateObject().objectValue("properties").orElseThrow();
        assertThat(properties.objectValue("child").orElseThrow(), is(resource));
    }

    @Test
    void embeddedSchemaWithoutIdentifierInheritsTheParentDialect() {
        var sameDialect = Schema.parse("""
                {"$schema":"https://json-schema.org/draft/2020-12/schema","minLength":1}
                """);
        var parent = Schema.builder().rootObject(object -> object.addSchema("child", sameDialect)).build();
        var child = parent.generateObject().objectValue("properties").orElseThrow().objectValue("child").orElseThrow();
        assertThat(child, is(JsonParser.create("""
                {"minLength":1}
                """).readJsonObject()));

        var draft7Reference = Schema.parse("""
                {"$schema":"http://json-schema.org/draft-07/schema#","$id":"https://example.org/child","$ref":"item"}
                """);
        assertThrows(JsonSchemaException.class, () -> SchemaObject.builder().addSchema("child", draft7Reference));

        var otherDialect = Schema.parse("""
                {"$schema":"http://json-schema.org/draft-07/schema#","minLength":1}
                """);
        assertThrows(JsonSchemaException.class, () -> SchemaObject.builder().addSchema("child", otherDialect));
    }

    @Test
    void negativeNumberBounds() {
        var document = JsonParser.create("""
                {"type":"number","exclusiveMinimum":-2.5,"exclusiveMaximum":-0.5}
                """).readJsonObject();
        assertThat(Schema.parse(document.toString()).generateObjectNoKeywords(), is(document));
    }

    @Test
    void conflictingObjectAndUntypedRoots() {
        Schema untyped = Schema.parse("{}");
        assertThrows(JsonSchemaException.class, () -> Schema.builder().rootObject(SchemaObject.create())
                .rootFromSchema(untyped).build());
        assertThrows(JsonSchemaException.class, () -> Schema.builder().rootFromSchema(untyped)
                .rootObject(SchemaObject.create()).build());
        Schema object = Schema.parse("""
                {"type":"object"}
                """);
        assertThat(Schema.builder(object).build().generateObject(), is(object.generateObject()));
    }

    @Test
    void propertyWithoutType() {
        var keywords = JsonParser.create("""
                {"$id":"urn:test:data","title":"Payload","description":"Arbitrary data","additionalProperties":true}
                """).readJsonObject();
        var document = JsonParser.create("""
                {"type":"object","properties":{"data":%s},"required":["data"]}
                """.formatted(keywords)).readJsonObject();
        Schema schema = Schema.parse(document.toString());
        var property = schema.rootObject().orElseThrow().properties().get("data");

        assertThat(property.title().orElseThrow(), is("Payload"));
        assertThat(property.description().orElseThrow(), is("Arbitrary data"));
        assertThat(property.required(), is(true));
        assertThat(schema.generateObjectNoKeywords(), is(document));
    }

    @Test
    void embedUntypedSchemaAsProperty() {
        Schema content = Schema.parse("""
                {"minLength":1}
                """);
        Schema envelope = Schema.builder().rootObject(object -> object.addSchema("content", content)).build();

        assertThat(envelope.generateObjectNoKeywords(), is(JsonParser.create("""
                {"type":"object","properties":{"content":{"minLength":1}}}
                """).readJsonObject()));
    }

    @Test
    void emptyItemSchema() {
        var document = JsonParser.create("""
                {"type":"array","items":{}}
                """).readJsonObject();

        assertThat(Schema.parse(document.toString()).generateObjectNoKeywords(), is(document));
    }

    @Test
    void unknownExplicitType() {
        assertThrows(JsonSchemaException.class, () -> Schema.parse("""
                {"type":"unspecified"}
                """));
    }

    @Test
    void testParseInteger() {
        String jsonSchema = """
                {
                    "$schema": "https://json-schema.org/draft/2020-12/schema",
                    "title": "Test integer",
                    "description": "This integer is intended for a test",
                    "type": "integer",
                    "multipleOf": 2,
                    "minimum": 0,
                    "maximum": 4
                }
                """;
        Schema schema = Schema.parse(jsonSchema);
        assertThat(schema.root().schemaType(), is(SchemaType.INTEGER));
        SchemaInteger schemaInteger = (SchemaInteger) schema.root();

        assertThat(schemaInteger.title().isPresent(), is(true));
        assertThat(schemaInteger.title().get(), is("Test integer"));
        assertThat(schemaInteger.description().isPresent(), is(true));
        assertThat(schemaInteger.description().get(), is("This integer is intended for a test"));
        assertThat(schemaInteger.multipleOf().isPresent(), is(true));
        assertThat(schemaInteger.multipleOf().get(), is(2L));
        assertThat(schemaInteger.minimum().isPresent(), is(true));
        assertThat(schemaInteger.minimum().get(), is(0L));
        assertThat(schemaInteger.maximum().isPresent(), is(true));
        assertThat(schemaInteger.maximum().get(), is(4L));
        assertThat(schemaInteger.exclusiveMaximum().isPresent(), is(false));
        assertThat(schemaInteger.exclusiveMinimum().isPresent(), is(false));
    }

    @Test
    void testParseNumber() {
        String jsonSchema = """
                {
                    "$schema": "https://json-schema.org/draft/2020-12/schema",
                    "title": "Test number",
                    "description": "This number is intended for a test",
                    "type": "number",
                    "multipleOf": 2,
                    "minimum": 0,
                    "maximum": 4
                }
                """;
        Schema schema = Schema.parse(jsonSchema);
        assertThat(schema.root().schemaType(), is(SchemaType.NUMBER));
        SchemaNumber schemaNumber = (SchemaNumber) schema.root();

        assertThat(schemaNumber.title().isPresent(), is(true));
        assertThat(schemaNumber.title().get(), is("Test number"));
        assertThat(schemaNumber.description().isPresent(), is(true));
        assertThat(schemaNumber.description().get(), is("This number is intended for a test"));
        assertThat(schemaNumber.multipleOf().isPresent(), is(true));
        assertThat(schemaNumber.multipleOf().get(), is(2.0));
        assertThat(schemaNumber.minimum().isPresent(), is(true));
        assertThat(schemaNumber.minimum().get(), is(0.0));
        assertThat(schemaNumber.maximum().isPresent(), is(true));
        assertThat(schemaNumber.maximum().get(), is(4.0));
        assertThat(schemaNumber.exclusiveMaximum().isPresent(), is(false));
        assertThat(schemaNumber.exclusiveMinimum().isPresent(), is(false));
    }

    @Test
    void testParseString() {
        String jsonSchema = """
                {
                    "$schema": "https://json-schema.org/draft/2020-12/schema",
                    "title": "Test string",
                    "description": "This string is intended for a test",
                    "type": "string",
                    "minLength": 0,
                    "maxLength": 5,
                    "pattern": "myPattern"
                }
                """;
        Schema schema = Schema.parse(jsonSchema);
        assertThat(schema.root().schemaType(), is(SchemaType.STRING));
        SchemaString schemaString = (SchemaString) schema.root();

        assertThat(schemaString.title().isPresent(), is(true));
        assertThat(schemaString.title().get(), is("Test string"));
        assertThat(schemaString.description().isPresent(), is(true));
        assertThat(schemaString.description().get(), is("This string is intended for a test"));
        assertThat(schemaString.minLength().isPresent(), is(true));
        assertThat(schemaString.minLength().get(), is(0L));
        assertThat(schemaString.maxLength().isPresent(), is(true));
        assertThat(schemaString.maxLength().get(), is(5L));
        assertThat(schemaString.pattern().isPresent(), is(true));
        assertThat(schemaString.pattern().get(), is("myPattern"));
    }

    @Test
    void testParseBoolean() {
        String jsonSchema = """
                {
                    "$schema": "https://json-schema.org/draft/2020-12/schema",
                    "title": "Test boolean",
                    "description": "This boolean is intended for a test",
                    "type": "boolean"
                }
                """;
        Schema schema = Schema.parse(jsonSchema);
        assertThat(schema.root().schemaType(), is(SchemaType.BOOLEAN));
        SchemaBoolean schemaBoolean = (SchemaBoolean) schema.root();

        assertThat(schemaBoolean.title().isPresent(), is(true));
        assertThat(schemaBoolean.title().get(), is("Test boolean"));
        assertThat(schemaBoolean.description().isPresent(), is(true));
        assertThat(schemaBoolean.description().get(), is("This boolean is intended for a test"));
    }

    @Test
    void testParseNull() {
        String jsonSchema = """
                {
                    "$schema": "https://json-schema.org/draft/2020-12/schema",
                    "title": "Test null",
                    "description": "This null is intended for a test",
                    "type": "null"
                }
                """;
        Schema schema = Schema.parse(jsonSchema);
        assertThat(schema.root().schemaType(), is(SchemaType.NULL));
        SchemaNull schemaNull = (SchemaNull) schema.root();

        assertThat(schemaNull.title().isPresent(), is(true));
        assertThat(schemaNull.title().get(), is("Test null"));
        assertThat(schemaNull.description().isPresent(), is(true));
        assertThat(schemaNull.description().get(), is("This null is intended for a test"));
    }

    @Test
    void testParseArray() {
        String jsonSchema = """
                {
                    "$schema": "https://json-schema.org/draft/2020-12/schema",
                    "title": "Test array",
                    "description": "This array is intended for a test",
                    "type": "array",
                    "maxItems": 20,
                    "minItems": 0,
                    "items": {
                        "type": "string"
                    },
                    "uniqueItems": true
                }
                """;
        Schema schema = Schema.parse(jsonSchema);
        assertThat(schema.root().schemaType(), is(SchemaType.ARRAY));
        SchemaArray schemaArray = (SchemaArray) schema.root();

        assertThat(schemaArray.title().isPresent(), is(true));
        assertThat(schemaArray.title().get(), is("Test array"));
        assertThat(schemaArray.description().isPresent(), is(true));
        assertThat(schemaArray.description().get(), is("This array is intended for a test"));
        assertThat(schemaArray.maxItems().isPresent(), is(true));
        assertThat(schemaArray.maxItems().get(), is(20));
        assertThat(schemaArray.minItems().isPresent(), is(true));
        assertThat(schemaArray.minItems().get(), is(0));
        assertThat(schemaArray.items().isPresent(), is(true));
        assertThat(schemaArray.items().get().schemaType(), is(SchemaType.STRING));
        assertThat(schemaArray.uniqueItems().isPresent(), is(true));
        assertThat(schemaArray.uniqueItems().get(), is(true));
    }

    @Test
    void testParseObject() {
        String jsonSchema = """
                {
                    "$schema": "https://json-schema.org/draft/2020-12/schema",
                    "title": "Test object",
                    "description": "This object is intended for a test",
                    "type": "object",
                    "maxProperties": 20,
                    "minProperties": 0,
                    "additionalProperties": true,
                    "properties": {
                        "test": {
                            "type": "string"
                        },
                        "test2": {
                            "type": "integer"
                        }
                    }
                }
                """;
        Schema schema = Schema.parse(jsonSchema);
        assertThat(schema.root().schemaType(), is(SchemaType.OBJECT));
        SchemaObject schemaObject = (SchemaObject) schema.root();

        assertThat(schemaObject.title().isPresent(), is(true));
        assertThat(schemaObject.title().get(), is("Test object"));
        assertThat(schemaObject.description().isPresent(), is(true));
        assertThat(schemaObject.description().get(), is("This object is intended for a test"));
        assertThat(schemaObject.maxProperties().isPresent(), is(true));
        assertThat(schemaObject.maxProperties().get(), is(20));
        assertThat(schemaObject.minProperties().isPresent(), is(true));
        assertThat(schemaObject.minProperties().get(), is(0));
        assertThat(schemaObject.additionalProperties().isPresent(), is(true));
        assertThat(schemaObject.additionalProperties().get(), is(true));
        assertThat(schemaObject.properties().size(), is(2));
        assertThat(schemaObject.stringProperties().size(), is(1));
        assertThat(schemaObject.integerProperties().size(), is(1));
    }

}
