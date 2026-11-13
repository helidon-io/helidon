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

package io.helidon.json.tests;

import java.util.List;

import io.helidon.json.JsonException;
import io.helidon.json.JsonString;
import io.helidon.json.binding.JsonBinding;
import io.helidon.testing.junit5.Testing;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Testing.Test
class CharacterValidationTest {
    private static final List<String> INVALID_INPUTS = List.of(
            "\"a \"", "\"a\t\"", "\"a\n\"", "\"a\r\"", "\"\\u0061 \"", "\"é \"", "\"ab\"", "\"\"");

    private final JsonBinding jsonBinding;

    CharacterValidationTest(JsonBinding jsonBinding) {
        this.jsonBinding = jsonBinding;
    }

    @ParameterizedTest
    @EnumSource(BindingMethod.class)
    void rejectsInvalidPrimitiveAndBoxedCharacters(BindingMethod method) {
        for (String json : INVALID_INPUTS) {
            assertThrows(JsonException.class, () -> method.deserialize(jsonBinding, json, char.class), json);
            assertThrows(JsonException.class, () -> method.deserialize(jsonBinding, json, Character.class), json);
        }
    }

    @ParameterizedTest
    @EnumSource(BindingMethod.class)
    void rejectsInvalidCharacterArrayElements(BindingMethod method) {
        for (String value : INVALID_INPUTS) {
            String json = "[" + value + ",\"b\"]";
            assertThrows(JsonException.class, () -> method.deserialize(jsonBinding, json, char[].class), json);
            assertThrows(JsonException.class, () -> method.deserialize(jsonBinding, json, Character[].class), json);
        }
    }

    @ParameterizedTest
    @EnumSource(BindingMethod.class)
    void preservesWhitespaceAndEscapedCharacters(BindingMethod method) {
        assertThat(method.deserialize(jsonBinding, "\" \"", char.class), is(' '));
        assertThat(method.deserialize(jsonBinding, "\"\\t\"", Character.class), is('\t'));
        assertThat(method.deserialize(jsonBinding, "\"\\u0061\"", char.class), is('a'));
        assertThat(method.deserialize(jsonBinding, "[\" \",\"\\t\",\"é\"]", char[].class),
                   is(new char[] {' ', '\t', 'é'}));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "ab", "a ", "a\t", "a\r\n", "😀"})
    void rejectsJsonValuesWithoutExactlyOneCharacter(String value) {
        JsonString json = JsonString.create(value);

        assertThrows(JsonException.class, () -> jsonBinding.deserialize(json, char.class));
        assertThrows(JsonException.class, () -> jsonBinding.deserialize(json, Character.class));
    }
}
