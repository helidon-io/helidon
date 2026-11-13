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
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.helidon.common.buffers.BufferData;
import io.helidon.http.HeaderNames;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.FlowControl;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2GoAway;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2HuffmanDecoder;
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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.helidon.http.Method.POST;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.fail;

@ServerTest
class ConcurrentStreamsLimitTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_CONCURRENT_STREAMS = 1;
    private static final String BLOCKING_PATH = "/blocking";

    private static volatile CountDownLatch requestsStarted;
    private static volatile CountDownLatch releaseHandlers;

    private final Http2Headers.DynamicTable responseDynamicTable =
            Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
    private final Http2HuffmanDecoder responseHuffman = Http2HuffmanDecoder.create();

    @SetUpRoute
    static void router(HttpRouting.Builder router) {
        router.route(Http2Route.route(POST, BLOCKING_PATH, (req, res) -> {
            requestsStarted.countDown();
            try {
                if (!releaseHandlers.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release HTTP/2 handler");
                }
                res.send("done");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting to release HTTP/2 handler", e);
            }
        }));
    }

    @SetUpServer
    static void setup(WebServerConfig.Builder server) {
        server.addProtocol(Http2Config.builder()
                                   .sendErrorDetails(true)
                                   .maxConcurrentStreams(MAX_CONCURRENT_STREAMS)
                                   .maxHeadersSize(512)
                                   .build());
    }

    @BeforeEach
    void resetLatches() {
        requestsStarted = new CountDownLatch(MAX_CONCURRENT_STREAMS);
        releaseHandlers = new CountDownLatch(1);
    }

    @Test
    void completedStreamsDoNotConsumeConcurrentStreamLimit(Http2TestClient client) throws InterruptedException {
        try (Http2TestConnection h2conn = client.createConnection()) {
            h2conn.request(1, POST, BLOCKING_PATH, WritableHeaders.create(), BufferData.create(new byte[0]));

            assertThat("Initial streams did not start",
                       requestsStarted.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS),
                       is(true));

            releaseHandlers.countDown();
            assertOkResponse(h2conn, 1);

            h2conn.request(3, POST, BLOCKING_PATH, WritableHeaders.create(), BufferData.create(new byte[0]));
            assertOkResponse(h2conn, 3);
        }
    }

    @Test
    void delayedResetForClosedStreamDoesNotCloseConnection(Http2TestClient client) throws InterruptedException {
        try (Http2TestConnection h2conn = client.createConnection()) {
            h2conn.request(1, POST, BLOCKING_PATH, WritableHeaders.create(), BufferData.create(new byte[0]));
            assertThat("Initial stream did not start",
                       requestsStarted.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS),
                       is(true));
            releaseHandlers.countDown();
            assertOkResponse(h2conn, 1);

            requestsStarted = new CountDownLatch(MAX_CONCURRENT_STREAMS);
            releaseHandlers = new CountDownLatch(1);
            h2conn.request(3, POST, BLOCKING_PATH, WritableHeaders.create(), BufferData.create(new byte[0]));
            assertThat("Second stream did not start",
                       requestsStarted.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS),
                       is(true));

            h2conn.writer().write(new Http2RstStream(Http2ErrorCode.CANCEL)
                                         .toFrameData(null, 1, Http2Flag.NoFlags.create()));
            releaseHandlers.countDown();
            assertOkResponse(h2conn, 3);
            h2conn.request(5, POST, BLOCKING_PATH, WritableHeaders.create(), BufferData.create(new byte[0]));
            assertOkResponse(h2conn, 5);
        } finally {
            releaseHandlers.countDown();
        }
    }

    @Test
    void resetForImplicitlyClosedStreamDoesNotCloseConnection(Http2TestClient client) {
        try (Http2TestConnection h2conn = client.createConnection()) {
            releaseHandlers.countDown();
            h2conn.request(3, POST, BLOCKING_PATH, WritableHeaders.create(), BufferData.create(new byte[0]));
            assertOkResponse(h2conn, 3);

            h2conn.writer().write(new Http2RstStream(Http2ErrorCode.CANCEL)
                                         .toFrameData(null, 1, Http2Flag.NoFlags.create()));
            h2conn.request(5, POST, BLOCKING_PATH, WritableHeaders.create(), BufferData.create(new byte[0]));
            assertOkResponse(h2conn, 5);
        }
    }

    @Test
    void lowerUnusedStreamCannotOpenWhileHigherStreamIsActive(Http2TestClient client) throws InterruptedException {
        try (Http2TestConnection h2conn = client.createConnection()) {
            h2conn.request(3, POST, BLOCKING_PATH, WritableHeaders.create(), BufferData.create(new byte[0]));
            assertThat("Higher stream must be active before the lower HEADERS arrives",
                       requestsStarted.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS), is(true));

            Http2Headers headers = Http2Headers.create(WritableHeaders.create());
            headers.method(POST);
            headers.path(BLOCKING_PATH);
            headers.scheme(h2conn.clientUri().scheme());
            headers.authority(h2conn.clientUri().authority());
            h2conn.writer().writeHeaders(headers, 1,
                                         Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                         FlowControl.Outbound.NOOP);
            assertGoAwayError(h2conn, Http2ErrorCode.PROTOCOL);
        } finally {
            releaseHandlers.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2, 4, 5})
    void resetForIdleOrInvalidStreamClosesConnection(int streamId, Http2TestClient client) {
        try (Http2TestConnection h2conn = client.createConnection()) {
            releaseHandlers.countDown();
            h2conn.request(3, POST, BLOCKING_PATH, WritableHeaders.create(), BufferData.create(new byte[0]));
            assertOkResponse(h2conn, 3);

            h2conn.writer().write(new Http2RstStream(Http2ErrorCode.CANCEL)
                                         .toFrameData(null, streamId, Http2Flag.NoFlags.create()));
            assertGoAwayError(h2conn, Http2ErrorCode.PROTOCOL);
        }
    }

    @Test
    void delayedWindowUpdateForClosedStreamDoesNotCloseConnection(Http2TestClient client) throws InterruptedException {
        try (Http2TestConnection h2conn = client.createConnection()) {
            h2conn.request(1, POST, BLOCKING_PATH, WritableHeaders.create(), BufferData.create(new byte[0]));

            assertThat("Initial streams did not start",
                       requestsStarted.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS),
                       is(true));

            releaseHandlers.countDown();
            assertOkResponse(h2conn, 1);

            requestsStarted = new CountDownLatch(MAX_CONCURRENT_STREAMS);
            releaseHandlers = new CountDownLatch(1);

            h2conn.request(3, POST, BLOCKING_PATH, WritableHeaders.create(), BufferData.create(new byte[0]));
            assertThat("Second stream did not start",
                       requestsStarted.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS),
                       is(true));

            h2conn.writer().write(new Http2WindowUpdate(1)
                                          .toFrameData(null, 1, Http2Flag.NoFlags.create()));
            releaseHandlers.countDown();
            assertOkResponse(h2conn, 3);

            requestsStarted = new CountDownLatch(MAX_CONCURRENT_STREAMS);
            releaseHandlers = new CountDownLatch(1);

            h2conn.request(5, POST, BLOCKING_PATH, WritableHeaders.create(), BufferData.create(new byte[0]));
            assertThat("Third stream did not start",
                       requestsStarted.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS),
                       is(true));

            releaseHandlers.countDown();
            assertOkResponse(h2conn, 5);
        }
    }

    @Test
    void idlePriorityStreamDoesNotConsumeConcurrentStreamLimit(Http2TestClient client) {
        try (Http2TestConnection h2conn = client.createConnection()) {
            for (int streamId = 1; streamId < 20; streamId += 2) {
                h2conn.writer().write(new Http2Priority(false, 0, 16)
                                              .toFrameData(null, streamId, Http2Flag.NoFlags.create()));
            }
            releaseHandlers.countDown();

            h2conn.request(21, POST, BLOCKING_PATH, WritableHeaders.create(), BufferData.create(new byte[0]));
            assertOkResponse(h2conn, 21);
        }
    }

    @Test
    void activeStreamsConsumeConcurrentStreamLimit(Http2TestClient client) throws InterruptedException {
        try (Http2TestConnection h2conn = client.createConnection()) {
            h2conn.request(1, POST, BLOCKING_PATH, WritableHeaders.create(), BufferData.create(new byte[0]));

            assertThat("Initial streams did not start",
                       requestsStarted.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS),
                       is(true));

            h2conn.request(3, POST, BLOCKING_PATH, WritableHeaders.create(), BufferData.create(new byte[0]));
            for (;;) {
                Http2FrameData frame = h2conn.awaitNextFrame(TIMEOUT);
                assertThat("Timed out waiting for GOAWAY frame", frame, notNullValue());

                if (frame.header().type() == Http2FrameType.GO_AWAY) {
                    Http2GoAway goAway = Http2GoAway.create(frame.data());
                    assertThat(goAway.errorCode(), is(Http2ErrorCode.REFUSED_STREAM));
                    return;
                }
                if (frame.header().streamId() == 0) {
                    continue;
                }
                fail("Unexpected HTTP/2 frame " + frame.header().type() + " for stream " + frame.header().streamId());
            }
        } finally {
            releaseHandlers.countDown();
        }
    }

    @Test
    void synchronouslyResetStreamDoesNotConsumeConcurrentStreamLimit(Http2TestClient client) {
        try (Http2TestConnection h2conn = client.createConnection()) {
            WritableHeaders<?> headers = WritableHeaders.create();
            headers.add(HeaderNames.CONTENT_LENGTH, 1);

            Http2Headers h2Headers = Http2Headers.create(headers);
            h2Headers.method(POST);
            h2Headers.path(BLOCKING_PATH);
            h2Headers.scheme(h2conn.clientUri().scheme());
            h2Headers.authority(h2conn.clientUri().authority());
            h2conn.writer().writeHeaders(h2Headers,
                                         1,
                                         Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                         FlowControl.Outbound.NOOP);

            for (;;) {
                Http2FrameData frame = h2conn.awaitNextFrame(TIMEOUT);
                assertThat("Timed out waiting for RST_STREAM frame", frame, notNullValue());

                if (frame.header().type() == Http2FrameType.GO_AWAY) {
                    Http2GoAway goAway = Http2GoAway.create(frame.data());
                    fail("Unexpected GOAWAY " + goAway.errorCode() + ": "
                                 + frame.data().readString(frame.data().available()));
                }
                if (frame.header().streamId() == 0) {
                    continue;
                }
                assertThat("Unexpected response stream", frame.header().streamId(), is(1));
                assertThat("Unexpected frame type", frame.header().type(), is(Http2FrameType.RST_STREAM));
                Http2RstStream rstStream = Http2RstStream.create(frame.data());
                assertThat(rstStream.errorCode(), is(Http2ErrorCode.PROTOCOL));
                break;
            }
            releaseHandlers.countDown();

            h2conn.request(3, POST, BLOCKING_PATH, WritableHeaders.create(), BufferData.create(new byte[0]));
            assertOkResponse(h2conn, 3);
        }
    }

    @Test
    void decodedHeadersForLocallyResetRequestStillUseLocalLimit(Http2TestClient client) {
        try (Http2TestConnection h2conn = client.createConnection()) {
            WritableHeaders<?> headers = WritableHeaders.create();
            headers.add(HeaderNames.CONTENT_LENGTH, 1);

            Http2Headers h2Headers = Http2Headers.create(headers);
            h2Headers.method(POST);
            h2Headers.path(BLOCKING_PATH);
            h2Headers.scheme(h2conn.clientUri().scheme());
            h2Headers.authority(h2conn.clientUri().authority());
            h2conn.writer().writeHeaders(h2Headers,
                                         1,
                                         Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                         FlowControl.Outbound.NOOP);
            BufferData data = BufferData.create(new byte[2]);
            h2conn.writer().writeData(
                    new Http2FrameData(Http2FrameHeader.create(data.available(),
                                                               Http2FrameTypes.DATA,
                                                               Http2Flag.DataFlags.create(0),
                                                               1),
                                       data),
                    FlowControl.Outbound.NOOP);

            for (;;) {
                Http2FrameData frame = h2conn.awaitNextFrame(TIMEOUT);
                assertThat("Timed out waiting for RST_STREAM frame", frame, notNullValue());

                if (frame.header().type() == Http2FrameType.GO_AWAY) {
                    Http2GoAway goAway = Http2GoAway.create(frame.data());
                    fail("Unexpected GOAWAY " + goAway.errorCode() + ": "
                                 + frame.data().readString(frame.data().available()));
                }
                if (frame.header().streamId() == 0) {
                    continue;
                }
                assertThat("Unexpected response stream", frame.header().streamId(), is(1));
                assertThat("Unexpected frame type", frame.header().type(), is(Http2FrameType.RST_STREAM));
                Http2RstStream rstStream = Http2RstStream.create(frame.data());
                assertThat(rstStream.errorCode(), is(Http2ErrorCode.PROTOCOL));
                break;
            }

            byte[] headerBlock = new byte[20];
            Arrays.fill(headerBlock, (byte) 0x90);
            h2conn.writer().write(new Http2FrameData(
                    Http2FrameHeader.create(headerBlock.length,
                                            Http2FrameTypes.HEADERS,
                                            Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                            1),
                    BufferData.create(headerBlock)));

            for (;;) {
                Http2FrameData frame = h2conn.awaitNextFrame(TIMEOUT);
                assertThat("Timed out waiting for GOAWAY frame", frame, notNullValue());

                if (frame.header().type() != Http2FrameType.GO_AWAY) {
                    continue;
                }
                Http2GoAway goAway = Http2GoAway.create(frame.data());
                assertThat(goAway.errorCode(), is(Http2ErrorCode.ENHANCE_YOUR_CALM));
                return;
            }
        }
    }

    private void assertGoAwayError(Http2TestConnection h2conn, Http2ErrorCode errorCode) {
        for (;;) {
            Http2FrameData frame = h2conn.awaitNextFrame(TIMEOUT);
            assertThat("Timed out waiting for GOAWAY", frame, notNullValue());

            if (frame.header().type() != Http2FrameType.GO_AWAY) {
                continue;
            }

            Http2GoAway goAway = Http2GoAway.create(frame.data());
            assertThat(goAway.errorCode(), is(errorCode));
            return;
        }
    }

    private void assertOkResponse(Http2TestConnection h2conn, int streamId) {
        boolean headersSeen = false;
        boolean dataSeen = false;

        while (!headersSeen || !dataSeen) {
            Http2FrameData frame = h2conn.awaitNextFrame(TIMEOUT);
            assertThat("Timed out waiting for response frame", frame, notNullValue());

            if (frame.header().type() == Http2FrameType.GO_AWAY) {
                Http2GoAway goAway = Http2GoAway.create(frame.data());
                fail("Unexpected GOAWAY " + goAway.errorCode() + ": " + frame.data().readString(frame.data().available()));
            }
            if (frame.header().streamId() == 0) {
                continue;
            }
            if (frame.header().type() == Http2FrameType.RST_STREAM
                    && frame.header().streamId() < streamId) {
                assertThat(Http2RstStream.create(frame.data()).errorCode(), is(Http2ErrorCode.NO_ERROR));
                continue;
            }
            assertThat("Unexpected response stream", frame.header().streamId(), is(streamId));

            if (frame.header().type() == Http2FrameType.HEADERS) {
                Http2Headers headers = Http2Headers.create(null, responseDynamicTable, responseHuffman, frame);
                assertThat(headers.status(), is(Status.OK_200));
                headersSeen = true;
            } else if (frame.header().type() == Http2FrameType.DATA) {
                assertThat(frame.header().flags(Http2FrameTypes.DATA).endOfStream(), is(true));
                dataSeen = true;
            } else {
                fail("Unexpected HTTP/2 frame " + frame.header().type() + " for stream " + frame.header().streamId());
            }
        }
    }
}
