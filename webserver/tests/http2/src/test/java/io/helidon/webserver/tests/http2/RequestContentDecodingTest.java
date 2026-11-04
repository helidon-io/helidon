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

package io.helidon.webserver.tests.http2;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.stream.Stream;

import io.helidon.http.HeaderNames;
import io.helidon.http.Status;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.encoding.deflate.DeflateEncoding;
import io.helidon.http.encoding.gzip.GzipEncoding;
import io.helidon.webclient.http2.Http2Client;
import io.helidon.webclient.http2.Http2ClientProtocolConfig;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http2.Http2Config;
import io.helidon.webserver.http2.Http2Route;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static io.helidon.http.Method.GET;
import static io.helidon.http.Method.POST;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

@ServerTest
class RequestContentDecodingTest {
    private static final String PAYLOAD = "hello";
    private static final byte[] GZIP = HexFormat.of().parseHex("1f8b0800000000000003cb48cdc9c9070086a6103605000000");
    private static final byte[] DEFLATE = HexFormat.of().parseHex("789ccb48cdc9c90700062c0215");

    private final Http2Client client;

    RequestContentDecodingTest(WebServer server) {
        this.client = Http2Client.builder()
                .baseUri(URI.create("http://localhost:" + server.port()))
                .protocolConfig(Http2ClientProtocolConfig.builder().priorKnowledge(true).build())
                .shareConnectionCache(false)
                .build();
    }

    @SetUpServer
    static void server(WebServerConfig.Builder server) {
        server.contentEncoding(ContentEncodingContext.builder()
                .addContentEncoding(GzipEncoding.create())
                .addContentEncoding(DeflateEncoding.create())
                .build())
                .addProtocol(Http2Config.create());
    }

    @SetUpRoute
    static void routing(HttpRouting.Builder rules) {
        rules.route(Http2Route.route(POST, "/as-string", (req, res) -> res.send(req.content().as(String.class))))
                .route(Http2Route.route(POST, "/as-bytes", (req, res) -> res.send(req.content().as(byte[].class))))
                .route(Http2Route.route(POST, "/buffer", (req, res) -> {
                    req.content().buffer();
                    res.send(req.content().as(String.class));
                }))
                .route(Http2Route.route(POST, "/stream", (req, res) -> {
                    try (InputStream stream = req.content().inputStream()) {
                        res.send(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }))
                .route(Http2Route.route(POST, "/application-io", (req, res) -> {
                    req.content().as(String.class);
                    throw new UncheckedIOException(new IOException("Outbound client failure"));
                }))
                .route(Http2Route.route(POST, "/application-error", (req, res) -> {
                    req.content().as(String.class);
                    throw new IllegalStateException("Application failure");
                }))
                .route(Http2Route.route(GET, "/peer-port", (req, res) -> res.send(String.valueOf(req.remotePeer().port()))));
    }

    static Stream<Arguments> validRequests() {
        return paths().flatMap(path -> Stream.of(
                Arguments.of(path, "identity", PAYLOAD.getBytes(StandardCharsets.UTF_8)),
                Arguments.of(path, "gzip", GZIP),
                Arguments.of(path, "deflate", DEFLATE)));
    }

    static Stream<Arguments> malformedRequests() {
        byte[] corruptGzip = GZIP.clone();
        corruptGzip[corruptGzip.length - 8] ^= 1;
        byte[] corruptDeflate = DEFLATE.clone();
        corruptDeflate[corruptDeflate.length - 1] ^= 1;
        return paths().flatMap(path -> Stream.of(
                Arguments.of(path, "gzip", "invalid header", new byte[] {1, 2, 3, 4}),
                Arguments.of(path, "gzip", "invalid CRC", corruptGzip),
                Arguments.of(path, "gzip", "truncated trailer", Arrays.copyOf(GZIP, GZIP.length - 4)),
                Arguments.of(path, "deflate", "invalid header", new byte[] {1, 2, 3, 4}),
                Arguments.of(path, "deflate", "invalid checksum", corruptDeflate),
                Arguments.of(path, "deflate", "truncated trailer", Arrays.copyOf(DEFLATE, DEFLATE.length - 2))));
    }

    @AfterEach
    void cleanup() {
        client.closeResource();
    }

    @ParameterizedTest
    @MethodSource("validRequests")
    void validRequest(String path, String encoding, byte[] payload) {
        try (var response = client.post(path).header(HeaderNames.CONTENT_ENCODING, encoding).submit(payload)) {
            assertThat(path + " " + encoding, response.status(), is(Status.OK_200));
            assertThat(response.as(String.class), is(PAYLOAD));
        }
    }

    @ParameterizedTest(name = "{0} {1} {2}")
    @MethodSource("malformedRequests")
    void malformedRequest(String path, String encoding, String failure, byte[] payload) {
        try (var response = client.post(path).header(HeaderNames.CONTENT_ENCODING, encoding).submit(payload)) {
            assertThat(path + " " + encoding + " " + failure, response.status(), is(Status.BAD_REQUEST_400));
            assertThat(response.as(String.class), is("Invalid request content encoding"));
        }
        assertHealthy();
    }

    @Test
    void preservesUnsupportedEncodingStatus() {
        try (var response = client.post("/as-string")
                .header(HeaderNames.CONTENT_ENCODING, "unsupported-coding")
                .submit(PAYLOAD)) {
            assertThat(response.status(), is(Status.UNSUPPORTED_MEDIA_TYPE_415));
        }
        assertHealthy();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/application-io", "/application-error"})
    void genuineApplicationFailure(String path) {
        try (var response = client.post(path).header(HeaderNames.CONTENT_ENCODING, "gzip").submit(GZIP)) {
            assertThat(response.status(), is(Status.INTERNAL_SERVER_ERROR_500));
            response.as(byte[].class);
        }
        assertHealthy();
    }

    @Test
    void repeatedFailuresLeaveConnectionUsable() {
        String originalPeerPort = peerPort();
        for (int i = 0; i < 32; i++) {
            try (var response = client.post("/as-string")
                    .header(HeaderNames.CONTENT_ENCODING, "gzip")
                    .submit(new byte[] {1, 2, 3, 4})) {
                assertThat("malformed request " + i, response.status(), is(Status.BAD_REQUEST_400));
                assertThat(response.as(String.class), is("Invalid request content encoding"));
            }
            assertHealthy();
        }
        assertThat(peerPort(), is(originalPeerPort));
    }

    private static Stream<String> paths() {
        return Stream.of("/as-string", "/as-bytes", "/stream", "/buffer");
    }

    private void assertHealthy() {
        try (var response = client.post("/as-string").submit(PAYLOAD)) {
            assertThat(response.status(), is(Status.OK_200));
            assertThat(response.as(String.class), is(PAYLOAD));
        }
    }

    private String peerPort() {
        try (var response = client.get("/peer-port").request()) {
            assertThat(response.status(), is(Status.OK_200));
            return response.as(String.class);
        }
    }
}
