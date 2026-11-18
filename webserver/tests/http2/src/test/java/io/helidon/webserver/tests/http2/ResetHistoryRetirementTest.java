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

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.Socket;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.common.buffers.BufferData;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2GoAway;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2HuffmanDecoder;
import io.helidon.http.http2.Http2HuffmanEncoder;
import io.helidon.http.http2.Http2Priority;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.http.http2.Http2Setting;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2Util;
import io.helidon.http.http2.Http2WindowUpdate;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http2.Http2Config;
import io.helidon.webserver.http2.Http2ConnectionSelector;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;

@Timeout(20)
class ResetHistoryRetirementTest {
    @Test
    void matchingAcknowledgmentsPermitMoreThanTheResetHistoryCapacity() throws Exception {
        WebServer server = server();
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            Wire peer = new Wire(socket);
            for (int i = 0; i < 70; i++) {
                int streamId = 2 * i + 1;
                peer.requestReset(streamId);
                byte[] ping = peer.awaitResetAndPing(streamId);
                peer.acknowledge(ping);
            }
            peer.requestHealthy(141);
            peer.awaitHealthy(141);
        } finally {
            server.stop();
        }
    }

    @Test
    void missingAcknowledgmentsKeepResetHistoryBounded() throws Exception {
        LinkedBlockingQueue<Thread> workers = new LinkedBlockingQueue<>();
        WebServer server = server(1, workers, new AtomicInteger());
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            Wire peer = new Wire(socket);
            for (int i = 0; i < 64; i++) {
                int streamId = 2 * i + 1;
                peer.requestReset(streamId);
                peer.awaitResetAndPing(streamId);
                joinWorker(workers);
            }
            peer.sendHeaders(129, Method.POST, "/reset", false);
            assertThat("the final request is active", workers.poll(3, TimeUnit.SECONDS), notNullValue());
            // A zero increment resets this active stream synchronously on the connection thread.
            // Its next loop detects the 65th retained reset; no client writes race that closure.
            peer.send(new Http2WindowUpdate(0).toFrameData(Http2Settings.create(), 129,
                                                         Http2Flag.NoFlags.create(0)));
            peer.awaitGoAway(Http2ErrorCode.ENHANCE_YOUR_CALM);
        } finally {
            server.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void acknowledgmentsRetireOnlyTheirOwnStreamEvenInReverseOrder(boolean reverse) throws Exception {
        WebServer server = server();
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            Wire peer = new Wire(socket);
            peer.requestReset(1);
            byte[] first = peer.awaitResetAndPing(1);
            peer.requestReset(3);
            byte[] second = peer.awaitResetAndPing(3);
            assertThat("outstanding resets use distinct tokens", second, not(first));
            int stillTracked = reverse ? 1 : 3;
            peer.acknowledge(reverse ? second : first);
            // DATA already in flight for the unacknowledged reset remains discardable.
            peer.sendData(stillTracked, new byte[] {7});
            peer.requestHealthy(5);
            peer.awaitHealthy(5);

            peer.acknowledge(reverse ? first : second);
            peer.sendData(stillTracked, new byte[] {8});
            peer.awaitGoAway(Http2ErrorCode.PROTOCOL);
        } finally {
            server.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void wrongAndStaleAcknowledgmentsDoNotRetireAnOutstandingReset(boolean stale) throws Exception {
        WebServer server = server();
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            Wire peer = new Wire(socket);
            peer.requestReset(1);
            byte[] token = peer.awaitResetAndPing(1);
            byte[] wrong = new byte[Long.BYTES]; // Zero is never a server-generated reset token.
            int trackedStream = 1;
            if (stale) {
                peer.acknowledge(token);
                wrong = token;
                peer.requestReset(3);
                token = peer.awaitResetAndPing(3);
                trackedStream = 3;
            }
            peer.acknowledge(wrong);
            peer.sendData(trackedStream, new byte[] {7});
            peer.requestHealthy(5);
            peer.awaitHealthy(5);

            peer.acknowledge(token);
            peer.sendData(trackedStream, new byte[] {8});
            peer.awaitGoAway(Http2ErrorCode.PROTOCOL);
        } finally {
            server.stop();
        }
    }

    @Test
    void handlerFailureRegistersHistoryBeforePublishingTheReset() throws Exception {
        // Leave the request unfinished without finite-payload cleanup waiting for further DATA first.
        WebServer server = server(-1);
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            Wire peer = new Wire(socket);
            peer.sendHeaders(1, Method.POST, "/failure", false);
            byte[] token = peer.awaitResetAndPing(1, Http2ErrorCode.PROTOCOL);
            peer.acknowledge(token);
            peer.requestHealthy(3);
            peer.awaitHealthy(3);
        } finally {
            server.stop();
        }
    }

    @Test
    void acknowledgedResetCannotBeReusedAfterHigherStreamCleanup() throws Exception {
        LinkedBlockingQueue<Thread> workers = new LinkedBlockingQueue<>();
        AtomicInteger healthyInvocations = new AtomicInteger();
        WebServer server = server(1, workers, healthyInvocations);
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            Wire peer = new Wire(socket);
            peer.requestReset(1);
            byte[] first = peer.awaitResetAndPing(1);
            joinWorker(workers);
            peer.requestReset(3);
            peer.awaitResetAndPing(3);
            joinWorker(workers);
            peer.acknowledge(first);
            peer.roundTrip();

            peer.requestHealthy(1);
            peer.awaitRejectedHeaders(1);
            assertThat("the reused stream cannot reach application routing", healthyInvocations.get(), is(0));
        } finally {
            server.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void skippedLowerStreamCannotOpenAfterHigherStreamCleanup(boolean priorityHint) throws Exception {
        LinkedBlockingQueue<Thread> workers = new LinkedBlockingQueue<>();
        AtomicInteger healthyInvocations = new AtomicInteger();
        WebServer server = server(1, workers, healthyInvocations);
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            Wire peer = new Wire(socket);
            if (priorityHint) {
                peer.send(new Http2Priority(false, 0, 16).toFrameData(Http2Settings.create(), 1,
                                                                    Http2Flag.NoFlags.create(0)));
            }
            peer.requestReset(3);
            byte[] token = peer.awaitResetAndPing(3);
            joinWorker(workers);
            peer.acknowledge(token);
            peer.roundTrip();

            peer.requestHealthy(1);
            peer.awaitRejectedHeaders(1);
            assertThat("the skipped stream cannot reach application routing", healthyInvocations.get(), is(0));
        } finally {
            server.stop();
        }
    }

    @Test
    void existingLowerStreamAcceptsTrailersAfterHigherStreamCleanup() throws Exception {
        LinkedBlockingQueue<Thread> workers = new LinkedBlockingQueue<>();
        AtomicInteger healthyInvocations = new AtomicInteger();
        WebServer server = server(1, workers, healthyInvocations, 2);
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            Wire peer = new Wire(socket);
            peer.sendHeaders(1, Method.POST, "/body", false);
            Thread lowerWorker = workers.poll(3, TimeUnit.SECONDS);
            assertThat("the lower stream remains active", lowerWorker, notNullValue());
            peer.requestReset(3);
            byte[] token = peer.awaitResetAndPing(3);
            joinWorker(workers);
            peer.acknowledge(token);
            peer.roundTrip();

            peer.sendData(1, new byte[] {1});
            peer.sendTrailers(1);
            peer.awaitHealthy(1);
            assertThat(lowerWorker.join(Duration.ofSeconds(3)), is(true));
            peer.requestHealthy(5);
            peer.awaitHealthy(5);
            joinWorker(workers);
            assertThat("the existing lower stream and fresh stream reached routing", healthyInvocations.get(), is(2));
        } finally {
            server.stop();
        }
    }

    private static void joinWorker(LinkedBlockingQueue<Thread> workers) throws InterruptedException {
        Thread worker = workers.poll(3, TimeUnit.SECONDS);
        assertThat("the request handler ran", worker, notNullValue());
        assertThat("the stream worker completed cleanup", worker.join(Duration.ofSeconds(3)), is(true));
    }

    private static WebServer server() {
        return server(1);
    }

    private static WebServer server(long maxPayloadSize) {
        return server(maxPayloadSize, new LinkedBlockingQueue<>(), new AtomicInteger());
    }

    private static WebServer server(long maxPayloadSize,
                                    LinkedBlockingQueue<Thread> workers,
                                    AtomicInteger healthyInvocations) {
        return server(maxPayloadSize, workers, healthyInvocations, 1);
    }

    private static WebServer server(long maxPayloadSize,
                                    LinkedBlockingQueue<Thread> workers,
                                    AtomicInteger healthyInvocations,
                                    int maxConcurrentStreams) {
        Http2Config config = Http2Config.builder().maxConcurrentStreams(maxConcurrentStreams).maxRapidResets(-1).build();
        return WebServer.builder()
                .host("127.0.0.1").port(0).shutdownHook(false)
                .shutdownGracePeriod(Duration.ofSeconds(1))
                .maxPayloadSize(maxPayloadSize)
                .protocolsDiscoverServices(false)
                .connectionSelectorProvidersDiscoverServices(false)
                .addConnectionSelector(Http2ConnectionSelector.builder().http2Config(config).build())
                .routing(rules -> rules.post("/reset", (_, response) -> {
                    workers.add(Thread.currentThread());
                    response.send();
                })
                        .post("/failure", (_, response) -> {
                            response.send();
                            throw new CloseConnectionException("Expected handler failure",
                                                               new Http2Exception(Http2ErrorCode.PROTOCOL, "Invalid request"));
                        })
                        .post("/body", (request, response) -> {
                            workers.add(Thread.currentThread());
                            healthyInvocations.incrementAndGet();
                            request.content().consume();
                            response.send("ok");
                        })
                        .get("/healthy", (_, response) -> {
                            workers.add(Thread.currentThread());
                            healthyInvocations.incrementAndGet();
                            response.send("ok");
                        }))
                .build().start();
    }

    private static final class Wire {
        private final Socket socket;
        private final DataInputStream input;
        private final Http2Headers.DynamicTable requestTable =
                Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
        private final Http2Headers.DynamicTable responseTable =
                Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
        private final Http2HuffmanEncoder encoder = Http2HuffmanEncoder.create();
        private final Http2HuffmanDecoder decoder = Http2HuffmanDecoder.create();

        private Wire(Socket socket) throws IOException {
            this.socket = socket;
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(3000);
            input = new DataInputStream(socket.getInputStream());
            socket.getOutputStream().write(Http2Util.prefaceData().readBytes());
            send(Http2Settings.create().toFrameData(Http2Settings.create(), 0, Http2Flag.SettingsFlags.create(0)));
            Http2FrameData frame;
            do {
                frame = read();
                assertThat("handshake keeps the connection open", frame.header().type(), not(Http2FrameType.GO_AWAY));
            } while (frame.header().type() != Http2FrameType.SETTINGS
                    || !frame.header().flags(Http2FrameTypes.SETTINGS).ack());
        }

        private void requestReset(int streamId) throws IOException {
            sendHeaders(streamId, Method.POST, "/reset", false);
            sendData(streamId, new byte[] {1, 2});
        }

        private void requestHealthy(int streamId) throws IOException {
            sendHeaders(streamId, Method.GET, "/healthy", true);
        }

        private void sendHeaders(int streamId, Method method, String path, boolean endStream) throws IOException {
            Http2Headers headers = Http2Headers.create(WritableHeaders.create())
                    .method(method).scheme("http").path(path).authority("localhost");
            BufferData block = BufferData.growing(128);
            headers.write(requestTable, encoder, block);
            send(new Http2FrameData(Http2FrameHeader.create(block.available(), Http2FrameTypes.HEADERS,
                    Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | (endStream ? Http2Flag.END_OF_STREAM : 0)),
                    streamId), block));
        }

        private void sendTrailers(int streamId) throws IOException {
            send(new Http2FrameData(Http2FrameHeader.create(0, Http2FrameTypes.HEADERS,
                    Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                    streamId), BufferData.empty()));
        }

        private void sendData(int streamId, byte[] bytes) throws IOException {
            send(new Http2FrameData(Http2FrameHeader.create(bytes.length, Http2FrameTypes.DATA,
                    Http2Flag.DataFlags.create(0), streamId), BufferData.create(bytes)));
        }

        private byte[] awaitResetAndPing(int streamId) throws IOException {
            return awaitResetAndPing(streamId, Http2ErrorCode.NO_ERROR);
        }

        private byte[] awaitResetAndPing(int streamId, Http2ErrorCode code) throws IOException {
            boolean resetSeen = false;
            for (;;) {
                Http2FrameData frame = read();
                assertThat("a tracked reset keeps the connection open", frame.header().type(), not(Http2FrameType.GO_AWAY));
                if (frame.header().type() == Http2FrameType.RST_STREAM) {
                    assertThat(frame.header().streamId(), is(streamId));
                    assertThat(Http2RstStream.create(frame.data()).errorCode(), is(code));
                    resetSeen = true;
                } else if (frame.header().type() == Http2FrameType.PING && !frame.header().flags(Http2FrameTypes.PING).ack()) {
                    assertThat("the reset must be published before its retirement PING", resetSeen, is(true));
                    return frame.data().readBytes();
                }
            }
        }

        private void roundTrip() throws IOException {
            byte[] payload = new byte[] {42, 11, 39, 22, 7, 9, 6, 5};
            send(new Http2FrameData(Http2FrameHeader.create(Long.BYTES, Http2FrameTypes.PING,
                    Http2Flag.PingFlags.create(0), 0), BufferData.create(payload)));
            for (;;) {
                Http2FrameData frame = read();
                assertThat(frame.header().type(), not(Http2FrameType.GO_AWAY));
                if (frame.header().type() == Http2FrameType.PING && frame.header().flags(Http2FrameTypes.PING).ack()) {
                    assertThat(Arrays.equals(frame.data().readBytes(), payload), is(true));
                    return;
                }
            }
        }

        private void awaitRejectedHeaders(int streamId) throws IOException {
            for (;;) {
                Http2FrameData frame = read();
                if (frame.header().streamId() == streamId) {
                    assertThat("rejected HEADERS cannot receive a response", frame.header().type(), not(Http2FrameType.HEADERS));
                    assertThat("rejected HEADERS cannot receive response DATA", frame.header().type(), not(Http2FrameType.DATA));
                }
                if (frame.header().type() == Http2FrameType.GO_AWAY) {
                    assertThat(Http2GoAway.create(frame.data()).errorCode(), is(Http2ErrorCode.PROTOCOL));
                    return;
                }
            }
        }

        private void awaitGoAway(Http2ErrorCode expected) throws IOException {
            for (;;) {
                Http2FrameData frame = read();
                if (frame.header().type() == Http2FrameType.GO_AWAY) {
                    assertThat(Http2GoAway.create(frame.data()).errorCode(), is(expected));
                    return;
                }
            }
        }

        private void acknowledge(byte[] payload) throws IOException {
            assertThat(payload.length, is(Long.BYTES));
            send(new Http2FrameData(Http2FrameHeader.create(payload.length, Http2FrameTypes.PING,
                    Http2Flag.PingFlags.create(Http2Flag.ACK), 0), BufferData.create(payload)));
        }

        private void awaitHealthy(int streamId) throws IOException {
            for (;;) {
                Http2FrameData frame = read();
                assertThat("a healthy sibling keeps the connection open", frame.header().type(), not(Http2FrameType.GO_AWAY));
                assertThat("a healthy sibling is not reset", frame.header().type(), not(Http2FrameType.RST_STREAM));
                if (frame.header().streamId() == streamId && frame.header().type() == Http2FrameType.DATA) {
                    assertThat(frame.data().readString(frame.header().length()), is("ok"));
                    assertThat(frame.header().flags(Http2FrameTypes.DATA).endOfStream(), is(true));
                    return;
                }
            }
        }

        private void send(Http2FrameData frame) throws IOException {
            socket.getOutputStream().write(frame.header().write().readBytes());
            socket.getOutputStream().write(frame.data().readBytes());
            socket.getOutputStream().flush();
        }

        private Http2FrameData read() throws IOException {
            byte[] headerBytes = input.readNBytes(Http2FrameHeader.LENGTH);
            if (headerBytes.length != Http2FrameHeader.LENGTH) {
                throw new EOFException("EOF before HTTP/2 frame header");
            }
            Http2FrameHeader header = Http2FrameHeader.create(BufferData.create(headerBytes));
            byte[] payload = input.readNBytes(header.length());
            if (payload.length != header.length()) {
                throw new EOFException("EOF within HTTP/2 frame payload");
            }
            Http2FrameData frame = new Http2FrameData(header, BufferData.create(payload));
            if (header.type() == Http2FrameType.SETTINGS && !header.flags(Http2FrameTypes.SETTINGS).ack()) {
                send(Http2Settings.create().toFrameData(Http2Settings.create(), 0,
                                                       Http2Flag.SettingsFlags.create(Http2Flag.ACK)));
            } else if (header.type() == Http2FrameType.HEADERS) {
                assertThat(header.flags(Http2FrameTypes.HEADERS).endOfHeaders(), is(true));
                Http2Headers headers = Http2Headers.create(null, responseTable, decoder,
                                                           new Http2FrameData(header, frame.data().copy()));
                assertThat(headers.status(), is(Status.OK_200));
            }
            return frame;
        }
    }
}
