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
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.common.buffers.BufferData;
import io.helidon.http.Status;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2GoAway;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2HuffmanDecoder;
import io.helidon.http.http2.Http2Setting;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2Util;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.Handler;
import io.helidon.webserver.http2.Http2Config;
import io.helidon.webserver.http2.Http2ConnectionSelector;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

@Timeout(15)
class DecodedHeaderFieldCountTest {
    @ParameterizedTest
    @CsvSource({"8192, false", "8192, true", "100000, false", "100000, true"})
    void exactDefaultLimitIncludesPseudoAndRepeatedFields(int byteBudget, boolean continuation) throws Exception {
        assertHeaderBlock(byteBudget, continuation, 1024, true);
    }

    @ParameterizedTest
    @CsvSource({"8192, false", "8192, true", "100000, false", "100000, true"})
    void oneFieldOverDefaultLimitIsRejectedBeforeRouting(int byteBudget, boolean continuation) throws Exception {
        assertHeaderBlock(byteBudget, continuation, 1025, false);
    }

    @ParameterizedTest
    @CsvSource({"4, 4, true", "4, 5, false", "5, 5, true", "5, 6, false"})
    void configuredLimitCountsEveryFieldAcrossContinuation(int limit, int fields, boolean accepted) throws Exception {
        assertHeaderBlock(countLimitedConfig(limit), true, fields, accepted, false);
    }

    @Test
    void fieldCountRestartsForTheNextRequestOnTheConnection() throws Exception {
        AtomicInteger routed = new AtomicInteger();
        WebServer server = startServer(countLimitedConfig(4), routed);
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            Wire peer = new Wire(socket);
            peer.sendHeaderBlock(1, 4, false, false);
            peer.readSuccessfulResponse(peer.readApplicationFrame(), 1);
            peer.sendHeaderBlock(3, 4, true, false);
            peer.readSuccessfulResponse(peer.readApplicationFrame(), 3);
        } finally {
            server.stop();
        }
        assertThat(routed.get(), is(2));
    }

    @Test
    void tableSizeUpdateDoesNotConsumeAFieldCountSlot() throws Exception {
        assertHeaderBlock(countLimitedConfig(4), false, 4, true, true);
    }

    @ParameterizedTest
    @ValueSource(ints = {4, 5})
    void trailersHaveAnIndependentFieldCountLimit(int trailerFields) throws Exception {
        CountDownLatch handlerEntered = new CountDownLatch(1);
        WebServer server = startServer(countLimitedConfig(4), (request, response) -> {
            handlerEntered.countDown();
            request.content().consume();
            response.send("ok");
        });
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            Wire peer = new Wire(socket);
            peer.sendHeaderBlock(1, 4, false, false, false);
            assertThat("the initial four-field request reaches its handler", handlerEntered.await(5, TimeUnit.SECONDS), is(true));
            peer.sendTrailers(1, trailerFields);
            Http2FrameData first = peer.readApplicationFrame();
            if (trailerFields == 4) {
                peer.readSuccessfulResponse(first, 1);
            } else {
                assertThat(first.header().type(), is(Http2FrameType.GO_AWAY));
                assertThat(Http2GoAway.create(first.data()).errorCode(), is(Http2ErrorCode.ENHANCE_YOUR_CALM));
            }
        } finally {
            server.stop();
        }
    }

    private static Http2Config countLimitedConfig(int limit) {
        return Http2Config.builder()
                .maxHeadersSize(8192)
                .maxHeaderListSize(128_000)
                .maxHeaderFieldCount(limit)
                .build();
    }

    private static void assertHeaderBlock(int byteBudget,
                                          boolean continuation,
                                          int fields,
                                          boolean accepted) throws Exception {
        Http2Config config = Http2Config.builder()
                .maxHeadersSize(byteBudget)
                .maxHeaderListSize(128_000)
                .build();
        assertHeaderBlock(config, continuation, fields, accepted, false);
    }

    private static WebServer startServer(Http2Config config, AtomicInteger routed) {
        return startServer(config, (_, response) -> {
            routed.incrementAndGet();
            response.send("ok");
        });
    }

    private static WebServer startServer(Http2Config config, Handler handler) {
        return WebServer.builder()
                .host("127.0.0.1")
                .port(0)
                .shutdownHook(false)
                .shutdownGracePeriod(Duration.ofSeconds(1))
                .protocolsDiscoverServices(false)
                .connectionSelectorProvidersDiscoverServices(false)
                .addConnectionSelector(Http2ConnectionSelector.builder().http2Config(config).build())
                .routing(rules -> rules.get("/", handler))
                .build().start();
    }

    private static void assertHeaderBlock(Http2Config config,
                                          boolean continuation,
                                          int fields,
                                          boolean accepted,
                                          boolean tableSizeUpdate) throws Exception {
        AtomicInteger routed = new AtomicInteger();
        WebServer server = startServer(config, routed);
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            Wire peer = new Wire(socket);
            peer.sendHeaderBlock(1, fields, continuation, tableSizeUpdate);
            Http2FrameData first = peer.readApplicationFrame();
            if (accepted) {
                peer.readSuccessfulResponse(first, 1);
            } else {
                assertThat(first.header().type(), is(Http2FrameType.GO_AWAY));
                assertThat(Http2GoAway.create(first.data()).errorCode(), is(Http2ErrorCode.ENHANCE_YOUR_CALM));
            }
        } finally {
            server.stop();
        }
        assertThat("field-count rejection must happen before the handler is invoked", routed.get(), is(accepted ? 1 : 0));
    }

    private static final class Wire {
        private final Socket socket;
        private final DataInputStream input;
        private final Http2Headers.DynamicTable responseTable =
                Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
        private final Http2HuffmanDecoder responseHuffman = Http2HuffmanDecoder.create();

        private Wire(Socket socket) throws IOException {
            this.socket = socket;
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(5000);
            input = new DataInputStream(socket.getInputStream());
            socket.getOutputStream().write(Http2Util.prefaceData().readBytes());
            send(Http2Settings.create().toFrameData(Http2Settings.create(), 0, Http2Flag.SettingsFlags.create(0)));
            Http2FrameData frame;
            do {
                frame = read();
                if (frame.header().type() == Http2FrameType.GO_AWAY) {
                    throw new IOException("Unexpected GOAWAY during the SETTINGS handshake");
                }
            } while (frame.header().type() != Http2FrameType.SETTINGS
                    || !frame.header().flags(Http2FrameTypes.SETTINGS).ack());
        }

        private void sendHeaderBlock(int streamId, int fields, boolean continuation, boolean tableSizeUpdate) throws IOException {
            sendHeaderBlock(streamId, fields, continuation, tableSizeUpdate, true);
        }

        private void sendHeaderBlock(int streamId,
                                      int fields,
                                      boolean continuation,
                                      boolean tableSizeUpdate,
                                      boolean endStream) throws IOException {
            BufferData block = BufferData.growing(2048);
            if (tableSizeUpdate) {
                block.write(0x20); // A zero-sized HPACK dynamic table does not add a decoded field.
            }
            block.write(0x82); // Static indexed :method GET.
            block.write(0x86); // Static indexed :scheme http.
            block.write(0x84); // Static indexed :path /.
            block.write(0x01); // Literal :authority, using its indexed name without indexing the value.
            byte[] authority = "localhost".getBytes(StandardCharsets.US_ASCII);
            block.write(authority.length);
            block.write(authority);
            byte[] repeatedAccept = new byte[fields - 4];
            Arrays.fill(repeatedAccept, (byte) 0x93); // Static indexed accept with an empty value.
            block.write(repeatedAccept);
            byte[] encoded = block.readBytes();
            int endStreamFlag = endStream ? Http2Flag.END_OF_STREAM : 0;
            if (continuation) {
                // The final field crosses the frame boundary; neither repeated names nor pseudo fields may be discounted.
                send(new Http2FrameData(Http2FrameHeader.create(encoded.length - 1, Http2FrameTypes.HEADERS,
                        Http2Flag.HeaderFlags.create(endStreamFlag), streamId),
                        BufferData.create(Arrays.copyOf(encoded, encoded.length - 1))));
                send(new Http2FrameData(Http2FrameHeader.create(1, Http2FrameTypes.CONTINUATION,
                        Http2Flag.ContinuationFlags.create(Http2Flag.END_OF_HEADERS), streamId),
                        BufferData.create(new byte[] {encoded[encoded.length - 1]})));
            } else {
                send(new Http2FrameData(Http2FrameHeader.create(encoded.length, Http2FrameTypes.HEADERS,
                        Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | endStreamFlag), streamId),
                        BufferData.create(encoded)));
            }
        }

        private void sendTrailers(int streamId, int fields) throws IOException {
            BufferData block = BufferData.growing(128);
            byte[] name = "x-test-trailer".getBytes(StandardCharsets.US_ASCII);
            for (int i = 0; i < fields; i++) {
                block.write(0); // Literal custom trailer without indexing or a pseudoheader.
                block.write(name.length);
                block.write(name);
                block.write(0); // Empty value.
            }
            byte[] encoded = block.readBytes();
            send(new Http2FrameData(Http2FrameHeader.create(encoded.length, Http2FrameTypes.HEADERS,
                    Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM), streamId),
                    BufferData.create(encoded)));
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
            byte[] data = input.readNBytes(header.length());
            if (data.length != header.length()) {
                throw new EOFException("EOF within HTTP/2 frame payload");
            }
            Http2FrameData frame = new Http2FrameData(header, BufferData.create(data));
            if (header.type() == Http2FrameType.SETTINGS && !header.flags(Http2FrameTypes.SETTINGS).ack()) {
                send(Http2Settings.create().toFrameData(Http2Settings.create(), 0,
                                                       Http2Flag.SettingsFlags.create(Http2Flag.ACK)));
            }
            return frame;
        }

        private Http2FrameData readApplicationFrame() throws IOException {
            for (;;) {
                Http2FrameData frame = read();
                if (frame.header().type() != Http2FrameType.SETTINGS && frame.header().type() != Http2FrameType.WINDOW_UPDATE) {
                    return frame;
                }
            }
        }

        private void readSuccessfulResponse(Http2FrameData first, int streamId) throws IOException {
            assertThat(first.header().type(), is(Http2FrameType.HEADERS));
            assertThat(first.header().streamId(), is(streamId));
            assertThat(first.header().flags(Http2FrameTypes.HEADERS).endOfHeaders(), is(true));
            Http2Headers headers = Http2Headers.create(null, responseTable, responseHuffman, first);
            assertThat(headers.status(), is(Status.OK_200));
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            Http2FrameData data;
            do {
                data = readApplicationFrame();
                assertThat(data.header().type(), is(Http2FrameType.DATA));
                assertThat(data.header().streamId(), is(streamId));
                body.writeBytes(data.data().readBytes());
            } while (!data.header().flags(Http2FrameTypes.DATA).endOfStream());
            assertThat(body.toString(StandardCharsets.US_ASCII), is("ok"));
        }
    }
}
