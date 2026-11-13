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

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.common.buffers.BufferData;
import io.helidon.http.HeaderNames;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentDecoder;
import io.helidon.http.encoding.ContentEncoder;
import io.helidon.http.encoding.ContentEncoding;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.http2.FlowControl;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2HuffmanDecoder;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.http.http2.Http2Setting;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http2.Http2Config;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;
import io.helidon.webserver.testing.junit5.http2.Http2TestClient;
import io.helidon.webserver.testing.junit5.http2.Http2TestConnection;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;

@ServerTest
class EarlyResponseDecoderCloseTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final ConcurrentHashMap<String, Probe> PROBES = new ConcurrentHashMap<>();

    @SetUpServer
    static void server(WebServerConfig.Builder server) {
        server.addProtocol(Http2Config.create())
                .contentEncoding(ContentEncodingContext.builder().addContentEncoding(new TestEncoding()).build());
    }

    @SetUpRoute
    static void routing(HttpRouting.Builder routing) {
        routing.get("/healthy", (request, response) -> response.send("ok"))
                .post("/early", (request, response) -> {
                    Probe probe = PROBES.get(request.headers().get(HeaderNames.create("x-probe-id")).get());
                    request.streamFilter(input -> new FilterInputStream(input) {
                        @Override
                        public void close() throws IOException {
                            probe.closes.incrementAndGet();
                            try {
                                if (probe.mode.equals("read")) {
                                    probe.closeRead = in.read();
                                }
                                super.close();
                                if (probe.mode.equals("throw")) {
                                    throw new IOException("test decoder close failure");
                                }
                            } finally {
                                probe.closed.complete(null);
                            }
                        }
                    });
                    InputStream input = request.content().inputStream();
                    assertThat(input.read(), is(42));
                    if (probe.mode.equals("application")) {
                        input.close();
                    }
                    response.send("done");
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"framework", "application", "read", "throw"})
    void earlyResponseReleasesDecoderWithoutWaitingForUpload(String mode, Http2TestClient client) throws Exception {
        String id = UUID.randomUUID().toString();
        Probe probe = new Probe(mode);
        PROBES.put(id, probe);
        try (Http2TestConnection connection = client.createConnection()) {
            Http2Headers.DynamicTable responseTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2Headers headers = Http2Headers.create(WritableHeaders.create()
                                                              .add(HeaderNames.CONTENT_ENCODING, "test-decoder")
                                                              .add(HeaderNames.create("x-probe-id"), id));
            headers.method(Method.POST);
            headers.path("/early");
            headers.scheme(connection.clientUri().scheme());
            headers.authority(connection.clientUri().authority());
            connection.writer().writeHeaders(headers, 1, Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                             FlowControl.Outbound.NOOP);
            // Neither this DATA frame nor any later frame finishes the upload.
            connection.writer().write(new Http2FrameData(
                    Http2FrameHeader.create(1, Http2FrameTypes.DATA, Http2Flag.DataFlags.create(0), 1),
                    BufferData.create(new byte[] {42})));

            assertResponse(connection, responseTable, 1, "done");
            probe.closed.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(probe.closes.get(), is(1));
            if (mode.equals("read")) {
                assertThat("decoder close cannot resume the unfinished upload", probe.closeRead, is(-1));
            }

            connection.request(3, Method.GET, "/healthy", WritableHeaders.create(), BufferData.create(new byte[0]));
            assertResponse(connection, responseTable, 3, "ok");
            assertThat(probe.closes.get(), is(1));
        } finally {
            PROBES.remove(id);
        }
    }

    private static void assertResponse(Http2TestConnection connection,
                                       Http2Headers.DynamicTable responseTable,
                                       int streamId,
                                       String expectedBody) {
        Http2FrameData frame = nextStreamFrame(connection, streamId);
        assertThat(frame.header().type(), is(Http2FrameType.HEADERS));
        assertThat(Http2Headers.create(null, responseTable, Http2HuffmanDecoder.create(), frame).status(), is(Status.OK_200));
        boolean ended = frame.header().flags(Http2FrameTypes.HEADERS).endOfStream();
        StringBuilder body = new StringBuilder();
        while (!ended) {
            frame = nextStreamFrame(connection, streamId);
            assertThat(frame.header().type(), is(Http2FrameType.DATA));
            body.append(frame.data().readString(frame.data().available()));
            ended = frame.header().flags(Http2FrameTypes.DATA).endOfStream();
        }
        assertThat(body.toString(), is(expectedBody));
    }

    private static Http2FrameData nextStreamFrame(Http2TestConnection connection, int streamId) {
        for (;;) {
            Http2FrameData frame = connection.awaitNextFrame(TIMEOUT);
            assertThat("Expected a response frame", frame, notNullValue());
            assertThat("Connection remains usable", frame.header().type(), not(Http2FrameType.GO_AWAY));
            if (frame.header().streamId() == 0) {
                continue;
            }
            if (streamId == 3 && frame.header().streamId() == 1) {
                assertThat(frame.header().type(), is(Http2FrameType.RST_STREAM));
                assertThat(Http2RstStream.create(frame.data()).errorCode(), is(Http2ErrorCode.NO_ERROR));
                continue;
            }
            assertThat(frame.header().streamId(), is(streamId));
            return frame;
        }
    }

    private static final class Probe {
        private final String mode;
        private final AtomicInteger closes = new AtomicInteger();
        private final CompletableFuture<Void> closed = new CompletableFuture<>();
        private volatile int closeRead;

        private Probe(String mode) {
            this.mode = mode;
        }
    }

    private static final class TestEncoding implements ContentEncoding {
        @Override
        public String name() {
            return "test-decoder";
        }

        @Override
        public String type() {
            return name();
        }

        @Override
        public Set<String> ids() {
            return Set.of(name());
        }

        @Override
        public boolean supportsEncoding() {
            return false;
        }

        @Override
        public boolean supportsDecoding() {
            return true;
        }

        @Override
        public ContentDecoder decoder() {
            return input -> new FilterInputStream(input) { };
        }

        @Override
        public ContentEncoder encoder() {
            throw new UnsupportedOperationException();
        }
    }
}
