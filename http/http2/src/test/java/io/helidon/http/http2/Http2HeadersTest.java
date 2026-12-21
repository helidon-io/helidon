/*
 * Copyright (c) 2022, 2026 Oracle and/or its affiliates.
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

package io.helidon.http.http2;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;

import io.helidon.common.buffers.BufferData;
import io.helidon.http.ClientResponseHeaders;
import io.helidon.http.HeaderName;
import io.helidon.http.HeaderNames;
import io.helidon.http.Headers;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.Http2Headers.DynamicTable;
import io.helidon.http.http2.Http2Headers.HeaderRecord;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class Http2HeadersTest {
    private static final HeaderName CUSTOM_HEADER_NAME = HeaderNames.create("custom-key");
    private static final Method CUSTOM_METHOD = Method.create("SEARCH");

    @ParameterizedTest
    @CsvSource({
            ":method, b9495339e4, GET, 82",
            ":scheme, b8824e5a4b, http, 86",
            ":scheme, b8824e5a4b, https, 87",
            ":authority, b83b5339ec327d7f, example.com, 81",
            ":path, b958d33f, /resource, 84",
            ":status, b8848d36a3, 200, 88"
    })
    void literalPseudoHeaderNames(String name, String huffmanName, String value, String indexed) {
        String rawName = lengthAndValue(name);
        String encodedName = String.format("%02x %s", 0x80 + huffmanName.length() / 2, huffmanName);
        for (String prefix : new String[] {"00", "40", "10"}) {
            for (String wireName : new String[] {rawName, encodedName}) {
                DynamicTable table = DynamicTable.create(Http2Settings.create());
                Http2Headers decoded = headers(prefix + " " + wireName + " " + lengthAndValue(value), table);
                assertPseudoHeader(decoded, name, value);
                assertThat(decoded.httpHeaders().size(), is(0));
                Http2Exception trailer = assertThrows(Http2Exception.class, decoded::validateTrailers);
                assertThat(trailer.code(), is(Http2ErrorCode.PROTOCOL));

                if (prefix.equals("40")) {
                    Http2Headers reused = headers("be", table);
                    assertPseudoHeader(reused, name, value);
                    assertThat(reused.httpHeaders().size(), is(0));
                    Http2Exception duplicate = assertThrows(Http2Exception.class,
                            () -> headers(indexed + " be", table));
                    assertThat(duplicate.code(), is(Http2ErrorCode.PROTOCOL));
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({
            ":method, GET, 12",
            ":scheme, http, 16",
            ":path, /, 14",
            ":path, /resource, 14",
            ":authority, example.com, 11",
            ":status, 200, 18",
            ":status, 299, 18"
    })
    void neverIndexedPseudoHeadersRoundTrip(String name, String value, String indexedName) {
        for (String prefix : new String[] {"10 " + lengthAndValue(name), indexedName}) {
            Http2Headers decoded = headers(prefix + " " + lengthAndValue(value), DynamicTable.create(4096));
            DynamicTable outbound = DynamicTable.create(4096);
            BufferData buffer = BufferData.growing(64);

            decoded.write(outbound, Http2HuffmanEncoder.create(), buffer);

            byte[] encoded = buffer.readBytes();
            assertThat(name, encoded[0] & 0xf0, is(0x10));
            assertThat(outbound.currentTableSize(), is(0));
            assertPseudoHeader(headers(HexFormat.of().formatHex(encoded), DynamicTable.create(4096)), name, value);
        }
    }

    @Test
    void neverIndexedPseudoHeaderWithDynamicName() {
        DynamicTable inbound = DynamicTable.create(4096);
        inbound.add(Http2Headers.AUTHORITY_NAME, "first.example");
        // Never-indexed literal, with the name at dynamic index 62.
        Http2Headers decoded = headers("1f 2f " + lengthAndValue("second.example"), inbound);
        DynamicTable outbound = DynamicTable.create(4096);
        outbound.add(Http2Headers.AUTHORITY_NAME, "second.example");
        int size = outbound.currentTableSize();
        BufferData buffer = BufferData.growing(64);

        decoded.write(outbound, Http2HuffmanEncoder.create(), buffer);

        assertThat(buffer.read() & 0xf0, is(0x10));
        assertThat(outbound.currentTableSize(), is(size));
    }

    @Test
    void neverIndexedSchemeDoesNotAffectOtherFields() {
        Http2Headers decoded = headers("82 16 " + lengthAndValue("http") + " 84 01 " + lengthAndValue("example.com"),
                                       DynamicTable.create(4096));
        DynamicTable outbound = DynamicTable.create(4096);
        BufferData buffer = BufferData.growing(64);

        decoded.write(outbound, Http2HuffmanEncoder.create(), buffer);

        assertThat(buffer.read(), is(0x82));
        assertThat(buffer.read() & 0xf0, is(0x10));
        assertThat(outbound.get(62).headerName(), is(Http2Headers.AUTHORITY_NAME));
        assertThat(outbound.get(62).value(), is("example.com"));
    }

    @Test
    void literalPseudoHeadersRespectValidationAndOrdering() {
        DynamicTable table = DynamicTable.create(Http2Settings.create());
        String method = "00 " + lengthAndValue(":method") + " " + lengthAndValue("GET");
        String scheme = "10 " + lengthAndValue(":scheme") + " " + lengthAndValue("https");
        String path = "00 " + lengthAndValue(":path") + " " + lengthAndValue("/");
        String authority = "00 " + lengthAndValue(":authority") + " " + lengthAndValue("example.com");
        Http2Headers request = headers(method + " " + scheme + " " + path + " " + authority, table);
        request.validateRequest();
        Http2Exception trailer = assertThrows(Http2Exception.class, request::validateTrailers);
        assertThat(trailer.code(), is(Http2ErrorCode.PROTOCOL));

        Http2Headers response = headers("00 " + lengthAndValue(":status") + " " + lengthAndValue("200"), table);
        response.validateResponse();
        Http2Headers invalidResponse = headers("88 " + method, table);
        Http2Exception responseMethod = assertThrows(Http2Exception.class, invalidResponse::validateResponse);
        assertThat(responseMethod.code(), is(Http2ErrorCode.PROTOCOL));

        for (String invalid : new String[] {
                "00 " + lengthAndValue(":unknown") + " " + lengthAndValue("x"),
                "00 " + lengthAndValue(":Method") + " " + lengthAndValue("GET"),
                literalWithNewName("regular", "x") + " " + method,
                "82 " + method,
                method + " 82"
        }) {
            Http2Exception exception = assertThrows(Http2Exception.class, () -> headers(invalid, table));
            assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"200", "abc"})
    void requestRejectsLiteralStatus(String status) {
        String block = requestHeaders("example.com") + " " + literalWithNewName(":status", status);
        Http2Headers request = headers(block, DynamicTable.create(Http2Settings.create()));

        Http2Exception failure = assertThrows(Http2Exception.class, request::validateRequest);
        assertThat(failure.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void requestPromotesHostToAuthority(boolean methodInHeaders) {
        WritableHeaders<?> input = WritableHeaders.create().add(HeaderNames.HOST, "example.com");
        if (methodInHeaders) {
            input.add(Http2Headers.METHOD_NAME, "GET");
        }
        Http2Headers request = Http2Headers.create(input);
        if (!methodInHeaders) {
            request.method(Method.GET);
        }

        assertThat(request.authority(), is("example.com"));
        assertThat(request.httpHeaders().contains(HeaderNames.HOST), is(false));
    }

    @Test
    void requestPreservesHostWithExplicitAuthority() {
        WritableHeaders<?> input = WritableHeaders.create()
                .add(Http2Headers.METHOD_NAME, "GET")
                .add(Http2Headers.AUTHORITY_NAME, "example.com")
                .add(HeaderNames.HOST, "other.example");
        Http2Headers request = Http2Headers.create(input).scheme("https").path("/");

        Http2Exception failure = assertThrows(Http2Exception.class, request::validateRequest);
        assertThat(failure.code(), is(Http2ErrorCode.PROTOCOL));
        assertThat(request.httpHeaders().first(HeaderNames.HOST), is(Optional.of("other.example")));
    }

    @ParameterizedTest
    @CsvSource({"true, example.com", "false, example.com", "true, other.example", "false, other.example"})
    void requestChecksHostAddedBeforeOrAfterMethod(boolean hostFirst, String host) {
        WritableHeaders<?> input = WritableHeaders.create();
        Http2Headers request = Http2Headers.create(input).authority("example.com").scheme("https").path("/");
        if (hostFirst) {
            input.add(HeaderNames.HOST, host);
            request.method(Method.GET);
        } else {
            request.method(Method.GET);
            input.add(HeaderNames.HOST, host);
        }

        assertThat(request.authority(), is("example.com"));
        assertThat(request.httpHeaders().first(HeaderNames.HOST), is(Optional.of(host)));
        if (host.equals("example.com")) {
            request.validateRequest();
        } else {
            Http2Exception failure = assertThrows(Http2Exception.class, request::validateRequest);
            assertThat(failure.code(), is(Http2ErrorCode.PROTOCOL));
        }
    }

    @Test
    void responseRejectsAuthorityAfterDecodingEntireHeaderBlock() {
        for (String authority : new String[] {literalWithIndexedName(1, "example.com"),
                literalWithNewName(":authority", "example.com")}) {
            DynamicTable table = DynamicTable.create(Http2Settings.create());
            Http2Headers response = headers("88 " + authority + " "
                                                    + literalWithNewName("x-proof", "decoded"), table);

            Http2Exception exception = assertThrows(Http2Exception.class, response::validateResponse);
            assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));

            Http2Headers valid = headers("88 be", table);
            valid.validateResponse();
            assertThat(valid.httpHeaders().get(HeaderNames.create("x-proof")).get(), is("decoded"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "1http", "ht_tp", "h\u00e9"})
    void requestRejectsInvalidSchemeAfterDecodingEntireHeaderBlock(String scheme) {
        for (String encoded : new String[] {literalWithIndexedName(6, scheme),
                literalWithNewName(":scheme", scheme)}) {
            DynamicTable table = DynamicTable.create(Http2Settings.create());
            Http2Headers request = headers("82 " + encoded + " 84 01 " + lengthAndValue("example.com")
                                                   + " " + literalWithNewName("x-proof", "decoded"), table);

            Http2Exception exception = assertThrows(Http2Exception.class, request::validateRequest);
            assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));

            Http2Headers valid = headers("82 86 84 01 " + lengthAndValue("example.com") + " be", table);
            valid.validateRequest();
            assertThat(valid.httpHeaders().get(HeaderNames.create("x-proof")).get(), is("decoded"));
        }
    }

    @Test
    void requestAcceptsLiteralCustomScheme() {
        String scheme = literalWithNewName(":scheme", "Custom+Scheme.1-test");
        Http2Headers request = headers("82 " + scheme + " 84 01 " + lengthAndValue("example.com"),
                                       DynamicTable.create(Http2Settings.create()));

        request.validateRequest();
        assertThat(request.scheme(), is("Custom+Scheme.1-test"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0200", "", "abc", "+200", "-20", "20", "2000", "\u0662\u0660\u0660",
            "099", "600", "999"})
    void responseRejectsInvalidStatusAfterDecodingEntireHeaderBlock(String status) {
        for (String encoded : new String[] {"48 " + lengthAndValueUtf8(status),
                literalWithNewNameUtf8(":status", status)}) {
            DynamicTable table = DynamicTable.create(Http2Settings.create());
            Http2Headers response = headers(encoded + " " + literalWithNewName("x-proof", "decoded"), table);

            Http2Exception exception = assertThrows(Http2Exception.class, response::validateResponse);
            assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));

            // Both the later regular field and the invalid status remain in the HPACK table.
            Http2Headers reusedStatus = headers("bf", table);
            Http2Exception reusedException = assertThrows(Http2Exception.class, reusedStatus::validateResponse);
            assertThat(reusedException.code(), is(Http2ErrorCode.PROTOCOL));
            Http2Headers valid = headers("88 be", table);
            valid.validateResponse();
            assertThat(valid.httpHeaders().get(HeaderNames.create("x-proof")).get(), is("decoded"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0200", "abc", "099", "600"})
    void cannotEncodeMalformedWireStatusBeforeValidation(String status) {
        for (String encoded : new String[] {literalWithIndexedName(8, status), literalWithNewName(":status", status)}) {
            Http2Headers response = headers(encoded, DynamicTable.create(Http2Settings.create()));
            DynamicTable outbound = DynamicTable.create(Http2Settings.create());
            BufferData buffer = BufferData.growing(32);
            buffer.write(42);

            Http2Exception failure = assertThrows(Http2Exception.class,
                                                  () -> response.write(outbound, Http2HuffmanEncoder.create(), buffer));
            assertThat(failure.code(), is(Http2ErrorCode.PROTOCOL));
            assertThat(outbound.currentTableSize(), is(0));
            assertThat(buffer.available(), is(1));
            assertThat(buffer.read(), is(42));
        }
    }

    @Test
    void absentStatusReturnsNull() {
        Http2Headers request = headers(requestHeaders("example.com"), DynamicTable.create(4096));
        request.validateRequest();
        assertThat(request.status(), is(nullValue()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "0200", ""})
    void malformedStatusFailsOnAccessAfterDecoding(String value) {
        for (String field : new String[] {literalWithIndexedName(8, value), literalWithNewName(":status", value)}) {
            DynamicTable table = DynamicTable.create(4096);
            Http2Headers response = headers(field + " " + literalWithNewName("x-proof", "decoded"), table);

            Http2Exception failure = assertThrows(Http2Exception.class, response::status);
            assertThat(failure.code(), is(Http2ErrorCode.PROTOCOL));

            Http2Headers sibling = headers("88 be", table);
            assertThat(sibling.status(), is(Status.OK_200));
            assertThat(sibling.httpHeaders().get(HeaderNames.create("x-proof")).get(), is("decoded"));
        }
    }

    @ParameterizedTest
    @CsvSource({"099, 99", "600, 600"})
    void numericStatusIsReadableBeforeValidation(String value, int code) {
        Http2Headers response = headers(literalWithIndexedName(8, value), DynamicTable.create(4096));
        assertThat(response.status().code(), is(code));
    }

    @Test
    void responseAcceptsUnknownThreeDigitStatusInRange() {
        for (String encoded : new String[] {literalWithIndexedName(8, "299"),
                literalWithNewName(":status", "299")}) {
            Http2Headers response = headers(encoded, DynamicTable.create(Http2Settings.create()));

            response.validateResponse();
            assertThat(response.status().code(), is(299));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void programmaticStatusNormalizesAndRoundTrips(boolean readOnly) {
        WritableHeaders<?> input = WritableHeaders.create().add(Http2Headers.STATUS_NAME, "0200");
        Http2Headers outbound = readOnly
                ? Http2Headers.create(ClientResponseHeaders.create(input))
                : Http2Headers.create(input);

        assertThat(outbound.status(), is(Status.OK_200));
        BufferData buffer = BufferData.growing(32);
        outbound.write(DynamicTable.create(Http2Settings.create()), Http2HuffmanEncoder.create(), buffer);

        Http2Headers decoded = headers(HexFormat.of().formatHex(buffer.readBytes()),
                                       DynamicTable.create(Http2Settings.create()));
        decoded.validateResponse();
        assertThat(decoded.status(), is(Status.OK_200));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void programmaticNonnumericStatusIsRejectedImmediately(boolean readOnly) {
        WritableHeaders<?> input = WritableHeaders.create().add(Http2Headers.STATUS_NAME, "abc");

        if (readOnly) {
            Headers headers = ClientResponseHeaders.create(input);
            assertThrows(IllegalArgumentException.class, () -> Http2Headers.create(headers));
        } else {
            assertThrows(IllegalArgumentException.class, () -> Http2Headers.create(input));
        }
    }

    @Test
    void incrementallyIndexedEntryLargerThanTableIsDecodedWithoutInsertion() {
        DynamicTable dynamicTable = DynamicTable.create(40);

        Headers requestHeaders = headers("400178086161616161616161", dynamicTable).httpHeaders();

        assertThat(requestHeaders.get(HeaderNames.create("x")).get(), is("aaaaaaaa"));
        assertThat(dynamicTable.currentTableSize(), is(0));
    }

    @Test
    void callbackDecodeArgumentsAreValidatedAtTheApiBoundary() {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2HuffmanDecoder huffman = Http2HuffmanDecoder.create();
        Http2Headers basis = Http2Headers.create(WritableHeaders.create());

        NullPointerException ignoredHeaders = assertThrows(NullPointerException.class,
                                                            () -> Http2Headers.create(null,
                                                                                      dynamicTable,
                                                                                      huffman,
                                                                                      basis,
                                                                                      null,
                                                                                      _ -> { }));
        assertThat(ignoredHeaders.getMessage(), is("ignoredHeaders"));
        NullPointerException consumer = assertThrows(NullPointerException.class,
                                                      () -> Http2Headers.create(null,
                                                                                dynamicTable,
                                                                                huffman,
                                                                                basis,
                                                                                Set.of(),
                                                                                (LongConsumer) null));
        assertThat(consumer.getMessage(), is("decodedHeaderSizeConsumer"));
        NullPointerException frames = assertThrows(NullPointerException.class,
                                                    () -> Http2Headers.create(null,
                                                                              dynamicTable,
                                                                              huffman,
                                                                              basis,
                                                                              Set.of(),
                                                                              _ -> { },
                                                                              (Http2FrameData[]) null));
        assertThat(frames.getMessage(), is("frames"));
    }

    /*
    https://www.rfc-editor.org/rfc/rfc7541.html#appendix-C.2.1
     */
    @Test
    void testC_2_1() {
        String hexEncoded = "400a 6375 7374 6f6d 2d6b 6579 0d63 7573 746f 6d2d 6865 6164 6572";
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Headers requestHeaders = headers(hexEncoded, dynamicTable).httpHeaders();

        assertThat(requestHeaders.get(HeaderNames.create("custom-key")).get(), is("custom-header"));
    }

    BufferData data(String hexEncoded) {
        byte[] bytes = HexFormat.of().parseHex(hexEncoded.replace(" ", ""));
        return BufferData.create(bytes);
    }

    /*
   https://www.rfc-editor.org/rfc/rfc7541.html#appendix-C.2.2
    */
    @Test
    void testC_2_2() {
        String hexEncoded = "040c 2f73 616d 706c 652f 7061 7468";
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(hexEncoded, dynamicTable);

        assertThat(http2Headers.path(), is("/sample/path"));
        assertThat("Dynamic table should be empty", dynamicTable.currentTableSize(), is(0));
    }

    /*
   https://www.rfc-editor.org/rfc/rfc7541.html#appendix-C.2.3
    */
    @Test
    void testC_2_3() {
        String hexEncoded = "1008 7061 7373 776f 7264 0673 6563 7265 74";
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Headers requestHeaders = headers(hexEncoded, dynamicTable).httpHeaders();

        assertThat(requestHeaders.get(HeaderNames.create("password")).get(), is("secret"));
        assertThat("Dynamic table should be empty", dynamicTable.currentTableSize(), is(0));
    }

    /*
    https://www.rfc-editor.org/rfc/rfc7541.html#appendix-C.2.4
    */
    @Test
    void testC_2_4() {
        String hexEncoded = "82";
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(hexEncoded, dynamicTable);

        assertThat(http2Headers.method(), is(Method.GET));
        assertThat("Dynamic table should be empty", dynamicTable.currentTableSize(), is(0));
    }

    @Test
    void testMethodCasePreserved() {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());

        Method method = headers(literalWithIndexedName(2, "delete"), dynamicTable).method();

        assertThat(method.text(), is("delete"));
        assertThat(method, not(sameInstance(Method.DELETE)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " GET", "\tGET", "G\tET", "G/T", "G\u0000ET", "G\u001fET", "G\u007fET"})
    void invalidWireMethodRejectsRequestAfterDecodingEntireHeaderBlock(String method) {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        String encoded = literalWithIndexedName(2, method) + " 86 84 01 " + lengthAndValue("example.com")
                + " " + literalWithNewName("x-method-proof", "decoded");

        Http2Headers invalidHeaders = headers(encoded, dynamicTable);

        Http2Exception methodException = assertThrows(Http2Exception.class, invalidHeaders::method);
        assertThat(methodException.code(), is(Http2ErrorCode.PROTOCOL));
        Http2Exception requestException = assertThrows(Http2Exception.class, invalidHeaders::validateRequest);
        assertThat(requestException.code(), is(Http2ErrorCode.PROTOCOL));

        // Index 62 must refer to the field inserted after the rejected method.
        Http2Headers validHeaders = headers("82 86 84 01 " + lengthAndValue("example.com") + " be", dynamicTable);
        validHeaders.validateRequest();
        assertThat(validHeaders.method(), is(Method.GET));
        assertThat(validHeaders.httpHeaders().get(HeaderNames.create("x-method-proof")).get(), is("decoded"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " GET", "G\tET", "G/T", "G\u0000ET"})
    void invalidWritableMethodIsRejectedImmediately(String method) {
        WritableHeaders<?> headers = WritableHeaders.create().add(Http2Headers.METHOD_NAME, method);

        assertThrows(IllegalArgumentException.class, () -> Http2Headers.create(headers));
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "delete", "Custom", "!#$%&'*+-.^_`|~09AZaz"})
    void validWireMethodTokensArePreserved(String method) {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());

        Http2Headers request = headers(literalWithIndexedName(2, method) + " 86 84 01 "
                                              + lengthAndValue("example.com"), dynamicTable);

        request.validateRequest();
        assertThat(request.method().text(), is(method));
    }

    /*
    https://www.rfc-editor.org/rfc/rfc7541.html#appendix-C.3
    */
    @Test
    void testC_3() {
        // 3.1
        String hexEncoded = "8286 8441 0f77 7777 2e65 7861 6d70 6c65 2e63 6f6d";
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());

        Http2Headers http2Headers = headers(hexEncoded, dynamicTable);

        assertThat(http2Headers.method(), is(Method.GET));
        assertThat(http2Headers.scheme(), is("http"));
        assertThat(http2Headers.path(), is("/"));
        assertThat(http2Headers.authority(), is("www.example.com"));
        assertThat("Dynamic table should not be empty", dynamicTable.currentTableSize(), not(0));

        assertThat(dynamicTable.currentTableSize(), is(57));
        HeaderRecord headerRecord = dynamicTable.get(Http2Headers.StaticHeader.MAX_INDEX + 1);
        assertThat(headerRecord.headerName(), is(Http2Headers.AUTHORITY_NAME));
        assertThat(headerRecord.value(), is("www.example.com"));

        // 3.2
        hexEncoded = "8286 84be 5808 6e6f 2d63 6163 6865";
        http2Headers = headers(hexEncoded, dynamicTable);
        Headers requestHeaders = http2Headers.httpHeaders();

        assertThat(http2Headers.method(), is(Method.GET));
        assertThat(http2Headers.scheme(), is("http"));
        assertThat(http2Headers.path(), is("/"));
        assertThat(http2Headers.authority(), is("www.example.com"));
        assertThat(requestHeaders.get(HeaderNames.create("cache-control")).get(), is("no-cache"));

        assertThat("Dynamic table should not be empty", dynamicTable.currentTableSize(), not(0));

        assertThat(dynamicTable.currentTableSize(), is(110));
        headerRecord = dynamicTable.get(Http2Headers.StaticHeader.MAX_INDEX + 1);
        assertThat(headerRecord.headerName(), is(HeaderNames.CACHE_CONTROL));
        assertThat(headerRecord.value(), is("no-cache"));
        headerRecord = dynamicTable.get(Http2Headers.StaticHeader.MAX_INDEX + 2);
        assertThat(headerRecord.headerName(), is(Http2Headers.AUTHORITY_NAME));
        assertThat(headerRecord.value(), is("www.example.com"));

        // 3.3
        hexEncoded = "8287 85bf 400a 6375 7374 6f6d 2d6b 6579 0c63 7573 746f 6d2d 7661 6c75 65";
        http2Headers = headers(hexEncoded, dynamicTable);
        requestHeaders = http2Headers.httpHeaders();

        assertThat(http2Headers.method(), is(Method.GET));
        assertThat(http2Headers.scheme(), is("https"));
        assertThat(http2Headers.path(), is("/index.html"));
        assertThat(http2Headers.authority(), is("www.example.com"));
        assertThat(requestHeaders.get(CUSTOM_HEADER_NAME).get(), is("custom-value"));

        assertThat("Dynamic table should not be empty", dynamicTable.currentTableSize(), not(0));

        assertThat(dynamicTable.currentTableSize(), is(164));
        headerRecord = dynamicTable.get(Http2Headers.StaticHeader.MAX_INDEX + 1);
        assertThat(headerRecord.headerName(), is(CUSTOM_HEADER_NAME));
        assertThat(headerRecord.value(), is("custom-value"));
        headerRecord = dynamicTable.get(Http2Headers.StaticHeader.MAX_INDEX + 2);
        assertThat(headerRecord.headerName(), is(HeaderNames.CACHE_CONTROL));
        assertThat(headerRecord.value(), is("no-cache"));
        headerRecord = dynamicTable.get(Http2Headers.StaticHeader.MAX_INDEX + 3);
        assertThat(headerRecord.headerName(), is(Http2Headers.AUTHORITY_NAME));
        assertThat(headerRecord.value(), is("www.example.com"));
    }

    @Test
    void testC_4_toBytes() {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        WritableHeaders<?> headers = WritableHeaders.create();
        Http2Headers http2Headers = Http2Headers.create(headers);
        http2Headers.method(Method.GET);
        http2Headers.scheme("http");
        http2Headers.path("/");
        http2Headers.authority("www.example.com");

        Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();

        BufferData buffer = BufferData.growing(32);
        http2Headers.write(dynamicTable, huffman, buffer);

        byte[] expected = HexFormat.of().parseHex("8286 8441 8cf1 e3c2 e5f2 3a6b a0ab 90f4 ff".replace(" ", ""));
        byte[] actual = new byte[buffer.available()];
        buffer.read(actual);

        assertThat(actual, is(expected));
    }

    @Test
    void testLatin1HeaderValueRoundTrip() {
        assertHeaderValueRoundTrip("\u0080\u00ff");
        assertHeaderValueRoundTrip("a\u0080\u00ffb");
    }

    @Test
    void testRejectsNonLatin1ValueBeforeWritingOrIndexing() {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        BufferData buffer = BufferData.growing(32);
        Http2Headers http2Headers = Http2Headers.create(WritableHeaders.create()
                                                               .add(HeaderNames.CONTENT_TYPE, "text/plain")
                                                               .add(CUSTOM_HEADER_NAME, "\u0100"))
                .method(CUSTOM_METHOD)
                .scheme("https")
                .path("/");

        assertThrows(IllegalArgumentException.class,
                     () -> http2Headers.write(dynamicTable, Http2HuffmanEncoder.create(), buffer));
        assertThat(dynamicTable.currentTableSize(), is(0));
        assertThat(buffer.available(), is(0));
    }

    @Test
    void testRejectsNonLatin1ValueAfterPopulatedTableMutation() {
        DynamicTable outboundTable = DynamicTable.create(Http2Settings.create());
        DynamicTable inboundTable = DynamicTable.create(Http2Settings.create());
        Http2HuffmanEncoder encoder = Http2HuffmanEncoder.create();
        BufferData initialBlock = BufferData.growing(32);
        Http2Headers.create(WritableHeaders.create().add(CUSTOM_HEADER_NAME, "valid"))
                .status(Status.OK_200)
                .write(outboundTable, encoder, initialBlock);
        headers(HexFormat.of().formatHex(initialBlock.readBytes()), inboundTable);
        int tableSize = outboundTable.currentTableSize();
        HeaderRecord indexedHeader = outboundTable.get(Http2Headers.StaticHeader.MAX_INDEX + 1);

        BufferData rejectedBlock = BufferData.growing(32).write(42);
        Http2Headers rejected = Http2Headers.create(WritableHeaders.create()
                                                             .add(HeaderNames.CONTENT_TYPE, "text/plain")
                                                             .add(CUSTOM_HEADER_NAME, "\u0100"))
                .status(Status.OK_200);

        assertThrows(IllegalArgumentException.class,
                     () -> rejected.write(outboundTable, encoder, rejectedBlock));
        assertThat(outboundTable.currentTableSize(), is(tableSize));
        assertThat(outboundTable.get(Http2Headers.StaticHeader.MAX_INDEX + 1), is(indexedHeader));
        assertThat(rejectedBlock.available(), is(1));
        assertThat(rejectedBlock.get(0), is(42));

        BufferData nextBlock = BufferData.growing(32);
        Http2Headers.create(WritableHeaders.create().add(CUSTOM_HEADER_NAME, "valid"))
                .status(Status.OK_200)
                .write(outboundTable, encoder, nextBlock);
        Headers decoded = headers(HexFormat.of().formatHex(nextBlock.readBytes()), inboundTable).httpHeaders();

        assertThat(decoded.get(CUSTOM_HEADER_NAME).get(), is("valid"));
        assertThat(inboundTable.currentTableSize(), is(tableSize));
    }

    @Test
    void testRejectsNonLatin1ValueBeforeOversizedIndexing() throws InterruptedException {
        DynamicTable dynamicTable = DynamicTable.create(1);
        BufferData rejectedBlock = BufferData.growing(32);
        Http2Headers rejected = Http2Headers.create(WritableHeaders.create().add(CUSTOM_HEADER_NAME, "a\u0100"))
                .status(Status.OK_200);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread encoder = Thread.ofVirtual().start(() -> {
            try {
                rejected.write(dynamicTable, Http2HuffmanEncoder.create(), rejectedBlock);
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        boolean completed = encoder.join(Duration.ofSeconds(1));
        if (!completed) {
            encoder.interrupt();
        }

        assertThat("Header encoding did not complete", completed, is(true));
        assertThat(failure.get(), instanceOf(IllegalArgumentException.class));
        assertThat(dynamicTable.currentTableSize(), is(0));
        assertThat(rejectedBlock.available(), is(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"custom-\u0080", ":custom", ":bad\u0100"})
    void testRejectsInvalidHeaderNameBeforeWritingOrIndexing(String invalidName) {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        BufferData buffer = BufferData.growing(32);
        Http2Headers http2Headers = Http2Headers.create(WritableHeaders.create()
                                                               .add(HeaderNames.CONTENT_TYPE, "text/plain")
                                                               .add(HeaderNames.create(invalidName), "value"))
                .method(CUSTOM_METHOD)
                .scheme("https")
                .path("/");

        assertThrows(IllegalArgumentException.class,
                     () -> http2Headers.write(dynamicTable, Http2HuffmanEncoder.create(), buffer));
        assertThat(dynamicTable.currentTableSize(), is(0));
        assertThat(buffer.available(), is(0));
    }

    @Test
    void testRejectsPseudoHeaderAddedAfterCreation() {
        WritableHeaders<?> headers = WritableHeaders.create();
        Http2Headers http2Headers = Http2Headers.create(headers)
                .method(Method.GET)
                .scheme("https")
                .path("/")
                .authority("example.com");
        headers.add(Http2Headers.METHOD_NAME, Method.GET.text());
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        BufferData buffer = BufferData.growing(32);

        assertThrows(IllegalArgumentException.class,
                     () -> http2Headers.write(dynamicTable, Http2HuffmanEncoder.create(), buffer));
        assertThat(dynamicTable.currentTableSize(), is(0));
        assertThat(buffer.available(), is(0));
    }

    @Test
    void testFailedHeaderEncodingDoesNotPoisonNextHeaderBlock() {
        DynamicTable outboundTable = DynamicTable.create(Http2Settings.create());
        Http2HuffmanEncoder encoder = Http2HuffmanEncoder.create();
        Http2Headers rejected = Http2Headers.create(WritableHeaders.create()
                                                            .add(HeaderNames.HOST, "example.com")
                                                            .add(CUSTOM_HEADER_NAME, "invalid-\u0100")
                                                            .add(HeaderNames.CONTENT_TYPE, "text/plain"))
                .method(CUSTOM_METHOD)
                .scheme("https")
                .path("/");

        rejected.validateRequest();

        BufferData rejectedBlock = BufferData.growing(64);
        assertThrows(IllegalArgumentException.class,
                     () -> rejected.write(outboundTable, encoder, rejectedBlock));
        assertThat(outboundTable.currentTableSize(), is(0));
        assertThat(rejectedBlock.available(), is(0));

        BufferData nextBlock = BufferData.growing(64);
        Http2Headers.create(WritableHeaders.create()
                                    .add(HeaderNames.HOST, "example.com")
                                    .add(HeaderNames.CONTENT_TYPE, "text/plain"))
                .method(CUSTOM_METHOD)
                .scheme("https")
                .path("/")
                .write(outboundTable, encoder, nextBlock);

        DynamicTable inboundTable = DynamicTable.create(Http2Settings.create());
        Http2Headers decoded = headers(HexFormat.of().formatHex(nextBlock.readBytes()), inboundTable);

        assertThat(decoded.method(), is(CUSTOM_METHOD));
    }

    @Test
    void testRejectsNonAsciiLiteralHeaderName() {
        String hexEncoded = "40 01 80 01 61";
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());

        Http2Exception exception = assertThrows(Http2Exception.class, () -> headers(hexEncoded, dynamicTable));

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @Test
    void testRequestRejectsHostAuthorityMismatch() {
        String hexEncoded = requestHeaders("signed.example", "attacker.example");
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(hexEncoded, dynamicTable);

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
        assertThat(exception.requestTarget(), is(false));
    }

    @Test
    void testRequestRejectsEmptyPathAfterDecoding() {
        String hexEncoded = "82 86 " + literalWithIndexedName(4, "")
                + " " + literalWithIndexedName(1, "signed.example");
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(hexEncoded, dynamicTable);

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
        assertThat(exception.requestTarget(), is(true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"authority", "method", "path", "empty-path", "scheme", "status"})
    void testTrailersRejectPseudoHeaders(String pseudoHeader) {
        Http2Headers http2Headers = Http2Headers.create(WritableHeaders.create());
        switch (pseudoHeader) {
        case "authority" -> http2Headers.authority("www.example.com");
        case "method" -> http2Headers.method(Method.GET);
        case "path" -> http2Headers.path("/forbidden");
        case "empty-path" -> http2Headers.path("");
        case "scheme" -> http2Headers.scheme("https");
        case "status" -> http2Headers.status(Status.OK_200);
        default -> throw new AssertionError("Unexpected pseudo header: " + pseudoHeader);
        }

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateTrailers);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @Test
    void testTrailersRejectUnknownPseudoHeader() {
        WritableHeaders<?> trailers = WritableHeaders.create()
                .add(HeaderNames.create(":unknown"), "value");
        Http2Headers http2Headers = Http2Headers.create(trailers);

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateTrailers);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @Test
    void testRequestAcceptsOrdinaryConnect() {
        String hexEncoded = connectRequestHeaders("proxy.example:443", "proxy.example:443");
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(hexEncoded, dynamicTable);

        http2Headers.validateRequest();

        assertThat(http2Headers.method(), is(Method.CONNECT));
        assertThat(http2Headers.authority(), is("proxy.example:443"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"proxy.example\r\ninjected:443", "proxy.example\0injected:443", "admin@proxy.example:443"})
    void testRequestRejectsMalformedConnectAuthority(String authority) {
        Http2Headers http2Headers = Http2Headers.create(WritableHeaders.create())
                .method(Method.CONNECT)
                .authority(authority);

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @ParameterizedTest
    @CsvSource({
            "'[Vf.foo-bar]:443', '[Vf.foo-bar]:443'",
            "service+name:443, service+name:443",
            "service%2Dname:443, service%2Dname:443",
            "service%2Dname:443, service%2dname:443",
            "service-name:443, service%2Dname:443",
            "service%2Dname:443, service-name:443"
    })
    void testRequestAcceptsMatchingUriHostOnOrdinaryConnect(String authority, String host) {
        String hexEncoded = connectRequestHeaders(authority, host);
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(hexEncoded, dynamicTable);

        http2Headers.validateRequest();

        assertThat(http2Headers.authority(), is(authority));
    }

    @ParameterizedTest
    @CsvSource({
            "service+name:443, service%2Bname:443",
            "service%2Bname:443, service+name:443"
    })
    void testRequestRejectsReservedEncodingMismatchOnOrdinaryConnect(String authority, String host) {
        String hexEncoded = connectRequestHeaders(authority, host);
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(hexEncoded, dynamicTable);

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @Test
    void testRequestRejectsUnicodeCaseFoldedHostOnOrdinaryConnect() {
        String hexEncoded = literalWithIndexedName(2, "CONNECT")
                + " " + literalWithIndexedName(1, "service%2Di.example:443")
                + " " + literalWithNewNameUtf8("host", "service%2D\u0131.example:443");
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(hexEncoded, dynamicTable);

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @Test
    void testRequestRejectsConnectWithScheme() {
        Http2Headers http2Headers = Http2Headers.create(WritableHeaders.create())
                .method(Method.CONNECT)
                .scheme("https")
                .authority("proxy.example:443");

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @Test
    void testRequestRejectsConnectWithPath() {
        Http2Headers http2Headers = Http2Headers.create(WritableHeaders.create())
                .method(Method.CONNECT)
                .path("/")
                .authority("proxy.example:443");

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @Test
    void testRequestRejectsConnectWithHostOnly() {
        String hexEncoded = literalWithIndexedName(2, "CONNECT")
                + " " + literalWithNewName("host", "proxy.example:443");
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(hexEncoded, dynamicTable);

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @ParameterizedTest
    @ValueSource(strings = {"signed.example", "origin_1.example:8443"})
    void testRequestAcceptsMatchingHostAuthority(String authority) {
        String hexEncoded = requestHeaders(authority, authority);
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(hexEncoded, dynamicTable);

        http2Headers.validateRequest();

        assertThat(http2Headers.httpHeaders().get(HeaderNames.HOST).get(), is(authority));
    }

    @ParameterizedTest
    @CsvSource({
            "http, Signed.Example:80, signed.example",
            "https, api_1.example, api_1.example",
            "https, api_1.example:8443, API_1.EXAMPLE:8443",
            "https, api_1.example, api_1.example:443",
            "http, API_1.EXAMPLE:080, api_1.example",
            "https, api_1.example:, api_1.example:443",
            "https, api%5F1.example, api_1.example:443",
            "https, print%65r, printer:443",
            "https, printer%2e, PRINTER.:443",
            "https, printer., printer%2E:443",
            "https, api%5F1.example:65535, api_1.example:65535"
    })
    void testRequestAcceptsNormalizedHostAuthority(String scheme, String authority, String host) {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(requestHeaders(authority, host), dynamicTable).scheme(scheme);

        http2Headers.validateRequest();
        assertThat(http2Headers.authority(), is(authority));
        assertThat(http2Headers.httpHeaders().get(HeaderNames.HOST).get(), is(host));
    }

    @ParameterizedTest
    @CsvSource({
            "api_1.example, api_2.example",
            "api_1.example, api_1.example:80",
            "api_1.example:8443, api_1.example:443",
            "api_1.example, api_1.example:bad",
            "api_1.example, api_1.example::443",
            "api+1.example, api%2B1.example",
            "printer, printer.:443",
            "printer., printer:443",
            "print%65r, printer.:443",
            "printer%2E, printer:443",
            "printer, printer%2e:443",
            "api%5F1.example:65536, api_1.example:65536",
            "api_1.example:65536, api_1.example:65536"
    })
    void testRequestRejectsConflictingRegisteredName(String authority, String host) {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers request = headers(requestHeaders(authority, host), dynamicTable).scheme("https");

        Http2Exception exception = assertThrows(Http2Exception.class, request::validateRequest);
        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @ParameterizedTest
    @CsvSource({
            "http, example.org:, example.org:",
            "http, example.org:, example.org",
            "http, example.org, example.org:",
            "http, example.org:, example.org:80",
            "http, example.org:80, example.org:",
            "https, example.org:, example.org:443",
            "https, example.org:443, example.org:",
            "http, xn--9ca.example:, xn--9ca.example",
            "https, xn--9ca.example:, xn--9ca.example:443",
            "http, [::1]:, [::1]:",
            "http, [::1]:, [::1]",
            "http, [::1], [::1]:",
            "https, [::1]:, [::1]:443"
    })
    void testRequestAcceptsMatchingEmptyAuthorityPorts(String scheme, String authority, String host) {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(requestHeaders(authority, host), dynamicTable).scheme(scheme);

        http2Headers.validateRequest();

        assertThat(http2Headers.httpHeaders().get(HeaderNames.HOST).get(), is(host));
    }

    @ParameterizedTest
    @CsvSource({
            "http, example.org:, example.org:81",
            "http, example.org:81, example.org:",
            "https, example.org:, example.org:80",
            "http, example.org:, other.example:",
            "http, example.org:, example.org::",
            "http, example.org:80, example.org:80:",
            "http, [::1]:80, [::1]:80:",
            "http, [::1]:, [::1]:81"
    })
    void testRequestRejectsMismatchedEmptyAuthorityPorts(String scheme, String authority, String host) {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(requestHeaders(authority, host), dynamicTable).scheme(scheme);

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @ParameterizedTest
    @CsvSource({
            "http, xn--9ca.example:, é.example",
            "http, xn--9ca.example, é.example",
            "http, xn--9ca.example:80, é.example",
            "http, xn--9ca.example:, é.example:80",
            "https, xn--9ca.example:, é.example:443",
            "http, xn--9ca.example:, é.example:",
            "ftp, xn--9ca.example:, é.example"
    })
    void testRequestRejectsNonAsciiHostWithAuthority(String scheme, String authority, String host) {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(requestHeaders(authority, host), dynamicTable).scheme(scheme);

        assertThat(http2Headers.httpHeaders().get(HeaderNames.HOST).get(), is(host));
        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @ParameterizedTest
    @ValueSource(strings = {"signed.example", "signed.example:8080", "[2001:db8::1]", "[2001:db8::1]:8443", "[::1]:",
            "host_name.example", "%65xample.com", "[v1.address]", "signed.example:", "127.0.0.1:8080",
            "555.555.555.555:443", "%65xample.com:443", "signed.example:00080"})
    void testRequestAcceptsValidAuthority(String authority) {
        String hexEncoded = requestHeaders(authority);
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(hexEncoded, dynamicTable);

        http2Headers.validateRequest();

        assertThat(http2Headers.authority(), is(authority));
    }

    @ParameterizedTest
    @ValueSource(strings = {"victim.example\r\nx-injected", "victim.example\0x-injected",
            "admin@victim.example", "victim.example/path", "victim.example x", "victim.example:not-a-port",
            "[2001:db8::1]bad", ":443", "victim.example%:443", "victim.example%2:443", "victim.example:80:90",
            "victim.example:+80", "victim.example:-1", "victim.example\u0080:443",
            "victim.example:2147483648"})
    void testRequestRejectsInvalidAuthority(String authority) {
        String hexEncoded = requestHeaders(authority);
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(hexEncoded, dynamicTable);

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "0", "65536", "2147483647"})
    void testAuthorityOnlyRequestAcceptsPortBoundariesAndLeadingZeros(String port) {
        for (String prefix : new String[] {"", "0".repeat(4096)}) {
            String authority = "victim.example:" + prefix + port;
            Http2Headers headers = Http2Headers.create(WritableHeaders.create())
                    .method(Method.GET)
                    .scheme("http")
                    .path("/")
                    .authority(authority);

            headers.validateRequest();

            assertThat(headers.authority(), is(authority));
        }
    }

    @ParameterizedTest
    @CsvSource({"2147483647x, Port is not numeric", "2147483648x, Port is out of range",
            "2147483648, Port is out of range", "9223372036854775807, Port is out of range",
            "+1, Port is not numeric", "-1, Port is not numeric", "' 1', Port is not numeric",
            "'1 ', Port is not numeric", "\u0661, Port is not numeric", "\uff11, Port is not numeric"})
    void testAuthorityOnlyRequestPreservesPortFailureOrder(String port, String message) {
        for (String prefix : new String[] {"", "0".repeat(4096)}) {
            Http2Headers headers = Http2Headers.create(WritableHeaders.create())
                    .method(Method.GET)
                    .scheme("http")
                    .path("/")
                    .authority("victim.example:" + prefix + port);

            Http2Exception exception = assertThrows(Http2Exception.class, headers::validateRequest);

            assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
            assertThat(exception.getMessage(), is("Invalid :authority pseudo header"));
            assertThat(exception.getCause().getMessage(), is(message));
        }
    }

    @Test
    void testRequestRejectsNonLatinPortDigit() {
        Http2Headers headers = Http2Headers.create(WritableHeaders.create())
                .method(Method.GET)
                .scheme("http")
                .path("/")
                .authority("victim.example:\u0661");

        Http2Exception exception = assertThrows(Http2Exception.class, headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @ParameterizedTest
    @ValueSource(strings = {"anonymous@files.example", "user:password@files.example:21", "@files.example",
            "user%40name@files.example", "user!$&'()*+,;=:-._~@files.example", "user@[2001:db8::1]:21",
            "user@[v1.address]:21"})
    void testRequestAcceptsUserInfoForNonHttpScheme(String authority) {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(requestHeaders(authority), dynamicTable).scheme("ftp");

        http2Headers.validateRequest();

        assertThat(http2Headers.authority(), is(authority));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http", "https", "HTTP", "hTtPs"})
    void testRequestRejectsUserInfoForHttpSchemes(String scheme) {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(requestHeaders("anonymous@files.example"), dynamicTable).scheme(scheme);

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @ParameterizedTest
    @ValueSource(strings = {"user\r\ninjected@files.example", "user\0injected@files.example", "user name@files.example",
            "user/name@files.example", "user?name@files.example", "user#name@files.example", "user\\name@files.example",
            "user@name@files.example", "user%GG@files.example", "user%@files.example", "user@[::1]bad",
            "user@files.example:not-a-port", "user@files.example/path", "user@files.example\r\ninjected", "user@"})
    void testRequestRejectsMalformedAuthorityForNonHttpScheme(String authority) {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(requestHeaders(authority), dynamicTable).scheme("ftp");

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @Test
    void testRequestAcceptsLongUserInfoForNonHttpScheme() {
        String authority = "user".repeat(4096) + "@files.example";
        Http2Headers http2Headers = Http2Headers.create(WritableHeaders.create())
                .method(Method.GET)
                .scheme("ftp")
                .path("/")
                .authority(authority);

        http2Headers.validateRequest();

        assertThat(http2Headers.authority(), is(authority));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http", "https", "HTTP", "ftp", "custom+v1.2-transport"})
    void testRequestAcceptsValidScheme(String scheme) {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(requestHeaders("victim.example"), dynamicTable).scheme(scheme);

        http2Headers.validateRequest();

        assertThat(http2Headers.scheme(), is(scheme));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "1http", "+http", "http:", "http\r\ninjected", "http\0injected",
            "http injected", "http\t", "http\u007f", "http\u00e9", "\u00e9http"})
    void testRequestRejectsInvalidScheme(String scheme) {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(requestHeaders("victim.example"), dynamicTable).scheme(scheme);

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http\r\ninjected", "http\u00e9", "\u00e9http"})
    void testRequestRejectsMalformedSchemeWithUserInfo(String scheme) {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(requestHeaders("admin@victim.example"), dynamicTable)
                .scheme(scheme);

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @ParameterizedTest
    @ValueSource(strings = {"signed.example", "signed.example:", "signed.example:443", "[::1]:", "127.0.0.1:8080",
            "%65xample.com:443"})
    void testRequestAcceptsValidHostWithoutAuthority(String host) {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers("82 86 84 " + literalWithNewName("host", host), dynamicTable);

        http2Headers.validateRequest();

        assertThat(http2Headers.httpHeaders().get(HeaderNames.HOST).get(), is(host));
    }

    @ParameterizedTest
    @ValueSource(strings = {"victim.example\r\ninjected", "victim.example\0injected", "admin@victim.example",
            "victim.example/path", "victim.example:not-a-port", "[::1]bad"})
    void testRequestRejectsInvalidHostWithoutAuthority(String host) {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers("82 86 84 " + literalWithNewName("host", host), dynamicTable);

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @Test
    void testRequestRejectsMissingHostAndAuthority() {
        String hexEncoded = "82 86 84";
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(hexEncoded, dynamicTable);

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @Test
    void testRequestRejectsRepeatedHostWithAuthority() {
        String hexEncoded = requestHeaders("signed.example", "signed.example", "signed.example");
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(hexEncoded, dynamicTable);

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @Test
    void testRequestRejectsTransferEncoding() {
        WritableHeaders<?> headers = WritableHeaders.create()
                .add(HeaderNames.TRANSFER_ENCODING, "chunked");
        Http2Headers http2Headers = Http2Headers.create(headers);
        http2Headers.method(Method.GET);
        http2Headers.scheme("http");
        http2Headers.path("/");
        http2Headers.authority("signed.example");

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @Test
    void testRejectsHuffmanStringLengthLargerThanHeaderBlock() {
        String hexEncoded = "40 ff 81 c1 d7 2f";
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());

        Http2Exception exception = assertThrows(Http2Exception.class, () -> headers(hexEncoded, dynamicTable));

        assertThat(exception.code(), is(Http2ErrorCode.COMPRESSION));
    }

    @Test
    void testAcceptsExtendedPlainValueStringLength() {
        String value = "a".repeat(128);
        String hexEncoded = "40 " + lengthAndValue("custom-key") + " 7f 01 "
                + HexFormat.of().formatHex(value.getBytes(StandardCharsets.US_ASCII));
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Headers requestHeaders = headers(hexEncoded, dynamicTable).httpHeaders();

        assertThat(requestHeaders.get(CUSTOM_HEADER_NAME).get(), is(value));
    }

    @Test
    void testRejectsPlainValueStringLengthLargerThanHeaderBlock() {
        String hexEncoded = "41 7f 00";
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());

        Http2Exception exception = assertThrows(Http2Exception.class, () -> headers(hexEncoded, dynamicTable));

        assertThat(exception.code(), is(Http2ErrorCode.COMPRESSION));
    }

    @Test
    void testRejectsOverflowingStringLength() {
        String hexEncoded = "40 7f 80 80 80 80 80 01 " + "61 ".repeat(127);
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());

        Http2Exception exception = assertThrows(Http2Exception.class, () -> headers(hexEncoded, dynamicTable));

        assertThat(exception.code(), is(Http2ErrorCode.COMPRESSION));
    }

    @Test
    void testRejectsPositivelyWrappedStringLength() {
        String hexEncoded = "40 7f 80 80 80 80 10 " + "61 ".repeat(127) + "00";
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());

        Http2Exception exception = assertThrows(Http2Exception.class, () -> headers(hexEncoded, dynamicTable));

        assertThat(exception.code(), is(Http2ErrorCode.COMPRESSION));
    }

    @Test
    void testRejectsOverflowingIndexedHeader() {
        String hexEncoded = "ff ff ff ff ff 08";
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());

        Http2Exception exception = assertThrows(Http2Exception.class, () -> headers(hexEncoded, dynamicTable));

        assertThat(exception.code(), is(Http2ErrorCode.COMPRESSION));
    }

    @Test
    void testRejectsTruncatedIndexedHeader() {
        String hexEncoded = "ff 80";
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());

        Http2Exception exception = assertThrows(Http2Exception.class, () -> headers(hexEncoded, dynamicTable));

        assertThat(exception.code(), is(Http2ErrorCode.COMPRESSION));
    }

    @Test
    void testRejectsTooLongIndexedHeader() {
        String hexEncoded = "ff 80 80 80 80 80 00";
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());

        Http2Exception exception = assertThrows(Http2Exception.class, () -> headers(hexEncoded, dynamicTable));

        assertThat(exception.code(), is(Http2ErrorCode.COMPRESSION));
    }

    @Test
    void testRejectsTruncatedStringLength() {
        String hexEncoded = "40 ff";
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());

        Http2Exception exception = assertThrows(Http2Exception.class, () -> headers(hexEncoded, dynamicTable));

        assertThat(exception.code(), is(Http2ErrorCode.COMPRESSION));
    }

    /*
    https://www.rfc-editor.org/rfc/rfc7541.html#appendix-C.4
    */
    @Test
    void testC_4() {
        // 4.1
        String hexEncoded = "8286 8441 8cf1 e3c2 e5f2 3a6b a0ab 90f4 ff";
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(hexEncoded, dynamicTable);

        assertThat(http2Headers.method(), is(Method.GET));
        assertThat(http2Headers.scheme(), is("http"));
        assertThat(http2Headers.path(), is("/"));
        assertThat(http2Headers.authority(), is("www.example.com"));

        assertThat("Dynamic table should not be empty", dynamicTable.currentTableSize(), not(0));

        assertThat(dynamicTable.currentTableSize(), is(57));
        HeaderRecord headerRecord = dynamicTable.get(Http2Headers.StaticHeader.MAX_INDEX + 1);
        assertThat(headerRecord.headerName(), is(Http2Headers.AUTHORITY_NAME));
        assertThat(headerRecord.value(), is("www.example.com"));

        // 3.2
        hexEncoded = "8286 84be 5886 a8eb 1064 9cbf";
        http2Headers = headers(hexEncoded, dynamicTable);
        Headers requestHeaders = http2Headers.httpHeaders();

        assertThat(http2Headers.method(), is(Method.GET));
        assertThat(http2Headers.scheme(), is("http"));
        assertThat(http2Headers.path(), is("/"));
        assertThat(http2Headers.authority(), is("www.example.com"));
        assertThat(requestHeaders.get(HeaderNames.create("cache-control")).get(), is("no-cache"));

        assertThat("Dynamic table should not be empty", dynamicTable.currentTableSize(), not(0));

        assertThat(dynamicTable.currentTableSize(), is(110));
        headerRecord = dynamicTable.get(Http2Headers.StaticHeader.MAX_INDEX + 1);
        assertThat(headerRecord.headerName(), is(HeaderNames.CACHE_CONTROL));
        assertThat(headerRecord.value(), is("no-cache"));
        headerRecord = dynamicTable.get(Http2Headers.StaticHeader.MAX_INDEX + 2);
        assertThat(headerRecord.headerName(), is(Http2Headers.AUTHORITY_NAME));
        assertThat(headerRecord.value(), is("www.example.com"));

        // 3.3
        hexEncoded = "8287 85bf 4088 25a8 49e9 5ba9 7d7f 8925 a849 e95b b8e8 b4bf";
        http2Headers = headers(hexEncoded, dynamicTable);
        requestHeaders = http2Headers.httpHeaders();

        assertThat(http2Headers.method(), is(Method.GET));
        assertThat(http2Headers.scheme(), is("https"));
        assertThat(http2Headers.path(), is("/index.html"));
        assertThat(http2Headers.authority(), is("www.example.com"));
        assertThat(requestHeaders.get(CUSTOM_HEADER_NAME).get(), is("custom-value"));

        assertThat("Dynamic table should not be empty", dynamicTable.currentTableSize(), not(0));

        assertThat(dynamicTable.currentTableSize(), is(164));
        headerRecord = dynamicTable.get(Http2Headers.StaticHeader.MAX_INDEX + 1);
        assertThat(headerRecord.headerName(), is(CUSTOM_HEADER_NAME));
        assertThat(headerRecord.value(), is("custom-value"));
        headerRecord = dynamicTable.get(Http2Headers.StaticHeader.MAX_INDEX + 2);
        assertThat(headerRecord.headerName(), is(HeaderNames.CACHE_CONTROL));
        assertThat(headerRecord.value(), is("no-cache"));
        headerRecord = dynamicTable.get(Http2Headers.StaticHeader.MAX_INDEX + 3);
        assertThat(headerRecord.headerName(), is(Http2Headers.AUTHORITY_NAME));
        assertThat(headerRecord.value(), is("www.example.com"));
    }

    @Test
    void testStaticRangeHeaderName() {
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Headers requestHeaders = headers("b2", dynamicTable).httpHeaders();

        assertThat(requestHeaders.contains(HeaderNames.RANGE), is(true));
        assertThat(requestHeaders.contains(HeaderNames.CONTENT_LOCATION), is(false));
    }

    @Test
    void validatesRegularHostMatchesAuthority() {
        String hexEncoded = requestHeaders("api.example.com", "Api.Example.COM");
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(hexEncoded, dynamicTable);

        http2Headers.validateRequest();
    }

    @Test
    void rejectsRegularHostDifferentFromAuthority() {
        String hexEncoded = requestHeaders("api.example.com", "admin.example.com");
        DynamicTable dynamicTable = DynamicTable.create(Http2Settings.create());
        Http2Headers http2Headers = headers(hexEncoded, dynamicTable);

        Http2Exception exception = assertThrows(Http2Exception.class, http2Headers::validateRequest);

        assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
    }

    private static String connectRequestHeaders(String authority, String... hostValues) {
        StringBuilder headers = new StringBuilder(literalWithIndexedName(2, "CONNECT"));
        headers.append(' ')
                .append(literalWithIndexedName(1, authority));
        for (String hostValue : hostValues) {
            headers.append(' ')
                    .append(literalWithNewName("host", hostValue));
        }
        return headers.toString();
    }

    private static void assertPseudoHeader(Http2Headers headers, String name, String value) {
        switch (name) {
        case ":method" -> assertThat(headers.method().text(), is(value));
        case ":scheme" -> assertThat(headers.scheme(), is(value));
        case ":authority" -> assertThat(headers.authority(), is(value));
        case ":path" -> assertThat(headers.path(), is(value));
        case ":status" -> assertThat(headers.status().codeText(), is(value));
        default -> throw new AssertionError("Unexpected pseudo header: " + name);
        }
    }

    private Http2Headers headers(String hexEncoded, DynamicTable dynamicTable) {
        BufferData data = data(hexEncoded);
        Http2FrameHeader header = Http2FrameHeader.create(data.available(),
                                                          Http2FrameTypes.HEADERS,
                                                          Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                                          1);

        Http2Stream stream = Mockito.mock(Http2Stream.class);

        return Http2Headers.create(stream,
                                   dynamicTable,
                                   Http2HuffmanDecoder.create(),
                                   new Http2FrameData(header, data));
    }

    private void assertHeaderValueRoundTrip(String value) {
        DynamicTable outboundTable = DynamicTable.create(Http2Settings.create());
        BufferData buffer = BufferData.growing(32);
        Http2Headers outbound = Http2Headers.create(WritableHeaders.create().add(CUSTOM_HEADER_NAME, value));
        outbound.write(outboundTable, Http2HuffmanEncoder.create(), buffer);

        String encoded = HexFormat.of().formatHex(buffer.readBytes());
        DynamicTable inboundTable = DynamicTable.create(Http2Settings.create());
        Headers decoded = headers(encoded, inboundTable).httpHeaders();

        assertThat(decoded.get(CUSTOM_HEADER_NAME).get(), is(value));
    }

    private static String requestHeaders(String authority, String... hostValues) {
        StringBuilder headers = new StringBuilder("82 86 84 ");
        headers.append(literalWithIndexedName(1, authority));
        for (String hostValue : hostValues) {
            headers.append(' ')
                    .append(literalWithNewName("host", hostValue));
        }
        return headers.toString();
    }

    private static String literalWithIndexedName(int index, String value) {
        return "4" + index + " " + lengthAndValue(value);
    }

    private static String literalWithNewName(String name, String value) {
        return "40 " + lengthAndValue(name) + " " + lengthAndValue(value);
    }

    private static String literalWithNewNameUtf8(String name, String value) {
        return "40 " + lengthAndValue(name) + " " + lengthAndValueUtf8(value);
    }

    private static String lengthAndValueUtf8(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        return String.format("%02x %s", bytes.length, HexFormat.of().formatHex(bytes));
    }

    private static String lengthAndValue(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.ISO_8859_1);
        return String.format("%02x %s", bytes.length, HexFormat.of().formatHex(bytes));
    }
}
