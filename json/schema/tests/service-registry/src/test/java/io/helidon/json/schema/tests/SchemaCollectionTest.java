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

import io.helidon.json.JsonObject;
import io.helidon.json.JsonParser;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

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
                    "dates": {"type": "array", "items": {"type": "string", "format": "date"}},
                    "states": {"type": "array", "items": {"type": "string", "enum": ["ON", "OFF"]}},
                    "numbers": {"type": "array", "items": {"type": "number"}},
                    "data": {"description": "Arbitrary notification payload", "additionalProperties": true},
                    "values": {"type": "array"},
                    "opaqueCars": {"type": "array"}
                }
                """).readJsonObject();

        assertThat(schema.objectValue("properties").orElseThrow(), is(expected));
        assertThat(provider.schema().generateObject(), is(schema));
    }
}
