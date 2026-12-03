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
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JsonParserReplayTest {

    @Test
    void fullMarkedBufferFailsBeforeReadingTheFollowingByte() {
        byte[] bytes = "[\"abcdef\",42]".getBytes(StandardCharsets.UTF_8);
        var input = new ByteArrayInputStream(bytes);
        JsonParser parser = JsonParser.create(input, 8, 8);
        parser.nextToken();
        parser.mark();
        parser.skip();
        int remaining = input.available();
        JsonException exception = assertThrows(JsonException.class, parser::hasNext);
        assertThat(exception.getMessage(), containsString("max-replay-size of 8 bytes"));
        assertThat(input.available(), is(remaining));
        parser.resetToMark();
        assertThat(parser.readString(), is("abcdef"));
        assertThat(parser.nextToken(), is((byte) ','));
        parser.nextToken();
        assertThat(parser.readInt(), is(42));
    }

    @Test
    void fullMarkedBufferCanBeConsumedBeforeCheckingForEof() {
        byte[] value = "\"abcdef\"".getBytes(StandardCharsets.UTF_8);
        JsonParser parser = JsonParser.create(new ByteArrayInputStream(value), 8, 8);
        parser.mark();
        assertThat(parser.readString(), is("abcdef"));
        JsonException exception = assertThrows(JsonException.class, parser::hasNext);
        assertThat(exception.getMessage(), containsString("max-replay-size of 8 bytes"));
        parser.clearMark();
        assertThat(parser.hasNext(), is(false));
    }

    @Test
    void resettingAfterFailedMaterializationReleasesTheAbandonedScalar() {
        String value = "\"" + "x".repeat(100) + "\"";
        byte[] document = ("[" + value + "," + value + "]").getBytes(StandardCharsets.UTF_8);
        var input = new ByteArrayInputStream(document) {
            @Override
            public int read(byte[] bytes, int offset, int length) {
                assertThat("Skipping after reset should reuse the buffer", bytes.length, lessThanOrEqualTo(32));
                return super.read(bytes, offset, Math.min(3, length));
            }
        };
        JsonParser parser = JsonParser.create(input, 16, 32);
        parser.nextToken();
        parser.mark();
        assertThrows(JsonException.class, parser::readJsonString);
        parser.resetToMark();
        parser.skip();
        assertThat(parser.nextToken(), is((byte) ','));
        parser.nextToken();
        parser.skip();
        assertThat(parser.nextToken(), is((byte) ']'));
    }

    @ParameterizedTest
    @EnumSource(Input.class)
    void replaysWithoutFirstMiddleOrLastProperty(Input input) {
        String nested = "\"data\":{\"kind\":\"nested\",\"array\":[1,{\"x\":2}]}";
        List<String> properties = List.of("\"name\":\"sample\"", nested, "\"kind\":\"sample\"");
        for (int index = 0; index < 3; index++) {
            String json = switch (index) {
            case 0 -> "{" + properties.get(2) + "," + properties.get(0) + "," + properties.get(1) + "}";
            case 1 -> "{" + properties.get(0) + "," + properties.get(2) + "," + properties.get(1) + "}";
            default -> "{" + properties.get(0) + "," + properties.get(1) + "," + properties.get(2) + "}";
            };
            JsonParser parser = input.parser("[" + json + ",42]");
            parser.nextToken();
            parser.mark();
            parser.skip();
            parser.resetToMark();
            parser.nextToken();
            JsonParser replay = ObjectStartParser.create(parser, index);
            JsonParser filtered = input.parser("{" + properties.get(0) + "," + properties.get(1) + "}");
            filtered.nextToken();
            JsonParser reference = ObjectStartParser.create(filtered);
            replay.mark();
            reference.mark();
            assertThat(reference.checkNull(), is(false));
            assertThat(replay.checkNull(), is(false));
            assertThat(replay.currentByte(), is(reference.currentByte()));
            int depth = 1;
            while (depth > 0) {
                byte token = reference.nextToken();
                assertThat(replay.nextToken(), is(token));
                assertThat(replay.currentByte(), is(reference.currentByte()));
                switch (token) {
                case '{', '[' -> depth++;
                case '}', ']' -> depth--;
                case '"' -> assertThat(replay.readString(), is(reference.readString()));
                case '1', '2' -> assertThat(replay.readInt(), is(reference.readInt()));
                default -> { }
                }
            }
            replay.resetToMark();
            reference.resetToMark();
            assertThat(replay.currentByte(), is(reference.currentByte()));
            assertThat(replay.readJsonValue(), is(reference.readJsonValue()));
            assertThat(parser.nextToken(), is((byte) ','));
            parser.nextToken();
            assertThat(parser.readInt(), is(42));
            assertThat(parser.nextToken(), is((byte) ']'));
        }
    }

    @ParameterizedTest
    @EnumSource(Input.class)
    void replayMarkRestoresOmittedPropertyState(Input input) {
        JsonParser parser = input.parser("{\"name\":\"sample\",\"kind\":\"sample\",\"tail\":7}");
        parser.nextToken();
        JsonParser replay = ObjectStartParser.create(parser, 1);
        replay.mark();
        JsonObject first = replay.readJsonObject();
        replay.resetToMark();
        assertThat(replay.readJsonObject(), is(first));
        assertThat(first.size(), is(2));
    }

    @ParameterizedTest
    @EnumSource(Input.class)
    void skipNestedPrefixPreservesFollowingProperties(Input input) {
        JsonParser parser = input.parser("{\"ignored\":[{\"kind\":\"nested\"}],\"kind\":\"sample\",\"value\":7}");
        parser.nextToken();
        JsonParser replay = ObjectStartParser.create(parser, 1);
        replay.nextToken();
        replay.readString();
        replay.nextToken();
        replay.nextToken();
        replay.skip();
        assertThat(replay.nextToken(), is((byte) ','));
        replay.nextToken();
        assertThat(replay.readString(), is("value"));
        replay.nextToken();
        replay.nextToken();
        assertThat(replay.readInt(), is(7));
        assertThat(replay.nextToken(), is((byte) '}'));
    }

    @ParameterizedTest
    @EnumSource(Input.class)
    void propertyOmissionPreservesTheCallersMark(Input input) {
        JsonParser parser = input.parser("[{\"name\":\"sample\",\"kind\":\"sample\"},42]");
        parser.mark();
        assertThat(parser.nextToken(), is((byte) '{'));

        parser.nextToken();
        JsonParser replay = ObjectStartParser.create(parser, 1);

        assertThat(parser.currentByte(), is((byte) '"'));
        assertThat(replay.currentByte(), is((byte) '{'));
        assertThat(replay.readJsonObject(), is(JsonParser.create("{\"name\":\"sample\"}").readJsonObject()));
        parser.resetToMark();
        assertThat(parser.currentByte(), is((byte) '['));
    }

    @ParameterizedTest
    @EnumSource(Input.class)
    void propertyOmissionAtObjectEndProducesAnEmptyObject(Input input) {
        JsonParser source = input.parser("[{},{\"keep\":7}]");
        source.nextToken();
        source.nextToken();
        JsonParser replay = ObjectStartParser.create(source, 0);

        assertThat(source.currentByte(), is((byte) '}'));
        assertThat(replay.currentByte(), is((byte) '{'));
        assertThat(replay.readJsonObject(), is(JsonObject.empty()));
        assertThat(replay.nextToken(), is((byte) ','));
        assertThat(replay.nextToken(), is((byte) '{'));
        assertThat(replay.readJsonObject().intValue("keep", -1), is(7));
    }

    @ParameterizedTest
    @EnumSource(Input.class)
    void onlyPropertyCanBeOmitted(Input input) {
        JsonParser parser = input.parser("{\"kind\":\"sample\"}");
        parser.nextToken();
        JsonParser replay = ObjectStartParser.create(parser, 0);
        replay.mark();
        assertThat(replay.nextToken(), is((byte) '}'));
        replay.resetToMark();
        assertThat(replay.readJsonObject(), is(JsonObject.empty()));
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void omittingFirstPropertyRequiresANameAfterTheComma(ParserMethod method) {
        for (String whitespace : List.of("", " ", "\r\n\t")) {
            JsonParser valid = method.createParser("{\"kind\":0," + whitespace + "\"name\":\"Milo\"}");
            valid.nextToken();
            JsonObject result = ObjectStartParser.create(valid, 0).readJsonObject();
            assertThat(result, is(JsonObject.builder().set("name", "Milo").build()));

            JsonParser invalid = method.createParser("{\"kind\":0," + whitespace + "}");
            invalid.nextToken();
            JsonParser replay = ObjectStartParser.create(invalid, 0);
            assertThrows(JsonException.class, replay::readJsonObject);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void orderedProbesRespectTheHiddenMemberAndNesting(boolean stream) {
        byte[] bytes = "{\"a\":{\"x\":1,\"y\":2},\"b\":[],\"kind\":0,\"tail\":4,\"end\":5}".getBytes(StandardCharsets.UTF_8);
        JsonParser source = stream ? JsonParser.create(new ByteArrayInputStream(bytes)) : JsonParser.create(bytes);
        source.nextToken();
        JsonParser replay = ObjectStartParser.create(source, 2);
        JsonKey a = JsonKey.create("a");
        JsonKey kind = JsonKey.create("kind");

        replay.mark();
        assertThat(replay.tryReadProperty(a), is(false));
        assertThat(replay.nextToken(), is((byte) '"'));
        assertThat(replay.tryReadProperty(a), is(true));
        assertThat(replay.nextToken(), is((byte) '"'));
        assertThat(replay.tryReadProperty(JsonKey.create("x")), is(true));
        assertThat(replay.readInt(), is(1));
        assertThat(replay.tryNextProperty(JsonKey.create("y")), is(true));
        assertThat(replay.readInt(), is(2));
        assertThat(replay.nextToken(), is((byte) '}'));
        assertThat(replay.tryNextProperty(kind), is(false));
        assertThat(replay.tryNextProperty(JsonKey.create("b")), is(true));
        replay.skip();
        assertThat(replay.tryNextProperty(kind), is(false));
        assertThat(replay.currentByte(), is((byte) ']'));
        assertThat(replay.nextToken(), is((byte) ','));
        assertThat(replay.nextToken(), is((byte) '"'));
        assertThat(replay.tryReadProperty(JsonKey.create("tail")), is(true));
        assertThat(replay.readInt(), is(4));
        assertThat(replay.tryNextProperty(JsonKey.create("end")), is(true));
        assertThat(replay.readInt(), is(5));
        assertThat(replay.nextToken(), is((byte) '}'));

        replay.resetToMark();
        assertThat(replay.readJsonObject().toString(), is("{\"a\":{\"x\":1,\"y\":2},\"b\":[],\"tail\":4,\"end\":5}"));
    }

    @ParameterizedTest
    @EnumSource(Input.class)
    void scalarSkipLeavesSeparatorForNextToken(Input input) {
        JsonParser parser = input.parser("[1,\"value\",true,null,2,false]");
        for (int i = 0; i < 4; i++) {
            parser.nextToken();
            parser.skip();
            assertThat(parser.nextToken(), is((byte) ','));
        }
        parser.nextToken();
        assertThat(parser.readInt(), is(2));
        assertThat(parser.nextToken(), is((byte) ','));
        assertThat(parser.nextToken(), is((byte) 'f'));
        parser.skip();
        assertThat(parser.nextToken(), is((byte) ']'));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void orderedProbesFollowTheSyntheticStartAndItsMark(boolean stream) {
        byte[] json = "{\"a\":1,\"b\":2}".getBytes(StandardCharsets.UTF_8);
        JsonParser source = stream ? JsonParser.create(new ByteArrayInputStream(json)) : JsonParser.create(json);
        source.nextToken();
        JsonParser wrapper = ObjectStartParser.create(source);
        JsonKey a = JsonKey.create("a");
        JsonKey b = JsonKey.create("b");

        wrapper.mark();
        assertThat(wrapper.tryReadProperty(a), is(false));
        assertThat(wrapper.tryNextProperty(b), is(false));
        assertThat(wrapper.currentByte(), is((byte) '{'));
        assertThat(wrapper.nextToken(), is((byte) '"'));
        assertThat(wrapper.tryReadProperty(b), is(false));
        assertThat(wrapper.tryReadProperty(a), is(true));
        assertThat(wrapper.readInt(), is(1));
        assertThat(wrapper.tryNextProperty(a), is(false));
        assertThat(wrapper.tryNextProperty(b), is(true));
        assertThat(wrapper.readInt(), is(2));
        assertThat(wrapper.nextToken(), is((byte) '}'));

        wrapper.resetToMark();
        assertThat(wrapper.tryReadProperty(a), is(false));
        assertThat(wrapper.nextToken(), is((byte) '"'));
        assertThat(wrapper.tryReadProperty(a), is(true));
        assertThat(wrapper.readInt(), is(1));
    }

    @ParameterizedTest
    @EnumSource(Input.class)
    void syntheticStartCanBeMarkedAgainAfterReplay(Input input) {
        JsonParser parser = input.parser("{\"kind\":\"sample\",\"name\":\"value\"}");
        parser.nextToken();
        parser.readString();
        parser.nextToken();
        parser.nextToken();
        parser.readString();
        parser.nextToken();
        parser.nextToken();
        JsonParser start = ObjectStartParser.create(parser);
        start.mark();
        start.nextToken();
        start.resetToMark();
        start.nextToken();
        start.mark();
        assertThat(start.readString(), is("name"));
        start.resetToMark();
        assertThat(start.currentByte(), is((byte) '"'));
        assertThat(start.readString(), is("name"));
    }

    @ParameterizedTest
    @EnumSource(Input.class)
    void customObjectReadFromSyntheticStartConsumesNestedValues(Input input) {
        JsonParser parser = input.parser("{\"kind\":\"sample\",\"nested\":{\"list\":[1,2]},\"value\":3}");
        parser.nextToken();
        parser.readString();
        parser.nextToken();
        parser.nextToken();
        parser.readString();
        parser.nextToken();
        parser.nextToken();
        JsonParser start = ObjectStartParser.create(parser);
        assertThat(start.readJsonObject(), is(JsonParser.create("{\"nested\":{\"list\":[1,2]},\"value\":3}")
                                                     .readJsonObject()));
    }

    @ParameterizedTest
    @EnumSource(Input.class)
    void skippingAtSyntheticStartStopsOnClosingBrace(Input input) {
        for (String object : List.of("{}", "{\"only\":0}", "{\"first\":[1,{\"nested\":true}],\"last\":null}")) {
            for (boolean indexed : List.of(false, true)) {
                JsonParser source = input.parser("[" + object + ",42]");
                source.nextToken();
                byte first = source.nextToken();
                JsonParser wrapper = indexed ? ObjectStartParser.create(source, 0) : ObjectStartParser.create(source);

                wrapper.mark();
                assertThat(wrapper.hasNext(), is(true));
                assertThat(wrapper.currentByte(), is((byte) '{'));
                assertThat(source.currentByte(), is(first));
                wrapper.skip();
                assertThat(wrapper.currentByte(), is((byte) '}'));
                wrapper.resetToMark();
                assertThat(wrapper.currentByte(), is((byte) '{'));
                wrapper.skip();
                assertThat(source.currentByte(), is((byte) '}'));
                assertThat(wrapper.nextToken(), is((byte) ','));
                wrapper.nextToken();
                assertThat(wrapper.readInt(), is(42));
            }
        }
    }

    @ParameterizedTest
    @EnumSource(ParserMethod.class)
    void syntheticSkipValidatesTheRemainingObject(ParserMethod method) {
        for (String invalid : List.of("{\"a\":1,}", "{\"a\" 1}", "{\"a\":1 \"b\":2}", "{\"a\":[1,]}", "{\"a\":\"\\q\"}")) {
            JsonParser source = method.createParser(invalid);
            source.nextToken();
            assertThrows(JsonException.class, ObjectStartParser.create(source)::skip, invalid);
        }
    }

    enum Input {
        ARRAY,
        STREAM,
        VALUE;

        JsonParser parser(String json) {
            return switch (this) {
            case ARRAY -> JsonParser.create(json);
            case STREAM -> JsonParser.create(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)), 6);
            case VALUE -> JsonParser.create(JsonParser.create(json).readJsonValue());
            };
        }
    }
}
