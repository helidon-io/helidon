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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.common.buffers.BufferData;
import io.helidon.http.HeaderNames;
import io.helidon.http.HttpException;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.http2.ConnectionFlowControl;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.http.http2.Http2StreamWriter;
import io.helidon.http.media.MediaContext;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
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
        doAnswer(invocation -> {
            if (protocolError) {
                reference.get().resetProtocolError(0, true);
            } else {
                throw new HttpException("reject stream", Status.BAD_REQUEST_400, false);
            }
            return null;
        }).when(routing).route(any(), any(), any());
        var writer = mock(Http2StreamWriter.class);
        doAnswer(invocation -> {
            CompletableFuture.runAsync(reference.get()::closeFromConnection).join();
            assertThat(Thread.interrupted(), is(true));
            throw new IllegalStateException("Interrupted", new InterruptedException());
        }).when(writer).write(any(Http2FrameData.class));
        var connection = mock(Http2Connection.class);
        var stream = stream(routing, writer, connection, protocolError);
        reference.set(stream);
        try {
            stream.run();

            assertThat(Thread.currentThread().isInterrupted(), is(true));
            assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
            verify(writer).write(any(Http2FrameData.class));
            verify(connection, never()).finish();
            verify(connection, never()).writeConnectionFrame(any());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void connectionAbortDoesNotWriteResetFromInterruptedRunner() {
        var reference = new AtomicReference<Http2ServerStream>();
        var routing = mock(HttpRouting.class);
        doAnswer(invocation -> {
            CompletableFuture.runAsync(reference.get()::closeFromConnection).join();
            throw new CloseConnectionException("connection aborted");
        }).when(routing).route(any(), any(), any());
        var writer = mock(Http2StreamWriter.class);
        var stream = stream(routing, writer, mock(Http2Connection.class));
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
        doAnswer(invocation -> {
            throw new CloseConnectionException("reset stream");
        }).when(routing).route(any(), any(), any());
        var writer = mock(Http2StreamWriter.class);
        doAnswer(invocation -> {
            CompletableFuture.runAsync(reference.get()::closeFromConnection).join();
            // lockInterruptibly clears the flag when it throws.
            assertThat(Thread.interrupted(), is(true));
            throw new IllegalStateException("Interrupted", new InterruptedException());
        }).when(writer).write(any(Http2FrameData.class));
        var stream = stream(routing, writer, mock(Http2Connection.class));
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
        doAnswer(invocation -> {
            throw new CloseConnectionException("reset stream");
        }).when(routing).route(any(), any(), any());
        var writer = mock(Http2StreamWriter.class);
        var failure = new IllegalStateException("Interrupted", new InterruptedException());
        doAnswer(invocation -> {
            throw failure;
        }).when(writer).write(any(Http2FrameData.class));

        var stream = stream(routing, writer, mock(Http2Connection.class));
        assertThat(assertThrows(IllegalStateException.class, stream::run), sameInstance(failure));
    }

    @Test
    void connectionAbortDoesNotHideUnrelatedResetFailure() {
        var reference = new AtomicReference<Http2ServerStream>();
        var routing = mock(HttpRouting.class);
        doAnswer(invocation -> {
            throw new CloseConnectionException("reset stream");
        }).when(routing).route(any(), any(), any());
        var writer = mock(Http2StreamWriter.class);
        var failure = new IllegalStateException("unrelated writer failure");
        doAnswer(invocation -> {
            CompletableFuture.runAsync(reference.get()::closeFromConnection).join();
            throw failure;
        }).when(writer).write(any(Http2FrameData.class));
        var stream = stream(routing, writer, mock(Http2Connection.class));
        reference.set(stream);
        try {
            assertThat(assertThrows(IllegalStateException.class, stream::run), sameInstance(failure));
        } finally {
            Thread.interrupted();
        }
    }

    private static Http2ServerStream stream(HttpRouting routing, Http2StreamWriter writer, Http2Connection connection) {
        return stream(routing, writer, connection, true);
    }

    private static Http2ServerStream stream(HttpRouting routing,
                                           Http2StreamWriter writer,
                                           Http2Connection connection,
                                           boolean requestComplete) {
        var config = Http2Config.builder().initialWindowSize(8).maxRapidResets(0).build();
        var listener = Http2TestFixtures.listenerContext();
        when(listener.contentEncodingContext()).thenReturn(ContentEncodingContext.create());
        when(listener.mediaContext()).thenReturn(MediaContext.create());
        when(listener.directHandlers()).thenReturn(DirectHandlers.builder().build());
        var ctx = mock(ConnectionContext.class);
        when(ctx.router()).thenReturn(Router.empty());
        when(ctx.listenerContext()).thenReturn(listener);
        when(ctx.socketId()).thenReturn("socket");
        when(ctx.childSocketId()).thenReturn("child");
        var streams = new Http2ConnectionStreams();
        streams.activate(STREAM_ID);
        var flowControl = ConnectionFlowControl.serverBuilder((streamId, update) -> { }).build();
        var stream = new Http2ServerStream(ctx,
                                           streams,
                                           mock(Http2ServerStream.LocallyResetStreamTracker.class),
                                           ignored -> { },
                                           routing,
                                           config,
                                           List.of(),
                                           STREAM_ID,
                                           Http2Settings.create(),
                                           Http2Settings.create(),
                                           writer,
                                           flowControl,
                                           new Http2InboundFlowControl((streamId, connectionUpdate, streamUpdate) -> { },
                                                                       failure -> { }),
                                           new Http2ConnectionChecks(config, connection));
        stream.prologue(HttpPrologue.create(Http2Connection.FULL_PROTOCOL,
                                             "HTTP",
                                             "2.0",
                                             Method.GET,
                                             "/",
                                             false));
        var headers = Http2Headers.create(WritableHeaders.create().add(HeaderNames.CONTENT_LENGTH, "2"))
                .method(Method.GET)
                .path("/")
                .scheme("http")
                .authority("localhost");
        stream.headers(headers, false);
        if (requestComplete) {
            stream.flowControl().inbound().decrementWindowSize(2);
            stream.data(Http2FrameHeader.create(2, Http2FrameTypes.DATA,
                                                Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM), STREAM_ID),
                        BufferData.create(new byte[] {1, 2}), true);
        }
        return stream;
    }
}
