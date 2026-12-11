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
record SchemaTree(List<Level1> left, List<Level1> right) {
    record Level1(List<Level2> left, List<Level2> right) {
    }

    record Level2(List<Level3> left, List<Level3> right) {
    }

    record Level3(List<Level4> left, List<Level4> right) {
    }

    record Level4(List<Level5> left, List<Level5> right) {
    }

    record Level5(List<Level6> left, List<Level6> right) {
    }

    record Level6(List<Level7> left, List<Level7> right) {
    }

    record Level7(List<String> left, List<String> right) {
    }
}
