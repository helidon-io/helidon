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

package io.helidon.json;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReadCharTest {
    private static final List<CharacterInput> VALID_INPUTS = List.of(
            new CharacterInput("\"a\"", 'a'),
            new CharacterInput("\" \"", ' '),
            new CharacterInput("\"\\t\"", '\t'),
            new CharacterInput("\"\\n\"", '\n'),
            new CharacterInput("\"\\r\"", '\r'),
            new CharacterInput("\"\\\"\"", '"'),
            new CharacterInput("\"\\\\\"", '\\'),
            new CharacterInput("\"\\/\"", '/'),
            new CharacterInput("\"\\u0061\"", 'a'),
            new CharacterInput("\"\\u0020\"", ' '),
            new CharacterInput("\"é\"", 'é'),
            new CharacterInput("\"€\"", '€'));
    private static final List<String> INVALID_INPUTS = List.of(
            "\"a \"", "\"a  \"", "\"a\t\"", "\"a\n\"", "\"a\r\"", "\"a \t\r\n\"",
            "\"\\u0061 \"", "\"é \"", "\"ab\"", "\" a\"", "\"a\\t\"", "\"\t\"",
            "\"\"", "\"\"\"", "\"", "\"a", "\"\\uD83D\\uDE00\"");

    @ParameterizedTest
    @MethodSource("validCharacters")
    void readsCharacterAndFollowingValue(ParserMethod method, String json, char expected) {
        JsonParser parser = method.createParser("[" + json + " \t, 7]");

        assertCharacterAndFollowingValue(parser, expected);
    }

    @ParameterizedTest
    @MethodSource("invalidCharacters")
    void rejectsInvalidCharacterValues(ParserMethod method, String json) {
        JsonParser parser = method.createParser(json);

        assertThrows(JsonException.class, parser::readChar, json);
    }

    @ParameterizedTest
    @ValueSource(ints = {6, 7, 8})
    void readsClosingQuoteAcrossStreamRefills(int bufferSize) {
        for (int offset = 0; offset < bufferSize; offset++) {
            for (CharacterInput input : VALID_INPUTS) {
                String json = " ".repeat(offset) + "[" + input.json() + " \t, 7]";
                JsonParser parser = ParserMethod.STREAM.createParser(json, bufferSize);

                assertCharacterAndFollowingValue(parser, input.value());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {6, 7, 8})
    void rejectsTrailingWhitespaceAcrossStreamRefills(int bufferSize) {
        for (int offset = 0; offset < bufferSize; offset++) {
            for (String value : List.of("\"a \"", "\"a\t\"", "\"a\n\"", "\"a\r\"", "\"\\u0061 \"")) {
                String json = " ".repeat(offset) + value;
                JsonParser parser = ParserMethod.STREAM.createParser(json, bufferSize);

                assertThrows(JsonException.class, parser::readChar, json);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("decodedCharacters")
    void readsSingleCharacterFromJsonValue(char value) {
        JsonParser parser = JsonParser.create(JsonString.create(String.valueOf(value)));

        assertThat(parser.readChar(), is(value));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "ab", "a ", "a\t", "a\n", "a\r", "  ", "😀"})
    void rejectsJsonValuesWithoutExactlyOneCharacter(String value) {
        JsonParser parser = JsonParser.create(JsonString.create(value));

        assertThrows(JsonException.class, parser::readChar);
    }

    private static Stream<Arguments> validCharacters() {
        return Stream.of(ParserMethod.values())
                .flatMap(method -> VALID_INPUTS.stream()
                        .map(input -> Arguments.of(method, input.json(), input.value())));
    }

    private static Stream<Arguments> invalidCharacters() {
        return Stream.of(ParserMethod.values())
                .flatMap(method -> INVALID_INPUTS.stream().map(json -> Arguments.of(method, json)));
    }

    private static Stream<Character> decodedCharacters() {
        return VALID_INPUTS.stream().map(CharacterInput::value).distinct();
    }

    private static void assertCharacterAndFollowingValue(JsonParser parser, char expected) {
        assertThat(parser.nextToken(), is((byte) '"'));
        assertThat(parser.readChar(), is(expected));
        assertThat(parser.nextToken(), is((byte) ','));
        assertThat(parser.nextToken(), is((byte) '7'));
        assertThat(parser.readInt(), is(7));
        assertThat(parser.nextToken(), is((byte) ']'));
        assertThat(parser.hasNext(), is(false));
    }

    private record CharacterInput(String json, char value) {
    }
}
