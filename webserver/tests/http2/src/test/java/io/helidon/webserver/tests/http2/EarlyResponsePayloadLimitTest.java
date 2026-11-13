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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;

import io.helidon.common.buffers.BufferData;
import io.helidon.http.HeaderNames;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.encoding.deflate.DeflateEncoding;
import io.helidon.http.encoding.gzip.GzipEncoding;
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
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2WindowUpdate;
import io.helidon.webserver.ListenerConfig;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http2.Http2Config;
import io.helidon.webserver.http2.Http2ConnectionSelector;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;
import io.helidon.webserver.testing.junit5.Socket;
import io.helidon.webserver.testing.junit5.http2.Http2TestClient;
import io.helidon.webserver.testing.junit5.http2.Http2TestConnection;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static io.helidon.http.Method.GET;
import static io.helidon.http.Method.POST;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.MatcherAssert.assertThat;

@ServerTest
@Timeout(15)
@Execution(ExecutionMode.SAME_THREAD)
class EarlyResponsePayloadLimitTest {
    private static final int MAX_PAYLOAD_SIZE = 2048;
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final String ZERO_LIMIT_SOCKET = "zero-limit";
    private static final String ZERO_RESET_BUDGET_SOCKET = "zero-reset-budget";
    private static final String UNLIMITED_SOCKET = "unlimited";

    // SAME_THREAD serializes invocations; only stream 1 routes publish here, before sending the response.
    private static volatile Thread requestWorker;

    @SetUpServer
    static void setUpServer(WebServerConfig.Builder server) {
        server.maxPayloadSize(MAX_PAYLOAD_SIZE)
                .contentEncoding(ContentEncodingContext.builder()
                                         .addContentEncoding(GzipEncoding.create())
                                         .addContentEncoding(DeflateEncoding.create())
                                         .build())
                .addProtocol(Http2Config.builder().build());
    }

    @SetUpRoute
    static void setUpRoute(HttpRouting.Builder router) {
        router.post("/unread", (_, response) -> {
                    requestWorker = Thread.currentThread();
                    response.send("done");
                })
                .post("/partial", (request, response) -> {
                    requestWorker = Thread.currentThread();
                    assertThat(request.content().inputStream().read(), is(0));
                    response.send("done");
                })
                .post("/partial-close", (request, response) -> {
                    requestWorker = Thread.currentThread();
                    try (var input = request.content().inputStream()) {
                        assertThat(input.read(), is(0));
                    }
                    response.send("done");
                })
                .get("/alive", (_, response) -> response.send("alive"));
    }

    @SetUpRoute(ZERO_LIMIT_SOCKET)
    static void setUpZeroLimitRoute(ListenerConfig.Builder listener, HttpRouting.Builder router) {
        listener.port(-1)
                .maxPayloadSize(0)
                .protocolsDiscoverServices(false)
                .addConnectionSelector(Http2ConnectionSelector.builder()
                                               .http2Config(Http2Config.create())
                                               .build());
        router.post("/unread", (request, response) -> {
                    requestWorker = Thread.currentThread();
                    assertThat(request.listenerContext().config().maxPayloadSize(), is(0L));
                    response.send("done");
                })
                .get("/alive", (_, response) -> response.send("alive"));
    }

    @SetUpRoute(ZERO_RESET_BUDGET_SOCKET)
    static void setUpZeroResetBudgetRoute(ListenerConfig.Builder listener, HttpRouting.Builder router) {
        listener.port(-1)
                .maxPayloadSize(MAX_PAYLOAD_SIZE)
                .protocolsDiscoverServices(false)
                .addConnectionSelector(Http2ConnectionSelector.builder()
                                               .http2Config(Http2Config.builder().maxRapidResets(0).build())
                                               .build());
        router.post("/unread", (_, response) -> {
                    requestWorker = Thread.currentThread();
                    response.send("done");
                })
                .get("/alive", (_, response) -> response.send("alive"));
    }

    @SetUpRoute(UNLIMITED_SOCKET)
    static void setUpUnlimitedRoute(ListenerConfig.Builder listener, HttpRouting.Builder router) {
        listener.port(-1)
                .maxPayloadSize(-1)
                .protocolsDiscoverServices(false)
                .addConnectionSelector(Http2ConnectionSelector.builder()
                                               .http2Config(Http2Config.builder().initialWindowSize(65_535).build())
                                               .build());
        router.post("/unread", (request, response) -> {
                    requestWorker = Thread.currentThread();
                    assertThat(request.listenerContext().config().maxPayloadSize(), is(-1L));
                    response.send("done");
                })
                .get("/alive", (_, response) -> response.send("alive"));
    }

    @BeforeEach
    void resetRequestWorker() {
        requestWorker = null;
    }

    @Test
    void unlimitedWorkerExitsBeforeUploadEndAndConnectionDrains(@Socket(UNLIMITED_SOCKET) Http2TestClient client)
            throws InterruptedException {
        try (Http2TestConnection connection = client.createConnection()) {
            int connectionWindow = startRequest(connection, "/unread", "identity", BufferData.empty());
            Thread worker = requestWorker;
            assertThat("The complete response establishes the stream 1 worker identity", worker, notNullValue());
            // No request DATA or END_STREAM has been sent. Old worker-side consume waits here for the upload.
            assertThat("Unlimited request worker exits before upload END_STREAM",
                       worker.join(Duration.ofSeconds(2)), is(true));

            int streamWindow = 65_535;
            byte[] chunk = new byte[16_384];
            long deadline = System.nanoTime() + TIMEOUT.toNanos();
            // Exceed the initial stream window using only advertised credit, after the request worker has exited.
            for (int sent = 0; sent < 128 * 1024; sent += chunk.length) {
                while (streamWindow < chunk.length || connectionWindow < chunk.length) {
                    Http2FrameData frame = awaitFrame(connection, deadline);
                    if (frame.header().type() == Http2FrameType.WINDOW_UPDATE) {
                        int credit = Http2WindowUpdate.create(frame.data()).windowSizeIncrement();
                        assertThat("Positive receive credit", credit > 0, is(true));
                        if (frame.header().streamId() == 0) {
                            connectionWindow += credit;
                        } else {
                            assertThat(frame.header().streamId(), is(1));
                            streamWindow += credit;
                        }
                    } else {
                        acknowledgeControlFrame(connection, frame);
                    }
                }
                sendData(connection, chunk, false);
                streamWindow -= chunk.length;
                connectionWindow -= chunk.length;
            }
            sendData(connection, new byte[0], true);
            // A matching PING ACK orders the connection reader after all DATA and request END_STREAM.
            byte[] ping = new byte[] {1, 2, 3, 4, 5, 6, 7, 8};
            connection.writer().write(Http2Ping.create(BufferData.create(ping)).toFrameData());
            while (true) {
                Http2FrameData frame = awaitFrame(connection, deadline);
                if (frame.header().type() == Http2FrameType.PING && frame.header().flags(Http2FrameTypes.PING).ack()) {
                    assertThat(frame.data().readBytes(), is(ping));
                    break;
                }
                acknowledgeControlFrame(connection, frame);
            }
            assertConnectionUsable(connection);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"identity", "gzip", "deflate"})
    void unreadUploadExceedingLimitIsReset(String encoding, Http2TestClient client) throws IOException {
        try (Http2TestConnection connection = client.createConnection()) {
            startRequest(connection, "/unread", encoding, BufferData.empty());
            sendData(connection, encode(new byte[MAX_PAYLOAD_SIZE + 1], encoding), false);

            awaitReset(connection);
            assertConnectionUsable(connection);
        }
    }

    @Test
    void partiallyReadUploadStillCountsEarlierBytes(Http2TestClient client) throws IOException {
        try (Http2TestConnection connection = client.createConnection()) {
            startRequest(connection, "/partial", "identity", BufferData.create(new byte[MAX_PAYLOAD_SIZE]));
            sendData(connection, new byte[] {0}, false);

            awaitReset(connection);
            assertConnectionUsable(connection);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"gzip", "deflate"})
    void decoderEndDoesNotEnableUnlimitedDataDiscard(String encoding, Http2TestClient client) throws IOException {
        try (Http2TestConnection connection = client.createConnection()) {
            startRequest(connection, "/unread", encoding, BufferData.empty());
            sendData(connection, encode(new byte[] {0}, encoding), false);
            // Gzip probes two bytes for another member; leave one byte for the raw-stream close probe.
            sendData(connection, new byte[] {0, 0, 0}, false);

            awaitReset(connection);
            assertConnectionUsable(connection);
        }
    }

    @ParameterizedTest
    @CsvSource({"identity, false", "identity, true", "gzip, false", "gzip, true", "deflate, false", "deflate, true"})
    void uploadAtLimitCompletesWithoutReset(String encoding, boolean trailers, Http2TestClient client)
            throws IOException, InterruptedException {
        try (Http2TestConnection connection = client.createConnection()) {
            startRequest(connection, "/unread", encoding, BufferData.empty());
            sendData(connection, encode(new byte[MAX_PAYLOAD_SIZE], encoding), !trailers);
            if (trailers) {
                connection.writer().writeHeaders(Http2Headers.create(WritableHeaders.create()), 1,
                                                 Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS
                                                                                     | Http2Flag.END_OF_STREAM),
                                                 FlowControl.Outbound.NOOP);
            }

            assertCompletedWithoutReset(connection);
        }
    }

    @ParameterizedTest
    @CsvSource({"gzip, false", "gzip, true", "deflate, false", "deflate, true"})
    void closedDecoderAtLimitCompletesWithoutReset(String encoding, boolean trailers, Http2TestClient client)
            throws IOException, InterruptedException {
        try (Http2TestConnection connection = client.createConnection()) {
            startRequest(connection, "/partial-close", encoding,
                         BufferData.create(encode(new byte[MAX_PAYLOAD_SIZE], encoding)));
            if (trailers) {
                connection.writer().writeHeaders(Http2Headers.create(WritableHeaders.create()), 1,
                                                 Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS
                                                                                     | Http2Flag.END_OF_STREAM),
                                                 FlowControl.Outbound.NOOP);
            } else {
                sendData(connection, new byte[0], true);
            }

            assertCompletedWithoutReset(connection);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"gzip", "deflate"})
    void closedDecoderStillEnforcesDecodedPayloadLimit(String encoding, Http2TestClient client) throws IOException {
        try (Http2TestConnection connection = client.createConnection()) {
            startRequest(connection, "/partial-close", encoding,
                         BufferData.create(encode(new byte[MAX_PAYLOAD_SIZE + 1], encoding)));

            awaitReset(connection);
            assertConnectionUsable(connection);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"gzip", "deflate"})
    void closedDecoderRejectsOversizedSuffixAfterResponse(String encoding, Http2TestClient client) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] prefix;
        try (OutputStream output = "gzip".equals(encoding)
                ? new GZIPOutputStream(bytes, true)
                : new DeflaterOutputStream(bytes, true)) {
            output.write(0);
            output.flush();
            prefix = bytes.toByteArray();
            bytes.reset();
            output.write(new byte[MAX_PAYLOAD_SIZE]);
        }
        try (Http2TestConnection connection = client.createConnection()) {
            // The sync-flushed prefix lets the application read and close before any oversized suffix arrives.
            startRequest(connection, "/partial-close", encoding, BufferData.create(prefix));
            sendData(connection, bytes.toByteArray(), false);

            awaitReset(connection);
            assertConnectionUsable(connection);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {MAX_PAYLOAD_SIZE - 1, MAX_PAYLOAD_SIZE})
    void completedUploadPreservesConnectionWithZeroResetBudget(int payloadSize,
                                                               @Socket(ZERO_RESET_BUDGET_SOCKET) Http2TestClient client)
            throws InterruptedException {
        try (Http2TestConnection connection = client.createConnection()) {
            startRequest(connection, "/unread", "identity", BufferData.empty());
            sendData(connection, new byte[payloadSize], true);

            assertCompletedWithoutReset(connection);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void declaredEmptyUploadPreservesConnectionWithZeroResetBudget(boolean trailers,
                                                                  @Socket(ZERO_RESET_BUDGET_SOCKET) Http2TestClient client)
            throws InterruptedException {
        try (Http2TestConnection connection = client.createConnection()) {
            startRequest(connection, "/unread", "identity", BufferData.empty(),
                         WritableHeaders.create().add(HeaderNames.CONTENT_LENGTH, "0"));
            if (trailers) {
                connection.writer().writeHeaders(Http2Headers.create(WritableHeaders.create()), 1,
                                                 Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS
                                                                                     | Http2Flag.END_OF_STREAM),
                                                 FlowControl.Outbound.NOOP);
            } else {
                sendData(connection, new byte[0], true);
            }

            assertCompletedWithoutReset(connection);
        }
    }

    @Test
    void zeroLimitRejectsFirstPayloadByte(@Socket(ZERO_LIMIT_SOCKET) Http2TestClient client) {
        try (Http2TestConnection connection = client.createConnection()) {
            startRequest(connection, "/unread", "identity", BufferData.empty());
            sendData(connection, new byte[] {0}, false);

            awaitReset(connection);
            assertConnectionUsable(connection);
        }
    }

    @Test
    void zeroLimitAllowsEmptyUpload(@Socket(ZERO_LIMIT_SOCKET) Http2TestClient client) throws InterruptedException {
        try (Http2TestConnection connection = client.createConnection()) {
            startRequest(connection, "/unread", "identity", BufferData.empty());
            sendData(connection, new byte[0], true);

            assertCompletedWithoutReset(connection);
        }
    }

    private static int startRequest(Http2TestConnection connection, String path, String encoding, BufferData prefix) {
        return startRequest(connection, path, encoding, prefix, WritableHeaders.create());
    }

    private static int startRequest(Http2TestConnection connection,
                                     String path,
                                     String encoding,
                                     BufferData prefix,
                                     WritableHeaders<?> requestHeaders) {
        if (!"identity".equals(encoding)) {
            requestHeaders.add(HeaderNames.CONTENT_ENCODING, encoding);
        }
        Http2Headers headers = Http2Headers.create(requestHeaders);
        headers.method(POST);
        headers.path(path);
        headers.scheme(connection.clientUri().scheme());
        headers.authority(connection.clientUri().authority());
        connection.writer().writeHeaders(headers, 1,
                                         Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                         FlowControl.Outbound.NOOP);
        if (prefix.available() > 0) {
            sendData(connection, prefix.readBytes(), false);
        }
        // Send the request before awaiting startup acknowledgements, as in the donor fixture.
        connection.assertSettings(TIMEOUT);
        int connectionWindow = 65_535;
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (true) {
            Http2FrameData frame = awaitFrame(connection, deadline);
            if (frame.header().type() == Http2FrameType.SETTINGS) {
                assertThat(frame.header().flags(Http2FrameTypes.SETTINGS).ack(), is(true));
                break;
            }
            assertThat(frame.header().type(), is(Http2FrameType.WINDOW_UPDATE));
            assertThat(frame.header().streamId(), is(0));
            connectionWindow += Http2WindowUpdate.create(frame.data()).windowSizeIncrement();
        }
        assertThat(connection.assertHeaders(1, TIMEOUT).status(), is(Status.OK_200));
        Http2FrameData response = connection.assertNextFrame(Http2FrameType.DATA, TIMEOUT);
        assertThat(response.header().streamId(), is(1));
        assertThat(response.header().flags(Http2FrameTypes.DATA).endOfStream(), is(true));
        assertThat(response.data().readString(response.data().available()), is("done"));
        return connectionWindow;
    }

    private static void sendData(Http2TestConnection connection, byte[] payload, boolean endOfStream) {
        connection.writer().writeData(new Http2FrameData(
                Http2FrameHeader.create(payload.length, Http2FrameTypes.DATA,
                                        Http2Flag.DataFlags.create(endOfStream ? Http2Flag.END_OF_STREAM : 0), 1),
                BufferData.create(payload)), FlowControl.Outbound.NOOP);
    }

    private static void awaitReset(Http2TestConnection connection) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (true) {
            Http2FrameData frame = awaitFrame(connection, deadline);
            if (frame.header().type() == Http2FrameType.RST_STREAM) {
                assertThat(frame.header().streamId(), is(1));
                assertThat(Http2RstStream.create(frame.data()).errorCode(), is(Http2ErrorCode.NO_ERROR));
                return;
            }
            acknowledgeControlFrame(connection, frame);
        }
    }

    private static void assertCompletedWithoutReset(Http2TestConnection connection) throws InterruptedException {
        Thread worker = requestWorker;
        assertThat("Stream 1 request worker captured by the route", worker, notNullValue());
        // The response END_STREAM does not imply request cleanup has finished. Join before sending stream 3,
        // while this connection is still open, so its response cannot overtake a reset from stream 1 cleanup.
        assertThat("Stream 1 request cleanup completed", worker.join(TIMEOUT), is(true));
        // Inspect every queued frame through the sibling response, rejecting unexpected RST_STREAM or GO_AWAY.
        assertConnectionUsable(connection);
    }

    private static void assertConnectionUsable(Http2TestConnection connection) {
        connection.request(3, GET, "/alive", WritableHeaders.create(), BufferData.empty());
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (true) {
            Http2FrameData frame = awaitFrame(connection, deadline);
            if (frame.header().type() == Http2FrameType.HEADERS) {
                assertThat(frame.header().streamId(), is(3));
                Http2FrameData response = connection.assertNextFrame(Http2FrameType.DATA, TIMEOUT);
                assertThat(response.header().streamId(), is(3));
                assertThat(response.header().flags(Http2FrameTypes.DATA).endOfStream(), is(true));
                assertThat(response.data().readString(response.data().available()), is("alive"));
                return;
            }
            acknowledgeControlFrame(connection, frame);
        }
    }

    private static Http2FrameData awaitFrame(Http2TestConnection connection, long deadline) {
        long remaining = deadline - System.nanoTime();
        assertThat("HTTP/2 frame received before timeout", remaining > 0, is(true));
        Http2FrameData frame = connection.awaitNextFrame(Duration.ofNanos(remaining));
        assertThat("HTTP/2 frame", frame, notNullValue());
        return frame;
    }

    private static void acknowledgeControlFrame(Http2TestConnection connection, Http2FrameData frame) {
        if (frame.header().type() == Http2FrameType.PING) {
            assertThat(frame.header().flags(Http2FrameTypes.PING).ack(), is(false));
            connection.writer().write(Http2Ping.create(frame.data())
                                              .toFrameData(Http2Settings.create(), 0,
                                                           Http2Flag.PingFlags.create(Http2Flag.ACK)));
        } else {
            String description = frame.header().type() == Http2FrameType.RST_STREAM
                    ? "Unexpected reset on stream " + frame.header().streamId()
                            + ": " + Http2RstStream.create(frame.data().copy()).errorCode()
                    : "Expected connection control frame: " + frame.header();
            assertThat(description, frame.header().type(), is(Http2FrameType.WINDOW_UPDATE));
        }
    }

    private static byte[] encode(byte[] payload, String encoding) throws IOException {
        if ("identity".equals(encoding)) {
            return payload;
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (OutputStream output = "gzip".equals(encoding)
                ? new GZIPOutputStream(bytes)
                : new DeflaterOutputStream(bytes)) {
            output.write(payload);
        }
        return bytes.toByteArray();
    }
}
