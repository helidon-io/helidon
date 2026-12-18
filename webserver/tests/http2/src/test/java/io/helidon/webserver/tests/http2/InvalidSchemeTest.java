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
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.common.buffers.BufferData;
import io.helidon.http.HeaderNames;
import io.helidon.http.Status;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http2.Http2Config;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;
import io.helidon.webserver.testing.junit5.http2.Http2TestClient;
import io.helidon.webserver.testing.junit5.http2.Http2TestConnection;

import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

@ServerTest
class InvalidSchemeTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final AtomicInteger INVOCATIONS = new AtomicInteger();

    @SetUpRoute
    static void routing(HttpRouting.Builder router) {
        router.get("/", (req, res) -> {
            INVOCATIONS.incrementAndGet();
            res.send(req.headers().value(HeaderNames.create("x-sync")).orElse("missing"));
        });
    }

    @SetUpServer
    static void setup(WebServerConfig.Builder server) {
        server.addProtocol(Http2Config.builder().build());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Execution(ExecutionMode.SAME_THREAD) // The two cases share the route's invocation counter.
    void invalidSchemeIsRejectedWithoutDesynchronizingConnection(boolean literalName, Http2TestClient client) {
        INVOCATIONS.set(0);
        try (Http2TestConnection connection = client.createConnection()) {
            // GET, /, empty :scheme (literal or indexed name), then an indexed x-sync: ok entry.
            byte[] invalid = literalName
                    ? new byte[] {(byte) 0x82, (byte) 0x84, 0x00, 0x07, ':', 's', 'c', 'h', 'e', 'm', 'e', 0x00,
                                  0x01, 0x01, 'a', 0x40, 0x06, 'x', '-', 's', 'y', 'n', 'c', 0x02, 'o', 'k'}
                    : new byte[] {(byte) 0x82, (byte) 0x84, 0x06, 0x00,
                                  0x01, 0x01, 'a', 0x40, 0x06, 'x', '-', 's', 'y', 'n', 'c', 0x02, 'o', 'k'};
            writeHeaders(connection, 1, invalid);
            connection.assertSettings(TIMEOUT);
            connection.assertWindowsUpdate(0, TIMEOUT);
            connection.assertSettings(TIMEOUT);
            assertThat(connection.assertRstStream(1, TIMEOUT).errorCode(), is(Http2ErrorCode.PROTOCOL));
            assertThat(INVOCATIONS.get(), is(0));

            // Refer to the dynamic entry inserted after the invalid pseudo-header.
            writeHeaders(connection, 3, new byte[] {(byte) 0x82, (byte) 0x84, (byte) 0x86, 0x01, 0x01, 'a', (byte) 0xbe});
            assertThat(connection.assertHeaders(3, TIMEOUT).status(), is(Status.OK_200));
            byte[] body = connection.assertNextFrame(Http2FrameType.DATA, TIMEOUT).data().readBytes();
            assertThat(new String(body, StandardCharsets.UTF_8), is("ok"));
            assertThat(INVOCATIONS.get(), is(1));
        }
    }

    private static void writeHeaders(Http2TestConnection connection, int streamId, byte[] block) {
        connection.writer().write(new Http2FrameData(
                Http2FrameHeader.create(block.length,
                                        Http2FrameTypes.HEADERS,
                                        Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                        streamId),
                BufferData.create(block)));
    }
}
