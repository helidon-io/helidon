/*
 * Copyright (c) 2023, 2026 Oracle and/or its affiliates.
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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import io.helidon.common.Size;
import io.helidon.common.buffers.BufferData;
import io.helidon.http.Header;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.FlowControl;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2Ping;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.http.http2.Http2Setting;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2WindowUpdate;
import io.helidon.http.http2.WindowSize;
import io.helidon.webclient.api.ClientResponseTyped;
import io.helidon.webclient.http2.Http2Client;
import io.helidon.webclient.http2.Http2ClientProtocolConfig;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http1.Http1Config;
import io.helidon.webserver.http1.Http1ConnectionSelector;
import io.helidon.webserver.http2.Http2Config;
import io.helidon.webserver.http2.Http2ConnectionSelector;
import io.helidon.webserver.http2.Http2Route;
import io.helidon.webserver.http2.Http2Upgrader;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;
import io.helidon.webserver.testing.junit5.Socket;
import io.helidon.webserver.testing.junit5.http2.Http2TestClient;
import io.helidon.webserver.testing.junit5.http2.Http2TestConnection;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static io.helidon.common.testing.http.junit5.HttpHeaderMatcher.hasHeader;
import static io.helidon.http.Method.GET;
import static io.helidon.http.Method.POST;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;

@ServerTest
public class HeadersServerTest {

    private static final String SMALL_MAX_HEADERS_SOCKET = "small-max-headers";
    private static final String SMALL_MAX_HEADER_FIELD_COUNT_SOCKET = "small-max-header-field-count";
    private static final String LARGE_ENTITY_BUFFER_SOCKET = "large-entity-buffer";
    private static final String FLOW_CONTROL_TIMEOUT_SOCKET = "flow-control-timeout";
    private static final String FLOW_CONTROL_PROGRESS_SOCKET = "flow-control-progress";
    private static final String EARLY_RESPONSE_SOCKET = "early-response";
    private static final int SMALL_MAX_HEADERS_SIZE = 100;
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final Duration FLOW_CONTROL_TIMEOUT = Duration.ofMillis(300);
    private static final Duration FLOW_CONTROL_PROGRESS_TIMEOUT = Duration.ofDays(1);
    private static final String DATA = "Helidon!!!".repeat(10);
    private static final byte[] FLOW_CONTROL_PROGRESS_DATA = new byte[3 * WindowSize.DEFAULT_MAX_FRAME_SIZE];
    private static final Header TEST_TRAILER_HEADER = HeaderValues.create("test-trailer", "trailer-value");
    private static final Header STREAM_RESULT_OK = HeaderValues.create("stream-result", "OK");
    private static final Header INVALID_RESPONSE_HEADER = HeaderValues.create("valid-header-name", "Header\u001fValue");
    private static final Map<String, AtomicReference<Thread>> FLOW_CONTROL_WORKERS = new ConcurrentHashMap<>();
    private final Http2Client client;
    private final Http2Client responseValidationDisabledClient;

    HeadersServerTest(WebServer server) {
        client = Http2Client.builder()
                .baseUri("http://localhost:" + server.port())
                .protocolConfig(Http2ClientProtocolConfig.builder().priorKnowledge(true).build())
                .build();
        responseValidationDisabledClient = Http2Client.builder()
                .baseUri("http://localhost:" + server.port("response-validation-disabled"))
                .protocolConfig(Http2ClientProtocolConfig.builder()
                                        .priorKnowledge(true)
                                        .validateResponseHeaders(false)
                                        .build())
                .build();
    }

    @SetUpServer
    static void setUpServer(WebServerConfig.Builder serverBuilder) {
        Http2Config http2Config = Http2Config.builder()
                .sendErrorDetails(true)
                .maxHeadersSize(128_000)
                .maxHeaderListSize(128_000)
                .build();
        Http2Config responseValidationDisabledConfig = Http2Config.builder()
                .sendErrorDetails(true)
                .maxHeadersSize(128_000)
                .maxHeaderListSize(128_000)
                .validateResponseHeaders(false)
                .build();
        Http2Config smallMaxHeadersConfig = Http2Config.builder()
                .sendErrorDetails(true)
                .maxHeadersSize(SMALL_MAX_HEADERS_SIZE)
                .maxHeaderListSize(128_000)
                .build();
        Http2Config smallMaxHeaderFieldCountConfig = Http2Config.builder()
                .sendErrorDetails(true)
                .maxHeadersSize(128_000)
                .maxHeaderListSize(128_000)
                .maxHeaderFieldCount(4)
                .build();
        Http2Config largeEntityBufferConfig = Http2Config.builder()
                .sendErrorDetails(true)
                .maxHeadersSize(16_384)
                .maxHeaderListSize(128_000)
                .maxBufferedEntitySize(Size.create(Long.MAX_VALUE))
                .build();
        Http2Config flowControlTimeoutConfig = Http2Config.builder()
                .sendErrorDetails(true)
                .maxHeadersSize(128_000)
                .maxHeaderListSize(128_000)
                .flowControlTimeout(FLOW_CONTROL_TIMEOUT)
                .build();
        Http2Config flowControlProgressConfig = Http2Config.builder()
                .sendErrorDetails(true)
                .flowControlTimeout(FLOW_CONTROL_PROGRESS_TIMEOUT)
                .build();
        Http2Config earlyResponseConfig = Http2Config.builder()
                .sendErrorDetails(true)
                .maxConcurrentStreams(1)
                .maxRapidResets(0)
                .build();

        serverBuilder.port(-1)
                .protocolsDiscoverServices(false)
                // HTTP/2 prior knowledge config
                .addConnectionSelector(Http2ConnectionSelector.builder()
                                               .http2Config(http2Config)
                                               .build())
                // HTTP/1.1 -> HTTP/2 upgrade config
                .addConnectionSelector(Http1ConnectionSelector.builder()
                                               .config(Http1Config.create())
                        .addUpgrader(Http2Upgrader.create(http2Config))
                        .build());
        serverBuilder.putSocket("response-validation-disabled", socket -> socket
                .port(-1)
                .protocolsDiscoverServices(false)
                .addConnectionSelector(Http2ConnectionSelector.builder()
                                               .http2Config(responseValidationDisabledConfig)
                                               .build()));
        serverBuilder.putSocket(SMALL_MAX_HEADERS_SOCKET, socket -> socket
                .port(-1)
                .protocolsDiscoverServices(false)
                .addConnectionSelector(Http2ConnectionSelector.builder()
                                               .http2Config(smallMaxHeadersConfig)
                                               .build()));
        serverBuilder.putSocket(SMALL_MAX_HEADER_FIELD_COUNT_SOCKET, socket -> socket
                .port(-1)
                .protocolsDiscoverServices(false)
                .addConnectionSelector(Http2ConnectionSelector.builder()
                                               .http2Config(smallMaxHeaderFieldCountConfig)
                                               .build()));
        serverBuilder.putSocket(LARGE_ENTITY_BUFFER_SOCKET, socket -> socket
                .port(-1)
                .protocolsDiscoverServices(false)
                .addConnectionSelector(Http2ConnectionSelector.builder()
                                               .http2Config(largeEntityBufferConfig)
                                               .build()));
        serverBuilder.putSocket(FLOW_CONTROL_TIMEOUT_SOCKET, socket -> socket
                .port(-1)
                .protocolsDiscoverServices(false)
                .addConnectionSelector(Http2ConnectionSelector.builder()
                                               .http2Config(flowControlTimeoutConfig)
                                               .build()));
        serverBuilder.putSocket(FLOW_CONTROL_PROGRESS_SOCKET, socket -> socket
                .port(-1)
                .protocolsDiscoverServices(false)
                .addConnectionSelector(Http2ConnectionSelector.builder()
                                               .http2Config(flowControlProgressConfig)
                                               .build()));
        serverBuilder.putSocket(EARLY_RESPONSE_SOCKET, socket -> socket
                .port(-1)
                .protocolsDiscoverServices(false)
                .addConnectionSelector(Http2ConnectionSelector.builder()
                                               .http2Config(earlyResponseConfig)
                                               .build()));
    }

    @SetUpRoute
    static void router(HttpRouting.Builder router) {
        routes(router);
    }

    @SetUpRoute("response-validation-disabled")
    static void responseValidationDisabledRouter(HttpRouting.Builder router) {
        routes(router);
    }

    @SetUpRoute(SMALL_MAX_HEADERS_SOCKET)
    static void smallMaxHeadersRouter(HttpRouting.Builder router) {
        routes(router);
    }

    @SetUpRoute(SMALL_MAX_HEADER_FIELD_COUNT_SOCKET)
    static void smallMaxHeaderFieldCountRouter(HttpRouting.Builder router) {
        routes(router);
    }

    @SetUpRoute(FLOW_CONTROL_TIMEOUT_SOCKET)
    static void flowControlTimeoutRouter(HttpRouting.Builder router) {
        routes(router);
    }

    @SetUpRoute(FLOW_CONTROL_PROGRESS_SOCKET)
    static void flowControlProgressRouter(HttpRouting.Builder router) {
        routes(router);
    }

    @SetUpRoute(EARLY_RESPONSE_SOCKET)
    static void earlyResponseRouter(HttpRouting.Builder router) {
        routes(router);
    }

    private static void routes(HttpRouting.Builder router) {
        router.error(IllegalStateException.class, (req, res, t) -> res.status(500).send(t.getMessage()));
        router.route(Http2Route.route(GET, "/ping", (req, res) -> res.send("pong")));
        router.route(Http2Route.route(GET, "/response-host", (_, res) -> res
                .header(HeaderNames.HOST, "response.example")
                .send("pong")));
        router.route(Http2Route.route(GET, "/method-proof", (req, res) -> res
                .header("x-method-proof", req.headers().get(HeaderNames.create("x-method-proof")).get())
                .send()));
        router.route(Http2Route.route(GET, "/flow-control-timeout", (_, res) -> res.send(DATA)));
        router.route(Http2Route.route(GET, "/flow-control-progress", (req, res) -> {
            String requestId = req.headers().get(HeaderNames.create("test-request-id")).get();
            FLOW_CONTROL_WORKERS.get(requestId).set(Thread.currentThread());
            res.send(FLOW_CONTROL_PROGRESS_DATA);
        }));
        router.route(Http2Route.route(POST, "/early-response", (_, res) -> res.send("done")));
        router.route(Http2Route.route(GET, "/cont-out",
                                      (req, res) -> {
                                          for (int i = 0; i < 500; i++) {
                                              res.header("test-header-" + i, DATA + i);
                                          }
                                          res.send();
                                      }
        ));
        router.route(Http2Route.route(GET, "/cont-in",
                                      (req, res) -> {
                                          String joinedHeaders = req.headers()
                                                  .stream()
                                                  .filter(h -> h.name().startsWith("test-header-"))
                                                  .map(h -> h.name() + "=" + h.get())
                                                  .collect(Collectors.joining("\n"));
                                          res.send(joinedHeaders);
                                      }
        ));
        router.route(Http2Route.route(GET, "/trailers-stream",
                                      (req, res) -> {
                                          res.headers().add(HeaderNames.TRAILER, TEST_TRAILER_HEADER.name());
                                          try (var os = res.outputStream()) {
                                              os.write(DATA.getBytes());
                                              os.write(DATA.getBytes());
                                              os.write(DATA.getBytes());
                                              res.trailers().add(TEST_TRAILER_HEADER);
                                          }
                                      }
        ));
        router.route(Http2Route.route(GET, "/trailers-stream-result",
                                      (req, res) -> {
                                          try (var os = res.outputStream()) {
                                              os.write(DATA.getBytes());
                                              os.write(DATA.getBytes());
                                              os.write(DATA.getBytes());
                                              res.streamResult("Kaboom!");
                                          }
                                      }
        ));
        router.route(Http2Route.route(GET, "/trailers",
                                      (req, res) -> {
                                          res.header(HeaderNames.TRAILER, TEST_TRAILER_HEADER.name());
                                          res.trailers().add(TEST_TRAILER_HEADER);
                                          res.send(DATA.repeat(3));
                                      }
        ));
        router.route(Http2Route.route(GET, "/trailers-no-trailers",
                                      (req, res) -> {
                                          res.trailers().add(TEST_TRAILER_HEADER);
                                          res.send(DATA);
                                      }
        ));
        router.route(Http2Route.route(GET, "/invalid-response-header",
                                      (req, res) -> {
                                          res.header(INVALID_RESPONSE_HEADER);
                                          res.send(DATA);
                                      }
        ));
    }

    @Test
    void serverOutbound(WebServer server) throws IOException, InterruptedException {
        URI base = URI.create("http://localhost:" + server.port());
        HttpClient client = http2Client(base);

        Set<String> expected = new HashSet<>(500);
        for (int i = 0; i < 500; i++) {
            expected.add("test-header-" + i + "=" + DATA + i);
        }

        HttpResponse<String> res = client.send(HttpRequest.newBuilder()
                .timeout(TIMEOUT)
                .uri(base.resolve("/cont-out"))
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString());

        List<String> actual = res.headers()
                .map()
                .entrySet()
                .stream()
                .filter(e -> e.getKey().startsWith("test-header-"))
                .map(e -> e.getKey() + "=" + String.join("", e.getValue()))
                .toList();

        assertThat(res.statusCode(), is(200));
        assertThat(actual, containsInAnyOrder(expected.toArray(new String[0])));
    }

    @Test
    void serverInbound(WebServer server) throws IOException, InterruptedException {
        URI base = URI.create("http://localhost:" + server.port());
        HttpClient client = http2Client(base);

        HttpRequest.Builder req = HttpRequest.newBuilder()
                .timeout(TIMEOUT)
                .GET();

        Set<String> expected = new HashSet<>(500);
        for (int i = 0; i < 800; i++) {
            req.setHeader("test-header-" + i, DATA + i);
            expected.add("test-header-" + i + "=" + DATA + i);
        }

        HttpResponse<String> res = client.send(req.uri(base.resolve("/cont-in")).build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(res.statusCode(), is(200));
        assertThat(List.of(res.body().split("\n")), containsInAnyOrder(expected.toArray(new String[0])));
    }

    @Test
    void serverInboundTooLarge(WebServer server) throws IOException, InterruptedException {
        URI base = URI.create("http://localhost:" + server.port());
        try (HttpClient client = http2Client(base)) {

            HttpRequest.Builder req = HttpRequest.newBuilder()
                    .timeout(TIMEOUT)
                    .GET();

            for (int i = 0; i < 5200; i++) {
                req.setHeader("test-header-" + i, DATA + i);
            }

            // There is no way how to access GO_AWAY status code and additional data with JDK Http client
            try {
                HttpResponse<String> response = client.send(req.uri(base.resolve("/cont-in")).build(),
                                                            HttpResponse.BodyHandlers.ofString());

                int status = response.statusCode();
                // The client can report the rejected headers as a 400 response.
                assertThat("IOException or status 400 was expected, but got status " + response.statusCode()
                                   + ", headers: " + response.headers()
                                   + ", and response: " + response.body(),
                           status,
                           is(400));
            } catch (IOException e) {
                // this is expected
            }
        }
    }

    @Test
    void oversizedIgnoredRequestHeaderCountsAgainstLimit(@Socket(SMALL_MAX_HEADERS_SOCKET) Http2TestClient testClient) {
        try (Http2TestConnection connection = testClient.createConnection()) {
            connection.completeHandshake(TIMEOUT);

            WritableHeaders<?> writableHeaders = WritableHeaders.create();
            writableHeaders.add(HeaderValues.create(HeaderNames.X_HELIDON_CN, "a".repeat(128)));
            Http2Headers headers = Http2Headers.create(writableHeaders);
            headers.method(GET);
            headers.path("/cont-in");
            headers.scheme(connection.clientUri().scheme());
            headers.authority(connection.clientUri().authority());
            connection.writer()
                    .writeHeaders(headers,
                                  1,
                                  Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                  FlowControl.Outbound.NOOP);

            connection.assertGoAway(Http2ErrorCode.ENHANCE_YOUR_CALM,
                                    "Request Header Fields Too Large",
                                    TIMEOUT);
        }
    }

    @Test
    void splitHeaderBlockLimitIsIndependentOfBufferedEntityLimit(
            @Socket(LARGE_ENTITY_BUFFER_SOCKET) Http2TestClient testClient) {
        try (Http2TestConnection connection = testClient.createConnection()) {
            connection.completeHandshake(TIMEOUT);
            connection.writer().write(new Http2FrameData(
                    Http2FrameHeader.create(16_384,
                                            Http2FrameTypes.HEADERS,
                                            Http2Flag.HeaderFlags.create(0),
                                            1),
                    BufferData.create(new byte[16_384])));
            for (int i = 0; i < 3; i++) {
                connection.writer().write(new Http2FrameData(
                        Http2FrameHeader.create(16_384,
                                                Http2FrameTypes.CONTINUATION,
                                                Http2Flag.ContinuationFlags.create(0),
                                                1),
                        BufferData.create(new byte[16_384])));
            }
            connection.writer().write(new Http2FrameData(
                    Http2FrameHeader.create(1,
                                            Http2FrameTypes.CONTINUATION,
                                            Http2Flag.ContinuationFlags.create(Http2Flag.END_OF_HEADERS),
                                            1),
                    BufferData.create(new byte[1])));

            connection.assertGoAway(Http2ErrorCode.ENHANCE_YOUR_CALM,
                                    "Request Header Fields Too Large",
                                    TIMEOUT);
        }
    }

    @Test
    void decodedHeaderLimitStopsHpackDecode(@Socket(SMALL_MAX_HEADERS_SOCKET) Http2TestClient testClient) {
        try (Http2TestConnection connection = testClient.createConnection()) {
            connection.completeHandshake(TIMEOUT);
            byte[] headerBlock = {
                    (byte) 0x82, (byte) 0x86, (byte) 0x84,
                    (byte) 0x90, (byte) 0x90, (byte) 0x90,
                    0
            };
            Http2Flag.HeaderFlags flags = Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM);
            connection.writer()
                    .write(new Http2FrameData(
                            Http2FrameHeader.create(headerBlock.length,
                                                    Http2FrameTypes.HEADERS,
                                                    flags,
                                                    1),
                            BufferData.create(headerBlock)));

            connection.assertGoAway(Http2ErrorCode.ENHANCE_YOUR_CALM,
                                    "Request Header Fields Too Large",
                                    TIMEOUT);
        }
    }

    @Test
    void decodedHeaderFieldCountAcceptsExactLimit(
            @Socket(SMALL_MAX_HEADER_FIELD_COUNT_SOCKET) Http2TestClient testClient) {
        try (Http2TestConnection connection = testClient.createConnection()) {
            Http2Headers headers = Http2Headers.create(WritableHeaders.create());
            headers.method(GET);
            headers.path("/ping");
            headers.scheme(connection.clientUri().scheme());
            headers.authority(connection.clientUri().authority());
            connection.writer()
                    .writeHeaders(headers,
                                  1,
                                  Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                  FlowControl.Outbound.NOOP);

            connection.assertSettings(TIMEOUT);
            connection.assertWindowsUpdate(0, TIMEOUT);
            connection.assertSettings(TIMEOUT);

            assertThat(connection.assertHeaders(1, TIMEOUT).status(), is(Status.OK_200));
        }
    }

    @Test
    void decodedHeaderFieldCountStopsIndexedHeaders(
            @Socket(SMALL_MAX_HEADER_FIELD_COUNT_SOCKET) Http2TestClient testClient) {
        try (Http2TestConnection connection = testClient.createConnection()) {
            byte[] headerBlock = {
                    (byte) 0x82, (byte) 0x86, (byte) 0x84,
                    (byte) 0xA0, (byte) 0xA0
            };
            Http2Flag.HeaderFlags flags = Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM);
            connection.writer()
                    .write(new Http2FrameData(
                            Http2FrameHeader.create(headerBlock.length,
                                                    Http2FrameTypes.HEADERS,
                                                    flags,
                                                    1),
                            BufferData.create(headerBlock)));

            connection.assertSettings(TIMEOUT);
            connection.assertWindowsUpdate(0, TIMEOUT);
            connection.assertSettings(TIMEOUT);

            connection.assertGoAway(Http2ErrorCode.ENHANCE_YOUR_CALM,
                                    "Request Header Fields Too Large",
                                    TIMEOUT);
        }
    }

    @Test
    void outboundFlowControlTimeoutClosesConnection(
            @Socket(FLOW_CONTROL_TIMEOUT_SOCKET) Http2TestClient testClient) {
        try (Http2TestConnection connection = testClient.createConnection()) {
            connection.sendSettings(Http2Settings.builder()
                                            .add(Http2Setting.INITIAL_WINDOW_SIZE, 0L)
                                            .build());

            Http2Headers headers = Http2Headers.create(WritableHeaders.create());
            headers.method(GET);
            headers.path("/flow-control-timeout");
            headers.scheme(connection.clientUri().scheme());
            headers.authority(connection.clientUri().authority());
            connection.writer()
                    .writeHeaders(headers,
                                  1,
                                  Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                  FlowControl.Outbound.NOOP);

            connection.assertSettings(TIMEOUT);
            connection.assertWindowsUpdate(0, TIMEOUT);
            connection.assertSettings(TIMEOUT);
            connection.assertSettings(TIMEOUT);
            assertThat(connection.assertHeaders(1, TIMEOUT).status(), is(Status.OK_200));
            assertThat(connection.awaitClosed(Duration.ofSeconds(2)), is(true));
        }
    }

    @Test
    void windowUpdatesCompleteFlowControlledResponse(
            @Socket(FLOW_CONTROL_PROGRESS_SOCKET) Http2TestClient testClient) throws InterruptedException {
        try (Http2TestConnection connection = testClient.createConnection()) {
            Thread worker = startFlowControlledResponse(connection);

            for (int i = 0; i < 3; i++) {
                // Receiving the previous DATA does not prove that the worker has entered its next credit wait.
                awaitFlowControlWait(worker);
                connection.writer()
                        .write(new Http2WindowUpdate(WindowSize.DEFAULT_MAX_FRAME_SIZE)
                                       .toFrameData(null, 1, Http2Flag.NoFlags.create()));
                Http2FrameData data = connection.assertNextFrame(Http2FrameType.DATA, TIMEOUT);
                assertThat(data.header().streamId(), is(1));
                assertThat(data.header().length(), is(WindowSize.DEFAULT_MAX_FRAME_SIZE));
                assertThat(data.header().flags(Http2FrameTypes.DATA).endOfStream(), is(i == 2));
            }

            Http2Headers pingHeaders = Http2Headers.create(WritableHeaders.create());
            pingHeaders.method(GET);
            pingHeaders.path("/ping");
            pingHeaders.scheme(connection.clientUri().scheme());
            pingHeaders.authority(connection.clientUri().authority());
            connection.writer()
                    .writeHeaders(pingHeaders,
                                  3,
                                  Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                  FlowControl.Outbound.NOOP);
            assertThat(connection.assertHeaders(3, TIMEOUT).status(), is(Status.OK_200));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"data", "trailers", "reset"})
    void completeResponseDrainsUnreadRequestBody(String completion,
                                                @Socket(EARLY_RESPONSE_SOCKET) Http2TestClient testClient) {
        try (Http2TestConnection connection = testClient.createConnection()) {
            startEarlyResponse(connection);

            // This upload DATA arrives after the complete response, without a handler consuming it.
            BufferData paddedData = BufferData.create(new byte[] {3, 1, 2, 3, 4, 0, 0, 0});
            connection.writer().writeData(new Http2FrameData(
                    Http2FrameHeader.create(paddedData.available(), Http2FrameTypes.DATA,
                                            Http2Flag.DataFlags.create(Http2Flag.PADDED), 1),
                    paddedData), FlowControl.Outbound.NOOP);
            Http2Ping ping = Http2Ping.create(BufferData.create(8).writeInt64(123L));
            connection.writer().write(ping.toFrameData());
            Http2FrameData acknowledgment = connection.assertNextFrame(Http2FrameType.PING, TIMEOUT);
            assertThat(acknowledgment.header().flags(Http2FrameTypes.PING).ack(), is(true));
            assertThat(acknowledgment.data().readLong(), is(123L));

            switch (completion) {
            case "data" -> connection.writer().writeData(new Http2FrameData(
                    Http2FrameHeader.create(0, Http2FrameTypes.DATA,
                                            Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM), 1),
                    BufferData.empty()), FlowControl.Outbound.NOOP);
            case "trailers" -> connection.writer().writeHeaders(
                    Http2Headers.create(WritableHeaders.create().add(HeaderNames.create("upload-result"), "done")),
                    1, Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                    FlowControl.Outbound.NOOP);
            case "reset" -> connection.writer().write(new Http2RstStream(Http2ErrorCode.CANCEL)
                    .toFrameData(Http2Settings.create(), 1, Http2Flag.NoFlags.create()));
            default -> throw new IllegalArgumentException("Unknown completion: " + completion);
            }

            connection.request(3, GET, "/ping", WritableHeaders.create(), BufferData.empty());
            assertThat(connection.assertHeaders(3, TIMEOUT).status(), is(Status.OK_200));
        }
    }

    @Test
    void unfinishedUploadAfterCompleteResponseConsumesConcurrentStreamLimit(
            @Socket(EARLY_RESPONSE_SOCKET) Http2TestClient testClient) {
        try (Http2TestConnection connection = testClient.createConnection()) {
            startEarlyResponse(connection);
            connection.request(3, GET, "/ping", WritableHeaders.create(), BufferData.empty());
            connection.assertGoAway(Http2ErrorCode.REFUSED_STREAM, "Maximum concurrent streams limit 1 exceeded", TIMEOUT);
        }
    }

    @Test
    void trailersEntity() throws IOException {
        ClientResponseTyped<InputStream> res = client
                .get("/trailers")
                .request(InputStream.class);
        try (var is = res.entity()) {
            is.readAllBytes();
        }
        assertThat(res.trailers(), hasHeader(TEST_TRAILER_HEADER));
    }

    @Test
    void trailersStream() throws IOException {
        ClientResponseTyped<InputStream> res = client
                .get("/trailers-stream")
                .request(InputStream.class);
        try (var is = res.entity()) {
            is.readAllBytes();
        }
        List<String> trailerNames = res.headers()
                .get(HeaderNames.TRAILER)
                .allValues();

        assertThat(trailerNames, containsInAnyOrder("test-trailer"));

        assertThat(res.trailers(), hasHeader(TEST_TRAILER_HEADER));
    }

    @Test
    void trailersStreamWithTeTrailers() throws IOException {
        ClientResponseTyped<InputStream> res = client
                .get("/trailers-stream")
                .header(HeaderValues.TE_TRAILERS)
                .request(InputStream.class);
        try (var is = res.entity()) {
            is.readAllBytes();
        }
        List<String> trailerNames = res.headers()
                .get(HeaderNames.TRAILER)
                .allValues(true);

        assertThat(trailerNames, containsInAnyOrder("test-trailer", "stream-result"));

        assertThat(res.trailers(), hasHeader(TEST_TRAILER_HEADER));
        assertThat(res.trailers(), hasHeader(STREAM_RESULT_OK));
    }

    @Test
    void trailersStreamResult() throws IOException {
        ClientResponseTyped<InputStream> res = client
                .get("/trailers-stream-result")
                .header(HeaderValues.TE_TRAILERS)
                .request(InputStream.class);
        try (var is = res.entity()) {
            is.readAllBytes();
        }
        assertThat(res.trailers(), hasHeader(HeaderValues.create("stream-result", "Kaboom!")));
    }

    @Test
    void trailersNoTrailers() {
        ClientResponseTyped<String> res = client
                .get("/trailers-no-trailers")
                .request(String.class);

        assertThat(res.status(), is(Status.INTERNAL_SERVER_ERROR_500));
        assertThat(res.entity(), is(
                "Trailers are supported only when response headers have trailer names definition 'Trailer: <trailer-name>'"));
    }

    @Test
    void invalidResponseHeaderResetsStreamWhenValidationIsEnabled(Http2TestClient testClient) {
        try (Http2TestConnection connection = testClient.createConnection()) {
            Http2Headers headers = Http2Headers.create(WritableHeaders.create());
            headers.method(GET);
            headers.path("/invalid-response-header");
            headers.scheme(connection.clientUri().scheme());
            headers.authority(connection.clientUri().authority());
            connection.writer()
                    .writeHeaders(headers,
                                  1,
                                  Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                  FlowControl.Outbound.NOOP);

            connection.assertSettings(TIMEOUT);
            connection.assertWindowsUpdate(0, TIMEOUT);
            connection.assertSettings(TIMEOUT);

            Http2RstStream rstStream = connection.assertRstStream(1, TIMEOUT);
            assertThat(rstStream.errorCode(), is(Http2ErrorCode.PROTOCOL));
        }
    }

    @Test
    void missingRequestTargetResetsStreamAndKeepsConnectionOpen(Http2TestClient testClient) {
        try (Http2TestConnection connection = testClient.createConnection()) {
            Http2Headers invalidHeaders = Http2Headers.create(WritableHeaders.create());
            invalidHeaders.method(GET);
            invalidHeaders.scheme(connection.clientUri().scheme());
            invalidHeaders.authority(connection.clientUri().authority());
            connection.writer()
                    .writeHeaders(invalidHeaders,
                                  1,
                                  Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                  FlowControl.Outbound.NOOP);

            connection.assertSettings(TIMEOUT);
            connection.assertWindowsUpdate(0, TIMEOUT);
            connection.assertSettings(TIMEOUT);

            Http2RstStream rstStream = connection.assertRstStream(1, TIMEOUT);
            assertThat(rstStream.errorCode(), is(Http2ErrorCode.PROTOCOL));
            assertConnectionReusable(connection);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " GET", "\tGET", "G\tET", "G/T", "G\u0000ET", "G\u001fET", "G\u007fET"})
    void invalidMethodResetsStreamAndPreservesHeaderTable(String method, Http2TestClient testClient) {
        assertInvalidMethodResetsStreamAndPreservesHeaderTable(testClient, method, false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " GET", "\tGET", "G\tET", "G/T", "G\u0000ET", "G\u001fET", "G\u007fET"})
    void continuedInvalidMethodResetsStreamAndPreservesHeaderTable(String method, Http2TestClient testClient) {
        assertInvalidMethodResetsStreamAndPreservesHeaderTable(testClient, method, true);
    }

    @Test
    void emptyRequestTargetResetsStreamAndKeepsConnectionOpen(Http2TestClient testClient) {
        assertInvalidRequestTargetResetsStreamAndKeepsConnectionOpen(testClient, GET, "");
    }

    @Test
    void malformedContentLengthWithMissingRequestTargetResetsStream(Http2TestClient testClient) {
        assertMalformedContentLengthResetsStream(testClient, false);
    }

    @Test
    void malformedContentLengthWithEmptyRequestTargetResetsStream(Http2TestClient testClient) {
        assertMalformedContentLengthResetsStream(testClient, true);
    }

    @Test
    void relativeRequestTargetResetsStreamAndKeepsConnectionOpen(Http2TestClient testClient) {
        assertInvalidRequestTargetResetsStreamAndKeepsConnectionOpen(testClient, GET, "boards/");
    }

    @Test
    void queryOnlyRequestTargetResetsStreamAndKeepsConnectionOpen(Http2TestClient testClient) {
        assertInvalidRequestTargetResetsStreamAndKeepsConnectionOpen(testClient, GET, "?q=1");
    }

    @Test
    void malformedQueryRequestTargetResetsStreamAndKeepsConnectionOpen(Http2TestClient testClient) {
        assertInvalidRequestTargetResetsStreamAndKeepsConnectionOpen(testClient, GET, "/ok?q=%GG");
    }

    @Test
    void absoluteRequestTargetResetsStreamAndKeepsConnectionOpen(Http2TestClient testClient) {
        assertInvalidRequestTargetResetsStreamAndKeepsConnectionOpen(testClient, GET, "http://example/a");
    }

    @Test
    void asteriskRequestTargetRequiresOptions(Http2TestClient testClient) {
        assertInvalidRequestTargetResetsStreamAndKeepsConnectionOpen(testClient, GET, "*");
    }

    @Test
    void asteriskRequestTargetDoesNotAllowQuery(Http2TestClient testClient) {
        assertInvalidRequestTargetResetsStreamAndKeepsConnectionOpen(testClient, Method.OPTIONS, "*?q=1");
    }

    @Test
    void fragmentRequestTargetResetsStreamAndKeepsConnectionOpen(Http2TestClient testClient) {
        assertInvalidRequestTargetResetsStreamAndKeepsConnectionOpen(testClient, GET, "/boards/#fragment");
    }

    @ParameterizedTest
    @ValueSource(strings = {"proxy.example:443", "[::1]:443", "[Vf.foo-bar]:443"})
    void ordinaryConnectReturnsNotImplementedAndKeepsConnectionOpen(String authority, Http2TestClient testClient) {
        try (Http2TestConnection connection = testClient.createConnection()) {
            Http2Headers connectHeaders = Http2Headers.create(WritableHeaders.create());
            connectHeaders.method(Method.CONNECT);
            connectHeaders.authority(authority);
            connection.writer()
                    .writeHeaders(connectHeaders,
                                  1,
                                  Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                  FlowControl.Outbound.NOOP);

            connection.assertSettings(TIMEOUT);
            connection.assertWindowsUpdate(0, TIMEOUT);
            connection.assertSettings(TIMEOUT);

            assertThat(connection.assertHeaders(1, TIMEOUT).status(), is(Status.NOT_IMPLEMENTED_501));
            assertConnectionReusable(connection);
        }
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
    void ordinaryConnectWithMatchingHostReturnsNotImplementedAndKeepsConnectionOpen(String authority,
                                                                                     String host,
                                                                                     Http2TestClient testClient) {
        try (Http2TestConnection connection = testClient.createConnection()) {
            WritableHeaders<?> headers = WritableHeaders.create();
            Http2Headers connectHeaders = Http2Headers.create(headers);
            connectHeaders.method(Method.CONNECT);
            connectHeaders.authority(authority);
            // Add Host after setting the method so both fields are sent on the wire.
            headers.add(HeaderNames.HOST, host);
            connection.writer()
                    .writeHeaders(connectHeaders,
                                  1,
                                  Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                  FlowControl.Outbound.NOOP);

            connection.assertSettings(TIMEOUT);
            connection.assertWindowsUpdate(0, TIMEOUT);
            connection.assertSettings(TIMEOUT);

            assertThat(connection.assertHeaders(1, TIMEOUT).status(), is(Status.NOT_IMPLEMENTED_501));
            assertConnectionReusable(connection);
        }
    }

    @ParameterizedTest
    @CsvSource({
            "service+name:443, service%2Bname:443",
            "service%2Bname:443, service+name:443"
    })
    void ordinaryConnectRejectsReservedEncodingMismatchAndKeepsConnectionOpen(String authority,
                                                                               String host,
                                                                               Http2TestClient testClient) {
        try (Http2TestConnection connection = testClient.createConnection()) {
            WritableHeaders<?> headers = WritableHeaders.create();
            Http2Headers connectHeaders = Http2Headers.create(headers);
            connectHeaders.method(Method.CONNECT);
            connectHeaders.authority(authority);
            // Add Host after setting the method so both fields are sent on the wire.
            headers.add(HeaderNames.HOST, host);
            connection.writer()
                    .writeHeaders(connectHeaders,
                                  1,
                                  Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                  FlowControl.Outbound.NOOP);

            connection.assertSettings(TIMEOUT);
            connection.assertWindowsUpdate(0, TIMEOUT);
            connection.assertSettings(TIMEOUT);

            Http2RstStream rstStream = connection.assertRstStream(1, TIMEOUT);
            assertThat(rstStream.errorCode(), is(Http2ErrorCode.PROTOCOL));
            assertConnectionReusable(connection);
        }
    }

    @Test
    void ordinaryConnectRejectsUnicodeCaseFoldedHostAndKeepsConnectionOpen(Http2TestClient testClient) {
        try (Http2TestConnection connection = testClient.createConnection()) {
            BufferData headerBlock = BufferData.growing(128);
            writeLiteralWithIndexedName(headerBlock, 2, "CONNECT");
            writeLiteralWithIndexedName(headerBlock, 1, "service%2Di.example:443");
            writeLiteralWithNewName(headerBlock, "host", "service%2D\u0131.example:443");
            Http2Flag.HeaderFlags flags =
                    Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM);
            connection.writer()
                    .write(new Http2FrameData(Http2FrameHeader.create(headerBlock.available(),
                                                                     Http2FrameTypes.HEADERS,
                                                                     flags,
                                                                     1),
                                                  headerBlock));

            connection.assertSettings(TIMEOUT);
            connection.assertWindowsUpdate(0, TIMEOUT);
            connection.assertSettings(TIMEOUT);

            Http2RstStream rstStream = connection.assertRstStream(1, TIMEOUT);
            assertThat(rstStream.errorCode(), is(Http2ErrorCode.PROTOCOL));
            assertConnectionReusable(connection);
        }
    }

    @Test
    void connectWithPathResetsStreamAndKeepsConnectionOpen(Http2TestClient testClient) {
        assertInvalidRequestTargetResetsStreamAndKeepsConnectionOpen(testClient, Method.CONNECT, "/");
    }

    @Test
    void connectWithoutPortResetsStreamAndKeepsConnectionOpen(Http2TestClient testClient) {
        try (Http2TestConnection connection = testClient.createConnection()) {
            Http2Headers connectHeaders = Http2Headers.create(WritableHeaders.create());
            connectHeaders.method(Method.CONNECT);
            connectHeaders.authority("proxy.example");
            connection.writer()
                    .writeHeaders(connectHeaders,
                                  1,
                                  Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                  FlowControl.Outbound.NOOP);

            connection.assertSettings(TIMEOUT);
            connection.assertWindowsUpdate(0, TIMEOUT);
            connection.assertSettings(TIMEOUT);

            Http2RstStream rstStream = connection.assertRstStream(1, TIMEOUT);
            assertThat(rstStream.errorCode(), is(Http2ErrorCode.PROTOCOL));
            assertConnectionReusable(connection);
        }
    }

    @Test
    void asteriskRequestTargetReachesRequestHandlingForOptions(Http2TestClient testClient) {
        try (Http2TestConnection connection = testClient.createConnection()) {
            Http2Headers headers = Http2Headers.create(WritableHeaders.create());
            headers.method(Method.OPTIONS);
            headers.path("*");
            headers.scheme(connection.clientUri().scheme());
            headers.authority(connection.clientUri().authority());
            connection.writer()
                    .writeHeaders(headers,
                                  1,
                                  Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                  FlowControl.Outbound.NOOP);

            connection.assertSettings(TIMEOUT);
            connection.assertWindowsUpdate(0, TIMEOUT);
            connection.assertSettings(TIMEOUT);

            connection.assertHeaders(1, TIMEOUT);
        }
    }

    @Test
    void responsePreservesHostHeader() {
        ClientResponseTyped<String> res = client.get("/response-host").request(String.class);

        assertThat(res.status(), is(Status.OK_200));
        assertThat(res.headers().get(HeaderNames.HOST).get(), is("response.example"));
        assertThat(res.entity(), is("pong"));
    }

    @Test
    void invalidResponseHeaderCanBeWrittenWhenValidationIsDisabled() {
        ClientResponseTyped<String> res = responseValidationDisabledClient
                .get("/invalid-response-header")
                .request(String.class);

        assertThat(res.status(), is(Status.OK_200));
        assertThat(res.headers().get(INVALID_RESPONSE_HEADER.headerName()).get(),
                   is(INVALID_RESPONSE_HEADER.get()));
    }

    private static void assertInvalidRequestTargetResetsStreamAndKeepsConnectionOpen(Http2TestClient testClient,
                                                                                      Method method,
                                                                                      String requestTarget) {
        try (Http2TestConnection connection = testClient.createConnection()) {
            Http2Headers invalidHeaders = Http2Headers.create(WritableHeaders.create());
            invalidHeaders.method(method);
            invalidHeaders.path(requestTarget);
            invalidHeaders.scheme(connection.clientUri().scheme());
            invalidHeaders.authority(connection.clientUri().authority());
            connection.writer()
                    .writeHeaders(invalidHeaders,
                                  1,
                                  Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                  FlowControl.Outbound.NOOP);

            connection.assertSettings(TIMEOUT);
            connection.assertWindowsUpdate(0, TIMEOUT);
            connection.assertSettings(TIMEOUT);

            Http2RstStream rstStream = connection.assertRstStream(1, TIMEOUT);
            assertThat(rstStream.errorCode(), is(Http2ErrorCode.PROTOCOL));
            assertConnectionReusable(connection);
        }
    }

    private static void assertInvalidMethodResetsStreamAndPreservesHeaderTable(Http2TestClient testClient,
                                                                              String method,
                                                                              boolean continuation) {
        try (Http2TestConnection connection = testClient.createConnection()) {
            connection.completeHandshake(TIMEOUT);
            BufferData headerBlock = BufferData.growing(128);
            writeLiteralWithIndexedName(headerBlock, 2, method);
            int methodLength = headerBlock.available();
            headerBlock.write(0x86); // :scheme: http
            headerBlock.write(0x04); // :path, without indexing
            writeRawString(headerBlock, "/method-proof");
            headerBlock.write(0x01); // :authority, without indexing
            writeRawString(headerBlock, connection.clientUri().authority());
            writeLiteralWithNewName(headerBlock, "x-method-proof", "decoded");

            byte[] encoded = headerBlock.readBytes();
            if (continuation) {
                connection.writer().write(new Http2FrameData(
                        Http2FrameHeader.create(methodLength,
                                                Http2FrameTypes.HEADERS,
                                                Http2Flag.HeaderFlags.create(Http2Flag.END_OF_STREAM),
                                                1),
                        BufferData.create(Arrays.copyOf(encoded, methodLength))));
                connection.writer().write(new Http2FrameData(
                        Http2FrameHeader.create(encoded.length - methodLength,
                                                Http2FrameTypes.CONTINUATION,
                                                Http2Flag.ContinuationFlags.create(Http2Flag.END_OF_HEADERS),
                                                1),
                        BufferData.create(Arrays.copyOfRange(encoded, methodLength, encoded.length))));
            } else {
                connection.writer().write(new Http2FrameData(
                        Http2FrameHeader.create(encoded.length,
                                                Http2FrameTypes.HEADERS,
                                                Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                                1),
                        BufferData.create(encoded)));
            }

            assertThat(connection.assertRstStream(1, TIMEOUT).errorCode(), is(Http2ErrorCode.PROTOCOL));

            BufferData validBlock = BufferData.growing(128);
            validBlock.write(0x82); // :method: GET
            validBlock.write(0x86); // :scheme: http
            validBlock.write(0x04);
            writeRawString(validBlock, "/method-proof");
            validBlock.write(0x01);
            writeRawString(validBlock, connection.clientUri().authority());
            validBlock.write(0xbe); // Index 62: field inserted after the invalid method.
            connection.writer().write(new Http2FrameData(
                    Http2FrameHeader.create(validBlock.available(),
                                            Http2FrameTypes.HEADERS,
                                            Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                            3),
                    validBlock));

            Http2Headers response = connection.assertHeaders(3, TIMEOUT);
            assertThat(response.status(), is(Status.OK_200));
            assertThat(response.httpHeaders().get(HeaderNames.create("x-method-proof")).get(), is("decoded"));
        }
    }

    private static void assertMalformedContentLengthResetsStream(Http2TestClient testClient,
                                                                  boolean emptyRequestTarget) {
        try (Http2TestConnection connection = testClient.createConnection()) {
            WritableHeaders<?> headers = WritableHeaders.create();
            headers.add(HeaderNames.CONTENT_LENGTH, "+5");
            Http2Headers invalidHeaders = Http2Headers.create(headers);
            invalidHeaders.method(GET);
            if (emptyRequestTarget) {
                invalidHeaders.path("");
            }
            invalidHeaders.scheme(connection.clientUri().scheme());
            invalidHeaders.authority(connection.clientUri().authority());

            connection.completeHandshake(TIMEOUT);
            connection.writer()
                    .writeHeaders(invalidHeaders,
                                  1,
                                  Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                  FlowControl.Outbound.NOOP);

            Http2RstStream rstStream = connection.assertRstStream(1, TIMEOUT);
            assertThat(rstStream.errorCode(), is(Http2ErrorCode.PROTOCOL));
            assertConnectionReusable(connection);
        }
    }

    private static void assertConnectionReusable(Http2TestConnection connection) {
        Http2Headers validHeaders = Http2Headers.create(WritableHeaders.create());
        validHeaders.method(GET);
        validHeaders.path("/ping");
        validHeaders.scheme(connection.clientUri().scheme());
        validHeaders.authority(connection.clientUri().authority());
        connection.writer()
                .writeHeaders(validHeaders,
                              3,
                              Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                              FlowControl.Outbound.NOOP);

        Http2FrameData frame;
        while (true) {
            frame = connection.awaitNextFrame(TIMEOUT);
            assertThat("reused connection response or reset PING", frame, notNullValue());
            if (frame.header().type() != Http2FrameType.PING) {
                break;
            }
            connection.acknowledgePing(frame);
        }
        assertThat(connection.assertHeaders(frame, 3).status(), is(Status.OK_200));
    }

    private static void writeLiteralWithIndexedName(BufferData target, int index, String value) {
        target.write(0x40 | index);
        writeRawString(target, value);
    }

    private static void writeLiteralWithNewName(BufferData target, String name, String value) {
        target.write(0x40);
        writeRawString(target, name);
        writeRawString(target, value);
    }

    private static void writeRawString(BufferData target, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        target.write(bytes.length);
        target.write(bytes);
    }

    private static void startEarlyResponse(Http2TestConnection connection) {
        Http2Headers headers = Http2Headers.create(WritableHeaders.create());
        headers.method(POST);
        headers.path("/early-response");
        headers.scheme(connection.clientUri().scheme());
        headers.authority(connection.clientUri().authority());
        connection.writer()
                .writeHeaders(headers,
                              1,
                              Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                              FlowControl.Outbound.NOOP);

        connection.assertSettings(TIMEOUT);
        connection.assertWindowsUpdate(0, TIMEOUT);
        connection.assertSettings(TIMEOUT);
        assertThat(connection.assertHeaders(1, TIMEOUT).status(), is(Status.OK_200));
        Http2FrameData responseData = connection.assertNextFrame(Http2FrameType.DATA, TIMEOUT);
        assertThat(responseData.header().streamId(), is(1));
        assertThat(responseData.header().flags(Http2FrameTypes.DATA).endOfStream(), is(true));
    }

    private static Thread startFlowControlledResponse(Http2TestConnection connection) {
        String requestId = UUID.randomUUID().toString();
        AtomicReference<Thread> worker = new AtomicReference<>();
        FLOW_CONTROL_WORKERS.put(requestId, worker);
        try {
            connection.sendSettings(Http2Settings.builder()
                                            .add(Http2Setting.INITIAL_WINDOW_SIZE, 0L)
                                            .add(Http2Setting.MAX_FRAME_SIZE, (long) WindowSize.MAX_MAX_FRAME_SIZE)
                                            .build());

            Http2Headers headers = Http2Headers.create(WritableHeaders.create()
                                                              .add(HeaderValues.create("test-request-id", requestId)));
            headers.method(GET);
            headers.path("/flow-control-progress");
            headers.scheme(connection.clientUri().scheme());
            headers.authority(connection.clientUri().authority());
            connection.writer()
                    .writeHeaders(headers,
                                  1,
                                  Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                  FlowControl.Outbound.NOOP);

            connection.assertSettings(TIMEOUT);
            connection.assertWindowsUpdate(0, TIMEOUT);
            connection.assertSettings(TIMEOUT);
            connection.assertSettings(TIMEOUT);
            assertThat(connection.assertHeaders(1, TIMEOUT).status(), is(Status.OK_200));
            assertThat(worker.get(), notNullValue());
            return worker.get();
        } finally {
            FLOW_CONTROL_WORKERS.remove(requestId);
        }
    }

    private static void awaitFlowControlWait(Thread worker) throws InterruptedException {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        boolean waitingForCredit;
        do {
            StackTraceElement[] stack = worker.getStackTrace();
            waitingForCredit = worker.getState() == Thread.State.TIMED_WAITING
                    && Arrays.stream(stack).anyMatch(frame -> frame.getClassName()
                            .equals("io.helidon.http.http2.WindowSizeImpl$Outbound")
                            && frame.getMethodName().equals("blockTillUpdate"))
                    && Arrays.stream(stack).anyMatch(frame -> frame.getClassName()
                            .equals("java.util.concurrent.locks.AbstractQueuedSynchronizer$ConditionObject")
                            && frame.getMethodName().equals("awaitNanos"));
            if (waitingForCredit) {
                return;
            }
            // Polling only paces observation; the worker state and credit-wait stack establish readiness.
            Thread.sleep(1);
        } while (worker.isAlive() && System.nanoTime() < deadline);
        assertThat("Request worker did not enter the stream-credit wait: " + worker.getState()
                           + " " + Arrays.toString(worker.getStackTrace()), waitingForCredit, is(true));
    }

    private HttpClient http2Client(URI base) throws IOException, InterruptedException {
        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)
                .connectTimeout(TIMEOUT)
                .build();

        HttpRequest req = HttpRequest.newBuilder()
                .timeout(TIMEOUT)
                .GET()
                .uri(base.resolve("/ping"))
                .build();

        // Java client can't do the prior knowledge
        client.send(req, HttpResponse.BodyHandlers.ofString());
        return client;
    }

}
