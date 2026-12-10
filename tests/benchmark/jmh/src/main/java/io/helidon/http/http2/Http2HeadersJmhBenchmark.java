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

package io.helidon.http.http2;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.uri.UriValidator;
import io.helidon.http.WritableHeaders;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

/**
 * Pre-encoded HPACK decoding and validation. Each decode includes allocations performed by decoding and validation;
 * encoding, TCP, TLS, routing, connection locks and the complete stream lifecycle are excluded.
 */
public class Http2HeadersJmhBenchmark {
    @Benchmark
    public Http2Headers decodeRequest(RequestState state) {
        Http2Headers headers = state.fixture.decode();
        headers.validateRequest();
        return headers;
    }

    @Benchmark
    public Http2Headers decodeResponse(ResponseState state) {
        Http2Headers headers = state.fixture.decode();
        headers.validateResponse();
        return headers;
    }

    @Benchmark
    public Http2Headers decodeRequestTrailers(RequestTrailerState state) {
        Http2Headers headers = state.fixture.decode();
        headers.method();
        headers.validateTrailers();
        return headers;
    }

    @Benchmark
    public Http2Headers decodeResponseTrailers(ResponseTrailerState state) {
        Http2Headers headers = state.fixture.decode();
        headers.validateTrailers();
        return headers;
    }

    @Benchmark
    public String validateScheme(SchemeState state) {
        UriValidator.validateScheme(state.scheme);
        return state.scheme;
    }

    @Benchmark
    public Http2Headers decodeLiteralRequest(LiteralState state) {
        Http2Headers headers = state.fixture.decode();
        headers.validateRequest();
        return headers;
    }

    private static void verifyRequest(Http2Headers headers, String scheme) {
        headers.validateRequest();
        if (!scheme.equals(headers.scheme()) || !"GET".equals(headers.method().text())
                || !"/".equals(headers.path()) || !"example.com".equals(headers.authority())) {
            throw new IllegalStateException("Unexpected request headers");
        }
    }

    private static String indexedLiteral(String name, String value) {
        return "40" + literalString(name) + literalString(value);
    }

    private static String literalString(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
        return HexFormat.of().toHexDigits((byte) bytes.length) + HexFormat.of().formatHex(bytes);
    }

    @State(Scope.Thread)
    public static class RequestState {
        @Param({"http", "https", "Custom9+-.Scheme"})
        public String scheme;
        private Fixture fixture;

        @Setup
        public void setup() {
            String schemeField = switch (scheme) {
            case "http" -> "86";
            case "https" -> "87";
            case "Custom9+-.Scheme" -> "0610437573746f6d392b2d2e536368656d65";
            default -> throw new IllegalArgumentException(scheme);
            };
            fixture = new Fixture("82" + schemeField + "84010b6578616d706c652e636f6d");
            verifyRequest(fixture.decode(), scheme);
        }
    }

    @State(Scope.Thread)
    public static class ResponseState {
        @Param({"200", "299"})
        public String status;
        private Fixture fixture;

        @Setup
        public void setup() {
            fixture = new Fixture(switch (status) {
            case "200" -> "88";
            case "299" -> "0803323939";
            default -> throw new IllegalArgumentException(status);
            });
            Http2Headers headers = fixture.decode();
            headers.validateResponse();
            if (!status.equals(headers.status().codeText())) {
                throw new IllegalStateException("Unexpected response status");
            }
        }
    }

    @State(Scope.Thread)
    public static class SchemeState {
        @Param({"http", "https", "Custom9+-.Scheme"})
        public String scheme;
    }

    @State(Scope.Thread)
    public static class LiteralState {
        @Param({"raw", "huffman"})
        public String nameEncoding;
        private Fixture fixture;

        @Setup
        public void setup() {
            String name = switch (nameEncoding) {
            case "raw" -> "073a736368656d65";
            case "huffman" -> "85b8824e5a4b";
            default -> throw new IllegalArgumentException(nameEncoding);
            };
            fixture = new Fixture("8200" + name + "05687474707384010b6578616d706c652e636f6d");
            verifyRequest(fixture.decode(), "https");
        }
    }

    @State(Scope.Thread)
    public static class RequestTrailerState {
        private Fixture fixture;

        @Setup
        public void setup() {
            fixture = new Fixture("bfbe", true);
            fixture.prime(indexedLiteral("x-checksum", "abc") + indexedLiteral("x-count", "2"));
        }
    }

    @State(Scope.Thread)
    public static class ResponseTrailerState {
        @Param({"status", "metadata"})
        public String fields;
        private Fixture fixture;

        @Setup
        public void setup() {
            switch (fields) {
            case "status" -> {
                fixture = new Fixture("be", true);
                fixture.prime(indexedLiteral("grpc-status", "0"));
            }
            case "metadata" -> {
                fixture = new Fixture("c0bfbe", true);
                fixture.prime(indexedLiteral("grpc-status", "0")
                                      + indexedLiteral("grpc-message", "ok")
                                      + indexedLiteral("x-trace-id", "abc"));
            }
            default -> throw new IllegalArgumentException(fields);
            }
        }
    }

    private static class Fixture {
        private final Http2Headers.DynamicTable table = Http2Headers.DynamicTable.create(4096);
        private final Http2HuffmanDecoder huffman = Http2HuffmanDecoder.create();
        private final Http2Headers basis = Http2Headers.create(WritableHeaders.create());
        private final BufferData data;
        private final Http2FrameData[] frames;

        private Fixture(String hex) {
            this(hex, false);
        }

        private Fixture(String hex, boolean trailer) {
            data = BufferData.create(HexFormat.of().parseHex(hex));
            int flags = Http2Flag.END_OF_HEADERS | (trailer ? Http2Flag.END_OF_STREAM : 0);
            Http2FrameHeader header = Http2FrameHeader.create(data.available(),
                                                             Http2FrameTypes.HEADERS,
                                                             Http2Flag.HeaderFlags.create(flags),
                                                             1);
            frames = new Http2FrameData[] {new Http2FrameData(header, data)};
        }

        private void prime(String hex) {
            BufferData primeData = BufferData.create(HexFormat.of().parseHex(hex));
            Http2FrameHeader header = Http2FrameHeader.create(primeData.available(),
                                                             Http2FrameTypes.HEADERS,
                                                             Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                                             1);
            Http2Headers.create(null, table, huffman, basis, new Http2FrameData(header, primeData));
        }

        private Http2Headers decode() {
            data.rewind();
            return Http2Headers.create(null, table, huffman, basis, frames);
        }
    }
}
