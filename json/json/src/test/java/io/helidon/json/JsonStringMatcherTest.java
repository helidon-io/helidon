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

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JsonStringMatcherTest {

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void distinguishesEqualLengthNamesWithTheSameFnvHash(ParserMethod method) {
        String[] names = {"declinate", "macallums", "id", "name", "age", "status", "startedAt", "traceId",
                          "durationNanos", "serviceName", "region", "sequence", "elapsedMillis", "bytes", "host", "zone"};
        JsonStringMatcher both = JsonStringMatcher.create(names);
        names[1] = "other";
        JsonStringMatcher one = JsonStringMatcher.create(names);
        for (int buffer : List.of(7, 16, 64)) {
            for (String spelling : List.of("macallums", "macallum\\u0073")) {
                String document = "\"" + spelling + "\":1,\"declinate\":2}";
                JsonParser registered = method.createParser(document, buffer);
                assertThat(registered.readProperty(both), is(1));
                assertThat(registered.readInt(), is(1));
                assertThat(registered.nextProperty(both), is(0));
                assertThat(registered.readInt(), is(2));
                assertThat(registered.nextProperty(both), is(JsonParser.END_OBJECT));
                JsonParser unregistered = method.createParser(document, buffer);
                assertThat(unregistered.readProperty(one), is(-1));
                assertThat(unregistered.readInt(), is(1));
                assertThat(unregistered.nextProperty(one), is(0));
            }
        }
    }

    @Test
    void matchesAndValidatesNamesAfterASharedPrefixFallback() {
        String[] names = {"abcdefgh0", "abcdefgh1", "abcdefgh2", "abcdefgh3", "abcdefgh4", "id", "status", "code",
                          "kind", "total", "offset", "limit", "host", "zone", "region", "traceId"};
        JsonStringMatcher matcher = JsonStringMatcher.create(names);
        for (int ordinal = 0; ordinal < names.length; ordinal++) {
            assertThat(matcher.match(names[ordinal]), is(ordinal));
        }
        assertThat(matcher.match("abcdefgh5"), is(-1));

        names[15] = "region";
        assertThrows(IllegalArgumentException.class, () -> JsonStringMatcher.create(names));
        assertThat(matcher.match("traceId"), is(15));
    }

    @Test
    void verifiesOverlappingPropertyNamesThroughTheClosingQuote() {
        var matcher = JsonStringMatcher.create("traceId", "traceIdentifier", "account", "owner", "age", "name", "status",
                                               "packet", "id", "region", "durationNanos", "route", "bytes", "retries", "zone",
                                               "message");
        for (String miss : List.of("traceIdentifieX", "traceIdentifie", "traceIdentifierX")) {
            var parser = JsonParser.create("\"traceIdentifier\":1,\"" + miss + "\":2,\"traceId\":3}");
            assertThat(parser.readProperty(matcher), is(1));
            assertThat(parser.readInt(), is(1));
            assertThat(miss, parser.nextProperty(matcher), is(-1));
            assertThat(parser.readInt(), is(2));
            assertThat(parser.nextProperty(matcher), is(0));
            assertThat(parser.readInt(), is(3));
            assertThat(parser.nextProperty(matcher), is(JsonParser.END_OBJECT));
        }

        String quoted = "\"traceIdentifier\"";
        byte[] bytes = ("xx" + quoted + ":0}").getBytes(StandardCharsets.UTF_8);
        for (int length = 1; length < quoted.length(); length++) {
            JsonParser truncated = JsonParser.create(bytes, 2, length);
            assertThrows(JsonException.class, () -> truncated.readString(matcher));
        }
        assertThat(JsonParser.create(bytes, 2, quoted.length()).readString(matcher), is(1));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void validatesAndConsumesUnknownPropertiesInACompleteAsciiDictionary(ParserMethod method) {
        String[] names = {"ts", "kind", "traceId", "durationNanos", "host", "severity", "operationName",
                          "eventTimestamp", "bytes", "parentSpanId", "resourceId", "sequence", "elapsedMillis",
                          "retries", "errorCode", "httpStatus", "path", "method", "route", "requestBytes",
                          "responseBytes", "startedAt", "sampled", "serviceName", "serviceVersion", "zone", "endpoint",
                          "protocol", "attempt", "spanId", "clientRegion", "correlationId"};
        JsonStringMatcher matcher = JsonStringMatcher.create(names);
        for (int buffer : List.of(7, 8, 15, 16, 64)) {
            for (String miss : List.of("Ts", "traceID", "requestBytex", "durationNanoq", "absent".repeat(8),
                                       "trac\\u0065IX", "東京", "x\\\"")) {
                JsonParser parser = method.createParser("\"" + miss + "\":0,\"trac\\u0065Id\":1}", buffer);
                assertThat(miss, parser.readProperty(matcher), is(-1));
                assertThat(parser.readInt(), is(0));
                assertThat(parser.nextProperty(matcher), is(2));
                assertThat(parser.readInt(), is(1));
                assertThat(parser.nextProperty(matcher), is(JsonParser.END_OBJECT));
            }
            for (String invalid : List.of("unregistered\\uXYZ0", "a".repeat(24) + "\t", "unregistered\\x")) {
                JsonParser parser = method.createParser("\"" + invalid + "\":0}", buffer);
                assertThrows(JsonException.class, () -> parser.readProperty(matcher), invalid);
            }
        }
        byte[] slice = "xx\"requestBytex\":0}".getBytes(StandardCharsets.UTF_8);
        JsonParser bounded = JsonParser.create(slice, 2, 1 + "requestBytex".length());
        assertThrows(JsonException.class, () -> bounded.readProperty(matcher));
        JsonStringMatcher subset = JsonStringMatcher.ascii(matcher, (_, _) -> -1, "ts", "kind");
        assertThat(method.createParser("\"host\":0}", 32).readProperty(subset), is(4));
        names[4] = "overwritten";
        assertThat(matcher.match("host"), is(4));
        names[4] = "traceId";
        var duplicate = assertThrows(IllegalArgumentException.class, () -> JsonStringMatcher.create(names));
        assertThat(duplicate.getMessage(), is("Duplicate string in matcher: traceId"));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void matchesDecodedNamesAndPreservesTheDelimiter(ParserMethod method) {
        String[] names = {"", "user", "userId", "abcdefgh", "abcdefgh12345678", "abcdefg😀", "a\u0000", "a\"", "a\\"};
        JsonStringMatcher matcher = JsonStringMatcher.create(names);
        List<String> spellings = List.of("", "user", "us\\u0065rId", "abcdefgh", "abcdefgh12345678",
                                         "abcdefg\\uD83D\\uDE00", "a\\u0000", "a\\\"", "a\\\\");
        for (int i = 0; i < spellings.size(); i++) {
            assertThat(matcher.match(names[i]), is(i));
            JsonParser parser = method.createParser("\"" + spellings.get(i) + "\",5", 7);
            parser.mark();
            assertThat(parser.readString(matcher), is(i));
            assertThat(parser.nextToken(), is((byte) ','));
            parser.resetToMark();
            assertThat(parser.readString(matcher), is(i));
        }
        JsonParser unicode = method.createParser("\"abcdefg😀\"", 7);
        assertThat(unicode.readString(matcher), is(5));
        for (String miss : List.of("userI", "userId2", "abcdefgh123456789", "a", "abcdefg😁")) {
            JsonParser parser = method.createParser("\"" + miss + "\",5", 7);
            assertThat(parser.readString(matcher), is(-1));
            assertThat(parser.nextToken(), is((byte) ','));
        }
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void validatesTheRestOfAnUnknownName(ParserMethod method) {
        JsonStringMatcher matcher = JsonStringMatcher.create("known");
        for (String invalid : List.of("\"unregistered\\uXYZZ\"", "\"unregistered\\uD83D!\"",
                                      "\"abcdefghijk\t\"", "\"no closing quote", "\"unregistered\\x\"")) {
            assertThrows(JsonException.class, () -> method.createParser(invalid, 7).readString(matcher), invalid);
        }
        assertThrows(JsonException.class, () -> method.createParser("null").readString(matcher));
    }

    @Test
    void honorsLogicalInputLimitAndChecksMalformedUtf8AfterAMiss() {
        JsonStringMatcher matcher = JsonStringMatcher.create("revision", "abcdefg");
        byte[] bytes = "xx\"revision\",0".getBytes(StandardCharsets.UTF_8);
        for (int length = 1; length < 10; length++) {
            JsonParser parser = JsonParser.create(bytes, 2, length);
            assertThrows(JsonException.class, () -> parser.readString(matcher));
        }
        assertThat(JsonParser.create(bytes, 2, 10).readString(matcher), is(0));
        byte[] malformed = {'"', 'u', 'n', 'k', 'n', 'o', 'w', 'n', 'x', (byte) 0xc0, (byte) 0x80, '"'};
        assertThrows(JsonException.class, () -> JsonParser.create(malformed).readString(matcher));
    }

    @Test
    void ownsItsNamesAndHandlesExactBlockLengths() {
        String[] names = {"abcdefgh", "abcdefgh12345678", "abcdefgh12345679", ""};
        JsonStringMatcher matcher = JsonStringMatcher.create(names);
        names[0] = "other";
        assertThat(matcher.match("abcdefgh"), is(0));
        assertThat(matcher.match("abcdefgh12345679"), is(2));
        assertThat(matcher.match("abcdefgh1234567"), is(-1));
        assertThat(matcher.match(""), is(3));
        assertThrows(IllegalArgumentException.class, () -> JsonStringMatcher.create("abcdefgh", "abcdefgh"));
        assertThat(JsonStringMatcher.create().match(""), is(-1));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void rawSelectionAlwaysVerifiesTheCompleteSpelling(ParserMethod method) {
        String[] names = {"user", "userId", "abcdefgh1234567", "ascii\"quote", ""};
        JsonStringMatcher decoded = JsonStringMatcher.create(names);
        // Deliberately predict the same field for every input.
        JsonStringMatcher matcher = JsonStringMatcher.ascii(decoded, (_, _) -> 0, names);
        for (String spelling : List.of("userId", "us\\u0065rId", "userIdx", "user", "user\\\"x", "ascii\\\"quote")) {
            String json = "\"" + spelling + "\",12345678901234567890";
            JsonParser parser = method.createParser(json, 32);
            int expected = decoded.match(method.createParser(json).readString());
            assertThat(parser.readString(matcher), is(expected));
            assertThat(parser.currentByte(), is((byte) '"'));
            assertThat(parser.nextToken(), is((byte) ','));
        }
        assertThrows(JsonException.class, () -> method.createParser("\"user\\x followed by padding\"", 32).readString(matcher));
        JsonStringMatcher outside = JsonStringMatcher.ascii(decoded, (_, _) -> Integer.MAX_VALUE, names);
        assertThat(method.createParser("\"user\",12345678", 32).readString(outside), is(0));
    }

    @Test
    void rawWindowsRespectAllShortAndOverlappingSliceBoundaries() {
        for (int length = 0; length < 3 * Long.BYTES; length++) {
            String name = "abcdefghijklmnopqrstuvw".substring(0, length);
            byte[] data = ("prefix\"" + name + "\",padding after the logical input").getBytes(StandardCharsets.UTF_8);
            JsonStringMatcher decoded = JsonStringMatcher.create(name, "other");
            JsonStringMatcher single = JsonStringMatcher.ascii(JsonStringMatcher.create(name), (_, _) -> 0, name);
            for (JsonStringMatcher matcher : List.of(single,
                                                     JsonStringMatcher.ascii(decoded, (_, _) -> 0, name, "other"),
                                                     JsonStringMatcher.ascii(decoded, _ -> 0, name, "other"))) {
                for (int limit = 1; limit < length + 2; limit++) {
                    JsonParser parser = JsonParser.create(data, 6, limit);
                    assertThrows(JsonException.class, () -> parser.readString(matcher));
                }
                assertThat(JsonParser.create(data, 6, length + 2).readString(matcher), is(0));
                JsonParser padded = JsonParser.create(data, 6, data.length - 6);
                assertThat(padded.readString(matcher), is(0));
                assertThat(padded.nextToken(), is((byte) ','));
            }
        }
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void prefixSelectionChecksEveryByteAndTheClosingQuote(ParserMethod method) {
        String alphabet = "abcdefghijklmnopqrstuvw";
        for (int length : List.of(1, 7, 8, 15, 16, 23)) {
            String name = alphabet.substring(0, length);
            JsonStringMatcher decoded = JsonStringMatcher.create(name, "other");
            JsonStringMatcher matcher = JsonStringMatcher.ascii(decoded, _ -> 0, name, "other");
            for (int i = 0; i <= length; i++) {
                String near = name.substring(0, i) + "~" + name.substring(Math.min(i + 1, length));
                JsonParser parser = method.createParser("\"" + near + "\":12345678", 32);
                assertThat(parser.readProperty(matcher), is(-1));
                assertThat(parser.readInt(), is(12345678));
            }
            String escaped = "\"\\u0061" + name.substring(1) + "\":1";
            assertThat(method.createParser(escaped, 7).readProperty(matcher), is(0));
            assertThat(method.createParser("\"other\":12345678", 32).readProperty(matcher), is(1));
        }
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void continuesThroughLongSharedPrefixes(ParserMethod method) {
        String prefix = "abcdefgh".repeat(2048);
        JsonStringMatcher matcher = JsonStringMatcher.create(prefix, prefix + "x", prefix + "😀");
        JsonParser parser = method.createParser("[\"" + prefix + "\",\"" + prefix + "x\",\"" + prefix
                                                        + "\\uD83D\\uDE00\",\"" + prefix + "y\"]", 7);
        for (int expected : List.of(0, 1, 2, -1)) {
            assertThat(parser.nextToken(), is((byte) '"'));
            assertThat(parser.readString(matcher), is(expected));
            assertThat(parser.nextToken(), is(expected < 0 ? (byte) ']' : (byte) ','));
        }
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void matchesCanonicalUtf8AndEquivalentEscapes(ParserMethod method) {
        String[] names = {"設定前置甲", "設定前置乙", "abcdefg😀", "\uD800"};
        JsonStringMatcher decoded = JsonStringMatcher.create(names);
        for (int ordinal = 0; ordinal < 3; ordinal++) {
            int selected = ordinal;
            JsonStringMatcher matcher = JsonStringMatcher.utf8(decoded, (_, _) -> selected, 8, names);
            String spelling = List.of("設定前置\\u7532", "設定前置\\u4e59", "abcdefg\\uD83D\\uDE00").get(ordinal);
            for (String wire : List.of(names[ordinal], spelling)) {
                for (int buffer : List.of(7, 64)) {
                    JsonParser parser = method.createParser("\"" + wire + "\",12345678901234567890", buffer);
                    parser.mark();
                    assertThat(parser.readString(matcher), is(ordinal));
                    assertThat(parser.nextToken(), is((byte) ','));
                    parser.resetToMark();
                    assertThat(parser.readString(matcher), is(ordinal));
                }
            }
        }
        JsonStringMatcher surrogate = JsonStringMatcher.utf8(decoded, (_, _) -> 3, 0, names);
        assertThat(method.createParser("\"?\",1234567890", 32).readString(surrogate), is(-1));
        assertThat(surrogate.match("\uD800"), is(3));
    }

    @Test
    void checksUtf8ThroughTheQuoteAndWithinTheLogicalSlice() {
        String name = "設".repeat(6) + "😀";
        JsonStringMatcher matcher = JsonStringMatcher.utf8(JsonStringMatcher.create("other", name), (_, _) -> 1, 8,
                                                           "other", name);
        byte[] text = ("padding\"" + name + "\",bytes beyond the logical input").getBytes(StandardCharsets.UTF_8);
        int complete = name.getBytes(StandardCharsets.UTF_8).length + 2;
        for (int size = 1; size < complete; size++) {
            JsonParser parser = JsonParser.create(text, 7, size);
            assertThrows(JsonException.class, () -> parser.readString(matcher));
        }
        assertThat(JsonParser.create(text, 7, complete).readString(matcher), is(1));
        byte[] bad = Arrays.copyOf(text, text.length);
        bad[7 + complete - 2] = (byte) 0xff;
        assertThrows(JsonException.class, () -> JsonParser.create(bad, 7, complete).readString(matcher));
    }

    @Test
    void passesOnlyTheShiftedLogicalWindowToTheSelector() {
        String name = "abé123456789";
        String[] names = {"other", name};
        JsonStringMatcher decoded = JsonStringMatcher.create(names);
        long[] words = new long[2];
        JsonStringMatcher matcher = JsonStringMatcher.utf8(decoded, (first, second) -> {
            words[0] = first;
            words[1] = second;
            return 1;
        }, 3, names);
        byte[] data = ("padding\"" + name + "\",outside the slice").getBytes(StandardCharsets.UTF_8);
        int length = name.getBytes(StandardCharsets.UTF_8).length + 2;
        JsonParser parser = JsonParser.create(data, 7, length);
        assertThat(parser.readString(matcher), is(1));
        assertThat(words[0], is(0x37363534333231a9L));
        assertThat(words[1], is(0x223938L));
        assertThrows(IllegalArgumentException.class, () -> JsonStringMatcher.utf8(decoded, (_, _) -> 0, -1, names));
        JsonStringMatcher distant = JsonStringMatcher.utf8(decoded, (_, _) -> {
            throw new AssertionError("Window is outside the logical slice");
        }, Integer.MAX_VALUE, names);
        assertThat(JsonParser.create(data, 7, length).readString(distant), is(1));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void verifiesEveryByteOfLongWireNames(ParserMethod method) {
        String prefix = "配送設定".repeat(3) + ".";
        int offset = prefix.getBytes(StandardCharsets.UTF_8).length;
        String first = prefix + "postalCode";
        String second = prefix + "postalMode";
        String[] names = {first, second, "short", prefix + "\"", prefix + "\uD800"};
        JsonStringMatcher matcher = JsonStringMatcher.utf8(JsonStringMatcher.create(names), (_, _) -> 0, offset, names);
        names[0] = "replaced";
        List<String> keys = List.of(first, second, prefix + "postalNode", first + "s", "short",
                                    prefix + "postal\\u0043ode", prefix + "\\\"", prefix + "?");
        List<Integer> ordinals = List.of(0, 1, -1, -1, 2, 0, 3, -1);
        for (int i = 0; i < keys.size(); i++) {
            for (int size : List.of(7, 128)) {
                JsonParser parser = method.createParser("\"" + keys.get(i) + "\":7", size);
                parser.mark();
                assertThat(parser.readString(matcher), is(ordinals.get(i)));
                assertThat(parser.currentByte(), is((byte) '"'));
                parser.resetToMark();
                assertThat(parser.readProperty(matcher), is(ordinals.get(i)));
                assertThat(parser.readInt(), is(7));
            }
        }
    }

    @Test
    void longLiteralsRespectTheLogicalEndAndValidateRawUtf8() {
        String name = "情報".repeat(10) + "abcdefgh";
        JsonStringMatcher matcher = JsonStringMatcher.utf8(JsonStringMatcher.create(name, "short"),
                                                           (_, _) -> 0, 29, name, "short");
        byte[] bytes = ("xx\"" + name + "\",bytes outside the boundary").getBytes(StandardCharsets.UTF_8);
        int length = name.getBytes(StandardCharsets.UTF_8).length + 2;
        for (int size = 1; size < length; size++) {
            JsonParser parser = JsonParser.create(bytes, 2, size);
            assertThrows(JsonException.class, () -> parser.readString(matcher));
        }
        assertThat(JsonParser.create(bytes, 2, length).readString(matcher), is(0));
        bytes[22] = (byte) 0xff;
        assertThrows(JsonException.class, () -> JsonParser.create(bytes, 2, length).readString(matcher));
    }

    @Test
    void verifiesNamesAroundThePackedUtf8Limit() {
        for (int bytes : List.of(23, 24, 25, 1024)) {
            String name = "x".repeat(bytes - 4) + "😀";
            JsonStringMatcher matcher = JsonStringMatcher.utf8(JsonStringMatcher.create(name, "other"),
                                                               (_, _) -> 0, 0, name, "other");
            JsonParser parser = JsonParser.create("\"" + name + "\":7");
            assertThat(parser.readProperty(matcher), is(0));
            assertThat(parser.readInt(), is(7));
            String middle = name.substring(0, 16) + "y" + name.substring(17);
            JsonParser miss = JsonParser.create("\"" + middle + "\":7");
            assertThat(miss.readProperty(matcher), is(-1));
        }
    }

    @Test
    void unshiftedUtf8VerifiesTheInputAfterSelectingACandidate() {
        for (int length : List.of(3, 11, 19, 23)) {
            String name = "a".repeat(length - 2) + "é";
            for (int position : List.of(0, 7, 8, 15, 16, 20)) {
                if (position < length - 2) {
                    String changed = name.substring(0, position) + 'b' + name.substring(position + 1);
                    String[] names = {name, changed};
                    byte[] input = ("\"" + name + "\":7,\"next\":0").getBytes(StandardCharsets.UTF_8);
                    JsonStringMatcher matcher = JsonStringMatcher.utf8(JsonStringMatcher.create(names), (_, _) -> {
                        input[1 + position] = 'b';
                        return 0;
                    }, 0, names);
                    JsonParser parser = JsonParser.create(input);
                    assertThat(parser.readProperty(matcher), is(1));
                    assertThat(parser.readInt(), is(7));
                }
            }
        }
    }

    @Test
    void unshiftedUtf8NamesAndTheirQuotesStayInsideTheSlice() {
        for (int length : List.of(7, 8, 15, 16, 23)) {
            String name = "x".repeat(length - 2) + "é";
            JsonStringMatcher matcher = JsonStringMatcher.utf8(JsonStringMatcher.create(name, "other"), (_, _) -> 0, 0,
                                                               name, "other");
            byte[] input = ("xx\"" + name + "\",0123456789").getBytes(StandardCharsets.UTF_8);
            for (int cut = 1; cut <= length + 1; cut++) {
                JsonParser truncated = JsonParser.create(input, 2, cut);
                assertThrows(JsonException.class, () -> truncated.readString(matcher));
            }
            JsonParser complete = JsonParser.create(input, 2, length + 2);
            assertThat(complete.readString(matcher), is(0));
            assertThat(complete.currentByte(), is((byte) '"'));
        }
    }

    @Test
    void longSelectorChecksMiddleBytesAndUsesThePhysicalWindow() {
        String prefix = "abcdefghijklmnopqrst";
        String name = prefix + "postalCode" + "t".repeat(12);
        long[] words = new long[2];
        JsonStringMatcher matcher = JsonStringMatcher.utf8(JsonStringMatcher.create(name, "other"), (first, second) -> {
            words[0] = first;
            words[1] = second;
            return 0;
        }, prefix.length(), name, "other");
        assertThat(JsonParser.create("\"" + name + "\"").readString(matcher), is(0));
        assertThat((int) words[0] & 0xff, is((int) 'p'));
        assertThat((int) words[1] & 0xff, is((int) 'd'));
        String miss = prefix + "postalMode" + "t".repeat(12);
        assertThat(JsonParser.create("\"" + miss + "\"").readString(matcher), is(-1));
        String invalid = name + "\uD800";
        JsonStringMatcher surrogate = JsonStringMatcher.utf8(JsonStringMatcher.create(invalid), (_, _) -> 0, 0, invalid);
        assertThat(JsonParser.create("\"" + name + "?\"").readString(surrogate), is(-1));
        assertThat(surrogate.match(invalid), is(0));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void compactEscapesCrossEachWordBoundary(ParserMethod method) {
        String name = "abcdefghijklmnopqrstuvw";
        String[] names = {name, "other"};
        JsonStringMatcher matcher = JsonStringMatcher.utf8(JsonStringMatcher.create(names), (_, _) -> 0, 0, names);
        for (int a : List.of(0, 6, 7, 8, 14, 15, 16, 21)) {
            for (int b : List.of(a + 1, 22)) {
                String wire = escapedAt(name, a, b);
                for (int buffer : List.of(7, 64)) {
                    for (String value : List.of(wire, "x" + wire)) {
                        JsonParser p = method.createParser("\"" + value + "\",12345678901234567890", buffer);
                        int ordinal = value.equals(wire) ? 0 : -1;
                        p.mark();
                        assertThat(p.readString(matcher), is(ordinal));
                        assertThat(p.currentByte(), is((byte) '"'));
                        assertThat(p.nextToken(), is((byte) ','));
                        p.resetToMark();
                        assertThat(p.readString(matcher), is(ordinal));
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void resumesEscapesWithHighBytesAndSurrogatesAcrossRefills(ParserMethod method) {
        String[] names = {"abcdefg東京xyz", "abcdefg😀xyz", "abcdefg東😀xyz", "a東éabcdefghijkl", "a東\"abcdefghijkl"};
        JsonStringMatcher matcher = JsonStringMatcher.create(names);
        List<String> spellings = List.of("abcdefg\\u6771\\u4EACxyz", "abcdefg\\uD83D\\uDE00xyz",
                                         "abcdefg\\u6771\\uD83D\\uDE00xyz", "a\\u6771éabcdefghijkl", "a\\u6771\\\"abcdefghijkl");
        for (int i = 0; i < spellings.size(); i++) {
            for (int buffer = 6; buffer <= 24; buffer++) {
                JsonParser parser = method.createParser("\"" + spellings.get(i) + "\",1", buffer);
                assertThat(parser.readString(matcher), is(i));
                assertThat(parser.nextToken(), is((byte) ','));
            }
        }
        for (String invalid : List.of("abcdefg\\u6771\\uD800!", "abcdefg\\u6771\\uDX00", "abcdefg\\u6771\\uDC00")) {
            JsonParser parser = method.createParser("\"" + invalid + "\"", 7);
            assertThrows(JsonException.class, () -> parser.readString(matcher));
        }
    }

    @Test
    void escapedBlocksHonorTheLogicalSlice() {
        String wire = "\"abc\\u6771defgh\\u00e9xyz\"";
        byte[] bytes = ("prefix" + wire + ",valid bytes beyond the slice").getBytes(StandardCharsets.UTF_8);
        JsonStringMatcher matcher = JsonStringMatcher.create("abc東defghéxyz");
        for (int length = 1; length < wire.length(); length++) {
            JsonParser parser = JsonParser.create(bytes, 6, length);
            assertThrows(JsonException.class, () -> parser.readString(matcher));
        }
        assertThat(JsonParser.create(bytes, 6, wire.length()).readString(matcher), is(0));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void consumesUnknownsOnlyAfterValidatingTheName(ParserMethod method) {
        String[] names = {"abcde", "axcye", "abcdefgh", "abcdefgh12345678", "", "é"};
        JsonStringMatcher matcher = JsonStringMatcher.utf8(JsonStringMatcher.create(names), (_, _) -> 0, 0, names);
        for (int i = 0; i < names.length; i++) {
            JsonParser p = method.createParser("\"" + names[i] + "\",12345678901234567890", 64);
            assertThat(p.readString(matcher), is(i));
            assertThat(p.nextToken(), is((byte) ','));
        }
        for (String miss : List.of("azcze", "xxxxxxxx", "xxxxxxxxxxxxxxxx", "abcdefghijklmnopqrstuvw")) {
            JsonParser p = method.createParser("\"" + miss + "\",7", 64);
            assertThat(p.readString(matcher), is(-1));
            assertThat(p.nextToken(), is((byte) ','));
        }
        for (String invalid : List.of("unknown\\u00FG", "unknown\\u00a", "unknown\\uD800!",
                                      "unknown\\u0078xxxxxxxx\t", "unknown\\u00e9\\uDC00")) {
            assertThrows(JsonException.class, () -> method.createParser("\"" + invalid + "\",12345678", 64).readString(matcher));
        }
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void readsPropertyNamesAndTheirDelimitersAcrossRefills(ParserMethod method) {
        String[] names = {"id", "label", "東京"};
        JsonStringMatcher matcher = JsonStringMatcher.utf8(JsonStringMatcher.create(names), (_, _) -> 0, 0, names);
        for (int size : List.of(6, 9, 23, 64)) {
            String document = "{\"id\":1, \n \"unknown\\u0078\" \t: [1,2],\"東京\":{\"label\":3},\"id\":4 \n}";
            JsonParser parser = method.createParser(document, size);
            parser.mark();
            for (int pass = 0; pass < 2; pass++) {
                if (pass > 0) {
                    parser.resetToMark();
                }
                assertThat(parser.nextToken(), is((byte) '"'));
                assertThat(parser.readProperty(matcher), is(0));
                assertThat(parser.readInt(), is(1));
                assertThat(parser.nextProperty(matcher), is(-1));
                assertThat(parser.currentByte(), is((byte) '['));
                parser.skip();
                assertThat(parser.nextProperty(matcher), is(2));
                assertThat(parser.currentByte(), is((byte) '{'));
                assertThat(parser.nextToken(), is((byte) '"'));
                assertThat(parser.readProperty(matcher), is(1));
                assertThat(parser.readInt(), is(3));
                assertThat(parser.nextProperty(matcher), is(JsonParser.END_OBJECT));
                assertThat(parser.nextProperty(matcher), is(0));
                assertThat(parser.readInt(), is(4));
                assertThat(parser.nextProperty(matcher), is(JsonParser.END_OBJECT));
                assertThat(parser.currentByte(), is((byte) '}'));
            }
        }
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void rejectsMalformedPropertyHeaders(ParserMethod method) {
        JsonStringMatcher matcher = JsonStringMatcher.create("a", "b");
        for (String document : List.of("{,}", "{,\"a\":1}", "{a:1}", "{\"a\" 1}", "{\"a\":", "{\"a\\u00Q1\":1}")) {
            JsonParser parser = method.createParser(document, 6);
            parser.nextToken();
            assertThrows(JsonException.class, () -> parser.readProperty(matcher));
        }
        for (String tail : List.of(",}", " \"b\":2}", ",1:2}", ",\"b\" 2}", ",\"b\":", ",")) {
            JsonParser parser = method.createParser("{\"a\":1" + tail, 6);
            assertThat(parser.nextToken(), is((byte) '"'));
            assertThat(parser.readProperty(matcher), is(0));
            assertThat(parser.readInt(), is(1));
            assertThrows(JsonException.class, () -> parser.nextProperty(matcher));
        }
        JsonParser malformed = method.createParser("{\"other\":tru{\"a\":2}", 32);
        malformed.nextToken();
        assertThat(malformed.readProperty(matcher), is(-1));
        assertThrows(JsonException.class, () -> {
            malformed.skip();
            malformed.nextProperty(matcher);
        });
        assertThrows(NullPointerException.class, () -> method.createParser("\"a\":0").readProperty(null));
        assertThrows(NullPointerException.class, () -> method.createParser("0}").nextProperty(null));
    }

    @Test
    void propertyHeaderHonorsTheLogicalArraySlice() {
        byte[] bytes = "xx{\"abcdefgh\":7}xx".getBytes(StandardCharsets.UTF_8);
        JsonStringMatcher matcher = JsonStringMatcher.ascii(JsonStringMatcher.create("abcdefgh"),
                                                            (_, _) -> 0, "abcdefgh");
        for (int length = 2; length < 13; length++) {
            JsonParser parser = JsonParser.create(bytes, 2, length);
            parser.nextToken();
            assertThrows(JsonException.class, () -> parser.readProperty(matcher));
        }
        JsonParser parser = JsonParser.create(bytes, 2, 13);
        parser.nextToken();
        assertThat(parser.readProperty(matcher), is(0));
        assertThat(parser.readInt(), is(7));
        assertThrows(JsonException.class, () -> parser.nextProperty(matcher));
        JsonParser complete = JsonParser.create(bytes, 2, 14);
        complete.nextToken();
        assertThat(complete.readProperty(matcher), is(0));
        assertThat(complete.readInt(), is(7));
        assertThat(complete.nextProperty(matcher), is(JsonParser.END_OBJECT));
    }

    @Test
    void subsequentPropertyHonorsTheLogicalArraySlice() {
        byte[] bytes = "xx{\"a\":1,\"a\":2}xx".getBytes(StandardCharsets.UTF_8);
        JsonStringMatcher matcher = JsonStringMatcher.create("a");
        for (int length = 6; length < 12; length++) {
            JsonParser parser = JsonParser.create(bytes, 2, length);
            parser.nextToken();
            assertThat(parser.readProperty(matcher), is(0));
            assertThat(parser.readInt(), is(1));
            assertThrows(JsonException.class, () -> parser.nextProperty(matcher));
        }
        JsonParser complete = JsonParser.create(bytes, 2, 13);
        complete.nextToken();
        assertThat(complete.readProperty(matcher), is(0));
        assertThat(complete.readInt(), is(1));
        assertThat(complete.nextProperty(matcher), is(0));
        assertThat(complete.readInt(), is(2));
        assertThat(complete.nextProperty(matcher), is(JsonParser.END_OBJECT));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void readsBufferedUtf8AcrossDecodedWordAndStreamBoundaries(ParserMethod method) {
        String units = "\u0080\u07ff\u0800€\ud7ff\ue000\uffff😀東京";
        for (int prefix = 0; prefix < Long.BYTES; prefix++) {
            String name = "x".repeat(prefix) + units + "tail";
            JsonStringMatcher matcher = JsonStringMatcher.create(name, name + "s");
            for (int size : List.of(6, 7, 8, 13, 128)) {
                JsonParser parser = method.createParser("\"" + name + "\":7", size);
                parser.mark();
                assertThat(parser.readString(matcher), is(0));
                assertThat(parser.currentByte(), is((byte) '"'));
                parser.resetToMark();
                assertThat(parser.readProperty(matcher), is(0));
                assertThat(parser.readInt(), is(7));
            }
        }
    }

    @Test
    void validatesBufferedUtf8AfterTheDecodedStateRejectsAPrefix() {
        JsonStringMatcher matcher = JsonStringMatcher.create("different");
        byte[] prefix = "xx\"abcdefgh東".getBytes(StandardCharsets.UTF_8);
        byte[] tail = "本語abcdefghijkl\"".getBytes(StandardCharsets.UTF_8);
        List<byte[]> invalid = List.of(new byte[] {(byte) 0xc0, (byte) 0x80},
                                      new byte[] {(byte) 0xc2, 0x7f},
                                      new byte[] {(byte) 0xe0, (byte) 0x9f, (byte) 0x80},
                                      new byte[] {(byte) 0xed, (byte) 0xa0, (byte) 0x80},
                                      new byte[] {(byte) 0xe3, 0x41, (byte) 0x80},
                                      new byte[] {(byte) 0xe3, (byte) 0x81, 0x41},
                                      new byte[] {(byte) 0xf4, (byte) 0x90, (byte) 0x80, (byte) 0x80},
                                      new byte[] {(byte) 0x80});
        for (byte[] sequence : invalid) {
            byte[] bytes = Arrays.copyOf(prefix, prefix.length + sequence.length + tail.length);
            System.arraycopy(sequence, 0, bytes, prefix.length, sequence.length);
            System.arraycopy(tail, 0, bytes, prefix.length + sequence.length, tail.length);
            for (JsonParser parser : List.of(JsonParser.create(bytes, 2, bytes.length - 2),
                                              JsonParser.create(new ByteArrayInputStream(bytes, 2, bytes.length - 2), 7),
                                              JsonParser.create(new ByteArrayInputStream(bytes, 2, bytes.length - 2), 128))) {
                assertThrows(JsonException.class, () -> parser.readString(matcher));
                assertThat(parser.currentByte(), is(sequence[sequence.length - 1]));
            }
        }
    }

    @Test
    void bufferedUtf8HonorsTheLogicalEndOfEveryCodePoint() {
        String name = "é東京é😀予約";
        byte[] known = ("\"" + name + "\"").getBytes(StandardCharsets.UTF_8);
        byte[] storage = ("pre\"" + name + "\",complete trailing bytes").getBytes(StandardCharsets.UTF_8);
        JsonStringMatcher matcher = JsonStringMatcher.create(name);
        for (int length = 1; length < known.length; length++) {
            JsonParser parser = JsonParser.create(storage, 3, length);
            assertThrows(JsonException.class, () -> parser.readString(matcher));
        }
        assertThat(JsonParser.create(storage, 3, known.length).readString(matcher), is(0));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void preservesBothUtf16PlanesAcrossRawAndEscapedNames(ParserMethod method) {
        JsonStringMatcher matcher = JsonStringMatcher.create("東京é京都😀Ā終");
        for (int size : List.of(7, 16, 128)) {
            for (String wire : List.of("東京\\u00e9京都\\uD83D\\uDE00Ā終", "\\u6771京é京都😀\\u0100終")) {
                JsonParser parser = method.createParser("\"" + wire + "\",7", size);
                assertThat(parser.readString(matcher), is(0));
                assertThat(parser.nextToken(), is((byte) ','));
            }
            JsonParser malformed = method.createParser("\"東京\\uD800é京都\"", size);
            assertThrows(JsonException.class, () -> malformed.readString(matcher));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"a", "é"})
    void shortNamesPassBothPhysicalWordsToTheSelector(String key) {
        boolean ascii = key.equals("a");
        String[] names = {key, "ab", "abcdefg"};
        JsonStringMatcher decoded = JsonStringMatcher.create(names);
        byte[] data = ("pre\"" + key + "\":1234567890abcdef-extra").getBytes(StandardCharsets.UTF_8);
        for (int available = Long.BYTES; available <= 2 * Long.BYTES; available++) {
            long second = 0;
            for (int i = Long.BYTES; i < available; i++) {
                second |= (data[4 + i] & 0xffL) << ((i - Long.BYTES) * Byte.SIZE);
            }
            long[] supplied = {-1, -1};
            JsonStringMatcher.AsciiSelector selector = (first, following) -> {
                supplied[0] = first;
                supplied[1] = following;
                return 0;
            };
            JsonStringMatcher matcher = ascii ? JsonStringMatcher.ascii(decoded, selector, names)
                    : JsonStringMatcher.utf8(decoded, selector, 0, names);
            JsonParser parser = JsonParser.create(data, 3, available + 1);
            assertThat(parser.readString(matcher), is(0));
            assertThat(supplied[0], is(ascii ? 0x35343332313a2261L : 0x343332313a22a9c3L));
            assertThat(supplied[1], is(second));
            assertThat(parser.currentByte(), is((byte) '"'));
        }
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void verifiesShortCandidatesThroughTheirClosingQuote(ParserMethod method) {
        String[] names = {"", "a", "ab", "abcd", "abcde", "abcdef", "abcdefg"};
        JsonStringMatcher decoded = JsonStringMatcher.create(names);
        for (int i = 0; i < names.length; i++) {
            int guess = i;
            JsonStringMatcher matcher = JsonStringMatcher.ascii(decoded, (_, _) -> guess, names);
            for (int size : List.of(6, 32)) {
                String wire = "\"" + names[i] + "\":123456789";
                JsonParser parser = method.createParser(wire, size);
                assertThat(parser.readString(matcher), is(i));
                assertThat(parser.nextToken(), is((byte) ':'));
                String near = "\"" + names[i] + "~\":123456789";
                assertThat(method.createParser(near, size).readProperty(matcher), is(-1));
                int other = (i + 1) % names.length;
                assertThat(method.createParser("\"" + names[other] + "\":123456789", size).readProperty(matcher), is(other));
            }
        }
        String longest = names[names.length - 1];
        JsonStringMatcher predicted = JsonStringMatcher.ascii(decoded, (_, _) -> names.length - 1, names);
        for (int i = 0; i < longest.length(); i++) {
            char[] changed = longest.toCharArray();
            changed[i] = '~';
            JsonParser parser = method.createParser("\"" + new String(changed) + "\":123456789", 32);
            assertThat(parser.readProperty(predicted), is(-1));
        }
        JsonStringMatcher invalid = JsonStringMatcher.ascii(decoded, (_, _) -> Integer.MAX_VALUE, names);
        assertThat(method.createParser("\"a\\u0062\":0", 32).readProperty(invalid), is(2));
    }

    @Test
    void shortVocabulariesOwnTheirNamesAcrossDifferentSchemaSizes() {
        for (int count : List.of(2, 12, 13, 32, 128, 256, 257)) {
            String[] names = new String[count];
            for (int i = 0; i < count; i++) {
                names[i] = "key" + i;
            }
            int last = count - 1;
            String expected = names[last];
            JsonStringMatcher decoded = JsonStringMatcher.create(names);
            int[] calls = {0};
            JsonStringMatcher matcher = JsonStringMatcher.ascii((state, low, high, length) -> {
                calls[0]++;
                return decoded.advance(state, low, high, length);
            }, (_, _) -> last, names);
            names[last] = "changed";
            assertThat(JsonParser.create("\"" + expected + "\":123456789").readProperty(matcher), is(last));
            assertThat(calls[0], is(0));
            assertThat(JsonParser.create("\"changed\":123456789").readProperty(matcher), is(-1));
        }
    }

    private static String escapedAt(String value, int first, int second) {
        StringBuilder wire = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            if (i == first || i == second) {
                wire.append("\\u00").append(Integer.toHexString(value.charAt(i)));
            } else {
                wire.append(value.charAt(i));
            }
        }
        return wire.toString();
    }
}
