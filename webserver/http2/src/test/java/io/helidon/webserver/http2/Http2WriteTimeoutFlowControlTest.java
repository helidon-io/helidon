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

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.concurrency.limits.FixedLimit;
import io.helidon.common.socket.PeerInfo;
import io.helidon.http.HttpTransportObserver.ConnectionObservation;
import io.helidon.http.HttpTransportObserver.StreamObservation;
import io.helidon.http.Method;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2HuffmanEncoder;
import io.helidon.http.http2.Http2Setting;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.http.http2.WindowSize;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.HttpTransportObserverSupport.ConnectionObservationContext;
import io.helidon.webserver.ListenerContext;
import io.helidon.webserver.Router;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http2.spi.Http2SubProtocolSelector;
import io.helidon.webserver.http2.spi.SubProtocolResult;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class Http2WriteTimeoutFlowControlTest {
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(5);

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void writeTimeoutCancelsTerminalDataWithoutWaitingForConnectionTeardown(boolean connectionWindow,
                                                                          boolean timeoutBeforeWrite) throws Exception {
        CountDownLatch readerBlocked = new CountDownLatch(1);
        CountDownLatch releaseReader = new CountDownLatch(1);
        AtomicBoolean requestRead = new AtomicBoolean();
        DataReader reader = DataReader.create(() -> {
            if (requestRead.compareAndSet(false, true)) {
                return requestHeadersFrame();
            }
            readerBlocked.countDown();
            await(releaseReader);
            return null;
        });
        CountDownLatch writerReady = new CountDownLatch(1);
        CountDownLatch releaseWriter = new CountDownLatch(timeoutBeforeWrite ? 1 : 0);
        CountDownLatch writeFinished = new CountDownLatch(1);
        AtomicReference<Thread> writerThread = new AtomicReference<>();
        AtomicReference<Throwable> writeFailure = new AtomicReference<>();
        Http2SubProtocolSelector.SubProtocolHandler handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        when(handler.streamState()).thenReturn(Http2StreamState.CLOSED);
        Http2SubProtocolSelector selector = (ctx, prologue, headers, streamWriter, streamId, serverSettings,
                                             clientSettings, flowControl, streamState, router) -> {
            doAnswer(_ -> {
                if (connectionWindow) {
                    flowControl.outbound().decrementWindowSize(WindowSize.DEFAULT_WIN_SIZE);
                    flowControl.outbound().resetStreamWindowSize(WindowSize.DEFAULT_WIN_SIZE);
                } else {
                    flowControl.outbound().resetStreamWindowSize(0);
                }
                writerThread.set(Thread.currentThread());
                writerReady.countDown();
                await(releaseWriter);
                try {
                    streamWriter.writeData(new Http2FrameData(Http2FrameHeader.create(1,
                                                                                     Http2FrameTypes.DATA,
                                                                                     Http2Flag.DataFlags.create(
                                                                                             Http2Flag.END_OF_STREAM),
                                                                                     streamId),
                                                             BufferData.create(new byte[] {1})),
                                           flowControl.outbound());
                } catch (Throwable failure) {
                    writeFailure.set(failure);
                    throw failure;
                } finally {
                    writeFinished.countDown();
                }
                return null;
            }).when(handler).init();
            return new SubProtocolResult(true, handler);
        };
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        AtomicBoolean timedOut = new AtomicBoolean();
        ConnectionContext ctx = context(reader);
        when(ctx.executor()).thenReturn(executor);
        when(ctx.writeTimedOut()).thenAnswer(_ -> timedOut.get());
        Http2Connection connection = new Http2Connection(ctx,
                                                         Http2Config.builder().flowControlTimeout(Duration.ofMinutes(1)).build(),
                                                         List.of(selector));
        AtomicReference<Throwable> connectionFailure = new AtomicReference<>();
        Thread connectionThread = Thread.ofVirtual().start(() -> {
            try {
                connection.handle(FixedLimit.create());
            } catch (Throwable failure) {
                connectionFailure.set(failure);
            }
        });
        try {
            assertThat("Connection reader reached its separate gate",
                       readerBlocked.await(TEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
            assertThat("Production subprotocol reached its terminal write",
                       writerReady.await(TEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
            if (!timeoutBeforeWrite) {
                awaitFlowControlWait(writerThread.get());
            }
            timedOut.set(true);
            connection.onWriteTimeout();
            releaseWriter.countDown();

            assertThat("Write timeout wakes terminal DATA before connection teardown can begin",
                       writeFinished.await(TEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
            assertAll(
                    () -> assertThat("Connection teardown remains gated", releaseReader.getCount(), is(1L)),
                    () -> assertThat("Terminal DATA fails after timeout", writeFailure.get(), instanceOf(Http2Exception.class)),
                    () -> assertThat("Terminal DATA is cancelled", ((Http2Exception) writeFailure.get()).code(),
                                     is(Http2ErrorCode.CANCEL)));

            // The stream still has to write its reset after the terminal DATA write fails.
            executor.shutdown();
            assertThat("Stream finishes cancellation before connection teardown",
                       executor.awaitTermination(TEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
        } finally {
            releaseWriter.countDown();
            boolean streamsFinished;
            try {
                if (!executor.isTerminated()) {
                    executor.shutdownNow();
                }
                streamsFinished = executor.awaitTermination(TEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            } finally {
                releaseReader.countDown();
            }
            boolean connectionFinished = connectionThread.join(TEST_TIMEOUT);
            if (!connectionFinished) {
                connectionThread.interrupt();
                connectionFinished = connectionThread.join(TEST_TIMEOUT);
            }
            boolean connectionTerminated = connectionFinished;
            assertAll(
                    () -> assertThat("Connection cleanup terminates", connectionTerminated, is(true)),
                    () -> assertThat("Stream cleanup terminates", streamsFinished, is(true)));
        }
        assertThat("Connection exits through its gated end of input", connectionFailure.get(),
                   instanceOf(CloseConnectionException.class));
    }

    private static ConnectionContext context(DataReader reader) {
        ConnectionContext ctx = mock(ConnectionContext.class,
                                     withSettings().extraInterfaces(ConnectionObservationContext.class));
        ConnectionObservation observation = mock(ConnectionObservation.class);
        when(observation.streamOpened(any(), any())).thenReturn(mock(StreamObservation.class));
        when(((ConnectionObservationContext) ctx).httpTransportObservation()).thenReturn(observation);
        ListenerContext listenerContext = mock(ListenerContext.class);
        when(listenerContext.config()).thenReturn(WebServer.builder()
                                                         .writeTimeout(Duration.ofSeconds(1))
                                                         .shutdownGracePeriod(Duration.ofMinutes(1))
                                                         .buildPrototype());
        when(ctx.listenerContext()).thenReturn(listenerContext);
        when(ctx.router()).thenReturn(Router.empty());
        when(ctx.dataReader()).thenReturn(reader);
        when(ctx.dataWriter()).thenReturn(mock(DataWriter.class));
        when(ctx.remotePeer()).thenReturn(mock(PeerInfo.class));
        return ctx;
    }

    private static byte[] requestHeadersFrame() {
        Http2Headers headers = Http2Headers.create(WritableHeaders.create());
        headers.method(Method.GET);
        headers.path("/");
        headers.scheme("http");
        headers.authority("localhost");
        BufferData headerBlock = BufferData.growing(128);
        headers.write(Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                      Http2HuffmanEncoder.create(), headerBlock);
        Http2FrameHeader frame = Http2FrameHeader.create(headerBlock.available(), Http2FrameTypes.HEADERS,
                                                        Http2Flag.HeaderFlags.create(
                                                                Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM), 1);
        return BufferData.create(frame.write(), headerBlock).readBytes();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for the test gate", e);
        }
    }

    private static void awaitFlowControlWait(Thread thread) {
        long deadline = System.nanoTime() + TEST_TIMEOUT.toNanos();
        Thread.State state = thread.getState();
        while (state != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            state = thread.getState();
        }
        assertThat("Terminal DATA entered its flow-control condition", state, is(Thread.State.TIMED_WAITING));
    }
}
