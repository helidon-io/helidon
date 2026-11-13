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

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import io.helidon.common.buffers.BufferData;
import io.helidon.http.DirectHandler;
import io.helidon.http.HeaderNames;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.encoding.gzip.GzipEncoding;
import io.helidon.http.http2.FlowControl;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http.DirectHandlers;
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
class EarlyRejectionResetTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String ERROR_ENTITY = "unsupported request encoding";

    @SetUpServer
    static void server(WebServerConfig.Builder server) {
        server.addProtocol(Http2Config.create())
                .contentEncoding(ContentEncodingContext.builder().addContentEncoding(GzipEncoding.create()).build())
                .directHandlers(DirectHandlers.builder()
                                        .addHandler(DirectHandler.EventType.OTHER,
                                                    (_, _, _, _, _) -> DirectHandler.TransportResponse.builder()
                                                            .status(Status.UNSUPPORTED_MEDIA_TYPE_415)
                                                            .entity(ERROR_ENTITY.getBytes(StandardCharsets.UTF_8))
                                                            .build())
                                        .build());
    }

    @SetUpRoute
    static void routing(HttpRouting.Builder routing) {
        routing.get("/healthy", (_, response) -> response.send("ok"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void completedRejectionStopsUnsentUploadWithNoError(boolean head, Http2TestClient client) {
        try (Http2TestConnection connection = client.createConnection()) {
            Http2Headers headers = Http2Headers.create(WritableHeaders.create()
                                                              .add(HeaderNames.CONTENT_ENCODING, "unsupported-coding"));
            headers.method(head ? Method.HEAD : Method.POST);
            headers.path("/rejected");
            headers.scheme(connection.clientUri().scheme());
            headers.authority(connection.clientUri().authority());
            // Keep the upload open and unsent until the server has published its complete response and reset.
            connection.writer().writeHeaders(headers, 1, Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                             FlowControl.Outbound.NOOP);

            assertResponse(connection, 1, Status.UNSUPPORTED_MEDIA_TYPE_415, head ? "" : ERROR_ENTITY);
            Http2FrameData reset = nextStreamFrame(connection, 1);
            assertThat(reset.header().type(), is(Http2FrameType.RST_STREAM));
            assertThat(Http2RstStream.create(reset.data()).errorCode(), is(Http2ErrorCode.NO_ERROR));

            connection.request(3, Method.GET, "/healthy", WritableHeaders.create(), BufferData.create(new byte[0]));
            assertResponse(connection, 3, Status.OK_200, "ok");
        }
    }

    private static void assertResponse(Http2TestConnection connection, int streamId, Status status, String expectedBody) {
        Http2FrameData frame = nextStreamFrame(connection, streamId);
        assertThat(frame.header().type(), is(Http2FrameType.HEADERS));
        assertThat(connection.assertHeaders(frame, streamId).status(), is(status));
        boolean ended = frame.header().flags(Http2FrameTypes.HEADERS).endOfStream();
        assertThat(ended, is(expectedBody.isEmpty()));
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
            assertThat(frame.header().streamId(), is(streamId));
            return frame;
        }
    }
}
