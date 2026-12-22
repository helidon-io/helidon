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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.SocketException;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.concurrency.limits.FixedLimit;
import io.helidon.common.concurrency.limits.Limit;
import io.helidon.common.socket.HelidonSocket;
import io.helidon.common.socket.PeerInfo;
import io.helidon.common.socket.SocketWriter;
import io.helidon.common.socket.SocketWriterException;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Method;
import io.helidon.http.NotFoundException;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.http2.FlowControl;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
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
import io.helidon.http.http2.Http2StreamState;
import io.helidon.http.http2.Http2StreamWriter;
import io.helidon.http.http2.Http2Util;
import io.helidon.http.http2.Http2WindowUpdate;
import io.helidon.http.http2.WindowSize;
import io.helidon.http.media.MediaContext;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ListenerContext;
import io.helidon.webserver.ProxyProtocolData;
import io.helidon.webserver.Router;
import io.helidon.webserver.ServerConnectionException;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.DirectHandlers;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http2.spi.Http2SubProtocolSelector;
import io.helidon.webserver.http2.spi.SubProtocolResult;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Http2ConnectionTest {

    @Test
    void duplicateHeaderTableSettingsPreserveMinimumAndFinal() throws InterruptedException {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        input.add(Http2Util.prefaceData().readBytes());
        input.add(frameBytes(settingsFrame(Http2Setting.HEADER_TABLE_SIZE.identifier(), 4096,
                                           Http2Setting.HEADER_TABLE_SIZE.identifier(), 0,
                                           Http2Setting.HEADER_TABLE_SIZE.identifier(), 2048)));
        Http2Headers requestHeaders = Http2Headers.create(WritableHeaders.create())
                .method(Method.GET)
                .scheme("https")
                .path("/")
                .authority("www.example.com");
        BufferData requestHeaderBlock = BufferData.growing(512);
        requestHeaders.write(Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                             Http2HuffmanEncoder.create(),
                             requestHeaderBlock);
        input.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(requestHeaderBlock.available(),
                                                                        Http2FrameTypes.HEADERS,
                                                                        Http2Flag.HeaderFlags.create(
                                                                                Http2Flag.END_OF_HEADERS
                                                                                        | Http2Flag.END_OF_STREAM),
                                                                        1),
                                                requestHeaderBlock)));

        List<BufferData> writtenFrames = new ArrayList<>();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData data = invocation.getArgument(0);
            writtenFrames.add(data.copy());
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));

        ExecutorService executor = mock(ExecutorService.class);
        doAnswer(invocation -> {
            Runnable runnable = invocation.getArgument(0);
            runnable.run();
            return mock(Future.class);
        }).when(executor).submit(any(Runnable.class));
        Http2SubProtocolSelector selector = (_, _, _, streamWriter, streamId, _, _, streamFlowControl, _, _) -> {
            var handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
            when(handler.streamState()).thenReturn(Http2StreamState.CLOSED);
            doAnswer(_ -> {
                Http2Headers responseHeaders = Http2Headers.create(WritableHeaders.create())
                        .status(Status.OK_200);
                streamWriter.writeHeaders(responseHeaders,
                                          streamId,
                                          Http2Flag.HeaderFlags.create(
                                                  Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                          streamFlowControl.outbound());
                return null;
            }).when(handler).init();
            return new SubProtocolResult(true, handler);
        };
        ConnectionContext ctx = http2Context(dataWriter, DataReader.create(input::poll));
        when(ctx.executor()).thenReturn(executor);
        PeerInfo peerInfo = mock(PeerInfo.class);
        when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
        when(ctx.remotePeer()).thenReturn(peerInfo);
        when(ctx.proxyProtocolData()).thenReturn(Optional.empty());
        Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of(selector));
        connection.expectPreface();

        assertThrows(CloseConnectionException.class,
                     () -> connection.handle(FixedLimit.create()));

        List<Http2FrameHeader> frameHeaders = new ArrayList<>();
        BufferData responseHeaderBlock = null;
        for (BufferData writtenFrame : writtenFrames) {
            BufferData frame = writtenFrame.copy();
            Http2FrameHeader frameHeader = Http2FrameHeader.create(frame);
            frameHeaders.add(frameHeader);
            if (frameHeader.type() == Http2FrameType.HEADERS) {
                responseHeaderBlock = frame;
            }
        }
        BufferData capturedHeaderBlock = responseHeaderBlock;
        assertThat(capturedHeaderBlock, notNullValue());
        int minimumTableSizeByte = capturedHeaderBlock.read();
        int minimumTableSize = capturedHeaderBlock.readHpackInt(minimumTableSizeByte, 5);
        int finalTableSizeByte = capturedHeaderBlock.read();
        int finalTableSize = capturedHeaderBlock.readHpackInt(finalTableSizeByte, 5);
        List<Http2FrameHeader> settingsAndHeaders = frameHeaders.stream()
                .filter(it -> it.type() == Http2FrameType.SETTINGS || it.type() == Http2FrameType.HEADERS)
                .toList();
        List<Http2FrameType> frameTypes = settingsAndHeaders.stream()
                .map(Http2FrameHeader::type)
                .toList();

        assertAll(
                () -> assertThat(frameTypes,
                                 contains(Http2FrameType.SETTINGS, Http2FrameType.SETTINGS, Http2FrameType.HEADERS)),
                () -> assertThat(settingsAndHeaders.get(1).flags(Http2FrameTypes.SETTINGS).ack(), is(true)),
                () -> assertThat(minimumTableSizeByte & 0b11100000, is(0b00100000)),
                () -> assertThat(minimumTableSize, is(0)),
                () -> assertThat(finalTableSizeByte & 0b11100000, is(0b00100000)),
                () -> assertThat(finalTableSize, is(2048))
        );
    }

    @Test
    void interruptedHeaderTableUpdateRestoresInterruptStatus() throws InterruptedException {
        CountDownLatch writeStarted = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        AtomicReference<Throwable> writeFailure = new AtomicReference<>();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(_ -> {
            writeStarted.countDown();
            releaseWrite.await();
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2Connection connection = new Http2Connection(http2Context(dataWriter), Http2Config.create(), List.of());
        Thread writerThread = Thread.ofVirtual().start(() -> {
            try {
                connection.writeConnectionFrame(Http2Ping.create().toFrameData());
            } catch (Throwable t) {
                writeFailure.set(t);
            }
        });

        assertThat(writeStarted.await(1, TimeUnit.SECONDS), is(true));
        AtomicReference<Throwable> settingsFailure = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread settingsThread = Thread.ofVirtual().start(() -> {
            try {
                connection.clientSettings(Http2Settings.builder()
                                                  .add(Http2Setting.HEADER_TABLE_SIZE, 1024L)
                                                  .build());
                settingsFailure.set(new AssertionError("Header table update was not interrupted"));
            } catch (Throwable t) {
                settingsFailure.set(t);
                interrupted.set(Thread.currentThread().isInterrupted());
            }
        });

        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (settingsThread.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertThat(settingsThread.getState(), is(Thread.State.WAITING));
            settingsThread.interrupt();
            settingsThread.join(TimeUnit.SECONDS.toMillis(2));
        } finally {
            releaseWrite.countDown();
        }

        writerThread.join(TimeUnit.SECONDS.toMillis(2));
        assertAll(
                () -> assertThat(writerThread.isAlive(), is(false)),
                () -> assertThat(settingsThread.isAlive(), is(false)),
                () -> assertThat(writeFailure.get(), is(nullValue())),
                () -> assertThat(settingsFailure.get(), instanceOf(CloseConnectionException.class)),
                () -> assertThat(interrupted.get(), is(true))
        );
    }

    @Test
    void zeroInitialWindowStillCreatesConnection() {
        Http2Config config = Http2Config.builder()
                .initialWindowSize(0)
                .build();

        assertDoesNotThrow(() -> new Http2Connection(http2Context(mock(DataWriter.class)), config, List.of()));
    }

    @Test
    void streamContextDoesNotRetainEmptyContinuations() {
        Http2Connection.StreamContext streamContext =
                new Http2Connection.StreamContext(1, 16_384, mock(Http2ServerStream.class));
        Http2FrameHeader headers = Http2FrameHeader.create(0,
                                                           Http2FrameTypes.HEADERS,
                                                           Http2Flag.HeaderFlags.create(0),
                                                           1);
        streamContext.addHeadersToBeContinued(headers, BufferData.empty());

        Http2FrameHeader continuation = Http2FrameHeader.create(0,
                                                                Http2FrameTypes.CONTINUATION,
                                                                Http2Flag.ContinuationFlags.create(0),
                                                                1);
        for (int i = 0; i < 1_000; i++) {
            streamContext.addContinuation(new Http2FrameData(continuation, BufferData.empty()));
        }

        assertThat(streamContext.contData().length, is(1));
    }

    @Test
    void streamContextLimitsRetainedHeaderFrames() {
        Http2Connection.StreamContext streamContext =
                new Http2Connection.StreamContext(1, Long.MAX_VALUE, mock(Http2ServerStream.class));
        Http2FrameHeader headers = Http2FrameHeader.create(1,
                                                           Http2FrameTypes.HEADERS,
                                                           Http2Flag.HeaderFlags.create(0),
                                                           1);
        streamContext.addHeadersToBeContinued(headers, BufferData.create(new byte[1]));

        Http2FrameHeader continuation = Http2FrameHeader.create(1,
                                                                Http2FrameTypes.CONTINUATION,
                                                                Http2Flag.ContinuationFlags.create(0),
                                                                1);
        for (int i = 1; i < 8_192; i++) {
            streamContext.addContinuation(new Http2FrameData(continuation, BufferData.create(new byte[1])));
        }

        Http2FrameData excessContinuation = new Http2FrameData(continuation, BufferData.create(new byte[1]));
        Http2Exception exception = assertThrows(Http2Exception.class,
                                                () -> streamContext.addContinuation(excessContinuation));
        assertAll(
                () -> assertThat(exception.code(), is(Http2ErrorCode.ENHANCE_YOUR_CALM)),
                () -> assertThat(streamContext.contData().length, is(8_192))
        );
    }

    @Test
    void pingAckWrapsUncheckedIOException() {
        DataWriter writer = mock(DataWriter.class);
        doThrow(new UncheckedIOException(new SocketException("Broken pipe")))
                .when(writer)
                .writeNow(any(BufferData.class));

        ConnectionContext ctx = http2Context(writer);

        Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of());
        connection.pendingPing(Http2Ping.create());

        ServerConnectionException exception = assertThrows(ServerConnectionException.class,
                                                           connection::writePingAck);

        assertAll(
                () -> assertThat(exception.getCause(), instanceOf(UncheckedIOException.class)),
                () -> assertThat(exception.getCause().getCause(), instanceOf(SocketException.class))
        );
    }

    @Test
    void pingAckWrapsSocketWriterExceptionFromSmartWriter() {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        HelidonSocket socket = mock(HelidonSocket.class);
        when(socket.socketId()).thenReturn("test");
        when(socket.childSocketId()).thenReturn("child");
        doThrow(new UncheckedIOException(new SocketException("Broken pipe")))
                .when(socket)
                .write(any(BufferData.class));
        SocketWriter writer = SocketWriter.create(executor, socket, 2, true);
        try {
            ConnectionContext ctx = http2Context(writer);
            Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of());
            connection.pendingPing(Http2Ping.create());

            ServerConnectionException exception = assertThrows(ServerConnectionException.class,
                                                               connection::writePingAck);

            assertAll(
                    () -> assertThat(exception.getCause(), instanceOf(SocketWriterException.class)),
                    () -> assertThat(exception.getCause().getCause(), instanceOf(UncheckedIOException.class)),
                    () -> assertThat(exception.getCause().getCause().getCause(), instanceOf(SocketException.class))
            );
        } finally {
            writer.close();
            executor.shutdownNow();
        }
    }

    @Test
    void streamRunnableInterruptsConnectionThreadOnSocketWriterException() {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        Http2ServerStream stream = mock(Http2ServerStream.class);
        doThrow(new SocketWriterException()).when(stream).run();
        when(stream.streamId()).thenReturn(1);
        when(stream.streamState()).thenReturn(Http2StreamState.CLOSED);
        streams.put(new Http2Connection.StreamContext(1, 8192, stream));

        boolean previouslyInterrupted = Thread.interrupted();
        try {
            new Http2Connection.StreamRunnable(streams, stream, Thread.currentThread()).run();
            streams.doMaintenance();

            assertAll(
                    () -> assertThat(Thread.currentThread().isInterrupted(), is(true)),
                    () -> assertThat(streams.get(1), is(nullValue()))
            );
        } finally {
            Thread.interrupted();
            if (previouslyInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    void streamRunnableLogsUnhandledThrowable() throws Exception {
        IllegalStateException failure = new IllegalStateException("stream failure");
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        Http2ServerStream stream = mock(Http2ServerStream.class);
        ConnectionContext context = mock(ConnectionContext.class);
        when(stream.connectionContext()).thenReturn(context);
        when(context.listenerContext()).thenReturn(mock(ListenerContext.class, CALLS_REAL_METHODS));
        doThrow(failure).when(stream).run();
        when(stream.streamId()).thenReturn(1);
        when(stream.streamState()).thenReturn(Http2StreamState.CLOSED);
        streams.put(new Http2Connection.StreamContext(1, 8192, stream));

        try (TestLogHandler handler = TestLogHandler.install()) {
            assertDoesNotThrow(() -> new Http2Connection.StreamRunnable(streams, stream, Thread.currentThread()).run());
            streams.doMaintenance();
            LogRecord record = handler.await();

            assertAll(
                    () -> assertThat(record.getMessage(), containsString("Unhandled exception on HTTP/2 stream thread")),
                    () -> assertThat(record.getThrown(), sameInstance(failure)),
                    () -> assertThat(streams.get(1), is(nullValue()))
            );
        }
    }

    @Test
    void streamRunnableLogsUnhandledUncheckedIOException() throws Exception {
        UncheckedIOException failure = new UncheckedIOException(new IOException("stream failure"));
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        Http2ServerStream stream = mock(Http2ServerStream.class);
        ConnectionContext context = mock(ConnectionContext.class);
        when(stream.connectionContext()).thenReturn(context);
        when(context.listenerContext()).thenReturn(mock(ListenerContext.class, CALLS_REAL_METHODS));
        doThrow(failure).when(stream).run();
        when(stream.streamId()).thenReturn(1);
        when(stream.streamState()).thenReturn(Http2StreamState.CLOSED);
        streams.put(new Http2Connection.StreamContext(1, 8192, stream));

        try (TestLogHandler handler = TestLogHandler.install()) {
            assertDoesNotThrow(() -> new Http2Connection.StreamRunnable(streams, stream, Thread.currentThread()).run());
            streams.doMaintenance();
            LogRecord record = handler.await();

            assertAll(
                    () -> assertThat(record.getMessage(), containsString("Unhandled exception on HTTP/2 stream thread")),
                    () -> assertThat(record.getThrown(), sameInstance(failure)),
                    () -> assertThat(streams.get(1), is(nullValue()))
            );
        }
    }

    @Test
    void streamRunnableLogsServerConnectionExceptionAsServerIoIssue() throws Exception {
        ServerConnectionException failure = new ServerConnectionException("stream failure", new IOException("closed"));
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        Http2ServerStream stream = mock(Http2ServerStream.class);
        doThrow(failure).when(stream).run();
        when(stream.streamId()).thenReturn(1);
        when(stream.streamState()).thenReturn(Http2StreamState.CLOSED);
        streams.put(new Http2Connection.StreamContext(1, 8192, stream));

        boolean previouslyInterrupted = Thread.interrupted();
        try (TestLogHandler handler = TestLogHandler.install()) {
            assertDoesNotThrow(() -> new Http2Connection.StreamRunnable(streams, stream, Thread.currentThread()).run());
            boolean interrupted = Thread.currentThread().isInterrupted();
            Thread.interrupted();
            streams.doMaintenance();
            LogRecord record = handler.await();

            assertAll(
                    () -> assertThat(interrupted, is(true)),
                    () -> assertThat(record.getMessage(), containsString("server I/O issue on HTTP/2 stream thread")),
                    () -> assertThat(record.getLevel(), is(Level.FINER)),
                    () -> assertThat(record.getThrown(), sameInstance(failure)),
                    () -> assertThat(streams.get(1), is(nullValue()))
            );
        } finally {
            Thread.interrupted();
            if (previouslyInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    void connectionTerminationAbortsAndRemovesEveryStream() {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        Http2ServerStream first = mock(Http2ServerStream.class);
        Http2ServerStream second = mock(Http2ServerStream.class);
        doCallRealMethod().when(first).activateCount();
        doCallRealMethod().when(first).deactivateCount();
        doCallRealMethod().when(second).activateCount();
        doCallRealMethod().when(second).deactivateCount();
        when(first.streamId()).thenReturn(1);
        when(second.streamId()).thenReturn(3);
        streams.put(new Http2Connection.StreamContext(1, 8192, first));
        streams.put(new Http2Connection.StreamContext(3, 8192, second));
        streams.activate(1);
        streams.activate(3);

        streams.abortAll();

        verify(first).abortConnection();
        verify(second).abortConnection();
        assertAll(
                () -> assertThat(streams.isEmpty(), is(true)),
                () -> assertThat(streams.get(1), is(nullValue())),
                () -> assertThat(streams.get(3), is(nullValue()))
        );
    }

    @Test
    void peerDisconnectPreventsQueuedStreamHandlerFromStarting() {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        Http2Headers h2Headers = Http2Headers.create(WritableHeaders.create());
        h2Headers.method(Method.POST);
        h2Headers.path("/grpc");
        h2Headers.scheme("http");
        h2Headers.authority("localhost");
        BufferData headersData = BufferData.growing(512);
        h2Headers.write(Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                        Http2HuffmanEncoder.create(),
                        headersData);
        input.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(headersData.available(),
                                                                        Http2FrameTypes.HEADERS,
                                                                        Http2Flag.HeaderFlags.create(
                                                                                Http2Flag.END_OF_HEADERS),
                                                                        1),
                                                headersData)));
        DataReader reader = DataReader.create(input::poll);
        ExecutorService executor = mock(ExecutorService.class);
        AtomicReference<Runnable> queuedHandler = new AtomicReference<>();
        doAnswer(invocation -> {
            queuedHandler.set(invocation.getArgument(0));
            return null;
        }).when(executor).submit(any(Runnable.class));
        ConnectionContext ctx = http2Context(mock(DataWriter.class), reader);
        when(ctx.executor()).thenReturn(executor);
        PeerInfo peerInfo = mock(PeerInfo.class);
        when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
        when(ctx.remotePeer()).thenReturn(peerInfo);
        when(ctx.proxyProtocolData()).thenReturn(Optional.empty());
        Http2SubProtocolSelector.SubProtocolHandler handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        Http2SubProtocolSelector selector = (connectionContext,
                                             prologue,
                                             headers,
                                             streamWriter,
                                             streamId,
                                             serverSettings,
                                             clientSettings,
                                             streamFlowControl,
                                             currentStreamState,
                                             router) -> new SubProtocolResult(true, handler);
        Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of(selector));

        assertThrows(CloseConnectionException.class,
                     () -> connection.handle(mock(io.helidon.common.concurrency.limits.Limit.class)));
        queuedHandler.get().run();

        verify(handler, never()).init();
    }

    @Test
    void closeConnectionWrapsUncheckedIOException() {
        DataWriter writer = mock(DataWriter.class);
        doThrow(new UncheckedIOException(new SocketException("Broken pipe")))
                .when(writer)
                .writeNow(any(BufferData.class));

        Http2Config config = Http2Config.builder()
                .maxRapidResets(0)
                .build();
        ConnectionContext ctx = http2Context(writer);

        Http2Connection connection = new Http2Connection(ctx, config, List.of());
        Http2ConnectionChecks checks = new Http2ConnectionChecks(config, connection);

        ServerConnectionException exception = assertThrows(ServerConnectionException.class,
                                                           checks::madeYouResetCheck);

        assertAll(
                () -> assertThat(exception.getCause(), instanceOf(UncheckedIOException.class)),
                () -> assertThat(exception.getCause().getCause(), instanceOf(SocketException.class))
        );
    }

    @Test
    void peerCloseWhileReadingPrefaceClosesConnection() {
        byte[] preface = Http2Util.prefaceData().readBytes();
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        input.add(Arrays.copyOf(preface, preface.length - 1));
        DataWriter writer = mock(DataWriter.class);
        Http2Connection connection = new Http2Connection(http2Context(writer, DataReader.create(input::poll)),
                                                         Http2Config.create(),
                                                         List.of());
        connection.expectPreface();

        CloseConnectionException exception = assertThrows(CloseConnectionException.class,
                                                          () -> connection.handle(mock(Limit.class)));

        assertThat(exception.getCause(), instanceOf(DataReader.InsufficientDataAvailableException.class));
    }

    @Test
    void h2cUpgradeRespectsConcurrentStreamLimit() throws InterruptedException {
        List<BufferData> writtenFrames = new ArrayList<>();
        DataWriter writer = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData data = invocation.getArgument(0);
            writtenFrames.add(data.copy());
            return null;
        }).when(writer).writeNow(any(BufferData.class));
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        input.add(frameBytes(Http2Settings.builder()
                                   .build()
                                   .toFrameData(null, 0, Http2Flag.SettingsFlags.create(0))));
        ExecutorService executor = mock(ExecutorService.class);
        DataReader reader = DataReader.create(input::poll);
        ConnectionContext ctx = http2Context(writer, reader);
        when(ctx.executor()).thenReturn(executor);
        Http2Connection connection = new Http2Connection(ctx,
                                                         Http2Config.builder()
                                                                 .sendErrorDetails(true)
                                                                 .maxConcurrentStreams(0)
                                                                 .build(),
                                                         List.of());
        Http2Headers headers = Http2Headers.create(WritableHeaders.create());
        headers.method(Method.GET);
        headers.path("/upgrade");
        headers.scheme("http");
        headers.authority("localhost");
        connection.upgradeConnectionData(HttpPrologue.create("HTTP/1.1",
                                                             "HTTP",
                                                             "1.1",
                                                             Method.GET,
                                                             "/upgrade",
                                                             false),
                                         headers);

        connection.handle(mock(io.helidon.common.concurrency.limits.Limit.class));

        verify(executor, never()).submit(any(Runnable.class));
        BufferData goAwayData = writtenFrames.get(writtenFrames.size() - 1);
        byte[] headerBytes = new byte[Http2FrameHeader.LENGTH];
        goAwayData.read(headerBytes);
        Http2FrameHeader frameHeader = Http2FrameHeader.create(BufferData.create(headerBytes));
        assertThat(frameHeader.type(), is(Http2FrameType.GO_AWAY));

        byte[] payloadBytes = new byte[frameHeader.length()];
        goAwayData.read(payloadBytes);
        Http2GoAway goAway = Http2GoAway.create(BufferData.create(payloadBytes));
        assertThat(goAway.errorCode(), is(Http2ErrorCode.REFUSED_STREAM));
        assertThat(goAway.lastStreamId(), is(1));
    }

    @Test
    void droppedTrailersSurviveResetHistoryEviction() throws InterruptedException {
        // Fill the history so the last rejection evicts stream 1 between the fragments.
        assertTrailersAcrossUploadStop(64, false);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void uploadStopsDuringRequestTrailers(boolean padded) throws InterruptedException {
        // Stream 1 is still active when its trailer HEADERS arrive.
        assertTrailersAcrossUploadStop(0, padded);
    }

    private static void assertTrailersAcrossUploadStop(int priorResets, boolean padded) throws InterruptedException {
        Http2Config config = Http2Config.builder()
                .maxConcurrentStreams(64)
                .maxRapidResets(64)
                .sendErrorDetails(true)
                .build();
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        for (int i = 0; i <= priorResets; i++) {
            input.add(uploadHeadersFrame(2 * i + 1, false));
        }

        // Literal with incremental indexing, indexed name 17 (accept-language), value "en".
        byte[] fragment = padded ? new byte[] {1, 0x51, 2, 0} : new byte[] {0x51, 2};
        int flags = Http2Flag.END_OF_STREAM | (padded ? Http2Flag.PADDED : 0);
        byte[] trailers = frameBytes(new Http2FrameData(
                Http2FrameHeader.create(fragment.length, Http2FrameTypes.HEADERS, Http2Flag.HeaderFlags.create(flags), 1),
                BufferData.create(fragment)));
        byte[] continuation = frameBytes(new Http2FrameData(
                Http2FrameHeader.create(2, Http2FrameTypes.CONTINUATION,
                                        Http2Flag.ContinuationFlags.create(Http2Flag.END_OF_HEADERS), 1),
                BufferData.create("en")));
        input.add(trailers);
        input.add(continuation);
        input.add(uploadHeadersFrame(2 * priorResets + 3, true));
        input.add(frameBytes(new Http2GoAway(0, Http2ErrorCode.NO_ERROR, "")
                                     .toFrameData(Http2Settings.builder().build(), 0, Http2Flag.NoFlags.create())));

        // Complete the last rejection between the fragments without interleaving frames.
        List<Http2ErrorCode> resets = new ArrayList<>();
        ConnectionContext ctx = runnableConnectionContext(input);
        AtomicReference<Runnable> deferred = new AtomicReference<>();
        ExecutorService executor = ctx.executor();
        doAnswer(invocation -> {
            Runnable task = invocation.getArgument(0);
            if (input.peek() == trailers) {
                deferred.set(task);
            } else {
                task.run();
            }
            return null;
        }).when(executor).submit(any(Runnable.class));
        when(ctx.dataReader()).thenReturn(DataReader.create(() -> {
            byte[] frame = input.poll();
            if (frame == continuation) {
                assertThat("Resets before the last rejection", resets.size(), is(priorResets));
                deferred.get().run();
                assertThat(resets, is(Collections.nCopies(priorResets + 1, Http2ErrorCode.NO_ERROR)));
            }
            return frame;
        }));
        ListenerContext listener = ctx.listenerContext();
        when(listener.mediaContext()).thenReturn(MediaContext.create());
        when(listener.directHandlers()).thenReturn(DirectHandlers.create());
        when(listener.contentEncodingContext()).thenReturn(ContentEncodingContext.create());
        List<String> languages = new ArrayList<>();
        HttpRouting.Builder routing = HttpRouting.builder()
                .addFilter((chain, req, res) -> {
                    if (!req.headers().contains(HeaderNames.ACCEPT_LANGUAGE)) {
                        throw new NotFoundException("Rejected by filter");
                    }
                    chain.proceed();
                })
                .post("/", (req, res) -> {
                    req.headers().first(HeaderNames.ACCEPT_LANGUAGE).ifPresent(languages::add);
                    res.send();
                });
        when(ctx.router()).thenReturn(Router.builder().addRouting(routing).build());

        List<Http2GoAway> errors = new ArrayList<>();
        DataWriter writer = ctx.dataWriter();
        doAnswer(invocation -> {
            BufferData data = invocation.<BufferData>getArgument(0).copy();
            Http2FrameHeader sent = Http2FrameHeader.create(data);
            if (sent.type() == Http2FrameType.RST_STREAM) {
                resets.add(Http2RstStream.create(data).errorCode());
            } else if (sent.type() == Http2FrameType.GO_AWAY) {
                errors.add(Http2GoAway.create(data));
            }
            return null;
        }).when(writer).writeNow(any(BufferData.class));
        Http2Connection connection = new Http2Connection(ctx, config, List.of());
        connection.handle(FixedLimit.create());
        assertThat(errors, is(List.of()));
        assertThat(languages, contains("en"));
    }

    @Test
    void requestUsesConnectionLimitWithoutRenamingHandlerThread() {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        input.add(requestHeadersFrame());
        ConnectionContext ctx = runnableConnectionContext(input);
        Limit limit = throwingLimit();
        String originalThreadName = Thread.currentThread().getName();

        try {
            assertThrows(CloseConnectionException.class,
                         () -> new Http2Connection(ctx, Http2Config.create(), List.of()).handle(limit));
            assertThat(Thread.currentThread().getName(), is(originalThreadName));
        } finally {
            Thread.currentThread().setName(originalThreadName);
        }
        verify(limit).tryAcquireOutcome(true);
    }

    @Test
    void h2cUpgradeUsesConnectionLimit() {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        input.add(frameBytes(Http2Settings.builder()
                                     .build()
                                     .toFrameData(null, 0, Http2Flag.SettingsFlags.create(0))));
        ConnectionContext ctx = runnableConnectionContext(input);
        Limit limit = throwingLimit();
        Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of());
        Http2Headers headers = Http2Headers.create(WritableHeaders.create());
        headers.method(Method.GET);
        headers.path("/upgrade");
        headers.scheme("http");
        headers.authority("localhost");
        connection.upgradeConnectionData(HttpPrologue.create("HTTP/1.1",
                                                             "HTTP",
                                                             "1.1",
                                                             Method.GET,
                                                             "/upgrade",
                                                             false),
                                         headers);

        assertThrows(CloseConnectionException.class, () -> connection.handle(limit));

        verify(limit).tryAcquireOutcome(true);
    }

    @Test
    void belowLimitStreamIsRejectedAfterWriterFailure() {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        Http2Headers requestHeaders = Http2Headers.create(WritableHeaders.create());
        requestHeaders.method(Method.GET);
        requestHeaders.path("/grpc");
        requestHeaders.scheme("http");
        requestHeaders.authority("localhost");
        Http2Headers.DynamicTable dynamicTable = Http2Headers.DynamicTable.create(
                Http2Setting.HEADER_TABLE_SIZE.defaultValue());
        Http2HuffmanEncoder huffmanEncoder = Http2HuffmanEncoder.create();
        for (int streamId : List.of(1, 3)) {
            BufferData headersData = BufferData.growing(512);
            requestHeaders.write(dynamicTable, huffmanEncoder, headersData);
            input.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(headersData.available(),
                                                                            Http2FrameTypes.HEADERS,
                                                                            Http2Flag.HeaderFlags.create(
                                                                                    Http2Flag.END_OF_HEADERS
                                                                                            | Http2Flag.END_OF_STREAM),
                                                                            streamId),
                                                    headersData)));
        }

        AtomicBoolean failNextWrite = new AtomicBoolean();
        IllegalStateException writeFailure = new IllegalStateException("test terminal write failure");
        DataWriter writer = mock(DataWriter.class);
        doAnswer(invocation -> {
            if (failNextWrite.compareAndSet(true, false)) {
                throw writeFailure;
            }
            return null;
        }).when(writer).writeNow(any(BufferData.class));
        ExecutorService executor = mock(ExecutorService.class);
        doAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return null;
        }).when(executor).submit(any(Runnable.class));
        ConnectionContext ctx = http2Context(writer, DataReader.create(input::poll));
        when(ctx.executor()).thenReturn(executor);
        PeerInfo peerInfo = mock(PeerInfo.class);
        when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
        when(ctx.remotePeer()).thenReturn(peerInfo);
        when(ctx.proxyProtocolData()).thenReturn(Optional.empty());
        Http2SubProtocolSelector selector = (_,
                                             _,
                                             _,
                                             streamWriter,
                                             streamId,
                                             _,
                                             _,
                                             _,
                                             currentStreamState,
                                             _) -> new SubProtocolResult(true,
                                                                              new FailingTerminalSubProtocolHandler(
                                                                                      streamWriter,
                                                                                      streamId,
                                                                                      currentStreamState,
                                                                                      failNextWrite));
        Http2Connection connection = new Http2Connection(ctx,
                                                         Http2Config.builder().maxConcurrentStreams(2).build(),
                                                         List.of(selector));

        IllegalStateException failure;
        try {
            failure = assertThrows(IllegalStateException.class, () -> connection.handle(mock(Limit.class)));
        } finally {
            // This fixture executes stream tasks inline, so terminal writer cleanup can interrupt the test thread.
            Thread.interrupted();
        }

        assertThat(failure.getCause(), is(writeFailure));
        assertThat(input.size(), is(1));
        verify(executor, times(1)).submit(any(Runnable.class));
    }

    @Test
    void madeYouResetClosureReleasesAdmissionWaiter() throws InterruptedException {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        Http2Headers requestHeaders = Http2Headers.create(WritableHeaders.create());
        requestHeaders.method(Method.GET);
        requestHeaders.path("/grpc");
        requestHeaders.scheme("http");
        requestHeaders.authority("localhost");
        Http2Headers.DynamicTable dynamicTable = Http2Headers.DynamicTable.create(
                Http2Setting.HEADER_TABLE_SIZE.defaultValue());
        Http2HuffmanEncoder huffmanEncoder = Http2HuffmanEncoder.create();
        for (int streamId : List.of(1, 3)) {
            BufferData headersData = BufferData.growing(512);
            requestHeaders.write(dynamicTable, huffmanEncoder, headersData);
            input.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(headersData.available(),
                                                                            Http2FrameTypes.HEADERS,
                                                                            Http2Flag.HeaderFlags.create(
                                                                                    Http2Flag.END_OF_HEADERS
                                                                                            | Http2Flag.END_OF_STREAM),
                                                                            streamId),
                                                    headersData)));
        }

        CountDownLatch resetWriteStarted = new CountDownLatch(1);
        CountDownLatch releaseResetWrite = new CountDownLatch(1);
        CountDownLatch goAwayWriteStarted = new CountDownLatch(1);
        CountDownLatch releaseGoAwayWrite = new CountDownLatch(1);
        DataWriter writer = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData data = invocation.getArgument(0);
            Http2FrameHeader header = Http2FrameHeader.create(data.copy());
            if (header.type() == Http2FrameType.RST_STREAM) {
                resetWriteStarted.countDown();
                if (!releaseResetWrite.await(2, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release RST_STREAM write");
                }
            } else if (header.type() == Http2FrameType.GO_AWAY) {
                goAwayWriteStarted.countDown();
                if (!releaseGoAwayWrite.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release GOAWAY write");
                }
            }
            return null;
        }).when(writer).writeNow(any(BufferData.class));
        AtomicBoolean firstInput = new AtomicBoolean(true);
        DataReader reader = DataReader.create(() -> {
            byte[] frame = input.poll();
            if (!firstInput.compareAndSet(true, false) && frame != null) {
                try {
                    if (!resetWriteStarted.await(2, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for RST_STREAM write");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted waiting for RST_STREAM write", e);
                }
            }
            return frame;
        });
        ExecutorService executor = mock(ExecutorService.class);
        AtomicReference<Thread> streamThread = new AtomicReference<>();
        doAnswer(invocation -> {
            Thread thread = Thread.ofVirtual().start(invocation.<Runnable>getArgument(0));
            streamThread.set(thread);
            return null;
        }).when(executor).submit(any(Runnable.class));
        ConnectionContext ctx = http2Context(writer, reader);
        when(ctx.executor()).thenReturn(executor);
        PeerInfo peerInfo = mock(PeerInfo.class);
        when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
        when(ctx.remotePeer()).thenReturn(peerInfo);
        when(ctx.proxyProtocolData()).thenReturn(Optional.empty());
        Http2SubProtocolSelector.SubProtocolHandler handler =
                mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        when(handler.streamState()).thenReturn(Http2StreamState.HALF_CLOSED_REMOTE);
        doThrow(new Http2Exception(Http2ErrorCode.CANCEL, "test stream failure")).when(handler).init();
        Http2SubProtocolSelector selector = (_, _, _, _, _, _, _, _, _, _) -> new SubProtocolResult(true, handler);
        Http2Connection connection = new Http2Connection(ctx,
                                                         Http2Config.builder()
                                                                 .maxConcurrentStreams(1)
                                                                 .maxRapidResets(0)
                                                                 .build(),
                                                         List.of(selector));
        AtomicReference<Throwable> connectionFailure = new AtomicReference<>();
        Thread connectionThread = Thread.ofVirtual().start(() -> {
            try {
                connection.handle(mock(Limit.class));
            } catch (Throwable t) {
                connectionFailure.set(t);
            }
        });

        try {
            assertThat("RST_STREAM write must start",
                       resetWriteStarted.await(2, TimeUnit.SECONDS),
                       is(true));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (connectionThread.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertThat("replacement stream admission must be waiting for reset publication",
                       connectionThread.getState(),
                       is(Thread.State.WAITING));
            releaseResetWrite.countDown();
            assertThat("made-you-reset threshold must start writing GOAWAY",
                       goAwayWriteStarted.await(2, TimeUnit.SECONDS),
                       is(true));
            assertThat("connection dispatch must remain active until GOAWAY write completes",
                       connectionThread.join(Duration.ofSeconds(1)),
                       is(false));
            releaseGoAwayWrite.countDown();
            assertThat("connection dispatch must terminate after GOAWAY",
                       connectionThread.join(Duration.ofSeconds(2)),
                       is(true));
        } finally {
            releaseResetWrite.countDown();
            releaseGoAwayWrite.countDown();
            connection.close(true);
            connectionThread.join(TimeUnit.SECONDS.toMillis(2));
            Thread worker = streamThread.get();
            if (worker != null) {
                worker.join(TimeUnit.SECONDS.toMillis(2));
            }
        }
        assertThat(connectionFailure.get(), instanceOf(CloseConnectionException.class));
    }

    @Test
    void windowUpdateForActiveStreamRefreshesIdleTime() throws InterruptedException {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        Http2Headers h2Headers = Http2Headers.create(WritableHeaders.create());
        h2Headers.method(Method.POST);
        h2Headers.path("/data");
        h2Headers.scheme("http");
        h2Headers.authority("localhost");

        BufferData headersData = BufferData.growing(512);
        h2Headers.write(Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                        Http2HuffmanEncoder.create(),
                        headersData);
        input.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(headersData.available(),
                                                                        Http2FrameTypes.HEADERS,
                                                                        Http2Flag.HeaderFlags.create(
                                                                                Http2Flag.END_OF_HEADERS
                                                                                        | Http2Flag.END_OF_STREAM),
                                                                        1),
                                                headersData)));

        AtomicReference<Http2Connection> connectionRef = new AtomicReference<>();
        DataReader reader = DataReader.create(() -> {
            if (input.size() == 1) {
                connectionRef.get().lastRequestTimestamp(ZonedDateTime.now().minusHours(1));
            }
            return input.poll();
        });
        ConnectionContext ctx = http2Context(mock(DataWriter.class), reader);
        when(ctx.executor()).thenReturn(mock(ExecutorService.class));
        PeerInfo peerInfo = mock(PeerInfo.class);
        when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
        when(ctx.remotePeer()).thenReturn(peerInfo);
        when(ctx.proxyProtocolData()).thenReturn(Optional.empty());
        Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of());
        connectionRef.set(connection);
        input.add(frameBytes(new Http2WindowUpdate(1)
                                     .toFrameData(null, 1, Http2Flag.NoFlags.create())));

        assertThrows(CloseConnectionException.class,
                     () -> connection.handle(mock(io.helidon.common.concurrency.limits.Limit.class)));

        assertThat(connection.idleTime(), lessThan(Duration.ofSeconds(5)));
    }

    @Test
    void proxyProtocolHeadersReplaceClientForwardedHeaders() throws InterruptedException {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        WritableHeaders<?> forwardedHeaders = WritableHeaders.create()
                .add(HeaderValues.create(HeaderNames.X_FORWARDED_FOR, "10.0.0.5"))
                .add(HeaderValues.create(HeaderNames.X_FORWARDED_PORT, "1234"));
        Http2Headers h2Headers = Http2Headers.create(forwardedHeaders);
        h2Headers.method(Method.GET);
        h2Headers.path("/data");
        h2Headers.scheme("http");
        h2Headers.authority("localhost");

        BufferData headersData = BufferData.growing(512);
        h2Headers.write(Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                        Http2HuffmanEncoder.create(),
                        headersData);
        input.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(headersData.available(),
                                                                        Http2FrameTypes.HEADERS,
                                                                        Http2Flag.HeaderFlags.create(
                                                                                Http2Flag.END_OF_HEADERS
                                                                                        | Http2Flag.END_OF_STREAM),
                                                                        1),
                                                headersData)));

        ExecutorService executor = mock(ExecutorService.class);
        doAnswer(invocation -> {
            Runnable runnable = invocation.getArgument(0);
            runnable.run();
            return mock(Future.class);
        }).when(executor).submit(any(Runnable.class));

        AtomicReference<Http2ServerRequest> requestRef = new AtomicReference<>();
        Router router = mock(Router.class);
        HttpRouting routing = mock(HttpRouting.class);
        when(router.routing(eq(HttpRouting.class), any(HttpRouting.class))).thenReturn(routing);
        doAnswer(invocation -> {
            requestRef.set(invocation.getArgument(1));
            return null;
        }).when(routing).route(any(), any(), any());

        DataReader reader = DataReader.create(input::poll);
        ConnectionContext ctx = http2Context(mock(DataWriter.class), reader);
        when(ctx.router()).thenReturn(router);
        when(ctx.executor()).thenReturn(executor);
        PeerInfo peerInfo = mock(PeerInfo.class);
        when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
        when(ctx.remotePeer()).thenReturn(peerInfo);
        ProxyProtocolData proxyProtocolData = mock(ProxyProtocolData.class);
        when(proxyProtocolData.family()).thenReturn(ProxyProtocolData.Family.IPv4);
        when(proxyProtocolData.sourceAddress()).thenReturn("192.168.0.1");
        when(proxyProtocolData.destPort()).thenReturn(443);
        when(ctx.proxyProtocolData()).thenReturn(Optional.of(proxyProtocolData));
        ListenerContext listenerContext = Http2TestFixtures.listenerContext(WebServer.builder().buildPrototype());
        ContentEncodingContext contentEncodingContext = mock(ContentEncodingContext.class);
        when(contentEncodingContext.contentDecodingEnabled()).thenReturn(false);
        when(listenerContext.contentEncodingContext()).thenReturn(contentEncodingContext);
        when(listenerContext.mediaContext()).thenReturn(MediaContext.create());
        when(ctx.listenerContext()).thenReturn(listenerContext);

        Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of());

        assertThrows(CloseConnectionException.class,
                     () -> connection.handle(FixedLimit.create()));

        assertThat(requestRef.get(), notNullValue());
        assertThat(requestRef.get().headers().all(HeaderNames.X_FORWARDED_FOR, List::of),
                   is(List.of("192.168.0.1")));
        assertThat(requestRef.get().headers().all(HeaderNames.X_FORWARDED_PORT, List::of),
                   is(List.of("443")));
    }

    @Test
    void proxyProtocolUnixAddressDoesNotBecomeForwardedHeader() throws InterruptedException {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        WritableHeaders<?> forwardedHeaders = WritableHeaders.create()
                .add(HeaderValues.create(HeaderNames.X_FORWARDED_FOR, "10.0.0.5"))
                .add(HeaderValues.create(HeaderNames.X_FORWARDED_PORT, "1234"));
        Http2Headers h2Headers = Http2Headers.create(forwardedHeaders);
        h2Headers.method(Method.GET);
        h2Headers.path("/data");
        h2Headers.scheme("http");
        h2Headers.authority("localhost");

        BufferData headersData = BufferData.growing(512);
        h2Headers.write(Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                        Http2HuffmanEncoder.create(),
                        headersData);
        input.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(headersData.available(),
                                                                        Http2FrameTypes.HEADERS,
                                                                        Http2Flag.HeaderFlags.create(
                                                                                Http2Flag.END_OF_HEADERS
                                                                                        | Http2Flag.END_OF_STREAM),
                                                                        1),
                                                headersData)));

        ExecutorService executor = mock(ExecutorService.class);
        doAnswer(invocation -> {
            Runnable runnable = invocation.getArgument(0);
            runnable.run();
            return mock(Future.class);
        }).when(executor).submit(any(Runnable.class));

        AtomicReference<Http2ServerRequest> requestRef = new AtomicReference<>();
        Router router = mock(Router.class);
        HttpRouting routing = mock(HttpRouting.class);
        when(router.routing(eq(HttpRouting.class), any(HttpRouting.class))).thenReturn(routing);
        doAnswer(invocation -> {
            requestRef.set(invocation.getArgument(1));
            return null;
        }).when(routing).route(any(), any(), any());

        DataReader reader = DataReader.create(input::poll);
        ConnectionContext ctx = http2Context(mock(DataWriter.class), reader);
        when(ctx.router()).thenReturn(router);
        when(ctx.executor()).thenReturn(executor);
        PeerInfo peerInfo = mock(PeerInfo.class);
        when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
        when(ctx.remotePeer()).thenReturn(peerInfo);
        ProxyProtocolData proxyProtocolData = mock(ProxyProtocolData.class);
        when(proxyProtocolData.family()).thenReturn(ProxyProtocolData.Family.UNIX);
        when(proxyProtocolData.sourceAddress()).thenReturn("/tmp/source\r\nx-forwarded-for: attacker");
        when(proxyProtocolData.destPort()).thenReturn(-1);
        when(ctx.proxyProtocolData()).thenReturn(Optional.of(proxyProtocolData));
        ListenerContext listenerContext = Http2TestFixtures.listenerContext(WebServer.builder().buildPrototype());
        ContentEncodingContext contentEncodingContext = mock(ContentEncodingContext.class);
        when(contentEncodingContext.contentDecodingEnabled()).thenReturn(false);
        when(listenerContext.contentEncodingContext()).thenReturn(contentEncodingContext);
        when(listenerContext.mediaContext()).thenReturn(MediaContext.create());
        when(ctx.listenerContext()).thenReturn(listenerContext);

        Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of());

        assertThrows(CloseConnectionException.class,
                     () -> connection.handle(FixedLimit.create()));

        assertThat(requestRef.get(), notNullValue());
        assertThat(requestRef.get().headers().all(HeaderNames.X_FORWARDED_FOR, List::of),
                   is(List.of()));
        assertThat(requestRef.get().headers().all(HeaderNames.X_FORWARDED_PORT, List::of),
                   is(List.of()));
    }

    @Test
    void proxyProtocolHeadersRemoveClientPortWhenDestinationPortUnavailable() throws InterruptedException {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        WritableHeaders<?> forwardedHeaders = WritableHeaders.create()
                .add(HeaderValues.create(HeaderNames.X_FORWARDED_FOR, "10.0.0.5"))
                .add(HeaderValues.create(HeaderNames.X_FORWARDED_PORT, "1234"));
        Http2Headers h2Headers = Http2Headers.create(forwardedHeaders);
        h2Headers.method(Method.GET);
        h2Headers.path("/data");
        h2Headers.scheme("http");
        h2Headers.authority("localhost");

        BufferData headersData = BufferData.growing(512);
        h2Headers.write(Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                        Http2HuffmanEncoder.create(),
                        headersData);
        input.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(headersData.available(),
                                                                        Http2FrameTypes.HEADERS,
                                                                        Http2Flag.HeaderFlags.create(
                                                                                Http2Flag.END_OF_HEADERS
                                                                                        | Http2Flag.END_OF_STREAM),
                                                                        1),
                                                headersData)));

        ExecutorService executor = mock(ExecutorService.class);
        doAnswer(invocation -> {
            Runnable runnable = invocation.getArgument(0);
            runnable.run();
            return mock(Future.class);
        }).when(executor).submit(any(Runnable.class));

        AtomicReference<Http2ServerRequest> requestRef = new AtomicReference<>();
        Router router = mock(Router.class);
        HttpRouting routing = mock(HttpRouting.class);
        when(router.routing(eq(HttpRouting.class), any(HttpRouting.class))).thenReturn(routing);
        doAnswer(invocation -> {
            requestRef.set(invocation.getArgument(1));
            return null;
        }).when(routing).route(any(), any(), any());

        DataReader reader = DataReader.create(input::poll);
        ConnectionContext ctx = http2Context(mock(DataWriter.class), reader);
        when(ctx.router()).thenReturn(router);
        when(ctx.executor()).thenReturn(executor);
        PeerInfo peerInfo = mock(PeerInfo.class);
        when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
        when(ctx.remotePeer()).thenReturn(peerInfo);
        ProxyProtocolData proxyProtocolData = mock(ProxyProtocolData.class);
        when(proxyProtocolData.family()).thenReturn(ProxyProtocolData.Family.IPv4);
        when(proxyProtocolData.sourceAddress()).thenReturn("192.168.0.1");
        when(proxyProtocolData.destPort()).thenReturn(-1);
        when(ctx.proxyProtocolData()).thenReturn(Optional.of(proxyProtocolData));
        ListenerContext listenerContext = Http2TestFixtures.listenerContext(WebServer.builder().buildPrototype());
        ContentEncodingContext contentEncodingContext = mock(ContentEncodingContext.class);
        when(contentEncodingContext.contentDecodingEnabled()).thenReturn(false);
        when(listenerContext.contentEncodingContext()).thenReturn(contentEncodingContext);
        when(listenerContext.mediaContext()).thenReturn(MediaContext.create());
        when(ctx.listenerContext()).thenReturn(listenerContext);

        Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of());

        assertThrows(CloseConnectionException.class,
                     () -> connection.handle(FixedLimit.create()));

        assertThat(requestRef.get(), notNullValue());
        assertThat(requestRef.get().headers().all(HeaderNames.X_FORWARDED_FOR, List::of),
                   is(List.of("192.168.0.1")));
        assertThat(requestRef.get().headers().all(HeaderNames.X_FORWARDED_PORT, List::of),
                   is(List.of()));
    }

    @Test
    void proxyProtocolHeadersValidateBeforeReplacement() throws InterruptedException {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        BufferData headersData = BufferData.growing(512);
        headersData.write(0x82);       // :method GET
        headersData.write(0x04);       // literal without indexing, indexed name :path
        headersData.write(5);
        headersData.write("/data".getBytes(US_ASCII));
        headersData.write(0x86);       // :scheme http
        headersData.write(0x01);       // literal without indexing, indexed name :authority
        headersData.write(9);
        headersData.write("localhost".getBytes(US_ASCII));
        headersData.write(0x00);       // literal without indexing, custom name
        headersData.write(16);
        headersData.write("x-forwarded-port".getBytes(US_ASCII));
        headersData.write(5);
        headersData.write("\r1234".getBytes(US_ASCII));
        input.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(headersData.available(),
                                                                        Http2FrameTypes.HEADERS,
                                                                        Http2Flag.HeaderFlags.create(
                                                                                Http2Flag.END_OF_HEADERS
                                                                                        | Http2Flag.END_OF_STREAM),
                                                                        1),
                                                headersData)));

        List<BufferData> writtenFrames = new ArrayList<>();
        DataWriter writer = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData data = invocation.getArgument(0);
            writtenFrames.add(data.copy());
            return null;
        }).when(writer).writeNow(any(BufferData.class));

        DataReader reader = DataReader.create(input::poll);
        ConnectionContext ctx = http2Context(writer, reader);
        ExecutorService executor = mock(ExecutorService.class);
        when(ctx.executor()).thenReturn(executor);
        PeerInfo peerInfo = mock(PeerInfo.class);
        when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
        when(ctx.remotePeer()).thenReturn(peerInfo);
        ProxyProtocolData proxyProtocolData = mock(ProxyProtocolData.class);
        when(proxyProtocolData.family()).thenReturn(ProxyProtocolData.Family.IPv4);
        when(proxyProtocolData.sourceAddress()).thenReturn("192.168.0.1");
        when(proxyProtocolData.destPort()).thenReturn(443);
        when(ctx.proxyProtocolData()).thenReturn(Optional.of(proxyProtocolData));

        Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of());
        assertThrows(CloseConnectionException.class, () -> connection.handle(FixedLimit.create()));

        BufferData pingData = writtenFrames.getLast();
        Http2FrameHeader pingHeader = Http2FrameHeader.create(pingData);
        assertThat(pingHeader.type(), is(Http2FrameType.PING));
        assertThat(pingHeader.streamId(), is(0));
        assertThat(pingHeader.length(), is(Long.BYTES));
        assertThat(pingHeader.flags(Http2FrameTypes.PING).ack(), is(false));

        BufferData resetData = writtenFrames.get(writtenFrames.size() - 2);
        byte[] headerBytes = new byte[Http2FrameHeader.LENGTH];
        resetData.read(headerBytes);
        Http2FrameHeader frameHeader = Http2FrameHeader.create(BufferData.create(headerBytes));
        assertThat(frameHeader.type(), is(Http2FrameType.RST_STREAM));
        assertThat(frameHeader.streamId(), is(1));

        byte[] payloadBytes = new byte[frameHeader.length()];
        resetData.read(payloadBytes);
        Http2RstStream reset = Http2RstStream.create(BufferData.create(payloadBytes));
        assertThat(reset.errorCode(), is(Http2ErrorCode.PROTOCOL));
        verify(executor, never()).submit(any(Runnable.class));
    }

    @Test
    void activeStreamInitialWindowSizeOverflowHandledWithFlowControlGoAway() throws InterruptedException {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        input.add(Http2Util.prefaceData().readBytes());
        Http2Headers h2Headers = Http2Headers.create(WritableHeaders.create());
        h2Headers.method(Method.POST);
        h2Headers.path("/data");
        h2Headers.scheme("http");
        h2Headers.authority("localhost");

        BufferData headersData = BufferData.growing(512);
        h2Headers.write(Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                        Http2HuffmanEncoder.create(),
                        headersData);
        input.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(headersData.available(),
                                                                        Http2FrameTypes.HEADERS,
                                                                        Http2Flag.HeaderFlags.create(
                                                                                Http2Flag.END_OF_HEADERS),
                                                                        1),
                                                headersData)));
        input.add(frameBytes(new Http2WindowUpdate(WindowSize.MAX_WIN_SIZE - WindowSize.DEFAULT_WIN_SIZE)
                                     .toFrameData(null, 1, Http2Flag.NoFlags.create())));
        input.add(frameBytes(Http2Settings.builder()
                                     .add(Http2Setting.INITIAL_WINDOW_SIZE, WindowSize.DEFAULT_WIN_SIZE + 1L)
                                     .build()
                                     .toFrameData(null, 0, Http2Flag.SettingsFlags.create(0))));

        List<BufferData> writtenFrames = new ArrayList<>();
        DataWriter writer = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData data = invocation.getArgument(0);
            writtenFrames.add(data.copy());
            return null;
        }).when(writer).writeNow(any(BufferData.class));
        DataReader reader = DataReader.create(input::poll);
        ExecutorService executor = mock(ExecutorService.class);
        ConnectionContext ctx = http2Context(writer, reader);
        when(ctx.executor()).thenReturn(executor);
        PeerInfo peerInfo = mock(PeerInfo.class);
        when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
        when(ctx.remotePeer()).thenReturn(peerInfo);
        when(ctx.proxyProtocolData()).thenReturn(Optional.empty());
        Http2Connection connection = new Http2Connection(ctx,
                                                         Http2Config.builder().sendErrorDetails(true).build(),
                                                         List.of());

        connection.expectPreface();
        connection.handle(mock(io.helidon.common.concurrency.limits.Limit.class));

        BufferData goAwayData = writtenFrames.get(writtenFrames.size() - 1);
        byte[] headerBytes = new byte[Http2FrameHeader.LENGTH];
        goAwayData.read(headerBytes);
        Http2FrameHeader frameHeader = Http2FrameHeader.create(BufferData.create(headerBytes));
        assertThat(frameHeader.type(), is(Http2FrameType.GO_AWAY));

        byte[] payloadBytes = new byte[frameHeader.length()];
        goAwayData.read(payloadBytes);
        Http2GoAway goAway = Http2GoAway.create(BufferData.create(payloadBytes));
        assertThat(goAway.errorCode(), is(Http2ErrorCode.FLOW_CONTROL));
    }

    @Test
    void invalidWindowUpdatesOnSparseStreamsTriggerGoAway() {
        record Frame(Http2FrameType type, int streamId, Http2ErrorCode code) {
        }

        int first = 1_000_001;
        int second = 1_010_001;
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        input.add(uploadHeadersFrame(first, false));
        input.add(frameBytes(new Http2WindowUpdate(0).toFrameData(null, first, Http2Flag.NoFlags.create())));
        input.add(uploadHeadersFrame(second, false));
        input.add(frameBytes(new Http2WindowUpdate(Integer.MAX_VALUE)
                                     .toFrameData(null, second, Http2Flag.NoFlags.create())));

        ConnectionContext ctx = runnableConnectionContext(input);
        // Keep both requests open until the dispatcher processes their respective WINDOW_UPDATE frames.
        when(ctx.executor()).thenReturn(mock(ExecutorService.class));
        List<Frame> frames = new ArrayList<>();
        DataWriter writer = ctx.dataWriter();
        doAnswer(invocation -> {
            BufferData data = invocation.<BufferData>getArgument(0).copy();
            Http2FrameHeader header = Http2FrameHeader.create(data);
            if (header.type() == Http2FrameType.RST_STREAM) {
                frames.add(new Frame(header.type(), header.streamId(), Http2RstStream.create(data).errorCode()));
            } else if (header.type() == Http2FrameType.GO_AWAY) {
                frames.add(new Frame(header.type(), header.streamId(), Http2GoAway.create(data).errorCode()));
            }
            return null;
        }).when(writer).writeNow(any(BufferData.class));

        Http2Config config = Http2Config.builder().maxRapidResets(1).build();
        var connection = new Http2Connection(ctx, config, List.of());
        assertThrows(CloseConnectionException.class, () -> connection.handle(FixedLimit.create()));
        assertThat(frames, contains(new Frame(Http2FrameType.RST_STREAM, first, Http2ErrorCode.PROTOCOL),
                                    new Frame(Http2FrameType.RST_STREAM, second, Http2ErrorCode.FLOW_CONTROL),
                                    new Frame(Http2FrameType.GO_AWAY, 0, Http2ErrorCode.ENHANCE_YOUR_CALM)));
    }

    @Test
    void madeYouResetClosesWhenThresholdIsExceeded() {
        DataWriter writer = mock(DataWriter.class);
        Http2Config config = Http2Config.builder()
                .maxRapidResets(2)
                .build();
        ConnectionContext ctx = http2Context(writer);
        Http2Connection connection = new Http2Connection(ctx, config, List.of());
        Http2ConnectionChecks checks = new Http2ConnectionChecks(config, connection);

        checks.madeYouResetCheck();
        checks.madeYouResetCheck();
        verify(writer, never()).writeNow(any(BufferData.class));

        assertThrows(CloseConnectionException.class, checks::madeYouResetCheck);
    }

    @Test
    void madeYouResetCanBeDisabled() {
        DataWriter writer = mock(DataWriter.class);
        Http2Config config = Http2Config.builder()
                .maxRapidResets(-1)
                .build();
        ConnectionContext ctx = http2Context(writer);
        Http2Connection connection = new Http2Connection(ctx, config, List.of());
        Http2ConnectionChecks checks = new Http2ConnectionChecks(config, connection);

        for (int i = 0; i < 10; i++) {
            checks.madeYouResetCheck();
        }

        verify(writer, never()).writeNow(any(BufferData.class));
    }

    @Test
    void rapidResetClosesWhenThresholdIsExceededWithinPeriod() {
        DataWriter writer = mock(DataWriter.class);
        Http2Config config = Http2Config.builder()
                .rapidResetCheckPeriod(Duration.ofSeconds(10))
                .maxRapidResets(2)
                .build();
        ConnectionContext ctx = http2Context(writer);
        Http2Connection connection = new Http2Connection(ctx, config, List.of());
        Http2ConnectionChecks checks = new Http2ConnectionChecks(config, connection);

        checks.rapidResetCheck(true);
        checks.rapidResetCheck(true);
        verify(writer, never()).writeNow(any(BufferData.class));

        assertThrows(CloseConnectionException.class, () -> checks.rapidResetCheck(true));
    }

    @Test
    void rapidResetCounterRestartsAfterCheckPeriod() throws InterruptedException {
        DataWriter writer = mock(DataWriter.class);
        Http2Config config = Http2Config.builder()
                .rapidResetCheckPeriod(Duration.ofNanos(1))
                .maxRapidResets(2)
                .build();
        ConnectionContext ctx = http2Context(writer);
        Http2Connection connection = new Http2Connection(ctx, config, List.of());
        Http2ConnectionChecks checks = new Http2ConnectionChecks(config, connection);

        checks.rapidResetCheck(true);
        checks.rapidResetCheck(true);
        TimeUnit.MILLISECONDS.sleep(1);
        checks.rapidResetCheck(true);
        checks.rapidResetCheck(true);

        verify(writer, never()).writeNow(any(BufferData.class));
    }

    @Test
    void gracefulCloseBeforeHandleDoesNotRequireHandlerThread() {
        closeBeforeHandleDoesNotRequireHandlerThread(false);
    }

    @Test
    void forcedCloseBeforeHandleDoesNotRequireHandlerThread() {
        closeBeforeHandleDoesNotRequireHandlerThread(true);
    }

    private static void closeBeforeHandleDoesNotRequireHandlerThread(boolean interrupt) {
        ConnectionContext ctx = http2Context(mock(DataWriter.class));

        Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of());

        connection.close(interrupt);

        assertThat(connection.canInterrupt(), is(true));
    }

    private static BufferData settingsData(long... identifierValues) {
        BufferData data = BufferData.create(identifierValues.length / 2 * 6);
        for (int i = 0; i < identifierValues.length; i += 2) {
            data.writeInt16((int) identifierValues[i]);
            data.writeUnsignedInt32(identifierValues[i + 1]);
        }
        return data;
    }

    private static Http2FrameData settingsFrame(long... identifierValues) {
        BufferData data = settingsData(identifierValues);
        Http2FrameHeader header = Http2FrameHeader.create(data.available(),
                                                          Http2FrameTypes.SETTINGS,
                                                          Http2Flag.SettingsFlags.create(0),
                                                          0);
        return new Http2FrameData(header, data);
    }

    private static ConnectionContext http2Context(DataWriter writer) {
        return http2Context(writer, mock(DataReader.class));
    }

    private static ConnectionContext http2Context(DataWriter writer, DataReader reader) {
        ConnectionContext ctx = mock(ConnectionContext.class);
        when(ctx.router()).thenReturn(Router.empty());
        ListenerContext listenerContext = Http2TestFixtures.listenerContext();
        when(ctx.listenerContext()).thenReturn(listenerContext);
        when(ctx.dataWriter()).thenReturn(writer);
        when(ctx.dataReader()).thenReturn(reader);
        return ctx;
    }

    private static ConnectionContext runnableConnectionContext(Queue<byte[]> input) {
        ConnectionContext ctx = http2Context(mock(DataWriter.class), DataReader.create(input::poll));
        ExecutorService executor = mock(ExecutorService.class);
        doAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return null;
        }).when(executor).submit(any(Runnable.class));
        when(ctx.executor()).thenReturn(executor);
        ListenerContext listenerContext = Http2TestFixtures.listenerContext();
        ContentEncodingContext contentEncodingContext = mock(ContentEncodingContext.class);
        when(listenerContext.contentEncodingContext()).thenReturn(contentEncodingContext);
        when(ctx.listenerContext()).thenReturn(listenerContext);
        PeerInfo peerInfo = mock(PeerInfo.class);
        when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
        when(ctx.remotePeer()).thenReturn(peerInfo);
        when(ctx.proxyProtocolData()).thenReturn(Optional.empty());
        return ctx;
    }

    private static Limit throwingLimit() {
        Limit limit = mock(Limit.class);
        doThrow(new IllegalStateException("connection limit used")).when(limit).tryAcquireOutcome(true);
        return limit;
    }

    private static byte[] uploadHeadersFrame(int streamId, boolean followUp) {
        BufferData data = BufferData.growing(32);
        data.write(0x83); // :method POST
        data.write(0x86); // :scheme http
        data.write(0x84); // :path /
        data.write(0x01); // :authority without indexing
        data.write(9);
        data.write("localhost".getBytes(US_ASCII));
        int flags = Http2Flag.END_OF_HEADERS;
        if (followUp) {
            data.write(0xbe); // Dynamic index 62, inserted by the discarded trailers
            flags |= Http2Flag.END_OF_STREAM;
        }
        return frameBytes(new Http2FrameData(
                Http2FrameHeader.create(data.available(), Http2FrameTypes.HEADERS, Http2Flag.HeaderFlags.create(flags), streamId),
                data));
    }

    private static byte[] requestHeadersFrame() {
        Http2Headers headers = Http2Headers.create(WritableHeaders.create());
        headers.method(Method.GET);
        headers.path("/");
        headers.scheme("http");
        headers.authority("localhost");
        BufferData headersData = BufferData.growing(512);
        headers.write(Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                      Http2HuffmanEncoder.create(),
                      headersData);
        return frameBytes(new Http2FrameData(Http2FrameHeader.create(headersData.available(),
                                                                     Http2FrameTypes.HEADERS,
                                                                     Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS
                                                                                                           | Http2Flag.END_OF_STREAM),
                                                                     1),
                                             headersData));
    }

    private static byte[] frameBytes(Http2FrameData frameData) {
        return BufferData.create(frameData.header().write(), frameData.data()).readBytes();
    }

    private static final class FailingTerminalSubProtocolHandler
            implements Http2SubProtocolSelector.SubProtocolHandler {
        private final Http2StreamWriter writer;
        private final int streamId;
        private final AtomicBoolean failNextWrite;
        private volatile Http2StreamState state;

        private FailingTerminalSubProtocolHandler(Http2StreamWriter writer,
                                                  int streamId,
                                                  Http2StreamState state,
                                                  AtomicBoolean failNextWrite) {
            this.writer = writer;
            this.streamId = streamId;
            this.state = state;
            this.failNextWrite = failNextWrite;
        }

        @Override
        public void init() {
            failNextWrite.set(true);
            Http2FrameData terminalData = new Http2FrameData(
                    Http2FrameHeader.create(1,
                                            Http2FrameTypes.DATA,
                                            Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                            streamId),
                    BufferData.create(new byte[] {1}));
            writer.writeData(terminalData, FlowControl.Outbound.NOOP);
        }

        @Override
        public Http2StreamState streamState() {
            return state;
        }

        @Override
        public void rstStream(Http2RstStream rstStream) {
            state = Http2StreamState.CLOSED;
        }

        @Override
        public void windowUpdate(Http2WindowUpdate update) {
        }

        @Override
        public void data(Http2FrameHeader header, BufferData data) {
        }
    }

    private static final class TestLogHandler extends Handler implements AutoCloseable {
        private final Logger logger;
        private final Level previousLevel;
        private final CountDownLatch latch = new CountDownLatch(1);
        private final AtomicReference<LogRecord> record = new AtomicReference<>();

        private TestLogHandler(Logger logger) {
            this.logger = logger;
            this.previousLevel = logger.getLevel();
            setLevel(Level.ALL);
        }

        static TestLogHandler install() {
            Logger logger = Logger.getLogger(Http2Connection.class.getName());
            TestLogHandler handler = new TestLogHandler(logger);
            logger.setLevel(Level.ALL);
            logger.addHandler(handler);
            return handler;
        }

        @Override
        public void publish(LogRecord record) {
            if (this.record.compareAndSet(null, record)) {
                latch.countDown();
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
            logger.removeHandler(this);
            logger.setLevel(previousLevel);
        }

        private LogRecord await() throws InterruptedException {
            assertThat(latch.await(5, TimeUnit.SECONDS), is(true));
            return record.get();
        }
    }
}
