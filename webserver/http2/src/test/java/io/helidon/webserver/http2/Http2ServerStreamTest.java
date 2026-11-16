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
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.concurrency.limits.FixedLimit;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Method;
import io.helidon.http.RequestException;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.http2.ConnectionFlowControl;
import io.helidon.http.http2.FlowControl;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.http.http2.Http2StreamWriter;
import io.helidon.http.http2.Http2WindowUpdate;
import io.helidon.http.http2.StreamFlowControl;
import io.helidon.http.http2.WindowSize;
import io.helidon.http.media.MediaContext;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ListenerContext;
import io.helidon.webserver.Router;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.HttpRouting;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Http2ServerStreamTest {
    private static final int STREAM_ID = 1;

    @Test
    void peerResetWhileConsumingFinalDataDoesNotDeliverCancelledBytes() {
        FlowControl.Inbound inbound = mock(FlowControl.Inbound.class);
        StreamFlowControl streamFlowControl = mock(StreamFlowControl.class);
        when(streamFlowControl.inbound()).thenReturn(inbound);
        when(streamFlowControl.outbound()).thenReturn(mock(FlowControl.Outbound.class));
        ConnectionFlowControl connectionFlowControl = mock(ConnectionFlowControl.class);
        when(connectionFlowControl.createStreamFlowControl(anyInt(), anyInt(), anyInt())).thenReturn(streamFlowControl);

        AtomicReference<Integer> readByte = new AtomicReference<>();
        AtomicReference<Throwable> readFailure = new AtomicReference<>();
        HttpRouting routing = mock(HttpRouting.class);
        doAnswer(invocation -> {
            Http2ServerRequest request = invocation.getArgument(1);
            try {
                readByte.set(request.content().inputStream().read());
            } catch (Throwable failure) {
                readFailure.set(failure);
            }
            return null;
        }).when(routing).route(any(), any(), any());

        Http2ServerStream stream = earlyResponseStream(connectionFlowControl,
                                                       mock(Http2StreamWriter.class),
                                                       new Http2ConnectionStreams(),
                                                       -1,
                                                       mock(Http2ConnectionChecks.class),
                                                       routing);
        doAnswer(_ -> {
            stream.rstStream(new Http2RstStream(Http2ErrorCode.CANCEL));
            return null;
        }).when(inbound).incrementStreamWindowSize(1);
        stream.headers(headers(), false);
        stream.data(dataHeader(1, Http2Flag.END_OF_STREAM), BufferData.create(new byte[] {42}), true);

        stream.run();

        assertAll(
                () -> assertThat(readByte.get(), nullValue()),
                () -> assertThat(readFailure.get(), instanceOf(RequestException.class)),
                () -> assertThat(stream.streamState(), is(Http2StreamState.CLOSED))
        );
    }

    @Test
    void windowUpdatePreservesNegativeWindowAfterSettingsShrink() {
        Http2StreamWriter writer = mock(Http2StreamWriter.class);
        Http2ServerStream stream = httpStream(ConnectionFlowControl.serverBuilder((_, _) -> { }).build(), writer);
        stream.headers(headers(), false);
        FlowControl.Outbound outbound = stream.flowControl().outbound();
        outbound.decrementWindowSize(1000);
        outbound.resetStreamWindowSize(0);

        stream.windowUpdate(new Http2WindowUpdate(500));

        assertThat(stream.streamState(), is(Http2StreamState.OPEN));
        assertThat(outbound.getRemainingWindowSize(), is(0));
        verify(writer, never()).write(any(Http2FrameData.class));

        stream.windowUpdate(new Http2WindowUpdate(1000));

        assertThat(stream.streamState(), is(Http2StreamState.OPEN));
        assertThat(outbound.getRemainingWindowSize(), is(500));
        verify(writer, never()).write(any(Http2FrameData.class));
    }

    @Test
    void overflowingWindowUpdateResetsStreamWithFlowControlError() {
        Http2StreamWriter writer = mock(Http2StreamWriter.class);
        Http2Config config = Http2Config.create();
        Http2OutboundFlowControl outboundFlowControl = new Http2OutboundFlowControl();
        Http2ServerStream stream = httpStream(ConnectionFlowControl.serverBuilder((_, _) -> { }).build(), writer,
                                              config, outboundFlowControl);
        stream.headers(headers(), false);

        stream.windowUpdate(new Http2WindowUpdate(WindowSize.MAX_WIN_SIZE));

        ArgumentCaptor<Http2FrameData> resetFrame = ArgumentCaptor.forClass(Http2FrameData.class);
        verify(writer).write(resetFrame.capture());
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
        assertThat(Http2RstStream.create(resetFrame.getValue().data()).errorCode(), is(Http2ErrorCode.FLOW_CONTROL));
        outboundFlowControl.registerStream(STREAM_ID, stream.flowControl());
        outboundFlowControl.streamFinished(STREAM_ID);
    }

    @Test
    void localResetWaitsForCreditPublicationAndLaterDataReturnsOnlyConnectionCredit() throws Exception {
        CountDownLatch publishing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch resetting = new CountDownLatch(1);
        AtomicReference<Thread> resetThread = new AtomicReference<>();
        Queue<String> events = new ConcurrentLinkedQueue<>();
        Http2InboundFlowControl inbound = new Http2InboundFlowControl((_, connectionUpdate, streamUpdate) -> {
            if (streamUpdate != null) {
                publishing.countDown();
                try {
                    assertThat(release.await(5, TimeUnit.SECONDS), is(true));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }
            if (connectionUpdate != null) {
                events.add("connection:" + connectionUpdate.windowSizeIncrement());
            }
            if (streamUpdate != null) {
                events.add("stream:" + streamUpdate.windowSizeIncrement());
            }
        }, failure -> {
            throw new AssertionError(failure);
        });
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder(inbound::record)
                .initialWindowSize(8)
                .build();
        Http2StreamWriter writer = mock(Http2StreamWriter.class);
        doAnswer(invocation -> {
            Http2FrameData frame = invocation.getArgument(0);
            assertThat(frame.header().type(), is(Http2FrameType.RST_STREAM));
            assertThat(Http2RstStream.create(frame.data()).errorCode(), is(Http2ErrorCode.PROTOCOL));
            events.add("reset");
            return null;
        }).when(writer).write(any(Http2FrameData.class));
        Http2Config config = Http2Config.builder().initialWindowSize(8).build();
        Http2OutboundFlowControl outbound = new Http2OutboundFlowControl();
        Http2ServerStream stream = httpStream(connection, writer, config, outbound, inbound);
        stream.headers(headers(), false);
        stream.flowControl().inbound().decrementWindowSize(1);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            // The parsed PADDED frame contains only the already-stripped pad-length byte (zero padding).
            Future<?> credit = executor.submit(() -> stream.data(dataHeader(1, Http2Flag.PADDED), BufferData.empty(), false));
            try {
                assertThat(publishing.await(5, TimeUnit.SECONDS), is(true));
                Future<?> reset = executor.submit(() -> {
                    resetThread.set(Thread.currentThread());
                    resetting.countDown();
                    stream.windowUpdate(new Http2WindowUpdate(0));
                });
                assertThat(resetting.await(5, TimeUnit.SECONDS), is(true));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!reset.isDone()
                        && resetThread.get().getState() != Thread.State.WAITING
                        && System.nanoTime() < deadline) {
                    Thread.sleep(1);
                }
                assertThat("reset cannot finish before credit publication", reset.isDone(), is(false));
                assertThat("reset has reached its lock wait", resetThread.get().getState(), is(Thread.State.WAITING));
                release.countDown();
                credit.get(5, TimeUnit.SECONDS);
                reset.get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }

        assertThat(events, contains("connection:1", "stream:1", "reset"));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
        stream.flowControl().inbound().decrementWindowSize(1);
        stream.data(dataHeader(1, Http2Flag.PADDED), BufferData.empty(), false);
        assertThat(events, contains("connection:1", "stream:1", "reset", "connection:1"));
        assertThat(connection.decrementInboundConnectionWindowSize(0), is(8L));
        assertThat(stream.flowControl().inbound().getRemainingWindowSize(), is(7));
        verify(writer).write(any(Http2FrameData.class));
    }

    @Test
    void completedUploadAtLimitDoesNotResetWhenStreamStateLags() {
        assertCompletedUploadDoesNotResetWhenStreamStateLags(1);
    }

    @Test
    void completedUploadBelowLimitDoesNotResetWhenStreamStateLags() {
        assertCompletedUploadDoesNotResetWhenStreamStateLags(2);
    }

    @Test
    void emptyRequestWithFiniteLimitWaitsForEndStreamWithoutReset() {
        assertEmptyRequestWaitsForRemoteCompletionWithoutReset(2048, false);
    }

    @Test
    void emptyRequestWithZeroLimitWaitsForEndStreamWithoutReset() {
        assertEmptyRequestWaitsForRemoteCompletionWithoutReset(0, false);
    }

    @Test
    void emptyRequestWithFiniteLimitWaitsForTrailersWithoutReset() {
        assertEmptyRequestWaitsForRemoteCompletionWithoutReset(2048, true);
    }

    @Test
    void emptyRequestWithZeroLimitWaitsForTrailersWithoutReset() {
        assertEmptyRequestWaitsForRemoteCompletionWithoutReset(0, true);
    }

    @Test
    void emptyRequestWithFiniteLimitStillRejectsUnexpectedData() {
        for (boolean endOfStream : new boolean[] {false, true}) {
            ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((_, _) -> { }).build();
            Http2StreamWriter writer = mock(Http2StreamWriter.class);
            Http2ConnectionChecks checks = mock(Http2ConnectionChecks.class);
            Http2ServerStream stream = earlyResponseStream(connection, writer, new Http2ConnectionStreams(), 2048, checks);
            stream.headers(headers(0), false);
            stream.run();
            assertThat(stream.streamState(), is(Http2StreamState.HALF_CLOSED_LOCAL));

            stream.flowControl().inbound().decrementWindowSize(1);
            stream.data(dataHeader(1, endOfStream ? Http2Flag.END_OF_STREAM : 0),
                        BufferData.create(new byte[] {1}), endOfStream);

            ArgumentCaptor<Http2FrameData> resetFrame = ArgumentCaptor.forClass(Http2FrameData.class);
            verify(writer).write(resetFrame.capture());
            assertAll(
                    () -> assertThat(stream.streamState(), is(Http2StreamState.CLOSED)),
                    () -> assertThat(resetFrame.getValue().header().type(), is(Http2FrameType.RST_STREAM)),
                    () -> assertThat(Http2RstStream.create(resetFrame.getValue().data()).errorCode(), is(Http2ErrorCode.PROTOCOL))
            );
            verify(checks).madeYouResetCheck();
        }
    }

    @Test
    void completedResponseStillValidatesRequestContentLength() {
        for (int contentLength : new int[] {0, 2}) {
            ConnectionFlowControl connectionFlowControl = ConnectionFlowControl
                    .serverBuilder((_, _) -> { })
                    .build();
            Http2StreamWriter writer = mock(Http2StreamWriter.class);
            Http2ServerStream stream = earlyResponseStream(connectionFlowControl, writer, new Http2ConnectionStreams());
            stream.headers(headers(contentLength), false);
            stream.run();
            assertThat(stream.streamState(), is(Http2StreamState.HALF_CLOSED_LOCAL));

            stream.flowControl().inbound().decrementWindowSize(1);
            stream.data(dataHeader(1, Http2Flag.END_OF_STREAM), BufferData.create(new byte[] {1}), true);

            ArgumentCaptor<Http2FrameData> resetFrame = ArgumentCaptor.forClass(Http2FrameData.class);
            verify(writer).write(resetFrame.capture());
            assertAll(
                    () -> assertThat(stream.streamState(), is(Http2StreamState.CLOSED)),
                    () -> assertThat(resetFrame.getValue().header().type(), is(Http2FrameType.RST_STREAM)),
                    () -> assertThat(Http2RstStream.create(resetFrame.getValue().data()).errorCode(), is(Http2ErrorCode.PROTOCOL))
            );
        }
    }

    @Test
    void finalDataDuringEarlyResponseFinishesStream() {
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((_, _) -> { }).build();
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        Http2StreamWriter writer = mock(Http2StreamWriter.class);
        Http2ServerStream stream = earlyResponseStream(connection, writer, streams);
        stream.headers(headers(), false);
        int initialWindow = stream.flowControl().inbound().getRemainingWindowSize();
        stream.flowControl().inbound().decrementWindowSize(1);

        // Finish the response after DATA precheck but before its final offer reaches the queue.
        stream.enqueueDataAfterPrecheck(dataHeader(1, Http2Flag.END_OF_STREAM), BufferData.create(new byte[] {1}),
                                        true, stream::run);

        assertAll(
                () -> assertThat(stream.streamState(), is(Http2StreamState.CLOSED)),
                () -> assertThat(streams.isActive(STREAM_ID), is(false)),
                () -> assertThat(connection.incrementInboundConnectionWindowSize(0), is((long) initialWindow))
        );
        verify(writer, never()).write(any(Http2FrameData.class));
    }

    private static void assertCompletedUploadDoesNotResetWhenStreamStateLags(long maxPayloadSize) {
        ConnectionFlowControl connectionFlowControl = ConnectionFlowControl
                .serverBuilder((_, _) -> { })
                .build();
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        Http2StreamWriter writer = mock(Http2StreamWriter.class);
        Http2ConnectionChecks checks = mock(Http2ConnectionChecks.class);
        Http2ServerStream stream = earlyResponseStream(connectionFlowControl, writer, streams, maxPayloadSize, checks);
        FlowControl.Inbound inbound = stream.flowControl().inbound();
        int initialWindowSize = inbound.getRemainingWindowSize();

        stream.headers(headers(1), false);
        inbound.decrementWindowSize(1);
        // Model the state between publishing the final DATA and applying its END_STREAM state transition.
        // The consumer sees the real frame flag; the dispatcher-side transition is deliberately deferred.
        stream.data(dataHeader(1, Http2Flag.END_OF_STREAM), BufferData.create(new byte[] {1}), false);

        stream.run();

        assertAll(
                () -> assertThat(stream.streamState(), is(Http2StreamState.CLOSED)),
                () -> assertThat(streams.isActive(STREAM_ID), is(false)),
                () -> assertThat(inbound.getRemainingWindowSize(), is(initialWindowSize))
        );
        verify(writer, never()).write(any(Http2FrameData.class));
        verify(checks, never()).madeYouResetCheck();

        stream.closeFromRemote();

        assertThat(inbound.getRemainingWindowSize(), is(initialWindowSize));
        verify(writer, never()).write(any(Http2FrameData.class));
        verify(checks, never()).madeYouResetCheck();
    }

    private static void assertEmptyRequestWaitsForRemoteCompletionWithoutReset(long maxPayloadSize, boolean trailers) {
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((_, _) -> { }).build();
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        Http2StreamWriter writer = mock(Http2StreamWriter.class);
        Http2ConnectionChecks checks = mock(Http2ConnectionChecks.class);
        Http2ServerStream stream = earlyResponseStream(connection, writer, streams, maxPayloadSize, checks);
        int initialCredit = stream.flowControl().inbound().getRemainingWindowSize();

        stream.headers(headers(0), false);
        // Finish the handler and cleanup before allowing the peer to complete its empty request.
        stream.run();

        assertAll(
                () -> assertThat(stream.streamState(), is(Http2StreamState.HALF_CLOSED_LOCAL)),
                () -> assertThat(streams.isActive(STREAM_ID), is(true))
        );
        verify(writer, never()).write(any(Http2FrameData.class));
        verify(checks, never()).madeYouResetCheck();

        if (trailers) {
            assertThat(stream.checkHeadersReceivable(), is(true));
            stream.closeFromRemote();
        } else {
            stream.data(dataHeader(0, Http2Flag.END_OF_STREAM), BufferData.empty(), true);
        }

        assertAll(
                () -> assertThat(stream.streamState(), is(Http2StreamState.CLOSED)),
                () -> assertThat(streams.isActive(STREAM_ID), is(false)),
                () -> assertThat(stream.flowControl().inbound().getRemainingWindowSize(), is(initialCredit))
        );
        verify(writer, never()).write(any(Http2FrameData.class));
        verify(checks, never()).madeYouResetCheck();
    }

    private static Http2FrameHeader dataHeader(int length, int flags) {
        return Http2FrameHeader.create(length,
                                       Http2FrameTypes.DATA,
                                       Http2Flag.DataFlags.create(flags),
                                       STREAM_ID);
    }

    private static Http2StreamWriter noOpWriter() {
        return new Http2StreamWriter() {
            @Override
            public void write(Http2FrameData frame) {
            }

            @Override
            public void writeData(Http2FrameData frame, FlowControl.Outbound flowControl) {
            }

            @Override
            public int writeHeaders(Http2Headers headers,
                                    int streamId,
                                    Http2Flag.HeaderFlags flags,
                                    FlowControl.Outbound flowControl) {
                return 0;
            }

            @Override
            public int writeHeaders(Http2Headers headers,
                                    int streamId,
                                    Http2Flag.HeaderFlags flags,
                                    Http2FrameData dataFrame,
                                    FlowControl.Outbound flowControl) {
                return 0;
            }
        };
    }

    private static Http2ServerStream earlyResponseStream(ConnectionFlowControl connectionFlowControl,
                                                         Http2StreamWriter writer,
                                                         Http2ConnectionStreams streams) {
        return earlyResponseStream(connectionFlowControl, writer, streams, -1, mock(Http2ConnectionChecks.class));
    }

    private static Http2ServerStream earlyResponseStream(ConnectionFlowControl connectionFlowControl,
                                                         Http2StreamWriter writer,
                                                         Http2ConnectionStreams streams,
                                                         long maxPayloadSize,
                                                         Http2ConnectionChecks checks) {
        HttpRouting routing = mock(HttpRouting.class);
        doAnswer(invocation -> {
            invocation.<Http2ServerResponse>getArgument(2).send();
            return null;
        }).when(routing).route(any(), any(), any());
        return earlyResponseStream(connectionFlowControl, writer, streams, maxPayloadSize, checks, routing);
    }

    private static Http2ServerStream earlyResponseStream(ConnectionFlowControl connectionFlowControl,
                                                         Http2StreamWriter writer,
                                                         Http2ConnectionStreams streams,
                                                         long maxPayloadSize,
                                                         Http2ConnectionChecks checks,
                                                         HttpRouting routing) {
        ConnectionContext ctx = mock(ConnectionContext.class);
        when(ctx.router()).thenReturn(Router.empty());
        when(ctx.socketId()).thenReturn("socket");
        when(ctx.childSocketId()).thenReturn("child");
        ListenerContext listenerContext = mock(ListenerContext.class);
        when(listenerContext.contentEncodingContext()).thenReturn(mock(ContentEncodingContext.class));
        when(listenerContext.config()).thenReturn(WebServer.builder().maxPayloadSize(maxPayloadSize).buildPrototype());
        when(listenerContext.mediaContext()).thenReturn(MediaContext.create());
        when(ctx.listenerContext()).thenReturn(listenerContext);
        Http2Config config = Http2Config.create();
        Http2OutboundFlowControl outboundFlowControl = new Http2OutboundFlowControl();
        Http2ServerStream stream = new Http2ServerStream(ctx,
                                                         streams,
                                                         new Http2StreamAdmissionGate(),
                                                         mock(Http2ServerStream.LocallyResetStreamTracker.class),
                                                         outboundFlowControl::streamFinished,
                                                         routing,
                                                         config,
                                                         List.of(),
                                                         STREAM_ID,
                                                         Http2Settings.create(),
                                                         Http2Settings.create(),
                                                         writer,
                                                         connectionFlowControl,
                                                         new Http2InboundFlowControl((_, _, _) -> { }, _ -> { }),
                                                         new InboundDataBudget(64, 1_048_576),
                                                         checks,
                                                         null);
        outboundFlowControl.registerStream(STREAM_ID, stream.flowControl());
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        streams.activate(STREAM_ID);
        stream.prologue(HttpPrologue.create(Http2Connection.FULL_PROTOCOL, Http2Connection.PROTOCOL,
                                            Http2Connection.PROTOCOL_VERSION, Method.POST, "/service/method", false));
        stream.requestLimit(FixedLimit.create());
        return stream;
    }

    private static Http2ServerStream httpStream(ConnectionFlowControl connectionFlowControl,
                                                Http2StreamWriter writer) {
        return httpStream(connectionFlowControl, writer, Http2Config.create());
    }

    private static Http2ServerStream httpStream(ConnectionFlowControl connectionFlowControl,
                                                Http2StreamWriter writer,
                                                Http2Config http2Config) {
        Http2OutboundFlowControl outboundFlowControl =
                new Http2OutboundFlowControl();
        return httpStream(connectionFlowControl, writer, http2Config, outboundFlowControl);
    }

    private static Http2ServerStream httpStream(ConnectionFlowControl connectionFlowControl,
                                                Http2StreamWriter writer,
                                                Http2Config http2Config,
                                                Http2OutboundFlowControl outboundFlowControl) {
        return httpStream(connectionFlowControl, writer, http2Config, outboundFlowControl,
                          new Http2InboundFlowControl((_, _, _) -> { }, _ -> { }));
    }

    private static Http2ServerStream httpStream(ConnectionFlowControl connectionFlowControl,
                                                Http2StreamWriter writer,
                                                Http2Config http2Config,
                                                Http2OutboundFlowControl outboundFlowControl,
                                                Http2InboundFlowControl inboundFlowControl) {
        ConnectionContext ctx = mock(ConnectionContext.class);
        when(ctx.router()).thenReturn(Router.empty());
        when(ctx.socketId()).thenReturn("socket");
        when(ctx.childSocketId()).thenReturn("child");
        Http2ServerStream stream = new Http2ServerStream(ctx,
                                                         new Http2ConnectionStreams(),
                                                         new Http2StreamAdmissionGate(),
                                                         mock(Http2ServerStream.LocallyResetStreamTracker.class),
                                                         outboundFlowControl::streamFinished,
                                                         HttpRouting.empty(),
                                                         http2Config,
                                                         List.of(),
                                                         STREAM_ID,
                                                         Http2Settings.create(),
                                                         Http2Settings.create(),
                                                         writer,
                                                         connectionFlowControl,
                                                         inboundFlowControl,
                                                         new InboundDataBudget(64, 1_048_576),
                                                         mock(Http2ConnectionChecks.class),
                                                         null);
        outboundFlowControl.registerStream(STREAM_ID, stream.flowControl());
        return stream;
    }

    private static Http2Headers headers() {
        return headers(-1);
    }

    private static Http2Headers headers(int contentLength) {
        WritableHeaders<?> requestHeaders = WritableHeaders.create();
        if (contentLength >= 0) {
            requestHeaders.set(HeaderValues.create(HeaderNames.CONTENT_LENGTH, contentLength));
        }
        Http2Headers headers = Http2Headers.create(requestHeaders);
        headers.method(Method.POST);
        headers.path("/service/method");
        headers.scheme("http");
        headers.authority("localhost");
        return headers;
    }

}
