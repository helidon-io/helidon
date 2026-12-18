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

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import io.helidon.json.schema.JsonSchema;

@JsonSchema.Schema
record SchemaCollections(@JsonSchema.Array.MinItems(1)
                         @JsonSchema.Description("Cars in the fleet") List<SchemaCar> cars,
                         @JsonSchema.Array.MaxItems(3) Set<List<String>> groups,
                         int[] counts,
                         LocalDate[] dates,
                         Set<SchemaItemRecord.State> states,
                         @JsonSchema.Required
                         @JsonSchema.Description("Arbitrary notification payload")
                         @JsonSchema.Object.AdditionalProperties(true) Object data,
                         List<?> values,
                         List<? extends Number> numbers,
                         @JsonSchema.DoNotInspect List<SchemaCar> opaqueCars) {
}
