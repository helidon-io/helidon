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
import io.helidon.http.HeaderNames;
import io.helidon.http.RequestException;
import io.helidon.http.Status;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http2.Http2Config;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;
import io.helidon.webserver.testing.junit5.http2.Http2TestClient;
import io.helidon.webserver.testing.junit5.http2.Http2TestConnection;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

@ServerTest
class InvalidTrailersTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @SetUpRoute
    static void routing(HttpRouting.Builder router) {
        router.get("/", (req, res) -> res.send(req.headers().get(HeaderNames.create("x-sync")).get()));
        router.post("/index.html", (req, res) -> {
            req.content().consume();
            res.send("accepted");
        });
        router.post("/", (req, res) -> {
            try {
                req.content().consume();
            } catch (RequestException | CloseConnectionException ignored) {
                // The connection thread may have reset this stream while the handler was consuming its body.
            }
            try {
                res.send("unexpected success");
            } catch (CloseConnectionException | IllegalStateException ignored) {
                // Sending completes the route even if its stream has already been reset.
            }
        });
    }

    @SetUpServer
    static void setup(WebServerConfig.Builder server) {
        server.addProtocol(Http2Config.builder().build());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void pseudoHeaderTrailerIsRejectedWithoutDesynchronizingConnection(boolean literalName, Http2TestClient client) {
        try (Http2TestConnection connection = client.createConnection()) {
            startRequest(connection, 0x84); // :path: /

            // :method: GET with a literal or indexed name, followed by an incrementally indexed entry.
            byte[] trailers = literalName
                    ? new byte[] {0x00, 0x07, ':', 'm', 'e', 't', 'h', 'o', 'd', 0x03, 'G', 'E', 'T',
                                  0x40, 0x06, 'x', '-', 's', 'y', 'n', 'c', 0x02, 'o', 'k'}
                    : new byte[] {0x02, 0x03, 'G', 'E', 'T',
                                  0x40, 0x06, 'x', '-', 's', 'y', 'n', 'c', 0x02, 'o', 'k'};
            writeHeaders(connection, 1, trailers, true);
            assertThat(connection.assertRstStream(1, TIMEOUT).errorCode(), is(Http2ErrorCode.PROTOCOL));

            // The first dynamic index must still refer to the entry after the invalid field.
            writeHeaders(connection, 3,
                         new byte[] {(byte) 0x82, (byte) 0x84, (byte) 0x86, 0x01, 0x01, 'a', (byte) 0xbe},
                         true);
            assertResponse(connection, 3, "ok");
        }
    }

    @Test
    void ordinaryTrailersAreAccepted(Http2TestClient client) {
        try (Http2TestConnection connection = client.createConnection()) {
            startRequest(connection, 0x85); // :path: /index.html
            writeHeaders(connection, 1, new byte[] {0x00, 0x01, 'x', 0x01, 'y'}, true);
            assertResponse(connection, 1, "accepted");
        }
    }

    private static void startRequest(Http2TestConnection connection, int indexedPath) {
        // POST with http scheme, authority a, and expect: 100-continue using static name index 35.
        byte[] request = {(byte) 0x83, (byte) indexedPath, (byte) 0x86, 0x01, 0x01, 'a',
                          0x0f, 0x14, 0x0c, '1', '0', '0', '-', 'c', 'o', 'n', 't', 'i', 'n', 'u', 'e'};
        writeHeaders(connection, 1, request, false);
        connection.assertSettings(TIMEOUT);
        connection.assertWindowsUpdate(0, TIMEOUT);
        connection.assertSettings(TIMEOUT);
        // The server sends 100 Continue when the route starts consuming the request body.
        assertThat(connection.assertHeaders(1, TIMEOUT).status(), is(Status.CONTINUE_100));
    }

    private static void writeHeaders(Http2TestConnection connection, int streamId, byte[] block, boolean endStream) {
        int flags = Http2Flag.END_OF_HEADERS | (endStream ? Http2Flag.END_OF_STREAM : 0);
        connection.writer().write(new Http2FrameData(
                Http2FrameHeader.create(block.length,
                                        Http2FrameTypes.HEADERS,
                                        Http2Flag.HeaderFlags.create(flags),
                                        streamId),
                BufferData.create(block)));
    }

    private static void assertResponse(Http2TestConnection connection, int streamId, String expectedBody) {
        assertThat(connection.assertHeaders(streamId, TIMEOUT).status(), is(Status.OK_200));
        byte[] body = connection.assertNextFrame(Http2FrameType.DATA, TIMEOUT).data().readBytes();
        assertThat(new String(body, StandardCharsets.UTF_8), is(expectedBody));
    }
}
