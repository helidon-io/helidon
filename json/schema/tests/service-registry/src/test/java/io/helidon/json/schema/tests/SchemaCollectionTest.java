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

package io.helidon.json.schema.tests;

import java.util.Set;

import io.helidon.json.JsonObject;
import io.helidon.json.JsonParser;
import io.helidon.json.schema.Schema;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;

class SchemaCollectionTest {

    @Test
    void generatedCollectionProperties() {
        var provider = new SchemaCollections__JsonSchema();
        JsonObject schema = JsonParser.create(provider.jsonSchema()).readJsonObject();
        JsonObject expected = JsonParser.create("""
                {
                    "cars": {
                        "type": "array", "minItems": 1, "description": "Cars in the fleet",
                        "items": {
                            "type": "object", "description": "My super car",
                            "properties": {
                                "color": {"type": "string", "description": "The color of my car"},
                                "spz": {"type": "string"}
                            },
                            "required": ["spz"]
                        }
                    },
                    "groups": {
                        "type": "array", "maxItems": 3,
                        "items": {"type": "array", "items": {"type": "string"}}
                    },
                    "counts": {"type": "array", "items": {"type": "integer"}},
                    "dates": {"type": "array", "items": {"anyOf": [{"type":"string","format":"date"},{"type":"null"}]}},
                    "states": {"type": "array", "items": {"type": "string", "enum": ["ON", "OFF"]}},
                    "numbers": {"type":"array","items":{"anyOf":[{"type":"number"},
                              {"type":"string","pattern":"^-?(0|[1-9][0-9]*)([.][0-9]+)?([eE][+-]?[0-9]+)?$"}]}},
                    "data": {"description": "Arbitrary notification payload", "additionalProperties": true},
                    "values": {"type": "array"},
                    "opaqueCars": {"type": "array"}
                }
                """).readJsonObject();

        assertThat(schema.objectValue("properties").orElseThrow(), is(expected));
        assertThat(provider.schema().generateObject(), is(schema));
    }

    @Test
    void genericCollectionItems() {
        var provider = new SchemaBatches__JsonSchema();
        var schema = JsonParser.create(provider.jsonSchema()).readJsonObject();
        var properties = schema.objectValue("properties").orElseThrow();
        assertThat(numericBranch(items(properties, "numbers")).stringValue("type").orElseThrow(), is("number"));
        var strings = items(properties, "strings").objectValue("properties").orElseThrow();
        var integers = items(properties, "integers").objectValue("properties").orElseThrow();
        assertThat(items(strings, "values").stringValue("type").orElseThrow(), is("string"));
        assertThat(items(integers, "values").stringValue("type").orElseThrow(), is("integer"));

        assertThat(numericBranch(items(strings, "scores")).stringValue("type").orElseThrow(), is("number"));
    }

    @Test
    void escapedDescriptionAndNegativeBoundsSurviveParsing() {
        var provider = new SchemaBatches__JsonSchema();
        var schema = JsonParser.create(provider.jsonSchema()).readJsonObject();
        var properties = schema.objectValue("properties").orElseThrow();
        var offset = items(properties, "strings").objectValue("properties").orElseThrow().objectValue("offset").orElseThrow();
        assertThat(offset.stringValue("description").orElseThrow(), is("Use \"offset\" in C:\\data\n@some.Type@"));
        assertThat(offset.intValue("minimum").orElseThrow(), is(-3));
        assertThat(offset.intValue("maximum").orElseThrow(), is(-1));
        assertThat(provider.schema().generateObject(), is(schema));
        assertThat(Schema.find(SchemaBatches.class).orElseThrow().generateObject(), is(schema));
    }

    @Test
    void nestedModelProviderLoadsItsOwnResource() {
        var provider = new Batch__JsonSchema();
        assertThat(provider.schemaClass(), is(SchemaBatches.Batch.class));
        var expected = Set.of("values", "offset", "scores");
        var inner = Schema.find(SchemaBatches.Batch.class).orElseThrow().generateObject();
        assertThat(inner.objectValue("properties").orElseThrow().keysAsStrings(), is(expected));
        var resource = JsonParser.create(provider.jsonSchema()).readJsonObject();
        assertThat(resource.objectValue("properties").orElseThrow().keysAsStrings(), is(expected));
        var outer = Schema.find(SchemaBatches.class).orElseThrow().generateObject();
        assertThat(outer.objectValue("properties").orElseThrow().keysAsStrings(), is(Set.of("numbers", "strings", "integers")));
    }

    @Test
    void specializedItemSchemas() {
        var provider = new SchemaTypeArguments__JsonSchema();
        var schema = JsonParser.create(provider.jsonSchema()).readJsonObject();
        var properties = schema.objectValue("properties").orElseThrow();
        for (String property : Set.of("bounded", "created", "strings", "integers", "dependent", "repeated")) {
            String type = switch (property) {
            case "bounded" -> "number";
            case "integers", "dependent" -> "integer";
            default -> "string";
            };
            var members = items(properties, property).objectValue("properties").orElseThrow();
            var value = items(members, "values");
            if (property.equals("bounded")) {
                value = numericBranch(value);
            }
            assertThat(property, value.stringValue("type").orElseThrow(), is(type));
        }
        assertThat(properties.objectValue("object").orElseThrow().booleanValue("additionalProperties").orElseThrow(), is(false));
        var boxed = items(properties, "boxed").objectValue("properties").orElseThrow();
        assertThat(boxed.objectValue("value").orElseThrow().stringValue("type").orElseThrow(), is("array"));
        assertThat(items(properties, "arrays").stringValue("type").orElseThrow(), is("array"));
        assertThat(items(properties, "structures"), is(JsonParser.create("""
                {"type":["object","array"]}
                """).readJsonObject()));
        assertThat(items(properties, "matrix"), is(JsonParser.create("""
                {"anyOf":[{"type":"array","items":{"anyOf":[{"type":"string"},{"type":"null"}]}},{"type":"null"}]}
                """).readJsonObject()));
        assertThat(items(properties, "primitive").stringValue("type").orElseThrow(), is("integer"));
        assertThat(provider.schema().generateObject(), is(schema));
    }

    @Test
    void largeCollectionSchema() {
        var provider = new SchemaTree__JsonSchema();
        String document = provider.jsonSchema();
        assertThat(document.length(), greaterThan(65_535));
        assertThat(provider.schema().generateObject(), is(JsonParser.create(document).readJsonObject()));
    }

    private static JsonObject numericBranch(JsonObject schema) {
        return schema.arrayValue("anyOf").orElseThrow().values().getFirst().asObject();
    }

    private static JsonObject items(JsonObject properties, String property) {
        return properties.objectValue(property).orElseThrow().objectValue("items").orElseThrow();
    }
}
