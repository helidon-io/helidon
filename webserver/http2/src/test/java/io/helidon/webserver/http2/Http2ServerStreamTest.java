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
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.NioSocket;
import io.helidon.common.socket.SocketWriter;
import io.helidon.common.socket.SocketWriterException;
import io.helidon.http.DirectHandler;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.HttpException;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.http2.ConnectionFlowControl;
import io.helidon.http.http2.FlowControl;
import io.helidon.http.http2.Http2ConnectionWriter;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2GoAway;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.http.http2.Http2StreamWriter;
import io.helidon.http.http2.Http2WindowUpdate;
import io.helidon.http.http2.WindowSize;
import io.helidon.http.media.MediaContext;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ListenerContext;
import io.helidon.webserver.Router;
import io.helidon.webserver.ServerConnectionException;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.DirectHandlers;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http2.spi.Http2SubProtocolSelector;
import io.helidon.webserver.http2.spi.SubProtocolResult;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.Answer;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Http2ServerStreamTest {
    private static final int STREAM_ID = 1;

    @Test
    @Timeout(10)
    void terminalDecoderClosePreservesRoutingFailure() {
        var closes = new AtomicInteger();
        var closeFailure = new IOException("filter close failed");
        var routingFailure = new CloseConnectionException("routing failed");
        HttpRouting routing = retainedDecoderRouting(closes, closeFailure, response -> {
            response.send();
            throw routingFailure;
        });
        Http2ServerStream stream = retainedDecoderStream(routing);

        // run handles CloseConnectionException; a replacement UncheckedIOException would escape instead.
        stream.run();

        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
        assertThat(closes.get(), is(1));
        assertThat(routingFailure.getSuppressed().length, is(1));
        assertThat(routingFailure.getSuppressed()[0].getCause(), sameInstance(closeFailure));
    }

    @Test
    @Timeout(10)
    void terminalDecoderClosePreservesRoutingError() {
        var closes = new AtomicInteger();
        var closeFailure = new IOException("filter close failed");
        var routingFailure = new AssertionError("routing failed");
        HttpRouting routing = retainedDecoderRouting(closes, closeFailure, response -> {
            response.send();
            throw routingFailure;
        });
        Http2ServerStream stream = retainedDecoderStream(routing);

        assertThat(assertThrows(AssertionError.class, stream::run), sameInstance(routingFailure));
        assertThat(closes.get(), is(1));
        assertThat(routingFailure.getSuppressed().length, is(1));
        assertThat(routingFailure.getSuppressed()[0].getCause(), sameInstance(closeFailure));
    }

    @Test
    @Timeout(10)
    void terminalDecoderClosePreservesErrorHandlerFailure() {
        var closes = new AtomicInteger();
        var handlerCalls = new AtomicInteger();
        var closeFailure = new IOException("filter close failed");
        var handlerFailure = new UncheckedIOException(new IOException("error handler failed"));
        HttpRouting routing = retainedDecoderRouting(closes, closeFailure, response -> {
            throw new HttpException("routing failed", Status.BAD_REQUEST_400, false);
        });
        Http2ServerStream stream = retainedDecoderStream(routing);
        DirectHandlers handlers = DirectHandlers.builder()
                .addHandler(DirectHandler.EventType.OTHER, (request, event, status, headers, message) -> {
                    handlerCalls.incrementAndGet();
                    stream.closeFromConnection();
                    throw handlerFailure;
                })
                .build();
        when(stream.connectionContext().listenerContext().directHandlers()).thenReturn(handlers);

        // Exercises handleHttpException -> handleRequestException from handle's catch block.
        assertThat(assertThrows(UncheckedIOException.class, stream::run), sameInstance(handlerFailure));
        assertThat(handlerCalls.get(), is(1));
        assertThat(closes.get(), is(1));
        assertThat(handlerFailure.getSuppressed().length, is(1));
        assertThat(handlerFailure.getSuppressed()[0].getCause(), sameInstance(closeFailure));
    }

    @Test
    @Timeout(10)
    void terminalDecoderCloseFailureWithoutPrimaryEscapes() {
        var closes = new AtomicInteger();
        var closeFailure = new IOException("filter close failed");
        HttpRouting routing = retainedDecoderRouting(closes, closeFailure, Http2ServerResponse::send);
        Http2ServerStream stream = retainedDecoderStream(routing);

        UncheckedIOException failure = assertThrows(UncheckedIOException.class, stream::run);
        assertThat(failure.getCause(), sameInstance(closeFailure));
        assertThat(closes.get(), is(1));
    }

    @Test
    @Timeout(20)
    void localResetWaitsForCreditPublicationAndLaterDataReturnsOnlyConnectionCredit() throws Exception {
        CountDownLatch publishing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch resetting = new CountDownLatch(1);
        AtomicReference<Thread> resetThread = new AtomicReference<>();
        Queue<String> events = new ConcurrentLinkedQueue<>();
        Http2InboundFlowControl inbound = new Http2InboundFlowControl((streamId, connectionUpdate, streamUpdate) -> {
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
        Http2ServerStream stream = httpStream(connection, writer, config, inbound);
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
    void testSubProtocolClosedWhenStreamExits() {
        var handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        when(handler.streamState()).thenReturn(Http2StreamState.CLOSED);
        var stream = stream(handler);
        stream.headers(headers(), false);

        stream.run();
        stream.closeFromConnection();

        verify(handler).close();
    }

    @Test
    void testConnectionCloseDuringSubProtocolInitDoesNotReopenStream() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        when(handler.streamState()).thenReturn(Http2StreamState.OPEN);
        doAnswer(invocation -> {
            entered.countDown();
            awaitIgnoringInterrupts(release);
            return null;
        }).when(handler).init();
        var stream = stream(handler);
        stream.headers(headers(), false);
        var failure = new AtomicReference<Throwable>();
        var thread = Thread.ofVirtual().uncaughtExceptionHandler((t, e) -> failure.set(e)).start(stream);
        try {
            assertThat("handler initialization started", entered.await(5, TimeUnit.SECONDS), is(true));
            stream.closeFromConnection();
            verify(handler).close();
            release.countDown();
            thread.join(5_000);

            assertThat("stream stopped", thread.isAlive(), is(false));
            assertThat(failure.get(), nullValue());
            assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
            verify(handler, times(1)).close();
        } finally {
            release.countDown();
            thread.interrupt();
            thread.join(5_000);
        }
    }

    @Test
    void testConnectionCloseDuringSubProtocolSelectionClosesWithoutInit() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        Http2SubProtocolSelector selector = (context, prologue, headers, writer, streamId, serverSettings,
                                             clientSettings, flowControl, streamState, router) -> {
            entered.countDown();
            awaitIgnoringInterrupts(release);
            return new SubProtocolResult(true, handler);
        };
        var stream = stream(selector, noOpWriter());
        stream.headers(headers(), false);
        var failure = new AtomicReference<Throwable>();
        var thread = Thread.ofVirtual().uncaughtExceptionHandler((t, e) -> failure.set(e)).start(stream);
        try {
            assertThat("handler selection started", entered.await(5, TimeUnit.SECONDS), is(true));
            stream.closeFromConnection();
            release.countDown();
            thread.join(5_000);

            assertThat("stream stopped", thread.isAlive(), is(false));
            assertThat(failure.get(), nullValue());
            assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
            verify(handler, never()).init();
            verify(handler).close();
        } finally {
            release.countDown();
            thread.interrupt();
            thread.join(5_000);
        }
    }

    @Test
    void testFailingSubProtocolCloseDoesNotPreventTransportCleanup() throws Exception {
        var entered = new CountDownLatch(1);
        var handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        when(handler.streamState()).thenReturn(Http2StreamState.OPEN);
        doAnswer(invocation -> {
            entered.countDown();
            return null;
        }).when(handler).init();
        doThrow(new IllegalStateException("test cleanup failure")).when(handler).close();
        var stream = stream(handler);
        stream.headers(headers(), false);
        var failure = new AtomicReference<Throwable>();
        var thread = Thread.ofVirtual().uncaughtExceptionHandler((t, e) -> failure.set(e)).start(stream);
        try {
            assertThat("handler initialization started", entered.await(5, TimeUnit.SECONDS), is(true));
            stream.closeFromConnection();
            thread.join(5_000);

            assertThat("stream stopped", thread.isAlive(), is(false));
            assertThat(failure.get(), nullValue());
            assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
            assertThat(stream.isRunning(), is(false));
            verify(handler).close();
        } finally {
            thread.interrupt();
            thread.join(5_000);
        }
    }

    @Test
    void testClosedSubProtocolInitCreditsQueuedData() {
        ClosingHandler handler = new ClosingHandler();
        List<WindowCredit> updates = new ArrayList<>();
        ConnectionFlowControl connection = smallWindowConnection(updates);
        Http2ServerStream stream = stream(handler,
                                          noOpWriter(),
                                          mock(Http2ServerStream.LocallyResetStreamTracker.class),
                                          ignored -> { },
                                          connection,
                                          Http2Config.builder().initialWindowSize(8).build());
        byte[] payload = new byte[] {1, 2, 3, 4, 5};
        Http2FrameHeader header = dataHeader(payload.length, 0);
        FlowControl.Inbound flowControl = stream.flowControl().inbound();
        int initialWindowSize = flowControl.getRemainingWindowSize();

        stream.headers(headers(), false);
        flowControl.decrementWindowSize(payload.length);
        stream.data(header, BufferData.create(payload), false);
        stream.run();

        assertThat(handler.dataCalls(), is(0));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
        assertThat("the closed stream cannot use more receive credit",
                   flowControl.getRemainingWindowSize(), is(initialWindowSize - payload.length));
        assertThat("a closed subprotocol must return shared credit without reopening stream credit",
                   updates, contains(new WindowCredit(0, payload.length)));
        assertSmallConnectionWindowRestored(connection);
    }

    @Test
    void testClosedSubProtocolInitCreditsBlockedProducerData() throws InterruptedException {
        ClosingHandler handler = new ClosingHandler();
        Http2ServerStream.LocallyResetStreamTracker resetStreams =
                mock(Http2ServerStream.LocallyResetStreamTracker.class);
        Http2ServerStream stream = stream(handler, resetStreams);
        FlowControl.Inbound flowControl = stream.flowControl().inbound();
        int initialWindowSize = flowControl.getRemainingWindowSize();
        byte[] payload = new byte[] {1};

        stream.headers(headers(), false);
        for (int i = 0; i < 32; i++) {
            flowControl.decrementWindowSize(payload.length);
            stream.data(dataHeader(payload.length, 0), BufferData.create(payload), false);
        }

        CountDownLatch producerStarted = new CountDownLatch(1);
        AtomicReference<Throwable> producerFailure = new AtomicReference<>();
        Thread blockedProducer = Thread.ofPlatform().start(() -> {
            try {
                flowControl.decrementWindowSize(payload.length);
                producerStarted.countDown();
                stream.data(dataHeader(payload.length, Http2Flag.END_OF_STREAM), BufferData.create(payload), true);
            } catch (Throwable t) {
                producerFailure.set(t);
            }
        });
        try {
            assertThat(producerStarted.await(10, TimeUnit.SECONDS), is(true));
            assertThat(awaitWaiting(blockedProducer), is(true));

            stream.run();
            blockedProducer.join(10_000);

            assertThat(blockedProducer.isAlive(), is(false));
            assertThat(producerFailure.get(), nullValue());
            assertThat(handler.dataCalls(), is(0));
            assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
            assertThat(flowControl.getRemainingWindowSize(), is(initialWindowSize));
            verify(resetStreams).remoteComplete(STREAM_ID);
        } finally {
            blockedProducer.interrupt();
            blockedProducer.join(10_000);
        }
    }

    @Test
    void testActiveSubProtocolDataCreditsWindow() {
        ActiveHandler handler = new ActiveHandler();
        Http2ServerStream stream = stream(handler);
        byte[] payload = new byte[] {1, 2, 3, 4, 5};
        Http2FrameHeader header = dataHeader(payload.length, 0);
        FlowControl.Inbound flowControl = stream.flowControl().inbound();
        int initialWindowSize = flowControl.getRemainingWindowSize();

        stream.headers(headers(), false);
        flowControl.decrementWindowSize(payload.length);
        stream.data(header, BufferData.create(payload), false);
        stream.run();

        assertThat(handler.dataCalls(), is(1));
        assertThat(handler.dataLength(), is(payload.length));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
        assertThat(flowControl.getRemainingWindowSize(), is(initialWindowSize));
    }

    @Test
    @Timeout(15)
    void connectionClosureDuringSubProtocolInitDoesNotReopenStream() throws InterruptedException {
        assertConnectionClosureDuringSubProtocolCallback(false);
    }

    @Test
    @Timeout(15)
    void connectionClosureDuringSubProtocolDataDoesNotReopenStream() throws InterruptedException {
        assertConnectionClosureDuringSubProtocolCallback(true);
    }

    @Test
    @Timeout(15)
    void connectionTeardownInterruptsStreamCreditPublication() throws InterruptedException {
        CountDownLatch creditStarted = new CountDownLatch(1);
        CountDownLatch creditInterrupted = new CountDownLatch(1);
        CountDownLatch releaseCredit = new CountDownLatch(1);
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((streamId, update) -> {
            if (streamId == 0) {
                creditStarted.countDown();
                try {
                    releaseCredit.await();
                } catch (InterruptedException e) {
                    creditInterrupted.countDown();
                    Thread.currentThread().interrupt();
                }
            }
        }).initialWindowSize(8).build();
        Http2ServerStream stream = stream(new ActiveHandler(),
                                          noOpWriter(),
                                          mock(Http2ServerStream.LocallyResetStreamTracker.class),
                                          ignored -> { },
                                          connection,
                                          Http2Config.builder().initialWindowSize(8).build());
        stream.headers(headers(), false);
        stream.flowControl().inbound().decrementWindowSize(1);
        stream.data(dataHeader(1, 0), BufferData.create(new byte[] {1}), false);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = Thread.ofVirtual().unstarted(() -> {
            try {
                stream.run();
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        });
        Thread closer = Thread.ofVirtual().unstarted(() -> {
            try {
                stream.closeFromConnection();
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        });
        try {
            worker.start();
            assertThat("the request must be publishing credit while holding its inbound lock",
                       creditStarted.await(5, TimeUnit.SECONDS), is(true));
            closer.start();
            assertThat("teardown must interrupt the request before waiting for its inbound lock",
                       creditInterrupted.await(2, TimeUnit.SECONDS), is(true));
            closer.join(2000);
            worker.join(2000);
            assertAll(
                    () -> assertThat(closer.isAlive(), is(false)),
                    () -> assertThat(worker.isAlive(), is(false)),
                    () -> assertThat(failure.get(), nullValue()),
                    () -> assertThat(stream.streamState(), is(Http2StreamState.CLOSED))
            );
        } finally {
            releaseCredit.countDown();
            worker.interrupt();
            closer.interrupt();
            worker.join(5000);
            closer.join(5000);
            assertAll(
                    () -> assertThat(worker.isAlive(), is(false)),
                    () -> assertThat(closer.isAlive(), is(false))
            );
        }
    }

    @Test
    @Timeout(20)
    void peerResetWaitsForAlreadyStartedStreamCreditPublication() throws InterruptedException {
        List<WindowCredit> updates = new CopyOnWriteArrayList<>();
        CountDownLatch creditStarted = new CountDownLatch(1);
        CountDownLatch releaseCredit = new CountDownLatch(1);
        CountDownLatch resetFinished = new CountDownLatch(1);
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((streamId, update) -> {
            updates.add(new WindowCredit(streamId, update.windowSizeIncrement()));
            if (streamId == 0) {
                creditStarted.countDown();
                try {
                    assertThat("credit publication must be released", releaseCredit.await(5, TimeUnit.SECONDS), is(true));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Interrupted while publishing credit", e);
                }
            }
        }).initialWindowSize(8).build();
        Http2ServerStream stream = stream(new ActiveHandler(),
                                          noOpWriter(),
                                          mock(Http2ServerStream.LocallyResetStreamTracker.class),
                                          ignored -> { },
                                          connection,
                                          Http2Config.builder().initialWindowSize(8).build());
        stream.headers(headers(), false);
        stream.flowControl().inbound().decrementWindowSize(1);
        stream.data(dataHeader(1, 0), BufferData.create(new byte[] {1}), false);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        AtomicReference<Throwable> resetFailure = new AtomicReference<>();
        Thread worker = Thread.ofPlatform().unstarted(() -> {
            try {
                stream.run();
            } catch (Throwable t) {
                workerFailure.set(t);
            }
        });
        Thread reset = Thread.ofPlatform().unstarted(() -> {
            try {
                stream.rstStream(new Http2RstStream(Http2ErrorCode.CANCEL));
            } catch (Throwable t) {
                resetFailure.set(t);
            } finally {
                resetFinished.countDown();
            }
        });
        try {
            worker.start();
            assertThat("the consumer started returning credit", creditStarted.await(5, TimeUnit.SECONDS), is(true));
            reset.start();
            assertThat("reset must serialize with the in-progress credit operation", awaitWaiting(reset), is(true));
            assertThat(resetFinished.getCount(), is(1L));
            assertThat(updates, contains(new WindowCredit(0, 1)));
        } finally {
            releaseCredit.countDown();
            worker.join(5000);
            reset.join(5000);
            worker.interrupt();
            reset.interrupt();
            worker.join(5000);
            reset.join(5000);
        }
        assertAll(
                () -> assertThat(worker.isAlive(), is(false)),
                () -> assertThat(reset.isAlive(), is(false)),
                () -> assertThat(workerFailure.get(), nullValue()),
                () -> assertThat(resetFailure.get(), nullValue()),
                () -> assertThat(stream.streamState(), is(Http2StreamState.CLOSED)),
                () -> assertThat(updates, contains(new WindowCredit(0, 1), new WindowCredit(STREAM_ID, 1)))
        );
        assertSmallConnectionWindowRestored(connection);
    }

    @Test
    @Timeout(10)
    void consumingFinalDataReturnsOnlyConnectionCreditWhenProducerStateLags() {
        byte[] payload = new byte[] {1, 2, 3, 4, 5};
        List<WindowCredit> updates = new ArrayList<>();
        ConnectionFlowControl connection = smallWindowConnection(updates);
        Http2StreamWriter writer = mock(Http2StreamWriter.class);
        Http2ServerStream stream = consumingStream(connection, writer, consumingRouting(payload));
        stream.headers(headers(payload.length), false);
        stream.flowControl().inbound().decrementWindowSize(payload.length);
        // Model publication of END_STREAM DATA before the producer applies its stream-state transition.
        stream.data(dataHeader(payload.length, Http2Flag.END_OF_STREAM), BufferData.create(payload), false);
        assertThat(stream.streamState(), is(Http2StreamState.OPEN));

        stream.run();

        assertThat("the peer cannot use further stream credit after END_STREAM",
                   updates, contains(new WindowCredit(0, payload.length)));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
        assertSmallConnectionWindowRestored(connection);
        verify(writer, never()).write(any(Http2FrameData.class));
    }

    @Test
    @Timeout(10)
    void consumingQueuedDataAfterRemoteEndReturnsOnlyConnectionCredit() {
        byte[] payload = new byte[] {1, 2, 3, 4, 5};
        List<WindowCredit> updates = new ArrayList<>();
        ConnectionFlowControl connection = smallWindowConnection(updates);
        Http2StreamWriter writer = mock(Http2StreamWriter.class);
        Http2ServerStream stream = consumingStream(connection, writer, consumingRouting(payload));
        stream.headers(headers(payload.length), false);
        stream.flowControl().inbound().decrementWindowSize(payload.length);
        stream.data(dataHeader(payload.length, 0), BufferData.create(payload), false);
        stream.closeFromRemote();
        assertThat(stream.streamState(), is(Http2StreamState.HALF_CLOSED_REMOTE));

        stream.run();

        assertThat("queued DATA needs only connection credit once the remote side is complete",
                   updates, contains(new WindowCredit(0, payload.length)));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
        assertSmallConnectionWindowRestored(connection);
        verify(writer, never()).write(any(Http2FrameData.class));
    }

    @Test
    @Timeout(15)
    void consumingLiveThenFinalDataReturnsStreamCreditOnlyWhileUploadIsOpen() throws InterruptedException {
        byte[] firstPayload = new byte[] {1, 2, 3};
        byte[] finalPayload = new byte[] {4, 5};
        CountDownLatch firstConsumed = new CountDownLatch(1);
        CountDownLatch consumeFinal = new CountDownLatch(1);
        HttpRouting routing = mock(HttpRouting.class);
        doAnswer(invocation -> {
            Http2ServerRequest request = invocation.getArgument(1);
            try (InputStream input = request.content().inputStream()) {
                assertThat(input.readNBytes(firstPayload.length), is(firstPayload));
                firstConsumed.countDown();
                assertThat("the producer must publish the final DATA before consumption resumes",
                           consumeFinal.await(5, TimeUnit.SECONDS), is(true));
                assertThat(input.readAllBytes(), is(finalPayload));
            }
            invocation.<Http2ServerResponse>getArgument(2).send();
            return null;
        }).when(routing).route(any(), any(), any());
        List<WindowCredit> updates = new ArrayList<>();
        ConnectionFlowControl connection = smallWindowConnection(updates);
        Http2StreamWriter writer = mock(Http2StreamWriter.class);
        Http2ServerStream stream = consumingStream(connection, writer, routing);
        stream.headers(headers(firstPayload.length + finalPayload.length), false);
        stream.flowControl().inbound().decrementWindowSize(firstPayload.length);
        stream.data(dataHeader(firstPayload.length, 0), BufferData.create(firstPayload), false);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        Thread worker = Thread.ofVirtual().start(() -> {
            try {
                stream.run();
            } catch (Throwable t) {
                workerFailure.set(t);
            }
        });
        try {
            assertThat("the live DATA must be consumed before the peer ends its upload",
                       firstConsumed.await(5, TimeUnit.SECONDS), is(true));
            assertThat(stream.streamState(), is(Http2StreamState.OPEN));
            assertThat("an unfinished upload still requires both connection and stream updates",
                       updates, contains(new WindowCredit(0, firstPayload.length), new WindowCredit(STREAM_ID, firstPayload.length)));
            assertSmallConnectionWindowRestored(connection);

            stream.flowControl().inbound().decrementWindowSize(finalPayload.length);
            stream.data(dataHeader(finalPayload.length, Http2Flag.END_OF_STREAM), BufferData.create(finalPayload), true);
            consumeFinal.countDown();
            worker.join(5000);

            assertAll(
                    () -> assertThat("the fully consumed request task must complete", worker.isAlive(), is(false)),
                    () -> assertThat(workerFailure.get(), nullValue()),
                    () -> assertThat(stream.streamState(), is(Http2StreamState.CLOSED)),
                    () -> assertThat("final DATA must restore only shared connection credit",
                                     updates, contains(new WindowCredit(0, firstPayload.length),
                                                       new WindowCredit(STREAM_ID, firstPayload.length),
                                                       new WindowCredit(0, finalPayload.length)))
            );
            assertSmallConnectionWindowRestored(connection);
            verify(writer, never()).write(any(Http2FrameData.class));
        } finally {
            consumeFinal.countDown();
            worker.interrupt();
            worker.join(5000);
            assertThat("the request task must terminate", worker.isAlive(), is(false));
        }
    }

    @Test
    void testRstStreamCreditsQueuedData() {
        ClosingHandler handler = new ClosingHandler();
        Http2ServerStream stream = stream(handler);
        FlowControl.Inbound flowControl = stream.flowControl().inbound();
        int initialWindowSize = flowControl.getRemainingWindowSize();
        byte[] payload = new byte[] {1};

        stream.headers(headers(), false);
        for (int i = 0; i < 32; i++) {
            flowControl.decrementWindowSize(payload.length);
            stream.data(dataHeader(payload.length, 0), BufferData.create(payload), false);
        }

        stream.rstStream(new Http2RstStream(Http2ErrorCode.CANCEL));

        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
        assertThat(flowControl.getRemainingWindowSize(), is(initialWindowSize));
    }

    @Test
    @Timeout(15)
    void peerResetPreservesAnInProgressSocketWrite() throws IOException, InterruptedException {
        assertStreamTerminationDuringSocketWrite(true);
    }

    @Test
    @Timeout(15)
    void connectionFinishInterruptsAnInProgressSocketWrite() throws IOException, InterruptedException {
        assertStreamTerminationDuringSocketWrite(false);
    }

    @Test
    void responseDataWrapsOrdinaryIoFailure() {
        UncheckedIOException writeFailure = new UncheckedIOException(new IOException("Transport write failed"));
        Http2StreamWriter writer = mock(Http2StreamWriter.class);
        when(writer.writeHeaders(any(Http2Headers.class), anyInt(), any(Http2Flag.HeaderFlags.class),
                                 any(Http2FrameData.class), any(FlowControl.Outbound.class))).thenThrow(writeFailure);
        Http2ServerStream stream = stream(new ClosingHandler(), writer);
        Http2Headers responseHeaders = Http2Headers.create(WritableHeaders.create()).status(Status.OK_200);

        ServerConnectionException exception = assertThrows(ServerConnectionException.class,
                () -> stream.writeHeadersWithData(responseHeaders, 1, BufferData.create(new byte[] {1}), true));

        assertThat(exception.getClass(), sameInstance(ServerConnectionException.class));
        assertThat(exception.getCause(), sameInstance(writeFailure));
    }

    @Test
    void invalidContentLengthResetWrapsSocketWriterException() {
        SocketWriterException writeFailure = new SocketWriterException();
        Http2ServerStream stream = stream(new ClosingHandler(), failingWriter(writeFailure));
        WritableHeaders<?> headers = WritableHeaders.create();
        headers.add(HeaderNames.CONTENT_LENGTH, 2);
        stream.headers(Http2Headers.create(headers), false);
        BufferData payload = BufferData.create("frank");
        Http2FrameHeader header = dataHeader(payload.available(), Http2Flag.END_OF_STREAM);

        ServerConnectionException exception = assertThrows(ServerConnectionException.class,
                                                           () -> stream.data(header, payload, true));

        assertThat(exception.getCause(), sameInstance(writeFailure));
    }

    @Test
    void invalidWindowUpdateResetWrapsSocketWriterException() {
        SocketWriterException writeFailure = new SocketWriterException();
        Http2ServerStream stream = stream(new ClosingHandler(), failingWriter(writeFailure));
        stream.headers(headers(), false);

        ServerConnectionException exception = assertThrows(ServerConnectionException.class,
                                                           () -> stream.windowUpdate(new Http2WindowUpdate(0)));

        assertThat(exception.getCause(), sameInstance(writeFailure));
    }

    @Test
    void oversizedFinalDataCompletesResetTracking() {
        assertFinalContentLengthFailureCompletesResetTracking(1, 2);
    }

    @Test
    void undersizedFinalDataCompletesResetTracking() {
        assertFinalContentLengthFailureCompletesResetTracking(2, 1);
    }

    @Test
    void invalidWindowUpdateFinishesStreamBeforeResetWrite() {
        CountDownLatch streamFinished = new CountDownLatch(1);
        AtomicReference<Http2FrameData> resetFrame = new AtomicReference<>();
        Http2ServerStream stream = stream(new ActiveHandler(), resetWriter(streamFinished, resetFrame),
                                         ignored -> streamFinished.countDown());
        stream.headers(headers(), false);

        stream.windowUpdate(new Http2WindowUpdate(0));

        assertServerReset(stream, streamFinished, resetFrame);
    }

    @Test
    void windowUpdatePreservesNegativeWindowAfterSettingsShrink() {
        Http2StreamWriter writer = mock(Http2StreamWriter.class);
        Http2ServerStream stream = stream(new ActiveHandler(), writer);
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
        CountDownLatch streamFinished = new CountDownLatch(1);
        AtomicReference<Http2FrameData> resetFrame = new AtomicReference<>();
        Http2ServerStream stream = stream(new ActiveHandler(), resetWriter(streamFinished, resetFrame),
                                         ignored -> streamFinished.countDown());
        stream.headers(headers(), false);

        stream.windowUpdate(new Http2WindowUpdate(WindowSize.MAX_WIN_SIZE));

        assertServerReset(stream, streamFinished, resetFrame);
        assertThat(Http2RstStream.create(resetFrame.get().data()).errorCode(), is(Http2ErrorCode.FLOW_CONTROL));
    }

    @Test
    void invalidContentLengthFinishesStreamBeforeResetWrite() {
        CountDownLatch streamFinished = new CountDownLatch(1);
        AtomicReference<Http2FrameData> resetFrame = new AtomicReference<>();
        Http2ServerStream stream = stream(new ActiveHandler(), resetWriter(streamFinished, resetFrame),
                                         ignored -> streamFinished.countDown());
        stream.headers(headers(1), false);
        FlowControl.Inbound inbound = stream.flowControl().inbound();
        inbound.decrementWindowSize(2);

        stream.data(dataHeader(2, 0), BufferData.create(new byte[] {1, 2}), false);

        assertServerReset(stream, streamFinished, resetFrame);
    }

    @Test
    void invalidContentLengthResetReturnsConnectionCreditOnly() {
        List<Integer> windowUpdates = new ArrayList<>();
        ConnectionFlowControl connectionFlowControl = ConnectionFlowControl
                .serverBuilder((streamId, update) -> windowUpdates.add(streamId))
                .initialWindowSize(8)
                .build();
        Http2StreamWriter writer = mock(Http2StreamWriter.class);
        Http2Config http2Config = Http2Config.builder()
                .initialWindowSize(8)
                .build();
        Http2ServerStream stream = httpStream(connectionFlowControl, writer, http2Config);
        byte[] payload = new byte[] {1, 2};

        stream.headers(headers(1), false);
        FlowControl.Inbound inbound = stream.flowControl().inbound();
        int initialWindowSize = inbound.getRemainingWindowSize();
        inbound.decrementWindowSize(payload.length);

        stream.data(dataHeader(payload.length, 0), BufferData.create(payload), false);

        FlowControl.Inbound probe = connectionFlowControl
                .createStreamFlowControl(3, initialWindowSize, WindowSize.DEFAULT_MAX_FRAME_SIZE)
                .inbound();
        assertAll(
                () -> assertThat(stream.streamState(), is(Http2StreamState.CLOSED)),
                () -> assertThat(probe.getRemainingWindowSize(), is(initialWindowSize)),
                () -> assertThat(windowUpdates, contains(0))
        );
        verify(writer).write(any(Http2FrameData.class));
    }

    @Test
    void closeConnectionFailureResetCreditsQueuedDataAndPublishesLocalReset() {
        ConnectionFlowControl connectionFlowControl = ConnectionFlowControl.serverBuilder((streamId, update) -> { }).build();
        CountDownLatch streamFinished = new CountDownLatch(1);
        AtomicReference<Http2FrameData> resetFrame = new AtomicReference<>();
        Http2ServerStream.LocallyResetStreamTracker locallyResetStreams =
                mock(Http2ServerStream.LocallyResetStreamTracker.class);
        Http2ServerStream stream = stream(new CloseConnectionHandler(),
                                         resetWriter(streamFinished, resetFrame),
                                         locallyResetStreams,
                                         ignored -> streamFinished.countDown(),
                                         connectionFlowControl);
        byte[] payload = new byte[] {1, 2, 3, 4, 5};

        stream.headers(headers(), false);
        FlowControl.Inbound inbound = stream.flowControl().inbound();
        int initialWindowSize = inbound.getRemainingWindowSize();
        inbound.decrementWindowSize(payload.length);
        stream.data(dataHeader(payload.length, 0), BufferData.create(payload), false);

        stream.run();

        FlowControl.Inbound probe = connectionFlowControl
                .createStreamFlowControl(3, initialWindowSize, WindowSize.DEFAULT_MAX_FRAME_SIZE)
                .inbound();
        assertAll(
                () -> verify(locallyResetStreams).add(STREAM_ID),
                () -> assertThat(probe.getRemainingWindowSize(), is(initialWindowSize))
        );
        assertServerReset(stream, streamFinished, resetFrame);
    }

    @Test
    void peerResetCancelsWorkerBeforeReturningInboundCredit() throws InterruptedException {
        CountDownLatch handlerStarted = new CountDownLatch(1);
        CountDownLatch workerFinished = new CountDownLatch(1);
        CountDownLatch windowUpdateStarted = new CountDownLatch(1);
        CountDownLatch releaseWindowUpdate = new CountDownLatch(1);
        AtomicReference<FlowControl.Outbound> outboundRef = new AtomicReference<>();
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        AtomicReference<Throwable> resetFailure = new AtomicReference<>();

        ConnectionContext ctx = mock(ConnectionContext.class);
        when(ctx.router()).thenReturn(Router.empty());
        when(ctx.socketId()).thenReturn("socket");
        when(ctx.childSocketId()).thenReturn("child");
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        ConnectionFlowControl flowControl = ConnectionFlowControl.serverBuilder((streamId, update) -> {
            windowUpdateStarted.countDown();
            try {
                releaseWindowUpdate.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while returning inbound credit", e);
            }
        })
                .initialWindowSize(8)
                .blockTimeout(Duration.ofSeconds(10))
                .build();
        flowControl.resetInitialWindowSize(0);
        Http2SubProtocolSelector.SubProtocolHandler handler = new Http2SubProtocolSelector.SubProtocolHandler() {
            @Override
            public void init() {
                handlerStarted.countDown();
                outboundRef.get().blockTillUpdate();
            }

            @Override
            public Http2StreamState streamState() {
                return Http2StreamState.OPEN;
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
        Http2ServerStream stream = new Http2ServerStream(ctx,
                                                        streams,
                                                        mock(Http2ServerStream.LocallyResetStreamTracker.class),
                                                        ignored -> { },
                                                        mock(HttpRouting.class),
                                                        Http2Config.create(),
                                                        List.of(selector),
                                                        STREAM_ID,
                                                        Http2Settings.create(),
                                                        Http2Settings.create(),
                                                        noOpWriter(),
                                                        flowControl,
                                                        new Http2InboundFlowControl((streamId, connectionUpdate, streamUpdate) -> { },
                                                                                    failure -> { }),
                                                        mock(Http2ConnectionChecks.class));
        outboundRef.set(stream.flowControl().outbound());
        stream.headers(headers(), false);
        FlowControl.Inbound inbound = stream.flowControl().inbound();
        int initialWindowSize = inbound.getRemainingWindowSize();
        inbound.decrementWindowSize(1);
        stream.data(dataHeader(1, 0), BufferData.create(new byte[] {1}), false);

        Thread worker = Thread.ofPlatform().start(() -> {
            try {
                stream.run();
            } catch (Throwable t) {
                workerFailure.set(t);
            } finally {
                workerFinished.countDown();
            }
        });
        Thread reset = null;
        try {
            assertThat(handlerStarted.await(1, TimeUnit.SECONDS), is(true));
            reset = Thread.ofPlatform().start(() -> {
                try {
                    stream.rstStream(new Http2RstStream(Http2ErrorCode.CANCEL));
                } catch (Throwable t) {
                    resetFailure.set(t);
                }
            });
            assertThat("returned credit reached the blocked writer",
                       windowUpdateStarted.await(1, TimeUnit.SECONDS), is(true));
            assertThat("worker must finish before inbound-credit write completes",
                       workerFinished.await(1, TimeUnit.SECONDS),
                       is(true));
        } finally {
            releaseWindowUpdate.countDown();
            worker.interrupt();
            worker.join(2000);
            if (reset != null) {
                reset.join(2000);
                if (reset.isAlive()) {
                    reset.interrupt();
                    reset.join(2000);
                }
            }
        }

        assertThat(worker.isAlive(), is(false));
        assertThat(reset.isAlive(), is(false));
        assertAll(
                () -> assertThat(stream.streamState(), is(Http2StreamState.CLOSED)),
                () -> assertThat(inbound.getRemainingWindowSize(), is(initialWindowSize)),
                () -> assertThat(workerFailure.get(), is(nullValue())),
                () -> assertThat(resetFailure.get(), is(nullValue()))
        );
    }

    @Test
    @Timeout(15)
    void completedResponseCreditsQueuedAndLaterRequestData() {
        ConnectionFlowControl connectionFlowControl = ConnectionFlowControl
                .serverBuilder((ignoredStreamId, ignoredUpdate) -> { })
                .build();
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        Http2StreamWriter writer = mock(Http2StreamWriter.class);
        Http2ServerStream stream = earlyResponseStream(connectionFlowControl, writer, streams);
        FlowControl.Inbound inbound = stream.flowControl().inbound();
        int initialWindowSize = inbound.getRemainingWindowSize();
        byte[] payload = new byte[] {1};

        stream.headers(headers(97), false);
        for (int i = 0; i < 32; i++) {
            inbound.decrementWindowSize(payload.length);
            stream.data(dataHeader(payload.length, 0), BufferData.create(payload), false);
        }

        stream.run();

        assertAll(
                () -> assertThat(stream.streamState(), is(Http2StreamState.HALF_CLOSED_LOCAL)),
                () -> assertThat(streams.isActive(STREAM_ID), is(true)),
                () -> assertThat(inbound.getRemainingWindowSize(), is(initialWindowSize))
        );
        for (int i = 0; i < 64; i++) {
            inbound.decrementWindowSize(payload.length);
            stream.data(dataHeader(payload.length, 0), BufferData.create(payload), false);
        }

        FlowControl.Inbound probe = connectionFlowControl
                .createStreamFlowControl(3, initialWindowSize, WindowSize.DEFAULT_MAX_FRAME_SIZE)
                .inbound();
        assertAll(
                () -> assertThat(stream.streamState(), is(Http2StreamState.HALF_CLOSED_LOCAL)),
                () -> assertThat(streams.isActive(STREAM_ID), is(true)),
                () -> assertThat(inbound.getRemainingWindowSize(), is(initialWindowSize)),
                () -> assertThat(probe.getRemainingWindowSize(), is(initialWindowSize))
        );

        inbound.decrementWindowSize(payload.length);
        stream.data(dataHeader(payload.length, Http2Flag.END_OF_STREAM), BufferData.create(payload), true);

        assertAll(
                () -> assertThat(stream.streamState(), is(Http2StreamState.CLOSED)),
                () -> assertThat(inbound.getRemainingWindowSize(), is(initialWindowSize)),
                () -> assertThat(probe.getRemainingWindowSize(), is(initialWindowSize))
        );
        verify(writer, never()).write(any(Http2FrameData.class));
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
            ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((streamId, update) -> { }).build();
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
    @Timeout(30)
    void completedResponseCreditsBlockedProducerAndRemainsActiveUntilTrailers() throws InterruptedException {
        ConnectionFlowControl connectionFlowControl = ConnectionFlowControl
                .serverBuilder((ignoredStreamId, ignoredUpdate) -> { })
                .build();
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        Http2StreamWriter writer = mock(Http2StreamWriter.class);
        Http2ServerStream stream = earlyResponseStream(connectionFlowControl, writer, streams);
        FlowControl.Inbound inbound = stream.flowControl().inbound();
        int initialWindowSize = inbound.getRemainingWindowSize();
        byte[] payload = new byte[] {1};

        stream.headers(headers(33), false);
        for (int i = 0; i < 32; i++) {
            inbound.decrementWindowSize(payload.length);
            stream.data(dataHeader(payload.length, 0), BufferData.create(payload), false);
        }

        AtomicReference<Throwable> producerFailure = new AtomicReference<>();
        Thread blockedProducer = Thread.ofPlatform().start(() -> {
            try {
                inbound.decrementWindowSize(payload.length);
                stream.data(dataHeader(payload.length, 0), BufferData.create(payload), false);
            } catch (Throwable t) {
                producerFailure.set(t);
            }
        });
        try {
            assertThat("request producer reached the full queue", awaitWaiting(blockedProducer), is(true));

            stream.run();
            blockedProducer.join(5000);

            FlowControl.Inbound probe = connectionFlowControl
                    .createStreamFlowControl(3, initialWindowSize, WindowSize.DEFAULT_MAX_FRAME_SIZE)
                    .inbound();
            assertAll(
                    () -> assertThat(blockedProducer.isAlive(), is(false)),
                    () -> assertThat(producerFailure.get(), nullValue()),
                    () -> assertThat(stream.streamState(), is(Http2StreamState.HALF_CLOSED_LOCAL)),
                    () -> assertThat(streams.isActive(STREAM_ID), is(true)),
                    () -> assertThat(inbound.getRemainingWindowSize(), is(initialWindowSize)),
                    () -> assertThat(probe.getRemainingWindowSize(), is(initialWindowSize))
            );

            stream.closeFromRemote();

            assertAll(
                    () -> assertThat(stream.streamState(), is(Http2StreamState.CLOSED)),
                    () -> assertThat(streams.isActive(STREAM_ID), is(false))
            );
            verify(writer, never()).write(any(Http2FrameData.class));
        } finally {
            blockedProducer.interrupt();
            blockedProducer.join(5000);
        }
    }

    @Test
    void completedResponseStillValidatesRequestContentLength() {
        for (int contentLength : new int[] {0, 2}) {
            ConnectionFlowControl connectionFlowControl = ConnectionFlowControl
                    .serverBuilder((ignoredStreamId, ignoredUpdate) -> { })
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
    void terminalDataAfterCompletedResponseReturnsConnectionCredit() throws InterruptedException {
        ConnectionFlowControl connectionFlowControl = ConnectionFlowControl.serverBuilder((streamId, update) -> { }).build();
        Http2StreamWriter writer = mock(Http2StreamWriter.class);
        Http2ServerStream stream = httpStream(connectionFlowControl, writer);
        stream.headers(headers(), false);
        stream.writeHeaders(Http2Headers.create(WritableHeaders.create()), true);

        byte[] payload = new byte[] {1, 2, 3, 4, 5};
        FlowControl.Inbound inbound = stream.flowControl().inbound();
        int initialWindowSize = inbound.getRemainingWindowSize();
        CountDownLatch terminalDataReceived = new CountDownLatch(1);
        CountDownLatch releaseCleanup = new CountDownLatch(1);
        AtomicReference<Throwable> dataFailure = new AtomicReference<>();
        AtomicReference<Throwable> cleanupFailure = new AtomicReference<>();
        Thread cleanupThread = Thread.ofPlatform().start(() -> {
            try {
                terminalDataReceived.await();
                releaseCleanup.await();
                stream.run();
            } catch (Throwable t) {
                cleanupFailure.set(t);
            }
        });
        Thread dataThread = Thread.ofPlatform().start(() -> {
            try {
                inbound.decrementWindowSize(payload.length);
                stream.data(dataHeader(payload.length, Http2Flag.END_OF_STREAM), BufferData.create(payload), true);
            } catch (Throwable t) {
                dataFailure.set(t);
            } finally {
                terminalDataReceived.countDown();
            }
        });
        try {
            assertThat(terminalDataReceived.await(2, TimeUnit.SECONDS), is(true));
            dataThread.join(2000);
            FlowControl.Inbound depletedProbe = connectionFlowControl
                    .createStreamFlowControl(3, initialWindowSize, WindowSize.DEFAULT_MAX_FRAME_SIZE)
                    .inbound();
            assertThat(depletedProbe.getRemainingWindowSize(), is(initialWindowSize - payload.length));
            releaseCleanup.countDown();
            cleanupThread.join(2000);
        } finally {
            releaseCleanup.countDown();
            dataThread.interrupt();
            cleanupThread.interrupt();
            dataThread.join(2000);
            cleanupThread.join(2000);
        }

        FlowControl.Inbound probe = connectionFlowControl
                .createStreamFlowControl(5, initialWindowSize, WindowSize.DEFAULT_MAX_FRAME_SIZE)
                .inbound();
        assertAll(
                () -> assertThat(dataThread.isAlive(), is(false)),
                () -> assertThat(cleanupThread.isAlive(), is(false)),
                () -> assertThat(dataFailure.get(), is(nullValue())),
                () -> assertThat(cleanupFailure.get(), is(nullValue())),
                () -> assertThat(stream.streamState(), is(Http2StreamState.CLOSED)),
                () -> assertThat(probe.getRemainingWindowSize(), is(initialWindowSize))
        );
        verify(writer, never()).write(any(Http2FrameData.class));
    }

    @Test
    void dataResolvedBeforeLocalResetCheckReturnsConnectionCredit() throws InterruptedException {
        ConnectionFlowControl connectionFlowControl = ConnectionFlowControl.serverBuilder((streamId, update) -> { }).build();
        Http2StreamWriter writer = mock(Http2StreamWriter.class);
        Http2ServerStream stream = httpStream(connectionFlowControl, writer);
        stream.headers(headers(), false);

        byte[] payload = new byte[] {1, 2, 3, 4, 5};
        FlowControl.Inbound inbound = stream.flowControl().inbound();
        int initialWindowSize = inbound.getRemainingWindowSize();
        CountDownLatch streamResolved = new CountDownLatch(1);
        CountDownLatch resetComplete = new CountDownLatch(1);
        AtomicReference<Throwable> dataFailure = new AtomicReference<>();
        AtomicReference<Throwable> resetFailure = new AtomicReference<>();
        Thread dataThread = Thread.ofPlatform().start(() -> {
            try {
                streamResolved.countDown();
                resetComplete.await();
                stream.checkDataReceivable();
                inbound.decrementWindowSize(payload.length);
                stream.data(dataHeader(payload.length, Http2Flag.END_OF_STREAM), BufferData.create(payload), true);
            } catch (Throwable t) {
                dataFailure.set(t);
            }
        });
        Thread resetThread = Thread.ofPlatform().start(() -> {
            try {
                streamResolved.await();
                stream.windowUpdate(new Http2WindowUpdate(0));
            } catch (Throwable t) {
                resetFailure.set(t);
            } finally {
                resetComplete.countDown();
            }
        });
        try {
            dataThread.join(2000);
            resetThread.join(2000);
        } finally {
            resetComplete.countDown();
            dataThread.interrupt();
            resetThread.interrupt();
            dataThread.join(2000);
            resetThread.join(2000);
        }

        FlowControl.Inbound probe = connectionFlowControl
                .createStreamFlowControl(3, initialWindowSize, WindowSize.DEFAULT_MAX_FRAME_SIZE)
                .inbound();
        assertAll(
                () -> assertThat(dataThread.isAlive(), is(false)),
                () -> assertThat(resetThread.isAlive(), is(false)),
                () -> assertThat(dataFailure.get(), is(nullValue())),
                () -> assertThat(resetFailure.get(), is(nullValue())),
                () -> assertThat(stream.streamState(), is(Http2StreamState.CLOSED)),
                () -> assertThat(probe.getRemainingWindowSize(), is(initialWindowSize))
        );
        verify(writer).write(any(Http2FrameData.class));
    }

    private static void assertFinalContentLengthFailureCompletesResetTracking(int contentLength, int dataLength) {
        Http2ServerStream.LocallyResetStreamTracker resetStreams =
                mock(Http2ServerStream.LocallyResetStreamTracker.class);
        Http2ServerStream stream = stream(mock(Http2SubProtocolSelector.SubProtocolHandler.class),
                                         noOpWriter(),
                                         resetStreams,
                                         ignored -> { },
                                         ConnectionFlowControl.serverBuilder((streamId, update) -> { }).build());
        byte[] payload = new byte[dataLength];
        FlowControl.Inbound flowControl = stream.flowControl().inbound();

        stream.headers(headers(contentLength), false);
        flowControl.decrementWindowSize(dataLength);
        stream.data(dataHeader(dataLength, Http2Flag.END_OF_STREAM), BufferData.create(payload), true);

        verify(resetStreams).remoteComplete(STREAM_ID);
    }

    private static void assertCompletedUploadDoesNotResetWhenStreamStateLags(long maxPayloadSize) {
        ConnectionFlowControl connectionFlowControl = ConnectionFlowControl
                .serverBuilder((ignoredStreamId, ignoredUpdate) -> { })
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
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((streamId, update) -> { }).build();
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
                () -> assertThat(streams.isActive(STREAM_ID), is(true)),
                () -> assertThat(stream.isRunning(), is(false))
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

    private static Http2ServerStream stream(Http2SubProtocolSelector.SubProtocolHandler handler) {
        return stream(handler, noOpWriter(), ignored -> { });
    }

    private static void assertConnectionClosureDuringSubProtocolCallback(boolean dataCallback) throws InterruptedException {
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch callbackInterrupted = new CountDownLatch(1);
        CountDownLatch releaseCallback = new CountDownLatch(1);
        Http2SubProtocolSelector.SubProtocolHandler handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        when(handler.streamState()).thenReturn(Http2StreamState.OPEN);
        Answer<Void> blockedCallback = invocation -> {
            callbackEntered.countDown();
            try {
                assertThat("the subprotocol callback must be released", releaseCallback.await(5, TimeUnit.SECONDS), is(true));
            } catch (InterruptedException e) {
                callbackInterrupted.countDown();
                Thread.currentThread().interrupt();
            }
            // Even a callback returning its stale OPEN state must not undo connection teardown.
            return null;
        };
        if (dataCallback) {
            doAnswer(blockedCallback).when(handler).data(any(Http2FrameHeader.class), any(BufferData.class));
        } else {
            doAnswer(blockedCallback).when(handler).init();
        }
        List<Integer> returnedConnectionCredit = new ArrayList<>();
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((streamId, update) -> {
            if (streamId == 0) {
                returnedConnectionCredit.add(update.windowSizeIncrement());
            }
        }).initialWindowSize(8).build();
        Http2ServerStream stream = stream(handler,
                                         noOpWriter(),
                                         mock(Http2ServerStream.LocallyResetStreamTracker.class),
                                         ignored -> { },
                                         connection);
        FlowControl.Inbound inbound = stream.flowControl().inbound();
        int initialWindowSize = inbound.getRemainingWindowSize();
        byte[] payload = new byte[] {1, 2, 3, 4, 5};
        stream.headers(headers(), false);
        if (dataCallback) {
            inbound.decrementWindowSize(payload.length);
            stream.data(dataHeader(payload.length, 0), BufferData.create(payload), false);
        }
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        Thread worker = Thread.ofVirtual().start(() -> {
            try {
                stream.run();
            } catch (Throwable t) {
                workerFailure.set(t);
            }
        });
        try {
            assertThat("the selected callback must be active before connection closure",
                       callbackEntered.await(5, TimeUnit.SECONDS), is(true));
            stream.closeFromConnection();
            assertThat("connection closure must close the stream while its callback is active",
                       stream.streamState(), is(Http2StreamState.CLOSED));

            assertThat("connection closure must interrupt the active callback",
                       callbackInterrupted.await(2, TimeUnit.SECONDS), is(true));
            worker.join(2000);

            assertAll(
                    () -> assertThat("the callback's OPEN state must not strand the stream task", worker.isAlive(), is(false)),
                    () -> assertThat("connection closure must remain authoritative after the callback returns",
                                     stream.streamState(), is(Http2StreamState.CLOSED)),
                    () -> assertThat(stream.isRunning(), is(false)),
                    () -> assertThat(workerFailure.get(), nullValue()),
                    () -> assertThat(inbound.getRemainingWindowSize(), is(initialWindowSize)),
                    () -> assertThat("received DATA must return connection credit exactly once",
                                     returnedConnectionCredit, is(dataCallback ? List.of(payload.length) : List.<Integer>of()))
            );
            verify(handler).init();
            if (dataCallback) {
                ArgumentCaptor<BufferData> receivedData = ArgumentCaptor.forClass(BufferData.class);
                verify(handler).data(any(Http2FrameHeader.class), receivedData.capture());
                assertThat(receivedData.getValue().readBytes(), is(payload));
            } else {
                verify(handler, never()).data(any(Http2FrameHeader.class), any(BufferData.class));
            }
        } finally {
            releaseCallback.countDown();
            worker.interrupt();
            worker.join(5000);
            assertThat("the stream task must terminate even with the regressed state update", worker.isAlive(), is(false));
        }
    }

    private static void assertStreamTerminationDuringSocketWrite(boolean peerReset)
            throws IOException, InterruptedException {
        try (ServerSocketChannel listener = ServerSocketChannel.open()) {
            listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            try (SocketChannel peer = SocketChannel.open(listener.getLocalAddress());
                 SocketChannel channel = listener.accept()) {
                NioSocket socket = NioSocket.server(channel, "stream", "listener");
                SocketWriter socketWriter = SocketWriter.create(socket);
                CountDownLatch writeStarted = new CountDownLatch(1);
                CountDownLatch releaseWrite = new CountDownLatch(1);
                AtomicReference<Throwable> writeFailure = new AtomicReference<>();
                DataWriter dataWriter = mock(DataWriter.class);
                doAnswer(invocation -> {
                    byte[] bytes = invocation.<BufferData>getArgument(0).readBytes();
                    Http2FrameHeader header = Http2FrameHeader.create(BufferData.create(bytes));
                    if (header.type() == Http2FrameType.DATA) {
                        writeStarted.countDown();
                        try {
                            if (!releaseWrite.await(5, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("Socket write was not released");
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    // A pending interrupt closes the real shared channel when this write starts.
                    socketWriter.writeNow(BufferData.create(bytes));
                    return null;
                }).when(dataWriter).writeNow(any(BufferData.class));
                Http2ConnectionWriter writer = new Http2ConnectionWriter(socket, dataWriter, List.of());
                Http2SubProtocolSelector.SubProtocolHandler handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
                when(handler.streamState()).thenReturn(Http2StreamState.CLOSED);
                Http2ServerStream stream = stream(handler, writer);
                doAnswer(invocation -> {
                    writer.writeData(new Http2FrameData(dataHeader(1, 0), BufferData.create(new byte[] {42})),
                                     stream.flowControl().outbound());
                    return null;
                }).when(handler).init();
                stream.headers(headers(), true);
                Thread worker = Thread.ofVirtual().start(() -> {
                    try {
                        stream.run();
                    } catch (Throwable t) {
                        writeFailure.set(t);
                    }
                });
                try {
                    assertThat("response reached the socket write", writeStarted.await(5, TimeUnit.SECONDS), is(true));
                    if (peerReset) {
                        stream.rstStream(new Http2RstStream(Http2ErrorCode.CANCEL));
                    } else {
                        stream.closeFromConnection();
                        worker.join(5000);
                        assertAll(
                                () -> assertThat("connection teardown must stop the response writer",
                                                 worker.isAlive(), is(false)),
                                () -> assertThat("interrupting the terminal connection write closes its channel",
                                                 channel.isOpen(), is(false)),
                                () -> assertThat("the writer must stop without a manual release",
                                                 releaseWrite.getCount(), is(1L)),
                                () -> assertThat(writeFailure.get(), instanceOf(UncheckedIOException.class))
                        );
                        assertThat(writeFailure.get().getCause(), instanceOf(ClosedByInterruptException.class));
                        return;
                    }
                    releaseWrite.countDown();
                    worker.join(5000);
                    assertAll(
                            () -> assertThat("response writer terminated", worker.isAlive(), is(false)),
                            () -> assertThat("stream cancellation preserved the shared socket", channel.isOpen(), is(true)),
                            () -> assertThat(writeFailure.get(), is(nullValue()))
                    );
                    writer.write(new Http2GoAway(STREAM_ID, Http2ErrorCode.NO_ERROR, "")
                                         .toFrameData(Http2Settings.create(), 0, Http2Flag.NoFlags.create()));
                    channel.shutdownOutput();
                    DataReader reader = DataReader.create(NioSocket.client(peer, "peer"));
                    Http2FrameHeader data = Http2FrameHeader.create(reader.readBuffer(Http2FrameHeader.LENGTH));
                    assertThat(data.type(), is(Http2FrameType.DATA));
                    assertThat(reader.readBuffer(data.length()).readBytes(), is(new byte[] {42}));
                    Http2FrameHeader goAway = Http2FrameHeader.create(reader.readBuffer(Http2FrameHeader.LENGTH));
                    assertThat(goAway.type(), is(Http2FrameType.GO_AWAY));
                    assertThat(Http2GoAway.create(reader.readBuffer(goAway.length())).errorCode(), is(Http2ErrorCode.NO_ERROR));
                } finally {
                    releaseWrite.countDown();
                    channel.close();
                    worker.interrupt();
                    worker.join(5000);
                }
            }
        }
    }

    private static Http2ServerStream stream(Http2SubProtocolSelector.SubProtocolHandler handler,
                                            Http2StreamWriter writer) {
        return stream(handler, writer, mock(Http2ServerStream.LocallyResetStreamTracker.class));
    }

    private static Http2ServerStream stream(Http2SubProtocolSelector.SubProtocolHandler handler,
                                            Http2ServerStream.LocallyResetStreamTracker resetStreams) {
        return stream(handler, noOpWriter(), resetStreams);
    }

    private static Http2ServerStream stream(Http2SubProtocolSelector.SubProtocolHandler handler,
                                            Http2StreamWriter writer,
                                            Http2ServerStream.LocallyResetStreamTracker resetStreams) {
        ConnectionFlowControl flowControl = ConnectionFlowControl.serverBuilder((streamId, update) -> { }).build();
        return stream(handler, writer, resetStreams, ignored -> { }, flowControl);
    }

    private static Http2ServerStream stream(Http2SubProtocolSelector.SubProtocolHandler handler,
                                            Http2StreamWriter writer,
                                            IntConsumer streamFinished) {
        ConnectionFlowControl flowControl = ConnectionFlowControl.serverBuilder((streamId, update) -> { }).build();
        return stream(handler, writer, mock(Http2ServerStream.LocallyResetStreamTracker.class), streamFinished, flowControl);
    }

    private static Http2ServerStream stream(Http2SubProtocolSelector.SubProtocolHandler handler,
                                            Http2StreamWriter writer,
                                            Http2ServerStream.LocallyResetStreamTracker locallyResetStreams,
                                            IntConsumer streamFinished,
                                            ConnectionFlowControl flowControl) {
        return stream(handler, writer, locallyResetStreams, streamFinished, flowControl, Http2Config.create());
    }

    private static Http2ServerStream stream(Http2SubProtocolSelector.SubProtocolHandler handler,
                                            Http2StreamWriter writer,
                                            Http2ServerStream.LocallyResetStreamTracker locallyResetStreams,
                                            IntConsumer streamFinished,
                                            ConnectionFlowControl flowControl,
                                            Http2Config http2Config) {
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
        return stream(selector, writer, locallyResetStreams, streamFinished, flowControl, http2Config);
    }

    private static Http2ServerStream stream(Http2SubProtocolSelector selector, Http2StreamWriter writer) {
        return stream(selector, writer, mock(Http2ServerStream.LocallyResetStreamTracker.class));
    }

    private static Http2ServerStream stream(Http2SubProtocolSelector selector,
                                            Http2StreamWriter writer,
                                            Http2ServerStream.LocallyResetStreamTracker resetStreams) {
        ConnectionFlowControl flowControl = ConnectionFlowControl.serverBuilder((streamId, update) -> { }).build();
        return stream(selector, writer, resetStreams, ignored -> { }, flowControl, Http2Config.create());
    }

    private static Http2ServerStream stream(Http2SubProtocolSelector selector,
                                            Http2StreamWriter writer,
                                            Http2ServerStream.LocallyResetStreamTracker locallyResetStreams,
                                            IntConsumer streamFinished,
                                            ConnectionFlowControl flowControl,
                                            Http2Config http2Config) {
        ConnectionContext ctx = mock(ConnectionContext.class);
        when(ctx.router()).thenReturn(Router.empty());
        when(ctx.socketId()).thenReturn("socket");
        when(ctx.childSocketId()).thenReturn("child");
        return new Http2ServerStream(ctx,
                                     new Http2ConnectionStreams(),
                                     locallyResetStreams,
                                     streamFinished,
                                     mock(HttpRouting.class),
                                     http2Config,
                                     List.of(selector),
                                     STREAM_ID,
                                     Http2Settings.create(),
                                     Http2Settings.create(),
                                     writer,
                                     flowControl,
                                     new Http2InboundFlowControl((streamId, connectionUpdate, streamUpdate) -> { },
                                                                 failure -> { }),
                                     mock(Http2ConnectionChecks.class));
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
        ConnectionContext ctx = mock(ConnectionContext.class);
        when(ctx.router()).thenReturn(Router.empty());
        when(ctx.socketId()).thenReturn("socket");
        when(ctx.childSocketId()).thenReturn("child");
        ListenerContext listenerContext = Http2TestFixtures.listenerContext();
        when(listenerContext.contentEncodingContext()).thenReturn(mock(ContentEncodingContext.class));
        when(listenerContext.config()).thenReturn(WebServer.builder().maxPayloadSize(maxPayloadSize).buildPrototype());
        when(listenerContext.mediaContext()).thenReturn(MediaContext.create());
        when(ctx.listenerContext()).thenReturn(listenerContext);
        HttpRouting routing = mock(HttpRouting.class);
        doAnswer(invocation -> {
            invocation.<Http2ServerResponse>getArgument(2).send();
            return null;
        }).when(routing).route(any(), any(), any());
        streams.activate(STREAM_ID);
        return new Http2ServerStream(ctx,
                                     streams,
                                     mock(Http2ServerStream.LocallyResetStreamTracker.class),
                                     ignored -> { },
                                     routing,
                                     Http2Config.create(),
                                     List.of(),
                                     STREAM_ID,
                                     Http2Settings.create(),
                                     Http2Settings.create(),
                                     writer,
                                     connectionFlowControl,
                                     new Http2InboundFlowControl((streamId, connectionUpdate, streamUpdate) -> { },
                                                                 failure -> { }),
                                     checks);
    }

    private static ConnectionFlowControl smallWindowConnection(List<WindowCredit> updates) {
        return ConnectionFlowControl.serverBuilder((streamId, update) ->
                updates.add(new WindowCredit(streamId, update.windowSizeIncrement())))
                .initialWindowSize(8)
                .build();
    }

    private static void assertSmallConnectionWindowRestored(ConnectionFlowControl connection) {
        FlowControl.Inbound probe = connection.createStreamFlowControl(3,
                                                                       WindowSize.DEFAULT_WIN_SIZE,
                                                                       WindowSize.DEFAULT_MAX_FRAME_SIZE).inbound();
        assertThat("all consumed bytes must restore shared connection credit exactly once", probe.getRemainingWindowSize(), is(8));
    }

    private static HttpRouting retainedDecoderRouting(AtomicInteger closes,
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
            assertThat("Application close must retain the filter for terminal cleanup", closes.get(), is(0));
            action.accept(invocation.getArgument(2));
            return null;
        }).when(routing).route(any(), any(), any());
        return routing;
    }

    private static Http2ServerStream retainedDecoderStream(HttpRouting routing) {
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((streamId, update) -> { }).build();
        Http2ServerStream stream = consumingStream(connection, noOpWriter(), routing);
        stream.prologue(HttpPrologue.create("HTTP/2.0", "HTTP", "2.0", Method.POST, "/service/method", false));
        stream.headers(headers(2), false);
        stream.flowControl().inbound().decrementWindowSize(2);
        stream.data(dataHeader(2, Http2Flag.END_OF_STREAM), BufferData.create(new byte[] {1, 2}), true);
        assertThat(stream.streamState(), is(Http2StreamState.HALF_CLOSED_REMOTE));
        return stream;
    }

    private static HttpRouting consumingRouting(byte[] expectedPayload) {
        HttpRouting routing = mock(HttpRouting.class);
        doAnswer(invocation -> {
            Http2ServerRequest request = invocation.getArgument(1);
            try (InputStream input = request.content().inputStream()) {
                assertThat(input.readAllBytes(), is(expectedPayload));
            }
            invocation.<Http2ServerResponse>getArgument(2).send();
            return null;
        }).when(routing).route(any(), any(), any());
        return routing;
    }

    private static Http2ServerStream consumingStream(ConnectionFlowControl connection,
                                                      Http2StreamWriter writer,
                                                      HttpRouting routing) {
        ConnectionContext ctx = mock(ConnectionContext.class);
        when(ctx.router()).thenReturn(Router.empty());
        when(ctx.socketId()).thenReturn("socket");
        when(ctx.childSocketId()).thenReturn("child");
        ListenerContext listenerContext = Http2TestFixtures.listenerContext();
        when(listenerContext.contentEncodingContext()).thenReturn(mock(ContentEncodingContext.class));
        when(listenerContext.config()).thenReturn(WebServer.builder().maxPayloadSize(8).buildPrototype());
        when(listenerContext.mediaContext()).thenReturn(MediaContext.create());
        when(ctx.listenerContext()).thenReturn(listenerContext);
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        streams.activate(STREAM_ID);
        return new Http2ServerStream(ctx,
                                     streams,
                                     mock(Http2ServerStream.LocallyResetStreamTracker.class),
                                     ignored -> { },
                                     routing,
                                     Http2Config.builder().initialWindowSize(8).build(),
                                     List.of(),
                                     STREAM_ID,
                                     Http2Settings.create(),
                                     Http2Settings.create(),
                                     writer,
                                     connection,
                                     new Http2InboundFlowControl((streamId, connectionUpdate, streamUpdate) -> { },
                                                                 failure -> { }),
                                     mock(Http2ConnectionChecks.class));
    }

    private static Http2ServerStream httpStream(ConnectionFlowControl connectionFlowControl,
                                                Http2StreamWriter writer) {
        return httpStream(connectionFlowControl, writer, Http2Config.create());
    }

    private static Http2ServerStream httpStream(ConnectionFlowControl connectionFlowControl,
                                                Http2StreamWriter writer,
                                                Http2Config http2Config) {
        return httpStream(connectionFlowControl, writer, http2Config,
                          new Http2InboundFlowControl((streamId, connectionUpdate, streamUpdate) -> { }, failure -> { }));
    }

    private static Http2ServerStream httpStream(ConnectionFlowControl connectionFlowControl,
                                                Http2StreamWriter writer,
                                                Http2Config http2Config,
                                                Http2InboundFlowControl inboundFlowControl) {
        ConnectionContext ctx = mock(ConnectionContext.class);
        when(ctx.router()).thenReturn(Router.empty());
        when(ctx.socketId()).thenReturn("socket");
        when(ctx.childSocketId()).thenReturn("child");
        return new Http2ServerStream(ctx,
                                     new Http2ConnectionStreams(),
                                     mock(Http2ServerStream.LocallyResetStreamTracker.class),
                                     ignored -> { },
                                     HttpRouting.empty(),
                                     http2Config,
                                     List.of(),
                                     STREAM_ID,
                                     Http2Settings.create(),
                                     Http2Settings.create(),
                                     writer,
                                     connectionFlowControl,
                                     inboundFlowControl,
                                     mock(Http2ConnectionChecks.class));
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

    private static void assertServerReset(Http2ServerStream stream,
                                          CountDownLatch streamFinished,
                                          AtomicReference<Http2FrameData> resetFrame) {
        assertThat(resetFrame.get(), notNullValue());
        assertAll(
                () -> assertThat(streamFinished.getCount(), is(0L)),
                () -> assertThat(stream.streamState(), is(Http2StreamState.CLOSED)),
                () -> assertThat(resetFrame.get().header().type(), is(Http2FrameType.RST_STREAM))
        );
    }

    private static Http2FrameHeader dataHeader(int length, int flags) {
        return Http2FrameHeader.create(length,
                                       Http2FrameTypes.DATA,
                                       Http2Flag.DataFlags.create(flags),
                                       STREAM_ID);
    }

    private static boolean awaitWaiting(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.isAlive() && System.nanoTime() < deadline) {
            if (thread.getState() == Thread.State.WAITING) {
                return true;
            }
            Thread.sleep(10);
        }
        return false;
    }

    private static void awaitIgnoringInterrupts(CountDownLatch latch) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    assertThat("callback released", latch.await(10, TimeUnit.SECONDS), is(true));
                    return;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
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

    private static Http2StreamWriter failingWriter(RuntimeException failure) {
        Http2StreamWriter writer = mock(Http2StreamWriter.class);
        doThrow(failure).when(writer).write(any(Http2FrameData.class));
        return writer;
    }

    private static Http2StreamWriter resetWriter(CountDownLatch streamFinished,
                                                 AtomicReference<Http2FrameData> resetFrame) {
        return new Http2StreamWriter() {
            @Override
            public void write(Http2FrameData frame) {
                assertThat("stream must finish before RST_STREAM is written", streamFinished.getCount(), is(0L));
                resetFrame.set(frame);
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

    private record WindowCredit(int streamId, int increment) {
    }

    private static class CloseConnectionHandler implements Http2SubProtocolSelector.SubProtocolHandler {
        @Override
        public void init() {
            throw new CloseConnectionException("test failure");
        }

        @Override
        public Http2StreamState streamState() {
            return Http2StreamState.OPEN;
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
    }

    private static class ClosingHandler implements Http2SubProtocolSelector.SubProtocolHandler {
        private Http2StreamState streamState = Http2StreamState.OPEN;
        private int dataCalls;

        @Override
        public void init() {
            streamState = Http2StreamState.CLOSED;
        }

        @Override
        public Http2StreamState streamState() {
            return streamState;
        }

        @Override
        public void rstStream(Http2RstStream rstStream) {
        }

        @Override
        public void windowUpdate(Http2WindowUpdate update) {
        }

        @Override
        public void data(Http2FrameHeader header, BufferData data) {
            dataCalls++;
        }

        private int dataCalls() {
            return dataCalls;
        }
    }

    private static class ActiveHandler implements Http2SubProtocolSelector.SubProtocolHandler {
        private Http2StreamState streamState = Http2StreamState.OPEN;
        private int dataCalls;
        private int dataLength;

        @Override
        public void init() {
        }

        @Override
        public Http2StreamState streamState() {
            return streamState;
        }

        @Override
        public void rstStream(Http2RstStream rstStream) {
        }

        @Override
        public void windowUpdate(Http2WindowUpdate update) {
        }

        @Override
        public void data(Http2FrameHeader header, BufferData data) {
            dataCalls++;
            dataLength = data.available();
            streamState = Http2StreamState.CLOSED;
        }

        private int dataCalls() {
            return dataCalls;
        }

        private int dataLength() {
            return dataLength;
        }
    }
}
