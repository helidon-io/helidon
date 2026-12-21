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

package io.helidon.builder.test.testsubjects.hash;

import io.helidon.builder.api.Option;
import io.helidon.builder.api.Prototype;

@Prototype.Blueprint
interface PrimitivesBlueprint extends HashConstants {
    boolean booleanValue();
    byte byteValue();
    short shortValue();
    char charValue();
    int intValue();
    int Integer();
    long longValue();
    float floatValue();
    double doubleValue();
    @Option.DefaultCode("null")
    Integer result();
    @Option.DefaultCode("null")
    Integer hash();
    @Option.DefaultCode("null")
    Integer superHash();
}
