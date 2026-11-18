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
import java.util.concurrent.TimeUnit;

import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2Headers;
import io.helidon.webserver.testing.junit5.http2.Http2TestConnection;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;

/** Handling of server-initiated reset PINGs for tests expecting other frames. */
final class ResetPingSupport {
    private ResetPingSupport() {
    }

    static Http2FrameData nextFrame(Http2TestConnection connection, Duration timeout, boolean acknowledge) {
        long deadline = System.nanoTime() + timeout.toNanos();
        for (;;) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return null;
            }
            Http2FrameData frame = connection.awaitNextFrame(Duration.ofMillis(
                    Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining))));
            if (frame == null || frame.header().type() != Http2FrameType.PING
                    || frame.header().flags(Http2FrameTypes.PING).ack()) {
                return frame;
            }
            assertThat("server PING stream ID", frame.header().streamId(), is(0));
            assertThat("server PING payload length", frame.header().length(), is(Long.BYTES));
            if (acknowledge) {
                connection.writer().write(new Http2FrameData(
                        Http2FrameHeader.create(Long.BYTES, Http2FrameTypes.PING,
                                                Http2Flag.PingFlags.create(Http2Flag.ACK), 0),
                        frame.data().copy()));
            }
        }
    }

    static Http2Headers headers(Http2TestConnection connection, int streamId, Duration timeout) {
        Http2FrameData frame = nextFrame(connection, timeout, true);
        assertThat("Timed out waiting for response HEADERS", frame, notNullValue());
        return connection.assertHeaders(frame, streamId);
    }
}
