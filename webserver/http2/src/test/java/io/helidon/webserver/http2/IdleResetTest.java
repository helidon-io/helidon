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

package io.helidon.webserver.http2;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.concurrency.limits.FixedLimit;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2GoAway;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2Util;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.Router;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class IdleResetTest {
    @ParameterizedTest
    @ValueSource(ints = {1, 3, Integer.MAX_VALUE})
    void futureIdleResetIsRejectedWithoutCreatingStream(int streamId) throws Exception {
        assertResetRejectedWithoutStream(streamId);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2, Integer.MAX_VALUE - 1})
    void invalidResetStreamIdIsRejectedWithoutCreatingStream(int streamId) throws Exception {
        assertResetRejectedWithoutStream(streamId);
    }

    private static void assertResetRejectedWithoutStream(int streamId) throws Exception {
        Queue<byte[]> input = new ArrayDeque<>();
        input.add(Http2Util.prefaceData().readBytes());
        input.add(frameBytes(Http2Settings.create().toFrameData(Http2Settings.create(), 0,
                                                               Http2Flag.SettingsFlags.create(0))));
        input.add(frameBytes(new Http2RstStream(Http2ErrorCode.CANCEL)
                                     .toFrameData(Http2Settings.create(), streamId, Http2Flag.NoFlags.create())));
        List<Http2ErrorCode> goAways = new ArrayList<>();
        DataWriter writer = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData bytes = invocation.<BufferData>getArgument(0).copy();
            Http2FrameHeader header = Http2FrameHeader.create(bytes);
            if (header.type() == Http2FrameType.GO_AWAY) {
                goAways.add(Http2GoAway.create(bytes).errorCode());
            }
            return null;
        }).when(writer).writeNow(any(BufferData.class));
        ConnectionContext context = mock(ConnectionContext.class);
        AtomicInteger routerReads = new AtomicInteger();
        Router router = Router.empty();
        doAnswer(invocation -> {
            routerReads.incrementAndGet();
            return router;
        }).when(context).router();
        var listenerContext = Http2TestFixtures.listenerContext();
        when(context.listenerContext()).thenReturn(listenerContext);
        when(context.dataWriter()).thenReturn(writer);
        when(context.dataReader()).thenReturn(DataReader.create(input::poll));
        Http2Connection connection = new Http2Connection(context, Http2Config.create(), List.of());
        int initialRouterReads = routerReads.get();
        connection.expectPreface();

        connection.handle(FixedLimit.create());

        // Stream construction consults the connection router. Invalid resets must not enter that path.
        assertAll(
                () -> assertThat("invalid RST_STREAM produces PROTOCOL GOAWAY", goAways,
                                 is(List.of(Http2ErrorCode.PROTOCOL))),
                () -> assertThat("invalid RST_STREAM does not construct a server stream",
                                 routerReads.get() - initialRouterReads, is(0))
        );
    }

    private static byte[] frameBytes(Http2FrameData frame) {
        return BufferData.create(frame.header().write(), frame.data()).readBytes();
    }
}
