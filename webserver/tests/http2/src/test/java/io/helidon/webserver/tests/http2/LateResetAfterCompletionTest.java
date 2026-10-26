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

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.helidon.common.buffers.BufferData;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2GoAway;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2HuffmanDecoder;
import io.helidon.http.http2.Http2Ping;
import io.helidon.http.http2.Http2Priority;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.http.http2.Http2Setting;
import io.helidon.http.http2.Http2WindowUpdate;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http2.Http2Config;
import io.helidon.webserver.http2.Http2Route;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;
import io.helidon.webserver.testing.junit5.http2.Http2TestClient;
import io.helidon.webserver.testing.junit5.http2.Http2TestConnection;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static io.helidon.http.Method.POST;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;

@ServerTest
class LateResetAfterCompletionTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private static volatile CountDownLatch requestStarted;
    private static volatile CountDownLatch releaseHandler;
    private static volatile Thread requestThread;

    private final Http2Headers.DynamicTable responseTable =
            Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
    private final Http2HuffmanDecoder responseHuffman = Http2HuffmanDecoder.create();

    @SetUpRoute
    static void router(HttpRouting.Builder router) {
        router.route(Http2Route.route(POST, "/blocking", (_, res) -> {
            CountDownLatch release = releaseHandler;
            requestThread = Thread.currentThread();
            requestStarted.countDown();
            try {
                assertThat(release.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS), is(true));
                res.send("done");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Sibling handler interrupted", e);
            }
        }));
    }

    @SetUpServer
    static void setup(WebServerConfig.Builder server) {
        server.addProtocol(Http2Config.builder().sendErrorDetails(true).maxConcurrentStreams(2).build());
    }

    @BeforeEach
    void resetLatches() {
        requestStarted = new CountDownLatch(1);
        releaseHandler = new CountDownLatch(1);
        requestThread = null;
    }

    @AfterEach
    void releaseRequest() throws InterruptedException {
        releaseHandler.countDown();
        Thread thread = requestThread;
        if (thread != null) {
            assertThat(thread.join(TIMEOUT), is(true));
        }
    }

    @ParameterizedTest
    @CsvSource({"1, 1", "3, 1", "3, 16"})
    void cancellationBeforeConsumingEndStreamPreservesSibling(int streamId, int resetCount, Http2TestClient client)
            throws InterruptedException {
        checkLateFrame(client, streamId, resetCount);
    }

    @Test
    void windowUpdateBeforeConsumingEndStreamPreservesSibling(Http2TestClient client) throws InterruptedException {
        checkLateFrame(client, 1, 0);
    }

    @Test
    void cancellationOfLatestCompletedStreamPreservesConnection(Http2TestClient client) throws InterruptedException {
        try (Http2TestConnection connection = client.createConnection()) {
            connection.completeHandshake(TIMEOUT);
            completeRequest(connection, 1);
            assertResponse(connection, 1);
            reset(connection, 1);
            connection.writer().write(Http2Ping.create().toFrameData());
            assertPingAck(connection);
            connection.request(3, POST, "/blocking", WritableHeaders.create(), BufferData.empty());
            assertResponse(connection, 3);
        }
    }

    @Test
    void cancellationOfSkippedClosedStreamPreservesSibling(Http2TestClient client) throws InterruptedException {
        try (Http2TestConnection connection = client.createConnection()) {
            connection.completeHandshake(TIMEOUT);
            connection.request(3, POST, "/blocking", WritableHeaders.create(), BufferData.empty());
            assertThat(requestStarted.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS), is(true));
            reset(connection, 1);
            connection.writer().write(Http2Ping.create().toFrameData());
            assertPingAck(connection);
            releaseHandler.countDown();
            assertResponse(connection, 3);
            connection.request(5, POST, "/blocking", WritableHeaders.create(), BufferData.empty());
            assertResponse(connection, 5);
        }
    }

    @ParameterizedTest
    @CsvSource({"0, false", "2, false", "5, false", "5, true"})
    void invalidResetPreservesLastAcceptedStreamId(int streamId, boolean priority, Http2TestClient client)
            throws InterruptedException {
        try (Http2TestConnection connection = client.createConnection()) {
            connection.completeHandshake(TIMEOUT);
            completeRequest(connection, 3);
            assertResponse(connection, 3);
            if (priority) {
                connection.writer().write(new Http2Priority(false, 0, 16)
                                                  .toFrameData(null, streamId, Http2Flag.NoFlags.create()));
            }
            reset(connection, streamId);
            Http2GoAway goAway = Http2GoAway.create(connection.assertNextFrame(Http2FrameType.GO_AWAY, TIMEOUT).data());
            assertThat(goAway.errorCode(), is(Http2ErrorCode.PROTOCOL));
            assertThat(goAway.lastStreamId(), is(3));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 3, 5})
    void invalidResetLengthRemainsConnectionError(int length, Http2TestClient client) throws InterruptedException {
        try (Http2TestConnection connection = client.createConnection()) {
            connection.completeHandshake(TIMEOUT);
            completeRequest(connection, 1);
            assertResponse(connection, 1);
            connection.writer().write(new Http2FrameData(Http2FrameHeader.create(length,
                                                                                Http2FrameTypes.RST_STREAM,
                                                                                Http2Flag.NoFlags.create(),
                                                                                1),
                                                         BufferData.create(new byte[length])));
            Http2GoAway goAway = Http2GoAway.create(connection.assertNextFrame(Http2FrameType.GO_AWAY, TIMEOUT).data());
            assertThat(goAway.errorCode(), is(Http2ErrorCode.FRAME_SIZE));
            assertThat(goAway.lastStreamId(), is(1));
        }
    }

    private static void reset(Http2TestConnection connection, int streamId) {
        connection.writer().write(new Http2RstStream(Http2ErrorCode.CANCEL)
                                          .toFrameData(null, streamId, Http2Flag.NoFlags.create()));
    }

    private static void completeRequest(Http2TestConnection connection, int streamId) throws InterruptedException {
        connection.request(streamId, POST, "/blocking", WritableHeaders.create(), BufferData.empty());
        assertThat(requestStarted.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS), is(true));
        Thread completed = requestThread;
        releaseHandler.countDown();
        // Wait for server cleanup without consuming the response or END_STREAM at the client.
        assertThat(completed.join(TIMEOUT), is(true));
    }

    private void checkLateFrame(Http2TestClient client, int streamId, int resetCount) throws InterruptedException {
        try (Http2TestConnection connection = client.createConnection()) {
            connection.completeHandshake(TIMEOUT);
            completeRequest(connection, streamId);

            // Admitting another stream evicts the completed stream while its response is still unconsumed.
            resetLatches();
            connection.request(streamId + 2, POST, "/blocking", WritableHeaders.create(), BufferData.empty());
            assertThat(requestStarted.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS), is(true));
            if (resetCount == 0) {
                connection.writer().write(new Http2WindowUpdate(1)
                                                  .toFrameData(null, streamId, Http2Flag.NoFlags.create()));
            } else {
                for (int i = 0; i < resetCount; i++) {
                    reset(connection, streamId);
                }
            }
            connection.writer().write(Http2Ping.create().toFrameData());

            // Only now consume the first response; its END_STREAM crossed the cancellation above.
            assertResponse(connection, streamId);
            assertPingAck(connection);
            releaseHandler.countDown();
            assertResponse(connection, streamId + 2);
            connection.request(streamId + 4, POST, "/blocking", WritableHeaders.create(), BufferData.empty());
            assertResponse(connection, streamId + 4);
        }
    }

    private Http2FrameData nextFrame(Http2TestConnection connection) {
        Http2FrameData frame = connection.awaitNextFrame(TIMEOUT);
        assertThat(frame, notNullValue());
        assertThat(frame.header().type(), is(not(Http2FrameType.GO_AWAY)));
        return frame;
    }

    private void assertPingAck(Http2TestConnection connection) {
        Http2FrameData frame = nextFrame(connection);
        assertThat(frame.header().streamId(), is(0));
        assertThat(frame.header().type(), is(Http2FrameType.PING));
        assertThat(frame.header().flags(Http2FrameTypes.PING).ack(), is(true));
    }

    private void assertResponse(Http2TestConnection connection, int streamId) {
        boolean headersSeen = false;
        boolean endSeen = false;
        StringBuilder body = new StringBuilder();
        while (!headersSeen || !endSeen) {
            Http2FrameData frame = nextFrame(connection);
            if (frame.header().streamId() == 0) {
                continue;
            }
            assertThat(frame.header().streamId(), is(streamId));
            if (frame.header().type() == Http2FrameType.HEADERS) {
                Http2Headers headers = Http2Headers.create(null, responseTable, responseHuffman, frame);
                assertThat(headers.status(), is(Status.OK_200));
                headersSeen = true;
                endSeen = frame.header().flags(Http2FrameTypes.HEADERS).endOfStream();
            } else {
                assertThat(frame.header().type(), is(Http2FrameType.DATA));
                body.append(frame.data().readString(frame.data().available()));
                endSeen = frame.header().flags(Http2FrameTypes.DATA).endOfStream();
            }
        }
        assertThat(body.toString(), is("done"));
    }
}
