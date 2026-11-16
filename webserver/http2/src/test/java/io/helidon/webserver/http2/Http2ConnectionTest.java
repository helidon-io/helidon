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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.concurrency.limits.FixedLimit;
import io.helidon.common.concurrency.limits.Limit;
import io.helidon.common.concurrency.limits.LimitAlgorithm;
import io.helidon.common.socket.HelidonSocket;
import io.helidon.common.socket.PeerInfo;
import io.helidon.common.socket.SocketWriter;
import io.helidon.common.socket.SocketWriterException;
import io.helidon.http.Header;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Method;
import io.helidon.http.RequestException;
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
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasSize;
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
    void completedSubProtocolReturnsSharedCreditWithoutRevivingStreamCredit() throws InterruptedException {
        int payloadSize = WindowSize.DEFAULT_MAX_FRAME_SIZE;
        Queue<byte[]> input = new ArrayDeque<>();
        Http2Headers request = Http2Headers.create(WritableHeaders.create())
                .method(Method.POST)
                .path("/data")
                .scheme("http")
                .authority("localhost");
        BufferData headersData = BufferData.growing(128);
        request.write(Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                      Http2HuffmanEncoder.create(),
                      headersData);
        input.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(headersData.available(),
                                                                        Http2FrameTypes.HEADERS,
                                                                        Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                                                        1), headersData)));
        input.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(payloadSize,
                                                                        Http2FrameTypes.DATA,
                                                                        Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                                                        1), BufferData.create(new byte[payloadSize]))));

        CountDownLatch creditPublished = new CountDownLatch(1);
        CountDownLatch dataConsumed = new CountDownLatch(1);
        Queue<BufferData> creditWrites = new ConcurrentLinkedQueue<>();
        DataWriter writer = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData bytes = invocation.<BufferData>getArgument(0).copy();
            BufferData frames = bytes.copy();
            bytes.rewind();
            boolean containsCredit = false;
            while (frames.available() > 0) {
                Http2FrameHeader header = Http2FrameHeader.create(frames);
                frames.read(new byte[header.length()]);
                if (header.type() == Http2FrameType.WINDOW_UPDATE) {
                    containsCredit = true;
                    if (header.streamId() == 0) {
                        creditPublished.countDown();
                    }
                }
            }
            if (containsCredit) {
                creditWrites.add(bytes);
            }
            return null;
        }).when(writer).writeNow(any(BufferData.class));
        DataReader reader = DataReader.create(() -> {
            byte[] next = input.poll();
            if (next == null) {
                try {
                    assertThat("queued DATA must restore shared credit before the peer disconnects",
                               creditPublished.await(5, TimeUnit.SECONDS), is(true));
                    assertThat(dataConsumed.await(5, TimeUnit.SECONDS), is(true));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Connection reader interrupted", e);
                }
            }
            return next;
        });
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            ConnectionContext ctx = http2Context(writer, reader);
            when(ctx.executor()).thenReturn(executor);
            PeerInfo peer = mock(PeerInfo.class);
            when(peer.tlsCertificates()).thenReturn(Optional.empty());
            when(ctx.remotePeer()).thenReturn(peer);
            when(ctx.proxyProtocolData()).thenReturn(Optional.empty());
            AtomicBoolean consumed = new AtomicBoolean();
            Http2SubProtocolSelector.SubProtocolHandler handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
            when(handler.streamState()).thenAnswer(_ -> consumed.get()
                    ? Http2StreamState.CLOSED : Http2StreamState.OPEN);
            doAnswer(_ -> {
                consumed.set(true);
                dataConsumed.countDown();
                return null;
            }).when(handler).data(any(Http2FrameHeader.class), any(BufferData.class));
            Http2SubProtocolSelector selector = (_, _, _, _, _, _, _, _, _, _) ->
                    new SubProtocolResult(true, handler);
            Http2Config config = Http2Config.builder().initialWindowSize(WindowSize.DEFAULT_WIN_SIZE).build();
            Http2Connection connection = new Http2Connection(ctx, config, List.of(selector));

            assertThrows(CloseConnectionException.class, () -> connection.handle(FixedLimit.create()));
            executor.shutdown();
            assertThat("stream processing must finish", executor.awaitTermination(5, TimeUnit.SECONDS), is(true));
            assertThat("shared credit is returned without reviving a completed stream", creditWrites, hasSize(1));
            BufferData frames = creditWrites.remove();
            Http2FrameHeader header = Http2FrameHeader.create(frames);
            assertThat(header.type(), is(Http2FrameType.WINDOW_UPDATE));
            assertThat(header.streamId(), is(0));
            assertThat(Http2WindowUpdate.create(frames).windowSizeIncrement(), is(payloadSize));
            assertThat(frames.available(), is(0));
        } finally {
            executor.shutdownNow();
            assertThat("the stream executor must terminate", executor.awaitTermination(5, TimeUnit.SECONDS), is(true));
        }
    }

    @Test
    void failedRequestsWithAcknowledgedResetsKeepConnectionUsable() {
        ResetResponseConnection fixture = new ResetResponseConnection();
        fixture.request(1, false);
        fixture.request(3, false);
        fixture.acknowledgeNextPing();
        fixture.request(5, false);
        fixture.acknowledgeNextPing();
        fixture.request(7, false);
        fixture.acknowledgeNextPing();
        fixture.acknowledgeNextPing();
        fixture.request(9, true);

        assertThrows(CloseConnectionException.class, () -> fixture.connection.handle(FixedLimit.create()));

        assertAll(
                () -> assertThat(fixture.requests, is(5)),
                () -> assertThat(fixture.resetStreamIds, contains(1, 3, 5, 7)),
                () -> assertThat(fixture.resetCodes, everyItem(is(Http2ErrorCode.PROTOCOL))),
                () -> assertThat(fixture.pingCount, is(4)),
                () -> assertThat(fixture.goAways, empty())
        );
    }

    @Test
    void unacknowledgedResetHistoryRemainsBounded() throws InterruptedException {
        assertUnacknowledgedResetHistoryRemainsBounded(false);
    }

    @Test
    void unknownPingAcknowledgmentDoesNotRetireResetStreams() throws InterruptedException {
        assertUnacknowledgedResetHistoryRemainsBounded(true);
    }

    @Test
    void acknowledgedResetStreamCannotBeReopened() throws InterruptedException {
        ResetResponseConnection fixture = new ResetResponseConnection();
        fixture.request(1, false);
        fixture.request(3, false);
        fixture.acknowledgeNextPing();
        fixture.acknowledgeNextPing();
        fixture.request(1, true);

        fixture.connection.handle(FixedLimit.create());

        assertAll(
                () -> assertThat(fixture.requests, is(2)),
                () -> assertThat(fixture.resetStreamIds, contains(1, 3)),
                () -> assertThat(fixture.goAways, contains(Http2ErrorCode.PROTOCOL))
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lowerUnusedStreamRemainsClosedAfterHigherContextRetires(boolean headers) throws InterruptedException {
        ResetResponseConnection fixture = new ResetResponseConnection();
        fixture.request(3, false);
        // The server-generated reset PING acknowledgment processes deferred stream removals.
        fixture.acknowledgeNextPing();
        if (headers) {
            fixture.request(1, true);
        } else {
            fixture.input.add(() -> frameBytes(new Http2FrameData(
                    Http2FrameHeader.create(1, Http2FrameTypes.DATA, Http2Flag.DataFlags.create(0), 1),
                    BufferData.create(new byte[] {0}))));
        }

        fixture.connection.handle(FixedLimit.create());

        assertAll(
                () -> assertThat(fixture.requests, is(1)),
                () -> assertThat(fixture.resetStreamIds, contains(3)),
                () -> assertThat(fixture.pingCount, is(1)),
                () -> assertThat(fixture.goAways,
                                 contains(headers ? Http2ErrorCode.PROTOCOL : Http2ErrorCode.STREAM_CLOSED))
        );
    }

    @Test
    void higherStreamCanOpenAfterPriorContextRetires() {
        ResetResponseConnection fixture = new ResetResponseConnection();
        fixture.request(3, false);
        fixture.acknowledgeNextPing();
        fixture.request(5, true);

        assertThrows(CloseConnectionException.class, () -> fixture.connection.handle(FixedLimit.create()));

        assertAll(
                () -> assertThat(fixture.requests, is(2)),
                () -> assertThat(fixture.resetStreamIds, contains(3)),
                () -> assertThat(fixture.pingCount, is(1)),
                () -> assertThat(fixture.goAways, empty())
        );
    }

    @Test
    void resetPingAcknowledgmentDoesNotRetireOtherStreams() throws InterruptedException {
        ResetResponseConnection fixture = new ResetResponseConnection();
        fixture.request(1, false);
        fixture.request(3, false);
        fixture.acknowledgeNextPing();
        fixture.request(5, false);
        fixture.request(7, false);

        fixture.connection.handle(FixedLimit.create());

        assertAll(
                () -> assertThat(fixture.requests, is(4)),
                () -> assertThat(fixture.pingCount, is(3)),
                () -> assertThat(fixture.goAways, contains(Http2ErrorCode.ENHANCE_YOUR_CALM))
        );
    }

    @Test
    @Timeout(10)
    void dataSentBeforeResetPingAcknowledgmentKeepsConnectionUsable() {
        ResetResponseConnection fixture = new ResetResponseConnection();
        fixture.request(1, false);
        fixture.input.add(() -> frameBytes(new Http2FrameData(Http2FrameHeader.create(1,
                                                                                   Http2FrameTypes.DATA,
                                                                                   Http2Flag.DataFlags.create(0),
                                                                                   1),
                                                           BufferData.create(new byte[1]))));
        fixture.acknowledgeNextPing();
        fixture.request(3, true);

        assertThrows(CloseConnectionException.class, () -> fixture.connection.handle(FixedLimit.create()));

        assertAll(
                () -> assertThat(fixture.requests, is(2)),
                () -> assertThat(fixture.resetStreamIds, contains(1)),
                () -> assertThat(fixture.goAways, empty())
        );
    }

    @Test
    void dataSentAfterResetPingAcknowledgmentClosesConnection() throws InterruptedException {
        ResetResponseConnection fixture = new ResetResponseConnection();
        fixture.request(1, false);
        fixture.acknowledgeNextPing();
        fixture.input.add(() -> frameBytes(new Http2FrameData(Http2FrameHeader.create(1,
                                                                                   Http2FrameTypes.DATA,
                                                                                   Http2Flag.DataFlags.create(0),
                                                                                   1),
                                                           BufferData.create(new byte[1]))));

        fixture.connection.handle(FixedLimit.create());

        assertAll(
                () -> assertThat(fixture.requests, is(1)),
                () -> assertThat(fixture.goAways, contains(Http2ErrorCode.STREAM_CLOSED))
        );
    }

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
        Http2SubProtocolSelector selector = (_, _, _, _, _, _, _, _, _, _) -> new SubProtocolResult(true, handler);
        Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of(selector));

        assertThrows(CloseConnectionException.class,
                     () -> connection.handle(mock(Limit.class)));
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

        connection.handle(mock(Limit.class));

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
        boolean interrupted;
        try {
            failure = assertThrows(IllegalStateException.class, () -> connection.handle(mock(Limit.class)));
            interrupted = Thread.currentThread().isInterrupted();
        } finally {
            // This fixture executes stream tasks inline, so terminal writer cleanup can interrupt the test thread.
            Thread.interrupted();
        }

        assertThat(failure.getCause(), anyOf(sameInstance(writeFailure), instanceOf(InterruptedException.class)));
        if (failure.getCause() instanceof InterruptedException) {
            assertThat(interrupted, is(true));
        }
        assertThat(failNextWrite.get(), is(false));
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
                assertThat("connection cleanup must not interrupt the worker publishing GOAWAY",
                           Thread.currentThread().isInterrupted(), is(false));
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
    void outboundFlowControlTimeoutInterruptsReaderWhileDataWriteIsBlocked() throws InterruptedException {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        input.add(frameBytes(Http2Settings.builder()
                                     .add(Http2Setting.INITIAL_WINDOW_SIZE, 1L)
                                     .build()
                                     .toFrameData(null, 0, Http2Flag.SettingsFlags.create(0))));
        Http2Headers h2Headers = Http2Headers.create(WritableHeaders.create());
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

        CountDownLatch readerBlocked = new CountDownLatch(1);
        CountDownLatch releaseReader = new CountDownLatch(1);
        CountDownLatch readerInterrupted = new CountDownLatch(1);
        CountDownLatch dataWriteStarted = new CountDownLatch(1);
        CountDownLatch releaseDataWrite = new CountDownLatch(1);
        CountDownLatch timeoutFired = new CountDownLatch(1);
        CountDownLatch handlerFinished = new CountDownLatch(1);
        CountDownLatch connectionFinished = new CountDownLatch(1);
        AtomicReference<Throwable> handlerFailure = new AtomicReference<>();
        AtomicReference<Throwable> connectionFailure = new AtomicReference<>();
        DataReader reader = DataReader.create(() -> {
            byte[] frame = input.poll();
            if (frame != null) {
                return frame;
            }
            readerBlocked.countDown();
            try {
                releaseReader.await();
            } catch (InterruptedException _) {
                readerInterrupted.countDown();
                Thread.currentThread().interrupt();
            }
            return null;
        });
        DataWriter writer = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData frameData = invocation.<BufferData>getArgument(0).copy();
            Http2FrameHeader writtenHeader = Http2FrameHeader.create(frameData);
            if (writtenHeader.type() == Http2FrameType.DATA) {
                dataWriteStarted.countDown();
                boolean interrupted = false;
                while (true) {
                    try {
                        releaseDataWrite.await();
                        break;
                    } catch (InterruptedException _) {
                        interrupted = true;
                    }
                }
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            return null;
        }).when(writer).writeNow(any(BufferData.class));
        ConnectionContext ctx = http2Context(writer, reader);
        HelidonSocket serverSocket = mock(HelidonSocket.class);
        when(ctx.serverSocket()).thenReturn(serverSocket);
        doAnswer(_ -> {
            timeoutFired.countDown();
            return null;
        }).when(ctx).abortSocket();
        ExecutorService executor = Executors.newSingleThreadExecutor();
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
                                             streamFlowControl,
                                             currentStreamState,
                                             _) -> {
            Http2SubProtocolSelector.SubProtocolHandler handler = new Http2SubProtocolSelector.SubProtocolHandler() {
                private volatile Http2StreamState handlerState = currentStreamState;

                @Override
                public void init() {
                    try {
                        if (!readerBlocked.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Connection reader did not block");
                        }
                        streamWriter.writeData(new Http2FrameData(Http2FrameHeader.create(2,
                                                                                          Http2FrameTypes.DATA,
                                                                                          Http2Flag.DataFlags.create(0),
                                                                                          streamId),
                                                                  BufferData.create(new byte[] {1, 2})),
                                               streamFlowControl.outbound());
                    } catch (Throwable t) {
                        handlerFailure.set(t);
                    } finally {
                        handlerState = Http2StreamState.CLOSED;
                        handlerFinished.countDown();
                    }
                }

                @Override
                public Http2StreamState streamState() {
                    return handlerState;
                }

                @Override
                public void rstStream(Http2RstStream rstStream) {
                }

                @Override
                public void windowUpdate(Http2WindowUpdate update) {
                }

                @Override
                public void data(Http2FrameHeader header, BufferData data) {
                }
            };
            return new SubProtocolResult(true, handler);
        };
        Http2Connection connection = new Http2Connection(ctx,
                                                         Http2Config.builder()
                                                                 .flowControlTimeout(Duration.ofSeconds(3))
                                                                 .build(),
                                                         List.of(selector));
        Thread connectionThread = Thread.ofPlatform().unstarted(() -> {
            try {
                connection.handle(FixedLimit.create());
            } catch (Throwable t) {
                connectionFailure.set(t);
            } finally {
                connectionFinished.countDown();
            }
        });
        try {
            connectionThread.start();
            assertThat("partial DATA write must block",
                       dataWriteStarted.await(5, TimeUnit.SECONDS),
                       is(true));
            assertThat("timeout must fire independently of the blocked DATA writer",
                       timeoutFired.await(5, TimeUnit.SECONDS),
                       is(true));
            verify(ctx).abortSocket();
            verify(serverSocket, never()).close();
            assertThat("DATA writer must remain blocked until explicitly released",
                       handlerFinished.getCount(),
                       is(1L));
            assertThat("timeout must interrupt a blocked connection reader",
                       connectionFinished.await(2, TimeUnit.SECONDS),
                       is(true));
            releaseDataWrite.countDown();
            assertThat(handlerFinished.await(2, TimeUnit.SECONDS), is(true));
            connectionThread.join(2000);
            assertThat(connectionThread.isAlive(), is(false));
            executor.shutdown();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS), is(true));
            assertAll(
                    () -> assertThat(readerInterrupted.getCount(), is(0L)),
                    () -> assertThat(handlerFailure.get(), notNullValue()),
                    () -> assertThat(connectionFailure.get(), anyOf(instanceOf(CloseConnectionException.class),
                                                                     instanceOf(InterruptedException.class)))
            );
        } finally {
            releaseDataWrite.countDown();
            releaseReader.countDown();
            if (connectionThread.isAlive()) {
                connectionThread.interrupt();
            }
            executor.shutdownNow();
            connectionThread.join(2000);
            executor.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    @Test
    @Timeout(15)
    void outboundFlowControlCompletesWhenPeerGrantsRemainingCredit() throws InterruptedException {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        input.add(frameBytes(Http2Settings.builder()
                                     .add(Http2Setting.INITIAL_WINDOW_SIZE, 1L)
                                     .build()
                                     .toFrameData(null, 0, Http2Flag.SettingsFlags.create(0))));
        Http2Headers h2Headers = Http2Headers.create(WritableHeaders.create());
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

        CountDownLatch releaseReader = new CountDownLatch(1);
        CountDownLatch firstDataWrite = new CountDownLatch(1);
        CountDownLatch handlerFinished = new CountDownLatch(1);
        CountDownLatch connectionFinished = new CountDownLatch(1);
        CountDownLatch timeoutFired = new CountDownLatch(1);
        AtomicInteger dataWrites = new AtomicInteger();
        AtomicReference<FlowControl.Outbound> outboundFlowControl = new AtomicReference<>();
        AtomicReference<Throwable> handlerFailure = new AtomicReference<>();
        AtomicReference<Throwable> connectionFailure = new AtomicReference<>();
        DataReader reader = DataReader.create(() -> {
            byte[] frame = input.poll();
            if (frame != null) {
                return frame;
            }
            try {
                releaseReader.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return null;
        });
        DataWriter writer = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData frameData = invocation.<BufferData>getArgument(0).copy();
            Http2FrameHeader writtenHeader = Http2FrameHeader.create(frameData);
            if (writtenHeader.type() == Http2FrameType.DATA
                    && dataWrites.incrementAndGet() == 1) {
                firstDataWrite.countDown();
            }
            return null;
        }).when(writer).writeNow(any(BufferData.class));
        ConnectionContext ctx = http2Context(writer, reader);
        HelidonSocket serverSocket = mock(HelidonSocket.class);
        when(ctx.serverSocket()).thenReturn(serverSocket);
        doAnswer(invocation -> {
            timeoutFired.countDown();
            return null;
        }).when(ctx).abortSocket();
        ExecutorService executor = Executors.newSingleThreadExecutor();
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
                                             streamFlowControl,
                                             currentStreamState,
                                             _) -> {
            outboundFlowControl.set(streamFlowControl.outbound());
            Http2SubProtocolSelector.SubProtocolHandler handler = new Http2SubProtocolSelector.SubProtocolHandler() {
                private volatile Http2StreamState handlerState = currentStreamState;

                @Override
                public void init() {
                    try {
                        streamWriter.writeData(new Http2FrameData(Http2FrameHeader.create(2,
                                                                                          Http2FrameTypes.DATA,
                                                                                          Http2Flag.DataFlags.create(0),
                                                                                          streamId),
                                                                  BufferData.create(new byte[] {1, 2})),
                                               streamFlowControl.outbound());
                    } catch (Throwable t) {
                        handlerFailure.set(t);
                    } finally {
                        handlerState = Http2StreamState.CLOSED;
                        handlerFinished.countDown();
                    }
                }

                @Override
                public Http2StreamState streamState() {
                    return handlerState;
                }

                @Override
                public void rstStream(Http2RstStream rstStream) {
                }

                @Override
                public void windowUpdate(Http2WindowUpdate update) {
                }

                @Override
                public void data(Http2FrameHeader header, BufferData data) {
                }
            };
            return new SubProtocolResult(true, handler);
        };
        Http2Connection connection = new Http2Connection(ctx,
                                                         Http2Config.builder()
                                                                 .flowControlTimeout(Duration.ofDays(1))
                                                                 .build(),
                                                         List.of(selector));
        Thread connectionThread = Thread.ofPlatform().start(() -> {
            try {
                connection.handle(FixedLimit.create());
            } catch (Throwable t) {
                connectionFailure.set(t);
            } finally {
                connectionFinished.countDown();
            }
        });
        try {
            assertThat("first flow-controlled DATA fragment must be written",
                       firstDataWrite.await(5, TimeUnit.SECONDS),
                       is(true));
            outboundFlowControl.get().incrementStreamWindowSize(1);
            assertThat("stream handler must finish after the peer grants enough credit",
                       handlerFinished.await(2, TimeUnit.SECONDS),
                       is(true));
            assertAll(
                    () -> assertThat(timeoutFired.getCount(), is(1L)),
                    () -> assertThat(dataWrites.get(), is(2)),
                    () -> assertThat(handlerFailure.get(), is(nullValue()))
            );
            verify(ctx, never()).abortSocket();
            verify(serverSocket, never()).close();
            releaseReader.countDown();
            assertThat(connectionFinished.await(2, TimeUnit.SECONDS), is(true));
            connectionThread.join(2000);
            assertThat(connectionThread.isAlive(), is(false));
            executor.shutdown();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS), is(true));
            assertThat(connectionFailure.get(), anyOf(instanceOf(CloseConnectionException.class),
                                                      instanceOf(InterruptedException.class)));
        } finally {
            releaseReader.countDown();
            connectionThread.interrupt();
            executor.shutdownNow();
            connectionThread.join(2000);
            executor.awaitTermination(2, TimeUnit.SECONDS);
        }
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
                     () -> connection.handle(mock(Limit.class)));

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

        BufferData resetData = writtenFrames.get(writtenFrames.size() - 1);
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
    void connectionErrorWakesActiveStreamTask() throws InterruptedException {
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
                                                                                Http2Flag.END_OF_HEADERS),
                                                                        1),
                                                headersData)));
        input.add(frameBytes(Http2Settings.builder()
                                     .add(Http2Setting.INITIAL_WINDOW_SIZE, 0xFFFFFFFFL)
                                     .build()
                                     .toFrameData(null, 0, Http2Flag.SettingsFlags.create(0))));

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            DataReader reader = DataReader.create(input::poll);
            ConnectionContext ctx = http2Context(mock(DataWriter.class), reader);
            when(ctx.executor()).thenReturn(executor);
            PeerInfo peerInfo = mock(PeerInfo.class);
            when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
            when(ctx.remotePeer()).thenReturn(peerInfo);
            when(ctx.proxyProtocolData()).thenReturn(Optional.empty());

            Http2SubProtocolSelector selector = (_,
                                                 _,
                                                 _,
                                                 _,
                                                 _,
                                                 _,
                                                 _,
                                                 _,
                                                 currentStreamState,
                                                 _) -> {
                Http2SubProtocolSelector.SubProtocolHandler handler = new Http2SubProtocolSelector.SubProtocolHandler() {
                    @Override
                    public void init() {
                    }

                    @Override
                    public Http2StreamState streamState() {
                        return currentStreamState;
                    }

                    @Override
                    public void rstStream(Http2RstStream rstStream) {
                    }

                    @Override
                    public void windowUpdate(Http2WindowUpdate update) {
                    }

                    @Override
                    public void data(Http2FrameHeader header, BufferData data) {
                    }
                };
                return new SubProtocolResult(true, handler);
            };
            Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of(selector));

            connection.handle(mock(Limit.class));
            executor.shutdown();

            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS), is(true));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @Timeout(20)
    void paddedDataStreamUpdateFailureStopsConnectionWithoutReplayingCredit() throws Exception {
        Queue<byte[]> input = new ArrayDeque<>();
        Http2Headers request = Http2Headers.create(WritableHeaders.create())
                .method(Method.POST).path("/data").scheme("http").authority("localhost");
        BufferData encodedHeaders = BufferData.growing(128);
        request.write(Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                      Http2HuffmanEncoder.create(), encodedHeaders);
        input.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(encodedHeaders.available(),
                Http2FrameTypes.HEADERS, Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS), 1), encodedHeaders)));
        byte[] padding = new byte[256];
        padding[0] = (byte) 255;
        byte[] paddedData = frameBytes(new Http2FrameData(Http2FrameHeader.create(padding.length, Http2FrameTypes.DATA,
                Http2Flag.DataFlags.create(Http2Flag.PADDED), 1), BufferData.create(padding)));
        input.add(paddedData);
        CountDownLatch handlerStarted = new CountDownLatch(1);
        AtomicReference<Thread> streamThread = new AtomicReference<>();
        DataReader reader = DataReader.create(() -> {
            byte[] frame = input.poll();
            if (frame == paddedData) {
                try {
                    assertThat(handlerStarted.await(5, TimeUnit.SECONDS), is(true));
                    assertThat("the active stream must await DATA",
                               awaitWaiting(streamThread.get(), Duration.ofSeconds(5)), is(true));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Interrupted before padded DATA", e);
                }
            }
            return frame;
        });
        List<Http2FrameType> attemptedFrames = new ArrayList<>();
        List<Integer> connectionCredit = new ArrayList<>();
        SocketWriterException expected = new SocketWriterException();
        DataWriter transport = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData frames = invocation.<BufferData>getArgument(0).copy();
            while (frames.available() > 0) {
                Http2FrameHeader header = Http2FrameHeader.create(frames);
                attemptedFrames.add(header.type());
                byte[] payload = new byte[header.length()];
                frames.read(payload);
                if (header.type() == Http2FrameType.WINDOW_UPDATE) {
                    assertThat(Http2WindowUpdate.create(BufferData.create(payload)).windowSizeIncrement(), is(padding.length));
                    if (header.streamId() == 1) {
                        assertThat(connectionCredit, contains(padding.length));
                        throw expected;
                    }
                    connectionCredit.add(padding.length);
                }
            }
            return null;
        }).when(transport).writeNow(any(BufferData.class));
        ConnectionContext ctx = http2Context(transport, reader);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        when(ctx.executor()).thenReturn(executor);
        PeerInfo peer = mock(PeerInfo.class);
        when(peer.tlsCertificates()).thenReturn(Optional.empty());
        when(ctx.remotePeer()).thenReturn(peer);
        when(ctx.proxyProtocolData()).thenReturn(Optional.empty());
        Http2SubProtocolSelector.SubProtocolHandler handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        when(handler.streamState()).thenReturn(Http2StreamState.OPEN);
        doAnswer(_ -> {
            streamThread.set(Thread.currentThread());
            handlerStarted.countDown();
            return null;
        }).when(handler).init();
        Http2SubProtocolSelector selector = (_, _, _, _, _, _, _, _, _, _) -> new SubProtocolResult(true, handler);
        Http2Connection connection = new Http2Connection(ctx,
                Http2Config.builder().initialWindowSize(padding.length).build(), List.of(selector));
        AtomicReference<Throwable> connectionFailure = new AtomicReference<>();
        Thread connectionThread = Thread.ofPlatform().unstarted(() -> {
            try {
                connection.handle(FixedLimit.create());
            } catch (Throwable t) {
                connectionFailure.set(t);
            }
        });
        try {
            connectionThread.start();
            assertThat("the failed connection must terminate", connectionThread.join(Duration.ofSeconds(5)), is(true));
            assertThat(connectionFailure.get(), notNullValue());
            executor.shutdown();
            assertThat("the active stream must terminate", executor.awaitTermination(5, TimeUnit.SECONDS), is(true));
            verify(handler).close();
            verify(handler, never()).data(any(Http2FrameHeader.class), any(BufferData.class));
            for (Http2FrameData frame : List.of(new Http2WindowUpdate(256).toFrameData(null, 0, Http2Flag.NoFlags.create()),
                                               new Http2WindowUpdate(256).toFrameData(null, 1, Http2Flag.NoFlags.create()),
                                               Http2Ping.create().toFrameData())) {
                assertThat(assertThrows(IllegalStateException.class, () -> connection.writeConnectionFrame(frame)).getCause(),
                           sameInstance(expected));
            }
            assertThat(connectionCredit, contains(padding.length));
            assertThat(attemptedFrames, contains(Http2FrameType.SETTINGS, Http2FrameType.WINDOW_UPDATE,
                                                Http2FrameType.WINDOW_UPDATE));
        } finally {
            connection.close(true);
            executor.shutdownNow();
            connectionThread.interrupt();
            assertThat(connectionThread.join(Duration.ofSeconds(2)), is(true));
            assertThat(executor.awaitTermination(2, TimeUnit.SECONDS), is(true));
        }
    }

    @Test
    @Timeout(30)
    void deferredWindowUpdateFailureStopsConnectionAndActiveStream() throws Exception {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        Http2Headers request = Http2Headers.create(WritableHeaders.create())
                .method(Method.POST).path("/data").scheme("http").authority("localhost");
        BufferData encodedHeaders = BufferData.growing(128);
        request.write(Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                      Http2HuffmanEncoder.create(), encodedHeaders);
        input.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(encodedHeaders.available(),
                                                                        Http2FrameTypes.HEADERS,
                                                                        Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                                                        1), encodedHeaders)));
        CountDownLatch readerBlocked = new CountDownLatch(1);
        CountDownLatch readerInterrupted = new CountDownLatch(1);
        CountDownLatch releaseReader = new CountDownLatch(1);
        DataReader reader = DataReader.create(() -> {
            byte[] frame = input.poll();
            if (frame == null) {
                readerBlocked.countDown();
                try {
                    assertThat("the connection reader must be released", releaseReader.await(10, TimeUnit.SECONDS), is(true));
                } catch (InterruptedException _) {
                    readerInterrupted.countDown();
                    Thread.currentThread().interrupt();
                }
            }
            return frame;
        });
        CountDownLatch dataWriteEntered = new CountDownLatch(1);
        CountDownLatch releaseDataWrite = new CountDownLatch(1);
        CountDownLatch updateFailed = new CountDownLatch(1);
        AtomicBoolean failUpdates = new AtomicBoolean();
        DataWriter transport = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData frame = invocation.<BufferData>getArgument(0).copy();
            Http2FrameHeader header = Http2FrameHeader.create(frame);
            if (header.type() == Http2FrameType.DATA) {
                dataWriteEntered.countDown();
                assertThat("the response DATA write must be released", releaseDataWrite.await(10, TimeUnit.SECONDS), is(true));
            } else if (header.type() == Http2FrameType.WINDOW_UPDATE && failUpdates.get()) {
                updateFailed.countDown();
                throw new SocketWriterException();
            }
            return null;
        }).when(transport).writeNow(any(BufferData.class));
        ConnectionContext ctx = http2Context(transport, reader);
        ExecutorService streamExecutor = Executors.newSingleThreadExecutor();
        ExecutorService ioExecutor = Executors.newVirtualThreadPerTaskExecutor();
        when(ctx.executor()).thenReturn(streamExecutor);
        PeerInfo peer = mock(PeerInfo.class);
        when(peer.tlsCertificates()).thenReturn(Optional.empty());
        when(ctx.remotePeer()).thenReturn(peer);
        when(ctx.proxyProtocolData()).thenReturn(Optional.empty());
        AtomicReference<Http2StreamWriter> streamWriter = new AtomicReference<>();
        AtomicReference<Thread> streamThread = new AtomicReference<>();
        CountDownLatch handlerStarted = new CountDownLatch(1);
        Http2SubProtocolSelector.SubProtocolHandler handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        when(handler.streamState()).thenReturn(Http2StreamState.OPEN);
        doAnswer(_ -> {
            streamThread.set(Thread.currentThread());
            handlerStarted.countDown();
            return null;
        }).when(handler).init();
        Http2SubProtocolSelector selector = (_, _, _, writer, _, _, _, _, _, _) -> {
            streamWriter.set(writer);
            return new SubProtocolResult(true, handler);
        };
        Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of(selector));
        AtomicReference<Throwable> connectionFailure = new AtomicReference<>();
        Thread connectionThread = Thread.ofPlatform().start(() -> {
            try {
                connection.handle(FixedLimit.create());
            } catch (Throwable t) {
                connectionFailure.set(t);
            }
        });
        try {
            assertThat(handlerStarted.await(5, TimeUnit.SECONDS), is(true));
            assertThat(readerBlocked.await(5, TimeUnit.SECONDS), is(true));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (streamThread.get().isAlive()
                    && streamThread.get().getState() != Thread.State.WAITING
                    && System.nanoTime() < deadline) {
                Thread.yield();
            }
            assertThat("the active stream must wait for inbound DATA before the writer fails",
                       streamThread.get().getState(), is(Thread.State.WAITING));
            Future<?> dataWrite = ioExecutor.submit(() -> streamWriter.get().write(new Http2FrameData(
                    Http2FrameHeader.create(1, Http2FrameTypes.DATA, Http2Flag.DataFlags.create(0), 1),
                    BufferData.create(new byte[] {1}))));
            assertThat(dataWriteEntered.await(5, TimeUnit.SECONDS), is(true));
            failUpdates.set(true);
            Future<?> updateAdmission = ioExecutor.submit(() -> streamWriter.get().write(
                    new Http2WindowUpdate(1).toFrameData(null, 0, Http2Flag.NoFlags.create())));
            updateAdmission.get(5, TimeUnit.SECONDS);
            releaseDataWrite.countDown();
            dataWrite.get(5, TimeUnit.SECONDS);
            assertThat("the admitted update must reach its deferred write", updateFailed.await(5, TimeUnit.SECONDS), is(true));
            assertThat("asynchronous writer failure must interrupt the blocked connection reader",
                       readerInterrupted.await(5, TimeUnit.SECONDS), is(true));
            connectionThread.join(5000);
            streamExecutor.shutdown();

            assertAll(
                    () -> assertThat("the connection task must stop", connectionThread.isAlive(), is(false)),
                    () -> assertThat("forced closure must wake the active stream task",
                                     streamExecutor.awaitTermination(5, TimeUnit.SECONDS), is(true)),
                    () -> assertThat(connectionFailure.get(), anyOf(instanceOf(CloseConnectionException.class),
                                                                     instanceOf(InterruptedException.class)))
            );
        } finally {
            releaseDataWrite.countDown();
            releaseReader.countDown();
            connection.close(true);
            connectionThread.interrupt();
            ioExecutor.shutdownNow();
            streamExecutor.shutdownNow();
            connectionThread.join(5000);
            assertAll(
                    () -> assertThat("the connection task must terminate", connectionThread.isAlive(), is(false)),
                    () -> assertThat("all write tasks must terminate", ioExecutor.awaitTermination(5, TimeUnit.SECONDS), is(true)),
                    () -> assertThat("the stream task must terminate", streamExecutor.awaitTermination(5, TimeUnit.SECONDS), is(true))
            );
        }
    }

    @Test
    void clientDisconnectWakesActiveStreamTask() throws InterruptedException {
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
                                                                                Http2Flag.END_OF_HEADERS),
                                                                        1),
                                                headersData)));

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            DataReader reader = DataReader.create(input::poll);
            ConnectionContext ctx = http2Context(mock(DataWriter.class), reader);
            when(ctx.executor()).thenReturn(executor);
            PeerInfo peerInfo = mock(PeerInfo.class);
            when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
            when(ctx.remotePeer()).thenReturn(peerInfo);
            when(ctx.proxyProtocolData()).thenReturn(Optional.empty());

            Http2SubProtocolSelector selector = (_,
                                                 _,
                                                 _,
                                                 _,
                                                 _,
                                                 _,
                                                 _,
                                                 _,
                                                 currentStreamState,
                                                 _) -> {
                Http2SubProtocolSelector.SubProtocolHandler handler = new Http2SubProtocolSelector.SubProtocolHandler() {
                    @Override
                    public void init() {
                    }

                    @Override
                    public Http2StreamState streamState() {
                        return currentStreamState;
                    }

                    @Override
                    public void rstStream(Http2RstStream rstStream) {
                    }

                    @Override
                    public void windowUpdate(Http2WindowUpdate update) {
                    }

                    @Override
                    public void data(Http2FrameHeader header, BufferData data) {
                    }
                };
                return new SubProtocolResult(true, handler);
            };
            Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of(selector));

            assertThrows(CloseConnectionException.class,
                         () -> connection.handle(mock(Limit.class)));
            executor.shutdown();

            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS), is(true));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void clientDisconnectFailsInterruptedRequestEntityRead() throws InterruptedException {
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
                                                                                Http2Flag.END_OF_HEADERS),
                                                                        1),
                                                headersData)));

        CountDownLatch entityReadStarted = new CountDownLatch(1);
        DataReader reader = DataReader.create(() -> {
            byte[] frame = input.poll();
            if (frame == null) {
                try {
                    assertThat(entityReadStarted.await(5, TimeUnit.SECONDS), is(true));
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
            return frame;
        });
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            DataWriter writer = mock(DataWriter.class);
            ConnectionContext ctx = http2Context(writer, reader);
            when(ctx.executor()).thenReturn(executor);
            PeerInfo peerInfo = mock(PeerInfo.class);
            when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
            when(ctx.remotePeer()).thenReturn(peerInfo);
            when(ctx.proxyProtocolData()).thenReturn(Optional.empty());

            Router router = mock(Router.class);
            HttpRouting routing = mock(HttpRouting.class);
            when(router.routing(eq(HttpRouting.class), any(HttpRouting.class))).thenReturn(routing);
            when(ctx.router()).thenReturn(router);

            ListenerContext listenerContext = mock(ListenerContext.class);
            ContentEncodingContext contentEncodingContext = mock(ContentEncodingContext.class);
            when(contentEncodingContext.contentDecodingEnabled()).thenReturn(false);
            when(listenerContext.contentEncodingContext()).thenReturn(contentEncodingContext);
            when(listenerContext.config()).thenReturn(WebServer.builder().buildPrototype());
            when(listenerContext.mediaContext()).thenReturn(MediaContext.create());
            when(ctx.listenerContext()).thenReturn(listenerContext);

            AtomicReference<Throwable> entityReadFailure = new AtomicReference<>();
            AtomicReference<Integer> entityReadResult = new AtomicReference<>();
            doAnswer(invocation -> {
                Http2ServerRequest request = invocation.getArgument(1);
                entityReadStarted.countDown();
                try {
                    entityReadResult.set(request.content().inputStream().read());
                } catch (RuntimeException e) {
                    entityReadFailure.set(e);
                    throw e;
                } catch (IOException e) {
                    entityReadFailure.set(e);
                    throw new UncheckedIOException(e);
                }
                return null;
            }).when(routing).route(any(), any(), any());

            Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of());

            assertThrows(CloseConnectionException.class,
                         () -> connection.handle(FixedLimit.create()));
            executor.shutdown();

            assertAll(
                    () -> assertThat(executor.awaitTermination(5, TimeUnit.SECONDS), is(true)),
                    () -> assertThat(entityReadFailure.get(), anyOf(instanceOf(CloseConnectionException.class),
                                                                    instanceOf(RequestException.class))),
                    () -> assertThat(entityReadResult.get(), nullValue())
            );
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @Timeout(15)
    void connectionErrorInterruptsApplicationWaitAndReleasesPermit() throws InterruptedException {
        assertConnectionTeardownInterruptsApplicationWait(true, false);
    }

    @Test
    @Timeout(15)
    void connectionErrorReleasesRequestAfterBlockedGoAwayTimeout() throws InterruptedException {
        assertConnectionTeardownInterruptsApplicationWait(true, true);
    }

    @Test
    @Timeout(15)
    void clientDisconnectInterruptsApplicationWaitAndReleasesPermit() throws InterruptedException {
        assertConnectionTeardownInterruptsApplicationWait(false, false);
    }

    @Test
    void peerGoAwayTerminatesActiveStreamWorker() throws InterruptedException {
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
                                                                                Http2Flag.END_OF_HEADERS),
                                                                        1),
                                                headersData)));

        CountDownLatch handlerStarted = new CountDownLatch(1);
        AtomicBoolean goAwaySent = new AtomicBoolean();
        DataReader reader = DataReader.create(() -> {
            byte[] frame = input.poll();
            if (frame != null) {
                return frame;
            }
            if (goAwaySent.compareAndSet(false, true)) {
                try {
                    assertThat(handlerStarted.await(5, TimeUnit.SECONDS), is(true));
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                return frameBytes(new Http2GoAway(1, Http2ErrorCode.NO_ERROR, "")
                                          .toFrameData(Http2Settings.create(), 0, Http2Flag.NoFlags.create()));
            }
            return null;
        });
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            ConnectionContext ctx = http2Context(mock(DataWriter.class), reader);
            when(ctx.executor()).thenReturn(executor);
            PeerInfo peerInfo = mock(PeerInfo.class);
            when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
            when(ctx.remotePeer()).thenReturn(peerInfo);
            when(ctx.proxyProtocolData()).thenReturn(Optional.empty());

            Http2SubProtocolSelector selector = (_,
                                                 _,
                                                 _,
                                                 _,
                                                 _,
                                                 _,
                                                 _,
                                                 _,
                                                 currentStreamState,
                                                 _) -> {
                Http2SubProtocolSelector.SubProtocolHandler handler = new Http2SubProtocolSelector.SubProtocolHandler() {
                    @Override
                    public void init() {
                        handlerStarted.countDown();
                    }

                    @Override
                    public Http2StreamState streamState() {
                        return currentStreamState;
                    }

                    @Override
                    public void rstStream(Http2RstStream rstStream) {
                    }

                    @Override
                    public void windowUpdate(Http2WindowUpdate update) {
                    }

                    @Override
                    public void data(Http2FrameHeader header, BufferData data) {
                    }
                };
                return new SubProtocolResult(true, handler);
            };
            Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of(selector));

            connection.handle(FixedLimit.create());
            executor.shutdown();

            assertThat(executor.awaitTermination(2, TimeUnit.SECONDS), is(true));
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void clientDisconnectWakesOutboundFlowControlWait() throws InterruptedException {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        input.add(frameBytes(Http2Settings.builder()
                                     .add(Http2Setting.INITIAL_WINDOW_SIZE, 0L)
                                     .build()
                                     .toFrameData(null, 0, Http2Flag.SettingsFlags.create(0))));
        Http2Headers h2Headers = Http2Headers.create(WritableHeaders.create());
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

        CountDownLatch responseWriteStarted = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Thread connectionThread = null;
        try {
            DataReader reader = DataReader.create(() -> {
                byte[] frame = input.poll();
                if (frame == null) {
                    try {
                        assertThat(responseWriteStarted.await(5, TimeUnit.SECONDS), is(true));
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                }
                return frame;
            });
            ConnectionContext ctx = http2Context(mock(DataWriter.class), reader);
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
                                                 streamFlowControl,
                                                 currentStreamState,
                                                 _) -> {
                Http2SubProtocolSelector.SubProtocolHandler handler = new Http2SubProtocolSelector.SubProtocolHandler() {
                    @Override
                    public void init() {
                        responseWriteStarted.countDown();
                        streamWriter.writeData(new Http2FrameData(Http2FrameHeader.create(1,
                                                                                          Http2FrameTypes.DATA,
                                                                                          Http2Flag.DataFlags.create(0),
                                                                                          streamId),
                                                                  BufferData.create(new byte[] {1})),
                                               streamFlowControl.outbound());
                    }

                    @Override
                    public Http2StreamState streamState() {
                        return currentStreamState;
                    }

                    @Override
                    public void rstStream(Http2RstStream rstStream) {
                    }

                    @Override
                    public void windowUpdate(Http2WindowUpdate update) {
                    }

                    @Override
                    public void data(Http2FrameHeader header, BufferData data) {
                    }
                };
                return new SubProtocolResult(true, handler);
            };
            Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of(selector));

            AtomicReference<Throwable> failure = new AtomicReference<>();
            connectionThread = Thread.ofVirtual().start(() -> {
                try {
                    connection.handle(mock(Limit.class));
                } catch (Throwable thrown) {
                    failure.set(thrown);
                }
            });
            assertThat(connectionThread.join(Duration.ofSeconds(5)), is(true));
            assertThat(failure.get(), instanceOf(CloseConnectionException.class));
            executor.shutdown();

            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS), is(true));
        } finally {
            executor.shutdownNow();
            if (connectionThread != null) {
                connectionThread.interrupt();
                assertThat(connectionThread.join(Duration.ofSeconds(5)), is(true));
            }
        }
    }

    @Test
    @Timeout(15)
    void peerResetWakesSecondaryOutboundFlowControlWriterBeforeTimeout() throws InterruptedException {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        input.add(frameBytes(Http2Settings.builder()
                                     .add(Http2Setting.INITIAL_WINDOW_SIZE, 0L)
                                     .build()
                                     .toFrameData(null, 0, Http2Flag.SettingsFlags.create(0))));
        Http2Headers h2Headers = Http2Headers.create(WritableHeaders.create());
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

        CountDownLatch responseWriteStarted = new CountDownLatch(1);
        CountDownLatch responseWriteFinished = new CountDownLatch(1);
        CountDownLatch releaseHandler = new CountDownLatch(1);
        CountDownLatch timeoutFired = new CountDownLatch(1);
        AtomicReference<Throwable> responseFailure = new AtomicReference<>();
        AtomicBoolean responseInterrupted = new AtomicBoolean();
        AtomicReference<Thread> responseWriterThread = new AtomicReference<>();
        AtomicBoolean resetSent = new AtomicBoolean();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            DataReader reader = DataReader.create(() -> {
                byte[] frame = input.poll();
                if (frame != null) {
                    return frame;
                }
                if (resetSent.compareAndSet(false, true)) {
                    try {
                        assertThat(responseWriteStarted.await(5, TimeUnit.SECONDS), is(true));
                        Thread responseWriter = responseWriterThread.get();
                        assertThat(responseWriter, notNullValue());
                        assertThat("secondary writer must reach the flow-control wait",
                                   awaitWaiting(responseWriter, Duration.ofSeconds(5)),
                                   is(true));
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                    return frameBytes(new Http2RstStream(Http2ErrorCode.CANCEL)
                                              .toFrameData(null, 1, Http2Flag.NoFlags.create()));
                }
                try {
                    assertThat("RST_STREAM must cancel the stalled stream before the configured timeout",
                               responseWriteFinished.await(5, TimeUnit.SECONDS),
                               is(true));
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                return null;
            });
            ConnectionContext ctx = http2Context(mock(DataWriter.class), reader);
            HelidonSocket serverSocket = mock(HelidonSocket.class);
            when(ctx.serverSocket()).thenReturn(serverSocket);
            doAnswer(_ -> {
                timeoutFired.countDown();
                return null;
            }).when(serverSocket).close();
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
                                                 streamFlowControl,
                                                 currentStreamState,
                                                 _) -> {
                Http2SubProtocolSelector.SubProtocolHandler handler = new Http2SubProtocolSelector.SubProtocolHandler() {
                    private volatile Http2StreamState handlerState = currentStreamState;

                    @Override
                    public void init() {
                        Thread responseWriter = Thread.ofPlatform().unstarted(() -> {
                            responseWriteStarted.countDown();
                            try {
                                streamWriter.writeData(new Http2FrameData(Http2FrameHeader.create(1,
                                                                                                  Http2FrameTypes.DATA,
                                                                                                  Http2Flag.DataFlags.create(0),
                                                                                                  streamId),
                                                                          BufferData.create(new byte[] {1})),
                                                       streamFlowControl.outbound());
                            } catch (RuntimeException | Error e) {
                                responseFailure.set(e);
                            } finally {
                                responseInterrupted.set(Thread.currentThread().isInterrupted());
                                responseWriteFinished.countDown();
                            }
                        });
                        responseWriterThread.set(responseWriter);
                        responseWriter.start();
                        boolean interrupted = false;
                        while (true) {
                            try {
                                releaseHandler.await();
                                break;
                            } catch (InterruptedException _) {
                                interrupted = true;
                            }
                        }
                        if (interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }

                    @Override
                    public Http2StreamState streamState() {
                        return handlerState;
                    }

                    @Override
                    public void rstStream(Http2RstStream rstStream) {
                        handlerState = Http2StreamState.CLOSED;
                        try {
                            if (!responseWriteFinished.await(5, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("RST_STREAM did not cancel the secondary writer");
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("Interrupted while waiting for the secondary writer", e);
                        } finally {
                            releaseHandler.countDown();
                        }
                    }

                    @Override
                    public void windowUpdate(Http2WindowUpdate update) {
                    }

                    @Override
                    public void data(Http2FrameHeader header, BufferData data) {
                    }
                };
                return new SubProtocolResult(true, handler);
            };
            Http2Config config = Http2Config.builder()
                    .flowControlTimeout(Duration.ofDays(1))
                    .build();
            Http2Connection connection = new Http2Connection(ctx, config, List.of(selector));

            assertThrows(CloseConnectionException.class,
                         () -> connection.handle(mock(Limit.class)));
            assertThat(responseWriteFinished.await(5, TimeUnit.SECONDS), is(true));
            Thread responseWriter = responseWriterThread.get();
            assertThat(responseWriter, notNullValue());
            responseWriter.join(2000);
            assertThat(responseWriter.isAlive(), is(false));
            executor.shutdown();

            assertThat(executor.awaitTermination(1, TimeUnit.SECONDS), is(true));
            assertThat(responseFailure.get(), instanceOf(Http2Exception.class));
            assertThat(((Http2Exception) responseFailure.get()).code(), is(Http2ErrorCode.STREAM_CLOSED));
            assertThat("stream cancellation must not interrupt a connection writer", responseInterrupted.get(), is(false));
            // Explicit post-close expiry is covered by FlowControlWatchdogTest.closedFragmentCannotExpire.
            assertThat(timeoutFired.getCount(), is(1L));
            verify(serverSocket, never()).close();
        } finally {
            Thread responseWriter = responseWriterThread.get();
            if (responseWriter != null) {
                responseWriter.interrupt();
            }
            releaseHandler.countDown();
            executor.shutdownNow();
            if (responseWriter != null) {
                responseWriter.join(2000);
            }
            executor.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void peerResetPreservesTransportCancelFailure(boolean combinedHeadersAndData) throws Exception {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        input.add(requestHeadersFrame());
        CountDownLatch transportWriteStarted = new CountDownLatch(1);
        CountDownLatch streamReset = new CountDownLatch(1);
        CountDownLatch responseWriteFinished = new CountDownLatch(1);
        AtomicBoolean resetSent = new AtomicBoolean();
        AtomicReference<Throwable> responseFailure = new AtomicReference<>();
        AtomicReference<List<Http2FrameType>> responseFrameTypes = new AtomicReference<>();
        Http2Exception transportFailure = new Http2Exception(Http2ErrorCode.CANCEL, "Transport write cancelled");
        DataWriter writer = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData frames = invocation.<BufferData>getArgument(0).copy();
            List<Http2FrameType> frameTypes = new ArrayList<>();
            while (frames.available() > 0) {
                Http2FrameHeader header = Http2FrameHeader.create(frames);
                frameTypes.add(header.type());
                frames.skip(header.length());
            }
            if (frameTypes.contains(Http2FrameType.DATA)) {
                responseFrameTypes.set(frameTypes);
                transportWriteStarted.countDown();
                assertThat("peer reset must close native flow control before the transport fails",
                           streamReset.await(5, TimeUnit.SECONDS), is(true));
                throw transportFailure;
            }
            return null;
        }).when(writer).writeNow(any(BufferData.class));
        DataReader reader = DataReader.create(() -> {
            byte[] frame = input.poll();
            if (frame != null) {
                return frame;
            }
            try {
                if (resetSent.compareAndSet(false, true)) {
                    assertThat("response must reach the transport before the peer resets it",
                               transportWriteStarted.await(5, TimeUnit.SECONDS), is(true));
                    return frameBytes(new Http2RstStream(Http2ErrorCode.CANCEL)
                                              .toFrameData(null, 1, Http2Flag.NoFlags.create()));
                }
                assertThat(responseWriteFinished.await(5, TimeUnit.SECONDS), is(true));
            } catch (InterruptedException _) {
                // A failed transport write closes and interrupts the connection reader.
                Thread.currentThread().interrupt();
            }
            return null;
        });
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            ConnectionContext ctx = http2Context(writer, reader);
            when(ctx.executor()).thenReturn(executor);
            PeerInfo peerInfo = mock(PeerInfo.class);
            when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
            when(ctx.remotePeer()).thenReturn(peerInfo);
            when(ctx.proxyProtocolData()).thenReturn(Optional.empty());
            Http2SubProtocolSelector selector = (_, _, _, streamWriter, streamId, _, _, streamFlowControl, _, _) -> {
                var handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
                when(handler.streamState()).thenReturn(Http2StreamState.CLOSED);
                doAnswer(_ -> {
                    assertThrows(Http2Exception.class, streamFlowControl.outbound()::getRemainingWindowSize);
                    streamReset.countDown();
                    return null;
                }).when(handler).rstStream(any(Http2RstStream.class));
                doAnswer(_ -> {
                    try {
                        Http2Headers headers = Http2Headers.create(WritableHeaders.create()).status(Status.OK_200);
                        Http2Flag.HeaderFlags flags = Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS);
                        Http2FrameData data = new Http2FrameData(Http2FrameHeader.create(1,
                                                                                       Http2FrameTypes.DATA,
                                                                                       Http2Flag.DataFlags.create(0),
                                                                                       streamId),
                                                               BufferData.create(new byte[] {1}));
                        if (combinedHeadersAndData) {
                            streamWriter.writeHeaders(headers, streamId, flags, data, streamFlowControl.outbound());
                        } else {
                            streamWriter.writeHeaders(headers, streamId, flags, streamFlowControl.outbound());
                            streamWriter.writeData(data, streamFlowControl.outbound());
                        }
                    } catch (RuntimeException | Error e) {
                        responseFailure.set(e);
                    } finally {
                        responseWriteFinished.countDown();
                    }
                    return null;
                }).when(handler).init();
                return new SubProtocolResult(true, handler);
            };
            Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of(selector));
            Future<?> connectionTask = executor.submit(() -> {
                try {
                    connection.handle(FixedLimit.create());
                } catch (CloseConnectionException | InterruptedException _) {
                    // The failed transport terminates the connection.
                } catch (IllegalStateException e) {
                    // Final GOAWAY can encounter the interrupt raised by transport-failure teardown.
                    assertThat("connection teardown must preserve the interruption cause",
                               e.getCause(), instanceOf(InterruptedException.class));
                }
            });

            assertThat("the response writer must report its transport failure",
                       responseWriteFinished.await(5, TimeUnit.SECONDS), is(true));
            assertThat("stream closure must preserve an unrelated CANCEL exception", responseFailure.get(),
                       sameInstance(transportFailure));
            assertThat(responseFrameTypes.get(), is(combinedHeadersAndData
                                                           ? List.of(Http2FrameType.HEADERS, Http2FrameType.DATA)
                                                           : List.of(Http2FrameType.DATA)));
            connectionTask.get(5, TimeUnit.SECONDS);
        } finally {
            streamReset.countDown();
            executor.shutdownNow();
            assertThat("connection and stream tasks must terminate",
                       executor.awaitTermination(5, TimeUnit.SECONDS), is(true));
        }
    }

    @Test
    void clientDisconnectClosesQueuedHalfClosedRemoteStreamTask() throws InterruptedException {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        Http2Headers h2Headers = Http2Headers.create(WritableHeaders.create());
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

        AtomicReference<Runnable> submitted = new AtomicReference<>();
        ExecutorService executor = mock(ExecutorService.class);
        doAnswer(invocation -> {
            Runnable runnable = invocation.getArgument(0);
            submitted.set(runnable);
            return mock(Future.class);
        }).when(executor).submit(any(Runnable.class));

        DataReader reader = DataReader.create(input::poll);
        Router router = mock(Router.class);
        HttpRouting routing = mock(HttpRouting.class);
        when(router.routing(eq(HttpRouting.class), any(HttpRouting.class))).thenReturn(routing);
        ConnectionContext ctx = http2Context(mock(DataWriter.class), reader);
        when(ctx.router()).thenReturn(router);
        when(ctx.executor()).thenReturn(executor);
        PeerInfo peerInfo = mock(PeerInfo.class);
        when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
        when(ctx.remotePeer()).thenReturn(peerInfo);
        when(ctx.proxyProtocolData()).thenReturn(Optional.empty());
        Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of());

        assertThrows(CloseConnectionException.class,
                     () -> connection.handle(mock(Limit.class)));

        assertThat(submitted.get(), notNullValue());
        submitted.get().run();

        verify(routing, never()).route(any(), any(), any());
    }

    @Test
    void splitTerminalTrailersAfterLocalResetKeepConnectionUsable() throws InterruptedException {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        Queue<byte[]> afterResetInput = new ConcurrentLinkedQueue<>();
        Http2Headers.DynamicTable dynamicTable =
                Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
        Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
        Header trailerHeader = HeaderValues.create("test-trailer", "trailer-value");
        Http2Headers h2Headers = Http2Headers.create(WritableHeaders.create());
        h2Headers.method(Method.POST);
        h2Headers.path("/data");
        h2Headers.scheme("http");
        h2Headers.authority("localhost");

        BufferData headersData = BufferData.growing(512);
        h2Headers.write(dynamicTable, huffman, headersData);
        Http2Flag.HeaderFlags initialFlags = Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS);
        input.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(headersData.available(),
                                                                        Http2FrameTypes.HEADERS,
                                                                        initialFlags,
                                                                        1),
                                                headersData)));

        Http2Headers trailers = Http2Headers.create(WritableHeaders.create()
                                                           .add(trailerHeader));
        BufferData trailerData = BufferData.growing(512);
        trailers.write(dynamicTable, huffman, trailerData);
        byte[] trailerBytes = trailerData.readBytes();
        int split = Math.max(1, trailerBytes.length / 2);
        Http2Flag.HeaderFlags trailerFlags = Http2Flag.HeaderFlags.create(Http2Flag.END_OF_STREAM);
        input.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(split,
                                                                        Http2FrameTypes.HEADERS,
                                                                        trailerFlags,
                                                                        1),
                                                BufferData.create(Arrays.copyOf(trailerBytes, split)))));
        afterResetInput.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(trailerBytes.length - split,
                                                                                  Http2FrameTypes.CONTINUATION,
                                                                                  Http2Flag.ContinuationFlags.create(
                                                                                          Http2Flag.END_OF_HEADERS),
                                                                                  1),
                                                  BufferData.create(Arrays.copyOfRange(trailerBytes,
                                                                                       split,
                                                                                       trailerBytes.length)))));

        Http2Headers pingHeaders = Http2Headers.create(WritableHeaders.create().add(trailerHeader));
        pingHeaders.method(Method.GET);
        pingHeaders.path("/ping");
        pingHeaders.scheme("http");
        pingHeaders.authority("localhost");
        BufferData pingHeadersData = BufferData.growing(512);
        pingHeaders.write(dynamicTable, huffman, pingHeadersData);
        Http2Flag.HeaderFlags pingFlags =
                Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM);
        afterResetInput.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(pingHeadersData.available(),
                                                                                  Http2FrameTypes.HEADERS,
                                                                                  pingFlags,
                                                                                  3),
                                                  pingHeadersData)));

        CountDownLatch firstTrailerParsed = new CountDownLatch(1);
        CountDownLatch releaseContinuation = new CountDownLatch(1);
        CountDownLatch resetWritten = new CountDownLatch(1);
        CountDownLatch stream3HeadersWritten = new CountDownLatch(1);
        CountDownLatch connectionFinished = new CountDownLatch(1);
        AtomicBoolean waitingForContinuation = new AtomicBoolean();
        AtomicInteger routes = new AtomicInteger();
        AtomicInteger goAways = new AtomicInteger();
        AtomicReference<Throwable> connectionFailure = new AtomicReference<>();
        AtomicReference<Throwable> routeFailure = new AtomicReference<>();
        AtomicReference<String> stream3TrailerHeader = new AtomicReference<>();
        DataReader reader = DataReader.create(() -> {
            byte[] frame = input.poll();
            if (frame != null) {
                return frame;
            }
            if (waitingForContinuation.compareAndSet(false, true)) {
                firstTrailerParsed.countDown();
                try {
                    releaseContinuation.await();
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
            frame = afterResetInput.poll();
            if (frame != null) {
                return frame;
            }
            try {
                stream3HeadersWritten.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return null;
        });

        DataWriter writer = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData frameData = invocation.<BufferData>getArgument(0).copy();
            Http2FrameHeader writtenHeader = Http2FrameHeader.create(frameData);
            if (writtenHeader.type() == Http2FrameType.GO_AWAY) {
                goAways.incrementAndGet();
            } else if (writtenHeader.type() == Http2FrameType.RST_STREAM && writtenHeader.streamId() == 1) {
                resetWritten.countDown();
            } else if (writtenHeader.type() == Http2FrameType.HEADERS && writtenHeader.streamId() == 3) {
                stream3HeadersWritten.countDown();
            }
            return null;
        }).when(writer).writeNow(any(BufferData.class));

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Router router = mock(Router.class);
            HttpRouting routing = mock(HttpRouting.class);
            when(router.routing(eq(HttpRouting.class), any(HttpRouting.class))).thenReturn(routing);
            doAnswer(invocation -> {
                Http2ServerRequest request = invocation.getArgument(1);
                Http2ServerResponse response = invocation.getArgument(2);
                int routeCount = routes.incrementAndGet();
                if (routeCount == 1) {
                    try {
                        if (!firstTrailerParsed.await(5, TimeUnit.SECONDS)) {
                            routeFailure.set(new IllegalStateException("First trailer fragment was not parsed"));
                            return null;
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        routeFailure.set(e);
                        return null;
                    }
                } else if (routeCount == 2) {
                    stream3TrailerHeader.set(request.headers().first(trailerHeader.headerName()).orElse(null));
                }
                response.send("done".getBytes(US_ASCII));
                if (routeCount == 1) {
                    throw new CloseConnectionException("Request failed after the response",
                                                       new Http2Exception(Http2ErrorCode.PROTOCOL, "Invalid request"));
                }
                return null;
            }).when(routing).route(any(), any(), any());

            ConnectionContext ctx = http2Context(writer, reader);
            when(ctx.router()).thenReturn(router);
            when(ctx.executor()).thenReturn(executor);
            PeerInfo peerInfo = mock(PeerInfo.class);
            when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
            when(ctx.remotePeer()).thenReturn(peerInfo);
            when(ctx.proxyProtocolData()).thenReturn(Optional.empty());
            ListenerContext listenerContext = mock(ListenerContext.class);
            ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
            when(listenerContext.contentEncodingContext()).thenReturn(contentEncodingContext);
            when(listenerContext.config()).thenReturn(WebServer.builder().buildPrototype());
            when(listenerContext.mediaContext()).thenReturn(MediaContext.create());
            when(ctx.listenerContext()).thenReturn(listenerContext);

            Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of());
            Thread connectionThread = Thread.ofPlatform().start(() -> {
                try {
                    connection.handle(FixedLimit.create());
                } catch (Throwable t) {
                    connectionFailure.set(t);
                } finally {
                    connectionFinished.countDown();
                }
            });
            try {
                assertThat("first trailer fragment must be parsed before the request fails",
                           firstTrailerParsed.await(5, TimeUnit.SECONDS),
                           is(true));
                assertThat("request failure must locally reset the unread stream",
                           resetWritten.await(5, TimeUnit.SECONDS),
                           is(true));
                releaseContinuation.countDown();
                assertThat("connection must remain usable after the final continuation",
                           stream3HeadersWritten.await(5, TimeUnit.SECONDS),
                           is(true));
                assertThat(connectionFinished.await(2, TimeUnit.SECONDS), is(true));
                connectionThread.join(2000);
                assertThat(connectionThread.isAlive(), is(false));
                executor.shutdown();
                assertThat(executor.awaitTermination(5, TimeUnit.SECONDS), is(true));
                assertAll(
                        () -> assertThat(routeFailure.get(), nullValue()),
                        () -> assertThat(connectionFailure.get(), instanceOf(CloseConnectionException.class)),
                        () -> assertThat(stream3TrailerHeader.get(), is("trailer-value")),
                        () -> assertThat(routes.get(), is(2)),
                        () -> assertThat(goAways.get(), is(0))
                );
            } finally {
                releaseContinuation.countDown();
                connectionThread.interrupt();
                connectionThread.join(2000);
            }
        } finally {
            releaseContinuation.countDown();
            executor.shutdownNow();
            executor.awaitTermination(2, TimeUnit.SECONDS);
        }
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
        connection.handle(mock(Limit.class));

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
    void madeYouResetCountsConcurrentRejectedStreams() throws Exception {
        int resetLimit = 50;
        int racingStreams = 128;
        Http2Config config = Http2Config.builder().maxRapidResets(resetLimit).build();
        Http2ConnectionChecks checks = new Http2ConnectionChecks(config, mock(Http2Connection.class));
        for (int reset = 1; reset < resetLimit; reset++) {
            checks.madeYouResetCheck();
        }

        ConnectionContext context = http2Context(mock(DataWriter.class));
        when(context.sniContext()).thenReturn(Optional.empty());
        ListenerContext listenerContext = context.listenerContext();
        ContentEncodingContext encodingContext = mock(ContentEncodingContext.class);
        when(encodingContext.contentDecodingEnabled()).thenReturn(true);
        when(listenerContext.contentEncodingContext()).thenReturn(encodingContext);
        when(listenerContext.directHandlers()).thenReturn(DirectHandlers.create());

        AtomicInteger resetFrames = new AtomicInteger();
        AtomicInteger acceptedResets = new AtomicInteger();
        AtomicInteger rejectedResets = new AtomicInteger();
        CyclicBarrier resetBarrier = new CyclicBarrier(racingStreams);
        Http2StreamWriter writer = mock(Http2StreamWriter.class);
        doAnswer(invocation -> {
            Http2FrameData frame = invocation.getArgument(0);
            if (frame.header().type() == Http2FrameType.RST_STREAM) {
                resetFrames.incrementAndGet();
                try {
                    resetBarrier.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Interrupted while aligning rejected streams", exception);
                } catch (BrokenBarrierException | TimeoutException exception) {
                    throw new AssertionError("Rejected streams did not reach the reset counter together", exception);
                }
            }
            return null;
        }).when(writer).write(any(Http2FrameData.class));

        try (ExecutorService executor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().factory())) {
            List<Future<?>> futures = new ArrayList<>(racingStreams);
            for (int streamNumber = 0; streamNumber < racingStreams; streamNumber++) {
                int streamId = 2 * streamNumber + 1;
                Http2ServerStream stream = unsupportedEncodingStream(config, context, checks, writer, streamId);
                futures.add(executor.submit(() -> {
                    try {
                        stream.run();
                        acceptedResets.incrementAndGet();
                    } catch (CloseConnectionException _) {
                        rejectedResets.incrementAndGet();
                    }
                }));
            }
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        }

        assertAll(
                () -> assertThat(resetFrames.get(), is(racingStreams)),
                () -> assertThat(acceptedResets.get(), is(1)),
                () -> assertThat(rejectedResets.get(), is(racingStreams - 1))
        );
    }

    @Test
    void madeYouResetEnforcesLimitUnderConcurrentChecks() throws Exception {
        int resetLimit = 100_000;
        int workerCount = 32;
        Http2Config config = Http2Config.builder().maxRapidResets(resetLimit).build();
        Http2ConnectionChecks checks = new Http2ConnectionChecks(config, mock(Http2Connection.class));
        CyclicBarrier startBarrier = new CyclicBarrier(workerCount);

        int acceptedResets = 0;
        try (ExecutorService executor = Executors.newFixedThreadPool(workerCount)) {
            List<Future<Integer>> futures = new ArrayList<>(workerCount);
            for (int worker = 0; worker < workerCount; worker++) {
                futures.add(executor.submit(() -> {
                    startBarrier.await(30, TimeUnit.SECONDS);
                    int successfulChecks = 0;
                    while (true) {
                        try {
                            checks.madeYouResetCheck();
                            successfulChecks++;
                        } catch (CloseConnectionException _) {
                            return successfulChecks;
                        }
                    }
                }));
            }
            for (Future<Integer> future : futures) {
                acceptedResets += future.get(30, TimeUnit.SECONDS);
            }
        }

        assertThat(acceptedResets, is(resetLimit));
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

    private static void assertConnectionTeardownInterruptsApplicationWait(boolean protocolError,
                                                                         boolean blockGoAway) throws InterruptedException {
        Http2Headers request = Http2Headers.create(WritableHeaders.create())
                .method(Method.GET).path("/blocked").scheme("http").authority("localhost");
        BufferData encodedHeaders = BufferData.growing(128);
        request.write(Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                      Http2HuffmanEncoder.create(), encodedHeaders);
        Queue<byte[]> input = new ArrayDeque<>();
        input.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(encodedHeaders.available(),
                                                                        Http2FrameTypes.HEADERS,
                                                                        Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS
                                                                                                            | Http2Flag.END_OF_STREAM),
                                                                        1), encodedHeaders)));
        CountDownLatch handlerEntered = new CountDownLatch(1);
        CountDownLatch handlerInterrupted = new CountDownLatch(1);
        CountDownLatch goAwayWriteStarted = new CountDownLatch(1);
        CountDownLatch releaseGoAwayWrite = new CountDownLatch(1);
        CompletableFuture<Void> applicationResult = new CompletableFuture<>();
        FixedLimit limit = FixedLimit.builder().permits(1).build();
        DataReader reader = DataReader.create(() -> {
            byte[] frame = input.poll();
            if (frame != null) {
                return frame;
            }
            try {
                assertThat("the application must own the request permit before teardown",
                           handlerEntered.await(5, TimeUnit.SECONDS), is(true));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted before application handler started", e);
            }
            assertThat(limit.tryAcquireOutcome(false).disposition(), is(LimitAlgorithm.Outcome.Disposition.REJECTED));
            if (blockGoAway) {
                return frameBytes(new Http2FrameData(Http2FrameHeader.create(4,
                                                                            Http2FrameTypes.WINDOW_UPDATE,
                                                                            Http2Flag.NoFlags.create(),
                                                                            0),
                                                    BufferData.create(4).writeInt32(0)));
            }
            return protocolError
                    ? frameBytes(Http2Settings.builder()
                                         .add(Http2Setting.INITIAL_WINDOW_SIZE, 0xFFFFFFFFL)
                                         .build()
                                         .toFrameData(null, 0, Http2Flag.SettingsFlags.create(0)))
                    : null;
        });
        AtomicReference<Http2ErrorCode> goAway = new AtomicReference<>();
        DataWriter writer = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData frame = invocation.<BufferData>getArgument(0).copy();
            Http2FrameHeader header = Http2FrameHeader.create(frame);
            if (header.type() == Http2FrameType.GO_AWAY) {
                goAway.set(Http2GoAway.create(frame).errorCode());
                if (blockGoAway) {
                    goAwayWriteStarted.countDown();
                    assertThat("the blocked GOAWAY write must be released",
                               releaseGoAwayWrite.await(10, TimeUnit.SECONDS), is(true));
                    throw new UncheckedIOException(new SocketException("GOAWAY transport aborted"));
                }
            }
            return null;
        }).when(writer).writeNow(any(BufferData.class));
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        Thread connectionThread = null;
        AtomicReference<Throwable> connectionFailure = new AtomicReference<>();
        try {
            ConnectionContext ctx = http2Context(writer, reader);
            when(ctx.executor()).thenReturn(executor);
            PeerInfo peer = mock(PeerInfo.class);
            when(peer.tlsCertificates()).thenReturn(Optional.empty());
            when(ctx.remotePeer()).thenReturn(peer);
            when(ctx.proxyProtocolData()).thenReturn(Optional.empty());
            Router router = mock(Router.class);
            HttpRouting routing = mock(HttpRouting.class);
            when(router.routing(eq(HttpRouting.class), any(HttpRouting.class))).thenReturn(routing);
            when(ctx.router()).thenReturn(router);
            ListenerContext listenerContext = mock(ListenerContext.class);
            ContentEncodingContext contentEncodingContext = mock(ContentEncodingContext.class);
            when(contentEncodingContext.contentDecodingEnabled()).thenReturn(false);
            when(listenerContext.contentEncodingContext()).thenReturn(contentEncodingContext);
            when(listenerContext.config()).thenReturn(WebServer.builder()
                                                              .shutdownGracePeriod(blockGoAway ? Duration.ZERO
                                                                                              : Duration.ofSeconds(10))
                                                              .buildPrototype());
            if (blockGoAway) {
                doAnswer(_ -> {
                    releaseGoAwayWrite.countDown();
                    return null;
                }).when(ctx).abortSocket();
            }
            when(listenerContext.mediaContext()).thenReturn(MediaContext.create());
            when(ctx.listenerContext()).thenReturn(listenerContext);
            doAnswer(_ -> {
                handlerEntered.countDown();
                try {
                    applicationResult.get();
                } catch (InterruptedException _) {
                    handlerInterrupted.countDown();
                    Thread.currentThread().interrupt();
                }
                return null;
            }).when(routing).route(any(), any(), any());
            Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of());

            if (blockGoAway) {
                connectionThread = Thread.ofVirtual().start(() -> {
                    try {
                        connection.handle(limit);
                    } catch (Throwable t) {
                        connectionFailure.set(t);
                    }
                });
                assertThat("fatal GOAWAY publication must start",
                           goAwayWriteStarted.await(5, TimeUnit.SECONDS), is(true));
                assertThat(goAway.get(), is(Http2ErrorCode.PROTOCOL));
            } else if (protocolError) {
                connection.handle(limit);
                assertThat(goAway.get(), is(Http2ErrorCode.FLOW_CONTROL));
            } else {
                assertThrows(CloseConnectionException.class, () -> connection.handle(limit));
            }
            executor.shutdown();
            assertThat("connection teardown must interrupt the application wait",
                       handlerInterrupted.await(2, TimeUnit.SECONDS), is(true));
            assertThat("the request task must finish without manually completing its application future",
                       executor.awaitTermination(2, TimeUnit.SECONDS), is(true));
            assertThat(applicationResult.isDone(), is(false));
            LimitAlgorithm.Outcome nextRequest = limit.tryAcquireOutcome(false);
            try {
                assertThat("teardown must return the request-limit permit", nextRequest,
                           instanceOf(LimitAlgorithm.Outcome.Accepted.class));
            } finally {
                if (nextRequest instanceof LimitAlgorithm.Outcome.Accepted accepted) {
                    accepted.token().ignore();
                }
            }
            if (blockGoAway) {
                assertThat("dispatch must terminate after the GOAWAY transport is aborted",
                           connectionThread.join(Duration.ofSeconds(2)), is(true));
                assertThat(connectionFailure.get(), instanceOf(ServerConnectionException.class));
                verify(ctx).abortSocket();
            }
        } finally {
            releaseGoAwayWrite.countDown();
            applicationResult.complete(null);
            executor.shutdownNow();
            if (connectionThread != null) {
                connectionThread.interrupt();
                assertThat("connection dispatch must terminate",
                           connectionThread.join(Duration.ofSeconds(2)), is(true));
            }
            assertThat("all request tasks must terminate", executor.awaitTermination(5, TimeUnit.SECONDS), is(true));
        }
    }

    private static void assertUnacknowledgedResetHistoryRemainsBounded(boolean unknownAck) throws InterruptedException {
        ResetResponseConnection fixture = new ResetResponseConnection();
        fixture.request(1, false);
        fixture.request(3, false);
        if (unknownAck) {
            fixture.input.add(() -> frameBytes(Http2Ping.create().toFrameData(Http2Settings.create(),
                                                                              0,
                                                                              Http2Flag.PingFlags.create(Http2Flag.ACK))));
        }
        fixture.request(5, false);
        fixture.request(7, false);

        fixture.connection.handle(FixedLimit.create());

        assertAll(
                () -> assertThat(fixture.requests, is(3)),
                () -> assertThat(fixture.pingCount, is(2)),
                () -> assertThat(fixture.goAways, contains(Http2ErrorCode.ENHANCE_YOUR_CALM))
        );
    }

    private static boolean awaitWaiting(Thread thread, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (thread.isAlive() && System.nanoTime() < deadline) {
            Thread.State state = thread.getState();
            if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) {
                return true;
            }
            Thread.sleep(10);
        }
        return false;
    }

    private static Http2ServerStream unsupportedEncodingStream(Http2Config config,
                                                               ConnectionContext context,
                                                               Http2ConnectionChecks checks,
                                                               Http2StreamWriter writer,
                                                               int streamId) {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        Http2InboundFlowControl inbound = new Http2InboundFlowControl((_, _, _) -> { }, _ -> { });
        ConnectionFlowControl flowControl = ConnectionFlowControl.serverBuilder(inbound::record)
                .initialWindowSize(config.initialWindowSize())
                .maxFrameSize(config.maxFrameSize())
                .build();
        Http2OutboundFlowControl outbound = new Http2OutboundFlowControl();
        Http2ServerStream stream = new Http2ServerStream(context,
                                                         streams,
                                                         new Http2StreamAdmissionGate(),
                                                         mock(Http2ServerStream.LocallyResetStreamTracker.class),
                                                         outbound::streamFinished,
                                                         HttpRouting.empty(),
                                                         config,
                                                         List.of(),
                                                         streamId,
                                                         Http2Settings.create(),
                                                         Http2Settings.create(),
                                                         writer,
                                                         flowControl,
                                                         inbound,
                                                         new InboundDataBudget(1024, 2L * config.initialWindowSize()),
                                                         checks,
                                                         null);
        outbound.registerStream(streamId, stream.flowControl());
        streams.put(new Http2Connection.StreamContext(streamId, config.maxHeaderListSize(), stream));
        stream.prologue(HttpPrologue.create(Http2Connection.FULL_PROTOCOL,
                                            Http2Connection.PROTOCOL,
                                            Http2Connection.PROTOCOL_VERSION,
                                            Method.POST,
                                            "/",
                                            true));
        WritableHeaders<?> headers = WritableHeaders.create();
        headers.add(HeaderNames.CONTENT_ENCODING, "br");
        stream.headers(Http2Headers.create(headers)
                               .method(Method.POST)
                               .path("/")
                               .scheme("http")
                               .authority("localhost"), false);
        return stream;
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

    private static class ResetResponseConnection {
        private final Queue<Supplier<byte[]>> input = new ArrayDeque<>();
        private final Queue<BufferData> resetPings = new ArrayDeque<>();
        private final List<Integer> resetStreamIds = new ArrayList<>();
        private final List<Http2ErrorCode> resetCodes = new ArrayList<>();
        private final List<Http2ErrorCode> goAways = new ArrayList<>();
        private final Http2Headers.DynamicTable requestDynamicTable =
                Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
        private final Http2HuffmanEncoder requestHuffman = Http2HuffmanEncoder.create();
        private final Http2Connection connection;
        private int requests;
        private int pingCount;

        private ResetResponseConnection() {
            DataWriter writer = mock(DataWriter.class);
            doAnswer(invocation -> {
                BufferData bytes = invocation.<BufferData>getArgument(0).copy();
                Http2FrameHeader header = Http2FrameHeader.create(bytes);
                if (header.type() == Http2FrameType.RST_STREAM) {
                    resetStreamIds.add(header.streamId());
                    resetCodes.add(Http2RstStream.create(bytes).errorCode());
                } else if (header.type() == Http2FrameType.PING && !header.flags(Http2FrameTypes.PING).ack()) {
                    pingCount++;
                    resetPings.add(bytes);
                } else if (header.type() == Http2FrameType.GO_AWAY) {
                    goAways.add(Http2GoAway.create(bytes).errorCode());
                }
                return null;
            }).when(writer).writeNow(any(BufferData.class));
            DataReader reader = DataReader.create(() -> {
                Supplier<byte[]> nextFrame = input.poll();
                return nextFrame == null ? null : nextFrame.get();
            });
            ConnectionContext ctx = http2Context(writer, reader);
            Router router = mock(Router.class);
            HttpRouting routing = mock(HttpRouting.class);
            when(router.routing(eq(HttpRouting.class), any(HttpRouting.class))).thenReturn(routing);
            when(ctx.router()).thenReturn(router);
            doAnswer(invocation -> {
                requests++;
                Http2ServerRequest request = invocation.getArgument(1);
                Http2ServerResponse response = invocation.getArgument(2);
                response.send("done".getBytes(US_ASCII));
                if (request.prologue().uriPath().path().equals("/reset")) {
                    throw new CloseConnectionException("Request failed after the response",
                                                       new Http2Exception(Http2ErrorCode.PROTOCOL, "Invalid request"));
                }
                return null;
            }).when(routing).route(any(), any(), any());
            ExecutorService executor = mock(ExecutorService.class);
            doAnswer(invocation -> {
                invocation.<Runnable>getArgument(0).run();
                return mock(Future.class);
            }).when(executor).submit(any(Runnable.class));
            when(ctx.executor()).thenReturn(executor);
            PeerInfo peerInfo = mock(PeerInfo.class);
            when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
            when(ctx.remotePeer()).thenReturn(peerInfo);
            when(ctx.proxyProtocolData()).thenReturn(Optional.empty());
            ListenerContext listenerContext = mock(ListenerContext.class);
            ContentEncodingContext encodingContext = ContentEncodingContext.create();
            when(listenerContext.contentEncodingContext()).thenReturn(encodingContext);
            when(listenerContext.config()).thenReturn(WebServer.builder().maxPayloadSize(-1).buildPrototype());
            when(listenerContext.mediaContext()).thenReturn(MediaContext.create());
            when(ctx.listenerContext()).thenReturn(listenerContext);
            connection = new Http2Connection(ctx,
                                             Http2Config.builder().maxConcurrentStreams(1).sendErrorDetails(true).build(),
                                             List.of());
        }

        private void request(int streamId, boolean endOfStream) {
            Http2Headers headers = Http2Headers.create(WritableHeaders.create());
            headers.method(Method.POST);
            headers.path(endOfStream ? "/complete" : "/reset");
            headers.scheme("http");
            headers.authority("localhost");
            BufferData encoded = BufferData.growing(128);
            headers.write(requestDynamicTable, requestHuffman, encoded);
            Http2Flag.HeaderFlags flags = Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS
                    | (endOfStream ? Http2Flag.END_OF_STREAM : 0));
            Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(encoded.available(),
                                                                            Http2FrameTypes.HEADERS,
                                                                            flags,
                                                                            streamId),
                                                    encoded);
            input.add(() -> frameBytes(frame));
        }

        private void acknowledgeNextPing() {
            input.add(() -> {
                Http2Ping ping = Http2Ping.create(resetPings.remove());
                return frameBytes(ping.toFrameData(Http2Settings.create(), 0, Http2Flag.PingFlags.create(Http2Flag.ACK)));
            });
        }
    }
}
