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

import java.util.List;

import io.helidon.json.schema.JsonSchema;

import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import jakarta.json.JsonStructure;
import jakarta.json.bind.annotation.JsonbCreator;
import jakarta.json.bind.annotation.JsonbProperty;

@JsonSchema.Schema
record SchemaTypeArguments(List<Bounded<?>> bounded,
                           List<Created<String>> created,
                           List<Dependent<Integer, ?>> dependent,
                           List<Pair<String, ?>> repeated,
                           @JsonSchema.Object.AdditionalProperties(false) JsonObject object,
                           List<Box<? extends String[]>> boxed,
                           List<Bucket<String>.Entry> strings,
                           List<Bucket<Integer>.Entry> integers,
                           List<JsonArray> arrays,
                           List<JsonStructure> structures,
                           String[][] matrix,
                           int[] primitive) {
    record Bounded<T extends Number>(List<T> values) {
    }

    record Dependent<A extends Number, B extends A>(List<B> values) {
    }

    static class Pair<A, B> {
        @JsonbCreator
        static <U> Pair<U, U> create(@JsonbProperty("values") List<U> values) {
            return new Pair<>();
        }
    }

    record Box<T>(T value) {
    }

    static class Created<T> {
        @JsonbCreator
        static <U> Created<U> create(@JsonbProperty("values") List<U> values) {
            return new Created<>();
        }
    }

    static class Bucket<T> {
        class Entry {
            List<T> values;
        }
    }
}
