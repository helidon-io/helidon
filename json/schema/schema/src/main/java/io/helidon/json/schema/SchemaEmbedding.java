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

import java.net.URI;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

import io.helidon.json.JsonArray;
import io.helidon.json.JsonObject;
import io.helidon.json.JsonValue;

/**
 * Checks the resource context needed when a standalone schema becomes an object property.
 */
final class SchemaEmbedding {
    private static final String DRAFT_7 = "http://json-schema.org/draft-07/schema#";

    private SchemaEmbedding() {
    }

    static Set<URI> check(JsonObject schema, String dialect) {
        Set<URI> resources = new HashSet<>();
        inspect(schema, URI.create(""), dialect, resources, true);
        return resources;
    }

    static void collect(JsonObject schema, Set<URI> resources) {
        inspect(schema, URI.create(""), SchemaSupport.DEFAULT_DIALECT, resources, false);
    }

    private static void inspect(JsonValue value, URI enclosingBase, String enclosingDialect, Set<URI> resources, boolean moving) {
        if (!(value instanceof JsonObject schema)) {
            return;
        }
        String dialect = schema.stringValue("$schema", enclosingDialect);
        boolean draft7 = DRAFT_7.equals(dialect);
        if (moving && DRAFT_7.equals(enclosingDialect) && !draft7) {
            throw new JsonSchemaException("A Draft 7 destination cannot declare a different dialect on a subschema");
        }
        // In Draft 7 a reference object ignores its siblings, including its identifier.
        boolean referenceObject = draft7 && schema.containsKey("$ref");
        var id = referenceObject ? Optional.<String>empty() : schema.stringValue("$id");
        URI base = id.map(enclosingBase::resolve).orElse(enclosingBase);
        boolean stableBase = base.isAbsolute();
        if (id.isPresent()) {
            if (moving && !stableBase) {
                throw new JsonSchemaException("Embedding a relative $id requires the original base URI");
            }
            if (!resources.add(base)) {
                throw new JsonSchemaException("Duplicate schema resource identifier: " + base);
            }
        }
        if (moving && !dialect.equals(enclosingDialect) && id.isEmpty()) {
            throw new JsonSchemaException("Embedding a schema with a different dialect requires an $id");
        }
        if (!SchemaSupport.DEFAULT_DIALECT.equals(dialect) && !draft7) {
            if (moving) {
                throw new JsonSchemaException("Unsupported embedding dialect: " + dialect);
            }
            return;
        }
        for (String key : schema.keysAsStrings()) {
            if (referenceObject && !"$ref".equals(key)) {
                continue;
            }
            JsonValue keyword = schema.value(key).orElseThrow();
            if (draft7 && switch (key) {
                case "$defs", "prefixItems", "dependentSchemas", "dependentRequired", "unevaluatedItems", "unevaluatedProperties",
                     "contentSchema", "$dynamicRef", "$dynamicAnchor", "$anchor", "minContains", "maxContains" -> true;
                default -> false;
            }) {
                continue;
            }
            switch (key) {
            case "$ref" -> {
                if (moving && !stableBase && !URI.create(keyword.asString().value()).isAbsolute()) {
                    throw new JsonSchemaException("Embedding a relative $ref requires an absolute resource identifier");
                }
            }
            case "$anchor", "$dynamicAnchor" -> {
                if (moving && !stableBase) {
                    throw new JsonSchemaException("Embedding an anchor requires an absolute resource identifier");
                }
            }
            case "$dynamicRef" -> {
                if (moving) {
                    throw new JsonSchemaException("Embedding a dynamic reference requires its evaluation context");
                }
            }
            case "$defs", "definitions", "properties", "patternProperties", "dependentSchemas", "dependencies" -> {
                var map = keyword.asObject();
                map.keysAsStrings().forEach(name -> inspect(map.value(name).orElseThrow(), base, dialect, resources, moving));
            }
            case "allOf", "anyOf", "oneOf", "prefixItems" ->
                    keyword.asArray().values().forEach(child -> inspect(child, base, dialect, resources, moving));
            case "items" -> {
                if (keyword instanceof JsonArray tuple) {
                    tuple.values().forEach(child -> inspect(child, base, dialect, resources, moving));
                } else {
                    inspect(keyword, base, dialect, resources, moving);
                }
            }
            case "additionalItems", "contains", "additionalProperties", "propertyNames", "if", "then", "else", "not",
                 "unevaluatedItems", "unevaluatedProperties", "contentSchema" ->
                    inspect(keyword, base, dialect, resources, moving);
            case "$schema", "$id", "$comment", "title", "description", "default", "examples", "deprecated", "readOnly",
                 "writeOnly", "type", "enum", "const", "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum",
                 "multipleOf", "minLength", "maxLength", "pattern", "format", "contentEncoding", "contentMediaType",
                 "minItems", "maxItems", "minContains", "maxContains", "uniqueItems", "minProperties", "maxProperties",
                 "required", "dependentRequired" -> {
                // These keywords do not contain references or subschemas.
            }
            default -> {
                if (moving) {
                    throw new JsonSchemaException("Cannot determine the embedding behavior of keyword: " + key);
                }
            }
            }
        }
    }
}
