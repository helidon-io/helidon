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

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.concurrency.limits.FixedLimit;
import io.helidon.common.socket.PeerInfo;
import io.helidon.http.HeaderNames;
import io.helidon.http.Method;
import io.helidon.http.PathMatchers;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2GoAway;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2HuffmanEncoder;
import io.helidon.http.http2.Http2Ping;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.http.http2.Http2Setting;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2Util;
import io.helidon.http.media.MediaContext;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.Router;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.HttpRouting;

import org.junit.jupiter.api.Test;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Http2ConnectionQueueBudgetTest {
    private static final int TIMEOUT_SECONDS = 10;

    @Test
    void smallStreamWindowsAllowQueuedDataAcrossStreams() throws Exception {
        var input = new LinkedBlockingQueue<byte[]>();
        Queue<String> resets = new ConcurrentLinkedQueue<>();
        Queue<Throwable> failures = new ConcurrentLinkedQueue<>();
        Map<String, String> bodies = new ConcurrentHashMap<>();
        Map<String, String> expected = Map.of("/upload/1", "a".repeat(4096),
                                              "/upload/3", "b".repeat(4096),
                                              "/upload/5", "c".repeat(4096));
        var handlersEntered = new CountDownLatch(3);
        var releaseReaders = new CountDownLatch(1);
        var bodiesRead = new CountDownLatch(3);
        var pingAcknowledged = new CountDownLatch(1);
        var executor = Executors.newVirtualThreadPerTaskExecutor();

        DataWriter writer = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData data = invocation.<BufferData>getArgument(0).copy();
            Http2FrameHeader header = Http2FrameHeader.create(data);
            if (header.type() == Http2FrameType.RST_STREAM) {
                resets.add(header.streamId() + ": " + Http2RstStream.create(data).errorCode());
            } else if (header.type() == Http2FrameType.PING && header.flags(Http2FrameTypes.PING).ack()) {
                pingAcknowledged.countDown();
            }
            return null;
        }).when(writer).writeNow(any(BufferData.class));

        HttpRouting routing = mock(HttpRouting.class);
        doAnswer(invocation -> {
            Http2ServerRequest request = invocation.getArgument(1);
            Http2ServerResponse response = invocation.getArgument(2);
            handlersEntered.countDown();
            try {
                // A real routing invocation installs the matched path before invoking the handler.
                request.path(PathMatchers.any().match(request.prologue().uriPath()).path());
                await(releaseReaders, "release body readers after the PING ACK");
                bodies.put(request.path().path(),
                           new String(request.content().inputStream().readAllBytes(), US_ASCII));
                response.send();
            } catch (Throwable failure) {
                failures.add(failure);
                throw failure;
            } finally {
                bodiesRead.countDown();
            }
            return null;
        }).when(routing).route(any(), any(), any());

        Router router = mock(Router.class);
        when(router.routing(eq(HttpRouting.class), any(HttpRouting.class))).thenReturn(routing);
        ConnectionContext ctx = mock(ConnectionContext.class);
        when(ctx.router()).thenReturn(router);
        when(ctx.executor()).thenReturn(executor);
        when(ctx.dataWriter()).thenReturn(writer);
        when(ctx.dataReader()).thenReturn(DataReader.create(() -> {
            try {
                return input.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for peer frames", e);
            }
        }));
        PeerInfo peer = mock(PeerInfo.class);
        when(peer.tlsCertificates()).thenReturn(Optional.empty());
        when(ctx.remotePeer()).thenReturn(peer);
        when(ctx.proxyProtocolData()).thenReturn(Optional.empty());
        var listener = Http2TestFixtures.listenerContext(WebServer.builder().buildPrototype());
        when(listener.contentEncodingContext()).thenReturn(mock(ContentEncodingContext.class));
        when(listener.mediaContext()).thenReturn(MediaContext.create());
        when(ctx.listenerContext()).thenReturn(listener);

        Http2Connection connection = new Http2Connection(ctx,
                                                        Http2Config.builder().initialWindowSize(4096).build(),
                                                        List.of());
        connection.expectPreface();
        try {
            input.add(Http2Util.prefaceData().readBytes());
            input.add(frameBytes(Http2Settings.builder().build()
                                         .toFrameData(null, 0, Http2Flag.SettingsFlags.create(0))));
            for (int streamId : List.of(1, 3, 5)) {
                input.add(requestHeaders(streamId));
            }
            var connectionTask = executor.submit(() -> {
                connection.handle(FixedLimit.create());
                return null;
            });
            await(handlersEntered, "all three handlers must enter before sending DATA");

            // Each stream stays within its 4 KiB window; the total is below the connection's 65,535 bytes.
            for (int streamId : List.of(1, 3, 5)) {
                BufferData body = BufferData.create(expected.get("/upload/" + streamId).getBytes(US_ASCII));
                input.add(frameBytes(new Http2FrameData(
                        Http2FrameHeader.create(body.available(), Http2FrameTypes.DATA,
                                               Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM), streamId), body)));
            }
            input.add(frameBytes(Http2Ping.create().toFrameData()));
            await(pingAcknowledged, "connection reader must process all DATA before releasing consumers");
            // The ACK follows all three DATA offers while every body reader is still held at the latch.
            assertThat("legal queued DATA must not reset a stream", resets, empty());
            releaseReaders.countDown();
            await(bodiesRead, "all three handlers must read their complete bodies");
            assertThat(failures, empty());
            assertThat(bodies, is(expected));
            assertThat(resets, empty());

            input.add(frameBytes(new Http2GoAway(0, Http2ErrorCode.NO_ERROR, "")
                                         .toFrameData(Http2Settings.create(), 0, Http2Flag.NoFlags.create())));
            connectionTask.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } finally {
            releaseReaders.countDown();
            connection.close(true);
            executor.shutdownNow();
            assertThat("connection and stream workers must terminate",
                       executor.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS), is(true));
        }
    }

    private static void await(CountDownLatch latch, String message) throws InterruptedException {
        assertThat(message, latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), is(true));
    }

    private static byte[] requestHeaders(int streamId) {
        Http2Headers headers = Http2Headers.create(WritableHeaders.create().set(HeaderNames.CONTENT_LENGTH, "4096"))
                .method(Method.POST)
                .scheme("http")
                .authority("localhost")
                .path("/upload/" + streamId);
        BufferData block = BufferData.growing(512);
        headers.write(Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                      Http2HuffmanEncoder.create(), block);
        return frameBytes(new Http2FrameData(Http2FrameHeader.create(block.available(), Http2FrameTypes.HEADERS,
                                                                    Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                                                    streamId), block));
    }

    private static byte[] frameBytes(Http2FrameData frame) {
        return BufferData.create(frame.header().write(), frame.data()).readBytes();
    }
}
