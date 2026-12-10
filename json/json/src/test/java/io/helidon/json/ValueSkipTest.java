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

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Tests for ArrayJsonParser value skipping functionality.
 * Covers skipping all JSON value types: objects, arrays, strings, numbers, booleans, and null.
 */
class ValueSkipTest {

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void skipValidatesLiteralSpellings(ParserMethod method) {
        for (String literal : List.of("trux", "falze", "nulk", "tru", "fals", "nul")) {
            assertThrows(JsonException.class, () -> method.createParser(literal).skip());
        }
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void skipValidatesLiteralsAtEachBufferOffset(ParserMethod method) {
        for (String literal : List.of("true", "false", "null")) {
            for (int padding = 0; padding < 6; padding++) {
                String prefix = "[" + " ".repeat(padding);
                JsonParser parser = method.createParser(prefix + literal + ",7]");
                parser.nextToken();
                parser.skip();
                assertThat(parser.currentByte(), is((byte) literal.charAt(literal.length() - 1)));
                assertThat(parser.nextToken(), is((byte) ','));
                assertThat(parser.nextToken(), is((byte) '7'));
                assertThat(parser.readInt(), is(7));
                for (int i = 1; i < literal.length(); i++) {
                    String invalid = literal.substring(0, i) + "x" + literal.substring(i + 1);
                    JsonParser mismatch = method.createParser(prefix + invalid + ",7]");
                    mismatch.nextToken();
                    assertThrows(JsonException.class, mismatch::skip);
                }
            }
        }
    }

    @Test
    void skipLiteralRespectsLogicalInputEnd() {
        for (String literal : List.of("true", "false", "null")) {
            byte[] bytes = ("xx" + literal + ",7").getBytes(StandardCharsets.UTF_8);
            for (int length = 1; length < literal.length(); length++) {
                JsonParser parser = JsonParser.create(bytes, 2, length);
                assertThrows(JsonException.class, parser::skip);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void skippedStringsAndObjectNamesValidateEscapes(ParserMethod method) {
        for (String invalid : List.of("\\x", "\\u123G", "\n", "\\uD800", "\\uDC00", "\\uD800\\n",
                                      "\\uD800\\u0041", "\\uD800\\uD800", "\\uD800\\uDC0G")) {
            String string = "\"abcdefgh" + invalid + "\"";
            assertThrows(JsonException.class, () -> method.createParser(string).skip());
            assertThrows(JsonException.class, () -> method.createParser("{" + string + ":0}").skip());
        }
    }

    @ParameterizedTest
    @EnumSource(Utf8InputMethod.class)
    void skippedStringsValidateUtf8(Utf8InputMethod method) {
        for (byte[] sequence : new byte[][] {
                {(byte) 0xc2, 'x'},
                {(byte) 0xe0, (byte) 0x9f, (byte) 0xbf},
                {(byte) 0xed, (byte) 0xa0, (byte) 0x80},
                {(byte) 0xf0, (byte) 0x8f, (byte) 0xbf, (byte) 0xbf},
                {(byte) 0xf4, (byte) 0x90, (byte) 0x80, (byte) 0x80},
                {(byte) 0xf5, (byte) 0x80, (byte) 0x80, (byte) 0x80}}) {
            byte[] data = {'"', 'a', 'b', 'c', 'd', 'a', 'b', 'c', 'd', '"'};
            System.arraycopy(sequence, 0, data, 5, sequence.length);
            assertThrows(JsonException.class, () -> method.createParser(data).skip());
        }
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void skipsValidUtf8AndEscapesAcrossInputBoundaries(ParserMethod method) {
        String value = "abcdefgh\\\"\\\\\\n\\u1234\\uD83D\\uDE00€😀";
        JsonParser parser = method.createParser("{\"" + value + "\":[\"" + value + "\"]} 42");
        parser.skip();
        assertThat(parser.nextToken(), is((byte) '4'));
        assertThat(parser.readInt(), is(42));
    }

    // Basic value skipping tests
    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipString(ParserMethod parserMethod) {
        String json = "\"hello world\" followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        // Parser should be positioned at the end of the string (closing quote)
        assertThat(parser.currentByte(), is((byte) '"'));
        assertThat(parser.hasNext(), is(true));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipEmptyString(ParserMethod parserMethod) {
        String json = "\"\" followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) '"'));
        assertThat(parser.hasNext(), is(true));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipStringWithEscapes(ParserMethod parserMethod) {
        String json = "\"hello \\\"world\\\"\" followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) '"'));
        assertThat(parser.hasNext(), is(true));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipStringWithUnicode(ParserMethod parserMethod) {
        String json = "\"hello \\u0041 world\" followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) '"'));
        assertThat(parser.hasNext(), is(true));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void skippedNumbersFollowJsonGrammar(ParserMethod method) {
        for (String number : List.of("0", "-0", "17", "-52", "0.25", "70.0001", "-12.345e-67", "0E+40",
                                     "1e9999999999999999", "1234567890".repeat(14))) {
            for (int padding = 0; padding < 8; padding++) {
                JsonParser parser = method.createParser("[" + " ".repeat(padding) + number + ",7]", 8);
                parser.nextToken();
                parser.mark();
                parser.skip();
                assertThat(parser.currentByte(), is((byte) number.charAt(number.length() - 1)));
                assertThat(parser.nextToken(), is((byte) ','));
                parser.resetToMark();
                parser.skip();
                assertThat(parser.nextToken(), is((byte) ','));
                assertThat(parser.nextToken(), is((byte) '7'));
                assertThat(parser.readInt(), is(7));
            }
            JsonParser atEnd = method.createParser(number, 8);
            atEnd.skip();
            assertThat(atEnd.hasNext(), is(false));
        }
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void rejectsMalformedSkippedNumbers(ParserMethod method) {
        for (String number : List.of("-", "01", "-00", "1.", "0.e2", "1e", "1E+", "-2e-", "1e+2.3",
                                     "1+2", "1.2.3", "1e2e3", "1x", "1234567890123456789é")) {
            for (int padding = 0; padding < 8; padding++) {
                JsonParser parser = method.createParser("[" + " ".repeat(padding) + number + ",7]", 8);
                parser.nextToken();
                assertThrows(JsonException.class, parser::skip);
            }
            assertThrows(JsonException.class, () -> method.createParser(number, 8).skip());
        }
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void rejectsInvalidBytesInsideLongDigitRuns(ParserMethod method) {
        String digits = "1234567890".repeat(4);
        for (int i = 8; i < 24; i++) {
            String number = digits.substring(0, i) + "x" + digits.substring(i + 1);
            JsonParser parser = method.createParser(number, 32);
            assertThrows(JsonException.class, parser::skip);
        }
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void skippedNumericArrayPrefixPreservesTheNextValue(ParserMethod method) {
        for (int offset = 0; offset < Long.BYTES; offset++) {
            for (String tail : List.of("12,0,-145,22", "0.7,1e-2,[-9.9E2],null", "\"x\",{},false,0")) {
                String json = "[[" + " ".repeat(offset) + "0,-2,54,3,7,0,10,-6,123," + tail + "],7]";
                JsonParser parser = method.createParser(json, 16);
                assertThat(parser.nextToken(), is((byte) '['));
                parser.mark();
                parser.skip();
                assertThat(parser.currentByte(), is((byte) ']'));
                assertThat(parser.nextToken(), is((byte) ','));
                parser.resetToMark();
                parser.skip();
                assertThat(parser.nextToken(), is((byte) ','));
                assertThat(parser.nextToken(), is((byte) '7'));
                assertThat(parser.readInt(), is(7));
            }
        }
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void skippedNumericArrayPrefixValidatesEachMember(ParserMethod method) {
        for (int offset = 0; offset < Long.BYTES; offset++) {
            for (String invalid : List.of("00", "-02", "2.", "1e-", "--1", "2e3.4", "2e1e4")) {
                String prefix = "[" + " ".repeat(offset) + "1,0,3,-4,5,606,77,8,9,";
                JsonParser parser = method.createParser(prefix + invalid + ",12,0,3,4,5,6]", 16);
                assertThrows(JsonException.class, parser::skip);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void skippedNumericArrayReportsTheMalformedMember(ParserMethod method) {
        String prefix = "[0,12,-3,0,123,2,1.1e4,235,-0.1,";
        JsonParser parser = method.createParser(prefix + "-,4,5,6]", 128);
        JsonException exception = assertThrows(JsonException.class, parser::skip);
        assertThat(exception.getMessage(), containsString("Error at JSON index: " + prefix.length() + "\n"));
    }

    @Test
    void skippedNumberRespectsSliceEnd() {
        byte[] bytes = "xx-12.34e+56,7".getBytes(StandardCharsets.UTF_8);
        for (int length = 1; length <= 10; length++) {
            JsonParser parser = JsonParser.create(bytes, 2, length);
            if (List.of(1, 4, 7, 8).contains(length)) {
                assertThrows(JsonException.class, parser::skip);
            } else {
                parser.skip();
                assertThat(parser.currentByte(), is(bytes[2 + length - 1]));
                assertThat(parser.hasNext(), is(false));
            }
        }
    }

    // Number skipping tests
    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipInteger(ParserMethod parserMethod) {
        String json = "123 followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) '3'));
        assertThat(parser.hasNext(), is(true));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipNegativeInteger(ParserMethod parserMethod) {
        String json = "-456 followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) '6'));
        assertThat(parser.hasNext(), is(true));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipFloat(ParserMethod parserMethod) {
        String json = "123.456 followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) '6'));
        assertThat(parser.hasNext(), is(true));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipScientificNotation(ParserMethod parserMethod) {
        String json = "1.23e10 followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) '0'));
        assertThat(parser.hasNext(), is(true));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipLargeNumber(ParserMethod parserMethod) {
        String json = "999999999999999999 followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) '9'));
        assertThat(parser.hasNext(), is(true));
    }

    // Boolean skipping tests
    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipBooleanTrue(ParserMethod parserMethod) {
        String json = "true followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) 'e'));
        assertThat(parser.hasNext(), is(true));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipBooleanFalse(ParserMethod parserMethod) {
        String json = "false followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) 'e'));
        assertThat(parser.hasNext(), is(true));
    }

    // Null skipping tests
    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipNull(ParserMethod parserMethod) {
        String json = "null followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) 'l'));
        assertThat(parser.hasNext(), is(true));
    }

    // Object skipping tests
    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipEmptyObject(ParserMethod parserMethod) {
        String json = "{} followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) '}'));
        assertThat(parser.hasNext(), is(true));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipSimpleObject(ParserMethod parserMethod) {
        String json = "{\"key\": \"value\"} followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) '}'));
        assertThat(parser.hasNext(), is(true));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipNestedObject(ParserMethod parserMethod) {
        String json = "{\"outer\": {\"inner\": \"value\"}} followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) '}'));
        assertThat(parser.hasNext(), is(true));
        assertThat(parser.nextToken(), is((byte) 'f'));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipComplexObject(ParserMethod parserMethod) {
        String json = "{\"string\": \"hello\", \"number\": 123, \"boolean\": true, \"null\": null, \"array\": [1, 2, 3]} "
                + "followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) '}'));
        assertThat(parser.hasNext(), is(true));
        assertThat(parser.nextToken(), is((byte) 'f'));
    }

    // Array skipping tests
    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipEmptyArray(ParserMethod parserMethod) {
        String json = "[] followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) ']'));
        assertThat(parser.hasNext(), is(true));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipSimpleArray(ParserMethod parserMethod) {
        String json = "[1, 2, 3] followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) ']'));
        assertThat(parser.hasNext(), is(true));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipNestedArray(ParserMethod parserMethod) {
        String json = "[[1, 2], [3, 4]] followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) ']'));
        assertThat(parser.hasNext(), is(true));
        assertThat(parser.nextToken(), is((byte) 'f'));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipMixedArray(ParserMethod parserMethod) {
        String json = "[\"string\", 123, true, null, {\"key\": \"value\"}] followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) ']'));
        assertThat(parser.hasNext(), is(true));
        assertThat(parser.nextToken(), is((byte) 'f'));
    }

    // Complex nested structures
    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipComplexNestedStructure(ParserMethod parserMethod) {
        String json = "{\"data\": {\"items\": [{\"id\": 1, \"values\": [10, 20, {\"nested\": {\"deep\": \"value\"}}]}, {\"id\":"
                + " 2}]}} followed content";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) '}'));
        assertThat(parser.hasNext(), is(true));
        assertThat(parser.nextToken(), is((byte) 'f'));
    }

    // Multiple consecutive skips
    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testMultipleSkips(ParserMethod parserMethod) {
        String json = "\"string\" 123 true null {} [] followed content";
        JsonParser parser = parserMethod.createParser(json);

        // Skip string
        parser.skip();
        assertThat(parser.currentByte(), is((byte) '"'));

        // Skip number
        parser.nextToken(); // advance to number
        parser.skip();
        assertThat(parser.currentByte(), is((byte) '3'));

        // Skip boolean
        parser.nextToken(); // advance to boolean
        parser.skip();
        assertThat(parser.currentByte(), is((byte) 'e'));

        // Skip null
        parser.nextToken(); // advance to null
        parser.skip();
        assertThat(parser.currentByte(), is((byte) 'l'));

        // Skip object
        parser.nextToken(); // advance to object
        parser.skip();
        assertThat(parser.currentByte(), is((byte) '}'));

        // Skip array
        parser.nextToken(); // advance to array
        parser.skip();
        assertThat(parser.currentByte(), is((byte) ']'));

        assertThat(parser.hasNext(), is(true));
        assertThat(parser.nextToken(), is((byte) 'f'));
    }

    // Error cases
    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipInvalidValue(ParserMethod parserMethod) {
        String json = "invalid";
        JsonParser parser = parserMethod.createParser(json);

        assertThrows(JsonException.class, parser::skip);
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipIncompleteString(ParserMethod parserMethod) {
        String json = "\"incomplete";
        JsonParser parser = parserMethod.createParser(json);

        assertThrows(JsonException.class, parser::skip);
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipIncompleteObject(ParserMethod parserMethod) {
        String json = "{\"incomplete\": ";
        JsonParser parser = parserMethod.createParser(json);

        assertThrows(JsonException.class, parser::skip);
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipIncompleteArray(ParserMethod parserMethod) {
        String json = "[1, 2";
        JsonParser parser = parserMethod.createParser(json);

        assertThrows(JsonException.class, parser::skip);
    }

    // Edge cases with whitespace
    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipWithWhitespace(ParserMethod parserMethod) {
        String json = "  \t\n  \"string\"  \t\n  followed content";
        JsonParser parser = parserMethod.createParser(json);

        parser.skip();

        assertThat(parser.currentByte(), is((byte) '"'));
        assertThat(parser.hasNext(), is(true));
        assertThat(parser.nextToken(), is((byte) 'f'));
    }

    // Test skip at end of input
    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    public void testSkipAtEndOfInput(ParserMethod parserMethod) {
        String json = "\"last value\"";
        JsonParser parser = parserMethod.createParser(json);
        parser.skip();

        assertThat(parser.currentByte(), is((byte) '"'));
        assertThat(parser.hasNext(), is(false));
    }

}
