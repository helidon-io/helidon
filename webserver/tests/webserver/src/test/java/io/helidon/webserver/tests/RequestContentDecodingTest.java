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

package io.helidon.webserver.tests;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.stream.Stream;

import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.Status;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.encoding.deflate.DeflateEncoding;
import io.helidon.http.encoding.gzip.GzipEncoding;
import io.helidon.webclient.http1.Http1Client;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http.HttpRules;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static io.helidon.common.testing.http.junit5.HttpHeaderMatcher.hasHeader;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.startsWith;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.lessThan;

@ServerTest
class RequestContentDecodingTest {
    private static final String PAYLOAD = "hello";
    private static final byte[] GZIP = HexFormat.of().parseHex("1f8b0800000000000003cb48cdc9c9070086a6103605000000");
    private static final byte[] DEFLATE = HexFormat.of().parseHex("789ccb48cdc9c90700062c0215");

    private final Http1Client client;
    private final int port;

    RequestContentDecodingTest(Http1Client client, WebServer server) {
        this.client = client;
        this.port = server.port();
    }

    @SetUpServer
    static void server(WebServerConfig.Builder server) {
        server.contentEncoding(ContentEncodingContext.builder()
                .addContentEncoding(GzipEncoding.create())
                .addContentEncoding(DeflateEncoding.create())
                .build());
    }

    @SetUpRoute
    static void routing(HttpRules rules) {
        rules.post("/as-string", (req, res) -> res.send(req.content().as(String.class)))
                .post("/as-bytes", (req, res) -> res.send(req.content().as(byte[].class)))
                .post("/buffer", (req, res) -> {
                    req.content().buffer();
                    res.send(req.content().as(String.class));
                })
                .post("/stream", (req, res) -> {
                    try (InputStream stream = req.content().inputStream()) {
                        res.send(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                })
                .post("/application-io", (req, res) -> {
                    req.content().as(String.class);
                    throw new UncheckedIOException(new IOException("Outbound client failure"));
                })
                .post("/application-error", (req, res) -> {
                    req.content().as(String.class);
                    throw new IllegalStateException("Application failure");
                });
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
            assertThat(response.headers(), hasHeader(HeaderValues.CONNECTION_CLOSE));
            assertThat(response.as(String.class), is("Invalid request content encoding"));
        }
        assertHealthy();
    }

    @Test
    void unsupportedEncoding() {
        try (var response = client.post("/as-string")
                .header(HeaderNames.CONTENT_ENCODING, "unsupported-coding")
                .submit(PAYLOAD)) {
            assertThat(response.status(), is(Status.BAD_REQUEST_400));
        }
        assertHealthy();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/application-io", "/application-error"})
    void genuineApplicationFailure(String path) {
        try (var response = client.post(path).header(HeaderNames.CONTENT_ENCODING, "gzip").submit(GZIP)) {
            assertThat(response.status(), is(Status.INTERNAL_SERVER_ERROR_500));
        }
        assertHealthy();
    }

    @Test
    void repeatedFailuresLeaveServerUsable() {
        for (int i = 0; i < 32; i++) {
            try (var response = client.post("/as-string")
                    .header(HeaderNames.CONTENT_ENCODING, "gzip")
                    .submit(new byte[] {1, 2, 3, 4})) {
                assertThat("malformed request " + i, response.status(), is(Status.BAD_REQUEST_400));
                assertThat(response.headers(), hasHeader(HeaderValues.CONNECTION_CLOSE));
                assertThat(response.as(String.class), is("Invalid request content encoding"));
            }
            assertHealthy();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"length", "chunked"})
    void malformedRequestClosesBeforePipelinedRequest(String framing) throws IOException {
        var requests = new ByteArrayOutputStream();
        String framingHeader = framing.equals("length") ? "Content-Length: 4\r\n" : "Transfer-Encoding: chunked\r\n";
        requests.write(("POST /as-string HTTP/1.1\r\nHost: localhost\r\nContent-Encoding: gzip\r\n"
                + framingHeader + "\r\n").getBytes(StandardCharsets.US_ASCII));
        if (framing.equals("chunked")) {
            requests.write("4\r\n".getBytes(StandardCharsets.US_ASCII));
        }
        requests.write(new byte[] {1, 2, 3, 4});
        if (framing.equals("chunked")) {
            requests.write("\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        }
        requests.write(("POST /as-string HTTP/1.1\r\nHost: localhost\r\nContent-Length: 5\r\n\r\nhello")
                .getBytes(StandardCharsets.US_ASCII));

        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", port), 10000);
            socket.setSoTimeout(10000);
            socket.getOutputStream().write(requests.toByteArray());
            socket.getOutputStream().flush();
            var responseBytes = new ByteArrayOutputStream();
            try {
                int next;
                while (responseBytes.size() < 16384 && (next = socket.getInputStream().read()) != -1) {
                    responseBytes.write(next);
                }
            } catch (SocketException ignored) {
                // Closing with unread pipelined bytes can reset the peer on some platforms.
            }
            assertThat(framing + " response remained bounded", responseBytes.size(), lessThan(16384));
            String response = responseBytes.toString(StandardCharsets.US_ASCII);
            assertThat(framing + " status", response, startsWith("HTTP/1.1 400"));
            assertThat(framing + " unexpected pipelined response", response.indexOf("HTTP/1.1", 1), is(-1));
        }
        assertHealthy();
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
}
