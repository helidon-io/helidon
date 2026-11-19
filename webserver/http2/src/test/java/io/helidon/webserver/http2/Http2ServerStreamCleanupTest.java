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

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.concurrency.limits.FixedLimit;
import io.helidon.http.DirectHandler;
import io.helidon.http.HeaderNames;
import io.helidon.http.HttpException;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.http2.ConnectionFlowControl;
import io.helidon.http.http2.FlowControl;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.http.http2.Http2StreamWriter;
import io.helidon.http.media.MediaContext;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ListenerConfig;
import io.helidon.webserver.Router;
import io.helidon.webserver.http.DirectHandlers;
import io.helidon.webserver.http.HttpRouting;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Timeout(10)
class Http2ServerStreamCleanupTest {
    private static final int STREAM_ID = 1;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void abortedResetDoesNotConsumePublishedResetQuota(boolean protocolError) {
        var reference = new AtomicReference<Http2ServerStream>();
        var routing = mock(HttpRouting.class);
        doAnswer(_ -> {
            if (protocolError) {
                reference.get().resetProtocolError(0, true);
            } else {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL, "reject stream");
            }
            return null;
        }).when(routing).route(any(), any(), any());
        var writer = mock(Http2StreamWriter.class);
        doAnswer(_ -> {
            CompletableFuture.runAsync(reference.get()::abortConnection).join();
            assertThat(Thread.interrupted(), is(true));
            throw new IllegalStateException("Interrupted", new InterruptedException());
        }).when(writer).write(any(Http2FrameData.class));
        var connection = mock(Http2Connection.class);
        var stream = stream(routing, writer, Http2Config.builder().initialWindowSize(8).maxRapidResets(0).build(), connection);
        reference.set(stream);
        try {
            stream.run();

            assertThat(Thread.currentThread().isInterrupted(), is(true));
            assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
            verify(writer).write(any(Http2FrameData.class));
            verify(connection, never()).writeGoAwayAndFinish(any(), any());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void connectionAbortDoesNotWriteResetFromInterruptedRunner() {
        var reference = new AtomicReference<Http2ServerStream>();
        var routing = mock(HttpRouting.class);
        doAnswer(_ -> {
            CompletableFuture.runAsync(reference.get()::abortConnection).join();
            throw new CloseConnectionException("connection aborted");
        }).when(routing).route(any(), any(), any());
        var writer = mock(Http2StreamWriter.class);
        var stream = stream(routing, writer);
        reference.set(stream);
        try {
            stream.run();

            assertThat(Thread.currentThread().isInterrupted(), is(true));
            assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
            verify(writer, never()).write(any(Http2FrameData.class));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void connectionAbortDuringResetPreservesInterruption() {
        var reference = new AtomicReference<Http2ServerStream>();
        var routing = mock(HttpRouting.class);
        doAnswer(_ -> {
            throw new CloseConnectionException("reset stream");
        }).when(routing).route(any(), any(), any());
        var writer = mock(Http2StreamWriter.class);
        doAnswer(_ -> {
            CompletableFuture.runAsync(reference.get()::abortConnection).join();
            // lockInterruptibly clears the flag when it throws.
            assertThat(Thread.interrupted(), is(true));
            throw new IllegalStateException("Interrupted", new InterruptedException());
        }).when(writer).write(any(Http2FrameData.class));
        var stream = stream(routing, writer);
        reference.set(stream);
        try {
            stream.run();

            assertThat(Thread.currentThread().isInterrupted(), is(true));
            assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
            verify(writer).write(any(Http2FrameData.class));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void resetInterruptionWithoutConnectionAbortEscapes() {
        var routing = mock(HttpRouting.class);
        doAnswer(_ -> {
            throw new CloseConnectionException("reset stream");
        }).when(routing).route(any(), any(), any());
        var writer = mock(Http2StreamWriter.class);
        var failure = new IllegalStateException("Interrupted", new InterruptedException());
        doAnswer(_ -> {
            throw failure;
        }).when(writer).write(any(Http2FrameData.class));

        assertThat(assertThrows(IllegalStateException.class, stream(routing, writer)::run), sameInstance(failure));
    }

    @Test
    void connectionAbortDoesNotHideUnrelatedResetFailure() {
        var reference = new AtomicReference<Http2ServerStream>();
        var routing = mock(HttpRouting.class);
        doAnswer(_ -> {
            throw new CloseConnectionException("reset stream");
        }).when(routing).route(any(), any(), any());
        var writer = mock(Http2StreamWriter.class);
        var failure = new IllegalStateException("unrelated writer failure");
        doAnswer(_ -> {
            CompletableFuture.runAsync(reference.get()::abortConnection).join();
            throw failure;
        }).when(writer).write(any(Http2FrameData.class));
        var stream = stream(routing, writer);
        reference.set(stream);
        try {
            assertThat(assertThrows(IllegalStateException.class, stream::run), sameInstance(failure));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void terminalDecoderClosePreservesRoutingFailure() {
        var closes = new AtomicInteger();
        var closeFailure = new IOException("filter close failed");
        var routingFailure = new CloseConnectionException("routing failed");
        Http2ServerStream stream = stream(routing(closes, closeFailure, response -> {
            response.send();
            throw routingFailure;
        }));

        // CloseConnectionException is handled by run; a replacement UncheckedIOException escapes.
        stream.run();

        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
        assertThat(closes.get(), is(1));
        assertThat(routingFailure.getSuppressed().length, is(1));
        assertThat(routingFailure.getSuppressed()[0].getCause(), sameInstance(closeFailure));
    }

    @Test
    void terminalDecoderClosePreservesRoutingError() {
        var closes = new AtomicInteger();
        var closeFailure = new IOException("filter close failed");
        var routingFailure = new AssertionError("routing failed");
        Http2ServerStream stream = stream(routing(closes, closeFailure, response -> {
            response.send();
            throw routingFailure;
        }));

        assertThat(assertThrows(AssertionError.class, stream::run), sameInstance(routingFailure));
        assertThat(closes.get(), is(1));
        assertThat(routingFailure.getSuppressed().length, is(1));
        assertThat(routingFailure.getSuppressed()[0].getCause(), sameInstance(closeFailure));
    }

    @Test
    void terminalDecoderClosePreservesErrorHandlerFailure() {
        var closes = new AtomicInteger();
        var handlerCalls = new AtomicInteger();
        var closeFailure = new IOException("filter close failed");
        var handlerFailure = new UncheckedIOException(new IOException("error handler failed"));
        Http2ServerStream stream = stream(routing(closes, closeFailure, _ -> {
            throw new HttpException("routing failed", Status.BAD_REQUEST_400, false);
        }));
        DirectHandlers handlers = DirectHandlers.builder()
                .addHandler(DirectHandler.EventType.OTHER, (_, _, _, _, _) -> {
                    handlerCalls.incrementAndGet();
                    stream.closeFromLocal();
                    throw handlerFailure;
                })
                .build();
        when(stream.connectionContext().listenerContext().directHandlers()).thenReturn(handlers);

        assertThat(assertThrows(UncheckedIOException.class, stream::run), sameInstance(handlerFailure));
        assertThat(handlerCalls.get(), is(1));
        assertThat(closes.get(), is(1));
        assertThat(handlerFailure.getSuppressed().length, is(1));
        assertThat(handlerFailure.getSuppressed()[0].getCause(), sameInstance(closeFailure));
    }

    @Test
    void terminalDecoderCloseFailureWithoutPrimaryEscapes() {
        var closes = new AtomicInteger();
        var closeFailure = new IOException("filter close failed");
        Http2ServerStream stream = stream(routing(closes, closeFailure, Http2ServerResponse::send));

        UncheckedIOException failure = assertThrows(UncheckedIOException.class, stream::run);

        assertThat(failure.getCause(), sameInstance(closeFailure));
        assertThat(closes.get(), is(1));
    }

    @Test
    void earlyResponseDrainFailureAllowsInFlightDataAfterReset() {
        var config = Http2Config.builder().initialWindowSize(8).build();
        var listener = Http2TestFixtures.listenerContext(ListenerConfig.builder().maxPayloadSize(1).build());
        when(listener.contentEncodingContext()).thenReturn(ContentEncodingContext.create());
        when(listener.mediaContext()).thenReturn(MediaContext.create());
        when(listener.directHandlers()).thenReturn(DirectHandlers.create());
        var context = mock(ConnectionContext.class);
        when(context.router()).thenReturn(Router.empty());
        when(context.listenerContext()).thenReturn(listener);
        when(context.sniContext()).thenReturn(Optional.empty());
        var windowUpdates = new ArrayList<List<Integer>>();
        var inboundFlowControl = new Http2InboundFlowControl((streamId, connectionUpdate, streamUpdate) -> {
            if (connectionUpdate != null) {
                windowUpdates.add(List.of(0, connectionUpdate.windowSizeIncrement()));
            }
            if (streamUpdate != null) {
                windowUpdates.add(List.of(streamId, streamUpdate.windowSizeIncrement()));
            }
        }, failure -> {
            throw new AssertionError("Receive-credit publication failed", failure);
        });
        var flowControl = ConnectionFlowControl.serverBuilder(inboundFlowControl::record)
                .initialWindowSize(config.initialWindowSize())
                .maxFrameSize(config.maxFrameSize())
                .build();
        var writer = mock(Http2StreamWriter.class);
        doAnswer(invocation -> {
            Http2Headers responseHeaders = invocation.getArgument(0);
            assertThat(responseHeaders.status(), is(Status.OK_200));
            return 0;
        }).when(writer).writeHeaders(any(Http2Headers.class), eq(STREAM_ID),
                                     any(Http2Flag.HeaderFlags.class), any(FlowControl.Outbound.class));
        var responseData = new ArrayList<Http2FrameData>();
        doAnswer(invocation -> {
            responseData.add(invocation.getArgument(0));
            return null;
        }).when(writer).writeData(any(Http2FrameData.class), any(FlowControl.Outbound.class));
        var resets = new ArrayList<Http2ErrorCode>();
        doAnswer(invocation -> {
            Http2FrameData frame = invocation.getArgument(0);
            assertThat(frame.header().type(), is(Http2FrameTypes.RST_STREAM.type()));
            resets.add(Http2RstStream.create(frame.data()).errorCode());
            return null;
        }).when(writer).write(any(Http2FrameData.class));
        var routing = mock(HttpRouting.class);
        doAnswer(invocation -> {
            invocation.<Http2ServerResponse>getArgument(2).send();
            return null;
        }).when(routing).route(any(), any(), any());
        var streams = new Http2ConnectionStreams();
        var outboundFlowControl = new Http2OutboundFlowControl();
        var stream = new Http2ServerStream(context,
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
                                           flowControl,
                                           inboundFlowControl,
                                           new InboundDataBudget(8, 64),
                                           new Http2ConnectionChecks(config, mock(Http2Connection.class)),
                                           null);
        outboundFlowControl.registerStream(STREAM_ID, stream.flowControl());
        streams.put(new Http2Connection.StreamContext(STREAM_ID, config.initialWindowSize(), stream));
        stream.requestLimit(FixedLimit.create());
        stream.prologue(HttpPrologue.create(Http2Connection.FULL_PROTOCOL, Http2Connection.PROTOCOL,
                                            Http2Connection.PROTOCOL_VERSION, Method.POST, "/", false));
        var headers = Http2Headers.create(WritableHeaders.create());
        headers.method(Method.POST);
        headers.path("/");
        headers.scheme("http");
        headers.authority("localhost");
        stream.headers(headers, false);
        stream.flowControl().inbound().decrementWindowSize(2);
        stream.data(Http2FrameHeader.create(2, Http2FrameTypes.DATA, Http2Flag.DataFlags.create(0), STREAM_ID),
                    BufferData.create(new byte[] {1, 2}), false);

        stream.run();

        verify(writer).writeHeaders(any(Http2Headers.class), eq(STREAM_ID),
                                    any(Http2Flag.HeaderFlags.class), any(FlowControl.Outbound.class));
        assertThat(responseData.size(), is(1));
        assertThat("Response completes before the request is drained",
                   responseData.getFirst().header().flags(Http2FrameTypes.DATA).endOfStream(), is(true));
        assertThat("Response entity is empty", responseData.getFirst().data().available(), is(0));
        assertThat(resets, is(List.of(Http2ErrorCode.NO_ERROR)));
        windowUpdates.clear();
        // The connection may have looked up this stream before its reset was published.
        stream.checkDataReceivable();
        stream.flowControl().inbound().decrementWindowSize(1);
        stream.data(Http2FrameHeader.create(1, Http2FrameTypes.DATA, Http2Flag.DataFlags.create(0), STREAM_ID),
                    BufferData.create(new byte[] {3}), false);

        assertThat("Discarded in-flight DATA restores only connection credit", windowUpdates, is(List.of(List.of(0, 1))));
        assertThat(resets, is(List.of(Http2ErrorCode.NO_ERROR)));
    }

    private static HttpRouting routing(AtomicInteger closes,
                                       IOException closeFailure,
                                       Consumer<Http2ServerResponse> action) {
        HttpRouting routing = mock(HttpRouting.class);
        doAnswer(invocation -> {
            Http2ServerRequest request = invocation.getArgument(1);
            request.streamFilter(input -> new FilterInputStream(input) {
                @Override
                public void close() throws IOException {
                    closes.incrementAndGet();
                    super.close();
                    throw closeFailure;
                }
            });
            try (InputStream input = request.content().inputStream()) {
                assertThat(input.read(), is(1));
            }
            assertThat("Application close retains the filter for terminal cleanup", closes.get(), is(0));
            action.accept(invocation.getArgument(2));
            return null;
        }).when(routing).route(any(), any(), any());
        return routing;
    }

    private static Http2ServerStream stream(HttpRouting routing) {
        return stream(routing, mock(Http2StreamWriter.class));
    }

    private static Http2ServerStream stream(HttpRouting routing, Http2StreamWriter writer) {
        return stream(routing, writer, Http2Config.builder().initialWindowSize(8).build(), mock(Http2Connection.class));
    }

    private static Http2ServerStream stream(HttpRouting routing,
                                           Http2StreamWriter writer,
                                           Http2Config config,
                                           Http2Connection connection) {
        var listener = Http2TestFixtures.listenerContext(ListenerConfig.builder().maxPayloadSize(8).build());
        when(listener.contentEncodingContext()).thenReturn(ContentEncodingContext.create());
        when(listener.mediaContext()).thenReturn(MediaContext.create());
        when(listener.directHandlers()).thenReturn(DirectHandlers.create());
        var context = mock(ConnectionContext.class);
        when(context.router()).thenReturn(Router.empty());
        when(context.listenerContext()).thenReturn(listener);
        when(context.sniContext()).thenReturn(Optional.empty());
        var inboundFlowControl = new Http2InboundFlowControl((_, _, _) -> { }, _ -> { });
        var flowControl = ConnectionFlowControl.serverBuilder(inboundFlowControl::record)
                .initialWindowSize(config.initialWindowSize())
                .maxFrameSize(config.maxFrameSize())
                .build();
        var streams = new Http2ConnectionStreams();
        var outboundFlowControl = new Http2OutboundFlowControl();
        var stream = new Http2ServerStream(context,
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
                                           flowControl,
                                           inboundFlowControl,
                                           new InboundDataBudget(8, 64),
                                           new Http2ConnectionChecks(config, connection),
                                           null);
        outboundFlowControl.registerStream(STREAM_ID, stream.flowControl());
        streams.put(new Http2Connection.StreamContext(STREAM_ID, config.initialWindowSize(), stream));
        stream.requestLimit(FixedLimit.create());
        stream.prologue(HttpPrologue.create(Http2Connection.FULL_PROTOCOL,
                                            Http2Connection.PROTOCOL,
                                            Http2Connection.PROTOCOL_VERSION,
                                            Method.POST,
                                            "/",
                                            false));
        Http2Headers headers = Http2Headers.create(WritableHeaders.create().add(HeaderNames.CONTENT_LENGTH, "2"));
        headers.method(Method.POST);
        headers.path("/");
        headers.scheme("http");
        headers.authority("localhost");
        stream.headers(headers, false);
        stream.flowControl().inbound().decrementWindowSize(2);
        stream.data(Http2FrameHeader.create(2, Http2FrameTypes.DATA,
                                            Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM), STREAM_ID),
                    BufferData.create(new byte[] {1, 2}), true);
        assertThat("Request END_STREAM precedes the response", stream.streamState(), is(Http2StreamState.HALF_CLOSED_REMOTE));
        return stream;
    }
}
