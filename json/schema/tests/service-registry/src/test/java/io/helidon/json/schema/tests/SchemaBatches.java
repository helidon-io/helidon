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

@JsonSchema.Schema
record SchemaBatches<T extends Number>(List<? extends T> numbers,
                                       List<Batch<String>> strings,
                                       List<Batch<Integer>> integers) {
    @JsonSchema.Schema
    record Batch<V>(List<V> values,
                    @JsonSchema.Description("Use \"offset\" in C:\\data\n@some.Type@")
                    @JsonSchema.Integer.Minimum(-3) @JsonSchema.Integer.Maximum(-1) int offset) {
        <V extends Number> void setScores(List<V> scores) {
        }
    }
}
