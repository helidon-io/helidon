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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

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
import io.helidon.webserver.ListenerConfig;
import io.helidon.webserver.ListenerContext;
import io.helidon.webserver.ProxyProtocolData;
import io.helidon.webserver.Router;
import io.helidon.webserver.ServerConnectionException;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http2.spi.Http2SubProtocolSelector;
import io.helidon.webserver.http2.spi.SubProtocolResult;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.hamcrest.CoreMatchers.anyOf;
import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Http2ConnectionTest {

    @Test
    void consumedDataCoalescesConnectionAndStreamCredit() throws InterruptedException {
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
                    if (header.streamId() == 1) {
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
                    assertThat("consumption must publish stream credit before the peer disconnects",
                               creditPublished.await(5, TimeUnit.SECONDS), is(true));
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
            when(handler.streamState()).thenAnswer(invocation -> consumed.get()
                    ? Http2StreamState.CLOSED : Http2StreamState.OPEN);
            doAnswer(invocation -> {
                consumed.set(true);
                return null;
            }).when(handler).data(any(Http2FrameHeader.class), any(BufferData.class));
            Http2SubProtocolSelector selector = (subCtx, prologue, headers, streamWriter, streamId,
                                                 serverSettings, clientSettings, flowControl, state, router) ->
                    new SubProtocolResult(true, handler);
            Http2Config config = Http2Config.builder().initialWindowSize(WindowSize.DEFAULT_WIN_SIZE).build();
            Http2Connection connection = new Http2Connection(ctx, config, List.of(selector));

            assertThrows(CloseConnectionException.class, () -> connection.handle(FixedLimit.create()));
            executor.shutdown();
            assertThat("stream processing must finish", executor.awaitTermination(5, TimeUnit.SECONDS), is(true));
            assertThat("eligible credit frames must share one data-writer call", creditWrites, hasSize(1));
            BufferData frames = creditWrites.remove();
            for (int streamId : List.of(0, 1)) {
                Http2FrameHeader header = Http2FrameHeader.create(frames);
                assertThat(header.type(), is(Http2FrameType.WINDOW_UPDATE));
                assertThat(header.streamId(), is(streamId));
                assertThat(Http2WindowUpdate.create(frames).windowSizeIncrement(), is(payloadSize));
            }
            assertThat("the combined write must contain exactly two complete frames", frames.available(), is(0));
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

    @ParameterizedTest
    @ValueSource(ints = {1, 3})
    void lateResetForAbsentClosedStreamKeepsConnectionUsable(int resetStreamId) {
        ResetResponseConnection fixture = new ResetResponseConnection();
        fixture.request(3, false);
        fixture.acknowledgeNextPing();
        fixture.input.add(() -> frameBytes(new Http2RstStream(Http2ErrorCode.CANCEL)
                .toFrameData(Http2Settings.create(), resetStreamId, Http2Flag.NoFlags.create())));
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
                                                          () -> connection.handle(FixedLimit.create()));

        assertThat(exception.getCause(), instanceOf(DataReader.InsufficientDataAvailableException.class));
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
        assertThat(goAway.lastStreamId(), is(0));
    }

    @Test
    void h2cUpgradeReportsAcceptedStreamInGoAway() throws InterruptedException {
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
        input.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(1,
                                                                       Http2FrameTypes.SETTINGS,
                                                                       Http2Flag.SettingsFlags.create(Http2Flag.ACK),
                                                                       0),
                                                    BufferData.create(new byte[1]))));
        ExecutorService executor = mock(ExecutorService.class);
        doAnswer(invocation -> mock(Future.class)).when(executor).submit(any(Runnable.class));
        DataReader reader = DataReader.create(input::poll);
        ConnectionContext ctx = http2Context(writer, reader);
        when(ctx.executor()).thenReturn(executor);
        Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of());
        Http2Headers headers = Http2Headers.create(WritableHeaders.create());
        headers.method(Method.POST);
        headers.path("/upgrade");
        headers.scheme("http");
        headers.authority("localhost");
        connection.upgradeConnectionData(HttpPrologue.create("HTTP/1.1",
                                                             "HTTP",
                                                             "1.1",
                                                             Method.POST,
                                                             "/upgrade",
                                                             false),
                                         headers);

        connection.handle(mock(io.helidon.common.concurrency.limits.Limit.class));

        verify(executor).submit(any(Runnable.class));
        BufferData goAwayData = writtenFrames.get(writtenFrames.size() - 1);
        byte[] headerBytes = new byte[Http2FrameHeader.LENGTH];
        goAwayData.read(headerBytes);
        Http2FrameHeader frameHeader = Http2FrameHeader.create(BufferData.create(headerBytes));
        assertThat(frameHeader.type(), is(Http2FrameType.GO_AWAY));

        byte[] payloadBytes = new byte[frameHeader.length()];
        goAwayData.read(payloadBytes);
        Http2GoAway goAway = Http2GoAway.create(BufferData.create(payloadBytes));
        assertThat(goAway.errorCode(), is(Http2ErrorCode.FRAME_SIZE));
        assertThat(goAway.lastStreamId(), is(1));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void outboundFlowControlTimeoutInterruptsReaderWhileDataWriteIsBlocked(boolean eofDuringAbort) throws InterruptedException {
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
        CountDownLatch releaseAbort = new CountDownLatch(1);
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
            } catch (InterruptedException e) {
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
                    } catch (InterruptedException e) {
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
        doAnswer(invocation -> {
            timeoutFired.countDown();
            if (eofDuringAbort) {
                releaseReader.countDown();
                assertThat(releaseAbort.await(5, TimeUnit.SECONDS), is(true));
            }
            return null;
        }).when(ctx).abortSocket();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        when(ctx.executor()).thenReturn(executor);
        PeerInfo peerInfo = mock(PeerInfo.class);
        when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
        when(ctx.remotePeer()).thenReturn(peerInfo);
        when(ctx.proxyProtocolData()).thenReturn(Optional.empty());

        Http2SubProtocolSelector selector = (subCtx,
                                             prologue,
                                             headers,
                                             streamWriter,
                                             streamId,
                                             serverSettings,
                                             clientSettings,
                                             streamFlowControl,
                                             currentStreamState,
                                             router) -> {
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
            if (eofDuringAbort) {
                awaitTimeoutFence(connectionThread);
                assertThat("EOF must not bypass the callback completion fence", connectionFinished.getCount(), is(1L));
                releaseAbort.countDown();
            }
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
                    () -> assertThat(readerInterrupted.getCount(), is(eofDuringAbort ? 1L : 0L)),
                    () -> assertThat(handlerFailure.get(), notNullValue()),
                    () -> assertThat(connectionFailure.get(), anyOf(instanceOf(CloseConnectionException.class),
                                                                     instanceOf(InterruptedException.class)))
            );
            if (eofDuringAbort) {
                assertThat(connectionFailure.get(), instanceOf(CloseConnectionException.class));
                assertThat(connectionFailure.get().getCause(), instanceOf(DataReader.InsufficientDataAvailableException.class));
            }
        } finally {
            releaseAbort.countDown();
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
    @Timeout(20)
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
            } catch (InterruptedException e) {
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

        Http2SubProtocolSelector selector = (subCtx,
                                             prologue,
                                             headers,
                                             streamWriter,
                                             streamId,
                                             serverSettings,
                                             clientSettings,
                                             streamFlowControl,
                                             currentStreamState,
                                             router) -> {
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
            // Core watchdog tests explicitly expire the completed fragment before stream closure.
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
        input.add(frameBytes(new Http2WindowUpdate(1)
                                     .toFrameData(null, 1, Http2Flag.NoFlags.create())));

        AtomicInteger framesRead = new AtomicInteger();
        AtomicReference<Http2Connection> connectionRef = new AtomicReference<>();
        DataReader reader = DataReader.create(() -> {
            byte[] frame = input.poll();
            if (frame != null && framesRead.incrementAndGet() == 2) {
                connectionRef.get().lastRequestTimestamp(ZonedDateTime.now().minusHours(1));
            }
            return frame;
        });
        ConnectionContext ctx = http2Context(mock(DataWriter.class), reader);
        when(ctx.executor()).thenReturn(mock(ExecutorService.class));
        PeerInfo peerInfo = mock(PeerInfo.class);
        when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
        when(ctx.remotePeer()).thenReturn(peerInfo);
        when(ctx.proxyProtocolData()).thenReturn(Optional.empty());
        Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of());
        connectionRef.set(connection);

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
        ListenerContext listenerContext = Http2TestFixtures.listenerContext();
        ContentEncodingContext contentEncodingContext = mock(ContentEncodingContext.class);
        when(contentEncodingContext.contentDecodingEnabled()).thenReturn(false);
        when(listenerContext.contentEncodingContext()).thenReturn(contentEncodingContext);
        when(listenerContext.config()).thenReturn(WebServer.builder().buildPrototype());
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
        ListenerContext listenerContext = Http2TestFixtures.listenerContext();
        ContentEncodingContext contentEncodingContext = mock(ContentEncodingContext.class);
        when(contentEncodingContext.contentDecodingEnabled()).thenReturn(false);
        when(listenerContext.contentEncodingContext()).thenReturn(contentEncodingContext);
        when(listenerContext.config()).thenReturn(WebServer.builder().buildPrototype());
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
        ListenerContext listenerContext = Http2TestFixtures.listenerContext();
        ContentEncodingContext contentEncodingContext = mock(ContentEncodingContext.class);
        when(contentEncodingContext.contentDecodingEnabled()).thenReturn(false);
        when(listenerContext.contentEncodingContext()).thenReturn(contentEncodingContext);
        when(listenerContext.config()).thenReturn(WebServer.builder().buildPrototype());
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

            Http2SubProtocolSelector selector = (subCtx,
                                                 prologue,
                                                 headers,
                                                 streamWriter,
                                                 streamId,
                                                 serverSettings,
                                                 clientSettings,
                                                 streamFlowControl,
                                                 currentStreamState,
                                                 router) -> {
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

            connection.handle(mock(io.helidon.common.concurrency.limits.Limit.class));
            executor.shutdown();

            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS), is(true));
        } finally {
            executor.shutdownNow();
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
                } catch (InterruptedException e) {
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
        doAnswer(invocation -> {
            streamThread.set(Thread.currentThread());
            handlerStarted.countDown();
            return null;
        }).when(handler).init();
        Http2SubProtocolSelector selector = (subCtx, prologue, headers, writer, streamId,
                                             serverSettings, clientSettings, flowControl, state, router) -> {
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

            Http2SubProtocolSelector selector = (subCtx,
                                                 prologue,
                                                 headers,
                                                 streamWriter,
                                                 streamId,
                                                 serverSettings,
                                                 clientSettings,
                                                 streamFlowControl,
                                                 currentStreamState,
                                                 router) -> {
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
                         () -> connection.handle(mock(io.helidon.common.concurrency.limits.Limit.class)));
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
                } catch (InterruptedException e) {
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

            ListenerContext listenerContext = Http2TestFixtures.listenerContext();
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
        assertConnectionTeardownInterruptsApplicationWait(true);
    }

    @Test
    @Timeout(15)
    void clientDisconnectInterruptsApplicationWaitAndReleasesPermit() throws InterruptedException {
        assertConnectionTeardownInterruptsApplicationWait(false);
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
                } catch (InterruptedException e) {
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

            Http2SubProtocolSelector selector = (subCtx,
                                                 prologue,
                                                 headers,
                                                 streamWriter,
                                                 streamId,
                                                 serverSettings,
                                                 clientSettings,
                                                 streamFlowControl,
                                                 currentStreamState,
                                                 router) -> {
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
        try {
            DataReader reader = DataReader.create(() -> {
                byte[] frame = input.poll();
                if (frame == null) {
                    try {
                        assertThat(responseWriteStarted.await(5, TimeUnit.SECONDS), is(true));
                    } catch (InterruptedException e) {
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

            Http2SubProtocolSelector selector = (subCtx,
                                                 prologue,
                                                 headers,
                                                 streamWriter,
                                                 streamId,
                                                 serverSettings,
                                                 clientSettings,
                                                 streamFlowControl,
                                                 currentStreamState,
                                                 router) -> {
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

            assertThrows(CloseConnectionException.class,
                         () -> connection.handle(mock(io.helidon.common.concurrency.limits.Limit.class)));
            executor.shutdown();

            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS), is(true));
        } finally {
            executor.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(20)
    void peerResetWakesSecondaryOutboundFlowControlWriter(boolean closeWhileWriterActive)
            throws InterruptedException {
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
        CountDownLatch responseCancelled = new CountDownLatch(1);
        CountDownLatch releaseCancellation = new CountDownLatch(1);
        CountDownLatch cancellationObserved = closeWhileWriterActive ? responseCancelled : responseWriteFinished;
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
                        boolean nativeWait = awaitNativeCreditWait(responseWriter, Duration.ofSeconds(5));
                        assertThat("secondary writer must enter the native credit condition: " + responseWriter.getState()
                                           + " " + Arrays.toString(responseWriter.getStackTrace()), nativeWait, is(true));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return frameBytes(new Http2RstStream(Http2ErrorCode.CANCEL)
                                              .toFrameData(null, 1, Http2Flag.NoFlags.create()));
                }
                try {
                    assertThat("RST_STREAM must cancel the stalled stream",
                               cancellationObserved.await(1, TimeUnit.SECONDS),
                               is(true));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return null;
            });
            ConnectionContext ctx = http2Context(mock(DataWriter.class), reader);
            HelidonSocket serverSocket = mock(HelidonSocket.class);
            when(ctx.serverSocket()).thenReturn(serverSocket);
            doAnswer(invocation -> {
                timeoutFired.countDown();
                return null;
            }).when(ctx).abortSocket();
            when(ctx.executor()).thenReturn(executor);
            PeerInfo peerInfo = mock(PeerInfo.class);
            when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
            when(ctx.remotePeer()).thenReturn(peerInfo);
            when(ctx.proxyProtocolData()).thenReturn(Optional.empty());

            Http2SubProtocolSelector selector = (subCtx,
                                                 prologue,
                                                 headers,
                                                 streamWriter,
                                                 streamId,
                                                 serverSettings,
                                                 clientSettings,
                                                 streamFlowControl,
                                                 currentStreamState,
                                                 router) -> {
                Http2SubProtocolSelector.SubProtocolHandler handler = new Http2SubProtocolSelector.SubProtocolHandler() {
                    private volatile Http2StreamState handlerState = currentStreamState;

                    @Override
                    public void init() {
                        FlowControl.Outbound outbound = mock(FlowControl.Outbound.class,
                                                             delegatesTo(streamFlowControl.outbound()));
                        doAnswer(invocation -> {
                            try {
                                streamFlowControl.outbound().blockTillUpdate();
                            } catch (Http2Exception failure) {
                                responseCancelled.countDown();
                                if (closeWhileWriterActive) {
                                    assertThat(releaseCancellation.await(5, TimeUnit.SECONDS), is(true));
                                    // Re-read after explicit connection closure while this invocation is still active.
                                    streamFlowControl.outbound().getRemainingWindowSize();
                                }
                                throw failure;
                            }
                            return null;
                        }).when(outbound).blockTillUpdate();
                        Thread responseWriter = Thread.ofPlatform().unstarted(() -> {
                            responseWriteStarted.countDown();
                            try {
                                streamWriter.writeData(new Http2FrameData(Http2FrameHeader.create(1,
                                                                                                  Http2FrameTypes.DATA,
                                                                                                  Http2Flag.DataFlags.create(0),
                                                                                                  streamId),
                                                                          BufferData.create(new byte[] {1})),
                                                       outbound);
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
                            } catch (InterruptedException e) {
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
                            if (!cancellationObserved.await(500, TimeUnit.MILLISECONDS)) {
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
                    // Cancellation is the event under test; expiry cannot race the bounded arrangement.
                    .flowControlTimeout(Duration.ofDays(1))
                    .build();
            Http2Connection connection = new Http2Connection(ctx, config, List.of(selector));

            assertThrows(CloseConnectionException.class,
                         () -> connection.handle(mock(Limit.class)));
            if (closeWhileWriterActive) {
                assertThat(responseWriteFinished.getCount(), is(1L));
                connection.close(true);
                // This test ran the connection reader on the calling thread; close interrupts that reader.
                assertThat(Thread.interrupted(), is(true));
                releaseCancellation.countDown();
            }
            assertThat(responseWriteFinished.await(1, TimeUnit.SECONDS), is(true));
            Thread responseWriter = responseWriterThread.get();
            assertThat(responseWriter, notNullValue());
            responseWriter.join(2000);
            assertThat(responseWriter.isAlive(), is(false));
            executor.shutdown();

            assertThat(executor.awaitTermination(1, TimeUnit.SECONDS), is(true));
            assertThat("cancellation was observed inside the native wait", responseCancelled.getCount(), is(0L));
            assertThat(responseFailure.get(), instanceOf(Http2Exception.class));
            assertThat(((Http2Exception) responseFailure.get()).code(), is(Http2ErrorCode.STREAM_CLOSED));
            if (closeWhileWriterActive) {
                assertThat(responseFailure.get().getMessage(), is("Connection is closed."));
            }
            assertThat("stream cancellation must not interrupt a connection writer", responseInterrupted.get(), is(false));
            // Joined teardown fences timeout callbacks; F03 core tests explicitly exercise post-close expiry.
            assertThat("cancellation and teardown must not abort the socket", timeoutFired.getCount(), is(1L));
            verify(ctx, never()).abortSocket();
            verify(serverSocket, never()).close();
        } finally {
            releaseCancellation.countDown();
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
            return mock(java.util.concurrent.Future.class);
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
                     () -> connection.handle(mock(io.helidon.common.concurrency.limits.Limit.class)));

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
                } catch (InterruptedException e) {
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
            } catch (InterruptedException e) {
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
            ListenerContext listenerContext = Http2TestFixtures.listenerContext();
            ContentEncodingContext contentEncodingContext = mock(ContentEncodingContext.class);
            when(contentEncodingContext.contentDecodingEnabled()).thenReturn(false);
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
    void connectionErrorWriteFailureSkipsPendingHttpStreamTask() throws InterruptedException {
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

        AtomicReference<Runnable> submitted = new AtomicReference<>();
        ExecutorService executor = mock(ExecutorService.class);
        doAnswer(invocation -> {
            Runnable runnable = invocation.getArgument(0);
            submitted.set(runnable);
            return mock(java.util.concurrent.Future.class);
        }).when(executor).submit(any(Runnable.class));

        DataReader reader = DataReader.create(input::poll);
        AtomicInteger writes = new AtomicInteger();
        DataWriter writer = mock(DataWriter.class);
        doAnswer(invocation -> {
            if (writes.incrementAndGet() == 3) {
                throw new UncheckedIOException(new SocketException("Broken pipe"));
            }
            return null;
        }).when(writer).writeNow(any(BufferData.class));
        Router router = mock(Router.class);
        HttpRouting routing = mock(HttpRouting.class);
        when(router.routing(eq(HttpRouting.class), any(HttpRouting.class))).thenReturn(routing);
        ConnectionContext ctx = http2Context(writer, reader);
        when(ctx.router()).thenReturn(router);
        when(ctx.executor()).thenReturn(executor);
        PeerInfo peerInfo = mock(PeerInfo.class);
        when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
        when(ctx.remotePeer()).thenReturn(peerInfo);
        when(ctx.proxyProtocolData()).thenReturn(Optional.empty());
        Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of());

        assertThrows(ServerConnectionException.class,
                     () -> connection.handle(mock(io.helidon.common.concurrency.limits.Limit.class)));

        assertThat(submitted.get(), notNullValue());
        submitted.get().run();

        verify(routing, never()).route(any(), any(), any());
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
        SocketWriter writer = smartFailingWriter(executor);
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

    private static void assertConnectionTeardownInterruptsApplicationWait(boolean protocolError) throws InterruptedException {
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
            }
            return null;
        }).when(writer).writeNow(any(BufferData.class));
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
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
            ListenerContext listenerContext = Http2TestFixtures.listenerContext();
            ContentEncodingContext contentEncodingContext = mock(ContentEncodingContext.class);
            when(contentEncodingContext.contentDecodingEnabled()).thenReturn(false);
            when(listenerContext.contentEncodingContext()).thenReturn(contentEncodingContext);
            when(listenerContext.config()).thenReturn(WebServer.builder().buildPrototype());
            when(listenerContext.mediaContext()).thenReturn(MediaContext.create());
            when(ctx.listenerContext()).thenReturn(listenerContext);
            doAnswer(invocation -> {
                handlerEntered.countDown();
                try {
                    applicationResult.get();
                } catch (InterruptedException e) {
                    handlerInterrupted.countDown();
                    Thread.currentThread().interrupt();
                }
                return null;
            }).when(routing).route(any(), any(), any());
            Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of());

            if (protocolError) {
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
        } finally {
            applicationResult.complete(null);
            executor.shutdownNow();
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

    private static void awaitTimeoutFence(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.isAlive() && System.nanoTime() < deadline) {
            boolean fence = false;
            boolean notificationWait = false;
            for (StackTraceElement frame : thread.getStackTrace()) {
                fence |= frame.getClassName().equals("io.helidon.http.http2.FlowControlWatchdog")
                        && frame.getMethodName().equals("awaitExpired");
                notificationWait |= frame.getClassName().equals(CountDownLatch.class.getName())
                        && frame.getMethodName().equals("await");
            }
            if (thread.getState() == Thread.State.WAITING && fence && notificationWait) {
                return;
            }
            // Polling only paces observation; the fence and notification-wait frames establish entry.
            Thread.sleep(1);
        }
        throw new AssertionError("Close did not enter the timeout callback fence: " + thread.getState());
    }

    private static boolean awaitNativeCreditWait(Thread thread, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (thread.isAlive() && System.nanoTime() < deadline) {
            StackTraceElement[] stack = thread.getStackTrace();
            if (thread.getState() == Thread.State.TIMED_WAITING
                    && Arrays.stream(stack).anyMatch(frame -> frame.getClassName()
                            .equals("io.helidon.http.http2.WindowSizeImpl$Outbound")
                            && frame.getMethodName().equals("blockTillUpdate"))
                    && Arrays.stream(stack).anyMatch(frame -> frame.getClassName()
                            .equals("java.util.concurrent.locks.AbstractQueuedSynchronizer$ConditionObject")
                            && frame.getMethodName().equals("awaitNanos"))) {
                return true;
            }
            // Polling only paces observation; the state and native condition stack establish readiness.
            Thread.sleep(1);
        }
        return false;
    }

    private static ConnectionContext http2Context(DataWriter writer) {
        return http2Context(writer, mock(DataReader.class));
    }

    private static ConnectionContext http2Context(DataWriter writer, DataReader reader) {
        ConnectionContext ctx = mock(ConnectionContext.class);
        ListenerContext listenerContext = Http2TestFixtures.listenerContext();
        when(ctx.router()).thenReturn(Router.empty());
        when(listenerContext.config()).thenReturn(ListenerConfig.builder().build());
        when(ctx.listenerContext()).thenReturn(listenerContext);
        when(ctx.dataWriter()).thenReturn(writer);
        when(ctx.dataReader()).thenReturn(reader);
        return ctx;
    }

    private static SocketWriter smartFailingWriter(ExecutorService executor) {
        HelidonSocket socket = mock(HelidonSocket.class);
        when(socket.socketId()).thenReturn("test");
        when(socket.childSocketId()).thenReturn("child");
        doThrow(new UncheckedIOException(new SocketException("Broken pipe")))
                .when(socket)
                .write(any(BufferData.class));
        return SocketWriter.create(executor, socket, 2, true);
    }

    private static byte[] frameBytes(Http2FrameData frameData) {
        return BufferData.create(frameData.header().write(), frameData.data()).readBytes();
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
            ListenerContext listenerContext = Http2TestFixtures.listenerContext();
            ContentEncodingContext encodingContext = mock(ContentEncodingContext.class);
            when(encodingContext.contentDecodingEnabled()).thenReturn(false);
            when(listenerContext.contentEncodingContext()).thenReturn(encodingContext);
            when(listenerContext.config()).thenReturn(WebServer.builder().buildPrototype());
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
