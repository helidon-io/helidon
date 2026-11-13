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

import java.io.UncheckedIOException;
import java.net.SocketException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.concurrency.limits.Limit;
import io.helidon.common.socket.PeerInfo;
import io.helidon.http.HttpTransportObserver.ConnectionObservation;
import io.helidon.http.HttpTransportObserver.ConnectionOutcome;
import io.helidon.http.HttpTransportObserver.Direction;
import io.helidon.http.HttpTransportObserver.Initiator;
import io.helidon.http.HttpTransportObserver.StreamOutcome;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.FlowControl;
import io.helidon.http.http2.Http2ConnectionWriter;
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
import io.helidon.http.http2.Http2Setting;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.HttpTransportObserverSupport;
import io.helidon.webserver.HttpTransportObserverSupport.ConnectionObservationContext;
import io.helidon.webserver.ListenerConfig;
import io.helidon.webserver.Router;
import io.helidon.webserver.http.DirectHandlers;
import io.helidon.webserver.http2.spi.Http2SubProtocolSelector;
import io.helidon.webserver.http2.spi.SubProtocolResult;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

@Timeout(20)
class Http2FlowControlTimeoutTest {
    @Test
    void completedHeadersRetireOutboundWithoutClosingConnection() throws InterruptedException {
        try (var fixture = new Fixture(false, true, false, null)) {
            fixture.start();
            await(fixture.partialWrite, "next stream must still write on the same connection");
            Http2Exception failure = assertThrows(Http2Exception.class, fixture.siblingOutbound.get()::blockTillUpdate);
            assertThat(failure.code(), is(Http2ErrorCode.CANCEL));
        }
    }

    @Test
    void blockedPartialWriteAbortsWithoutTransportObservation() throws InterruptedException {
        try (var fixture = new Fixture(false, true, false, null)) {
            fixture.start();
            await(fixture.partialWrite, "partial DATA must enter transport I/O");
            await(fixture.aborted, "deadline must abort blocked transport without metrics");
            fixture.awaitFinished();
            assertThat("timeout cannot publish GOAWAY", fixture.goAwayWrites.get(), is(0));
            assertThat(HttpTransportObserverSupport.isTimeout(fixture.writeFailure.get()), is(true));
            assertThat(fixture.writeFailure.get(), instanceOf(Http2Exception.class));
            Http2Exception failure = (Http2Exception) fixture.writeFailure.get();
            assertThat(failure.code(), is(Http2ErrorCode.FLOW_CONTROL));
            assertThat(failure.getCause(), instanceOf(TimeoutException.class));
        }
    }

    @Test
    void timeoutBeatsAbortEofAndPreservesSuccessfulSibling() throws InterruptedException {
        try (var fixture = new Fixture(true, true, false, null)) {
            fixture.start();
            await(fixture.aborted, "deadline must abort blocked transport");
            fixture.awaitFinished();
            assertThat(fixture.outcome.get(), is(ConnectionOutcome.TIMEOUT));
            assertThat(List.copyOf(fixture.streamOutcomes), is(List.of(StreamOutcome.COMPLETED, StreamOutcome.ERROR)));
            assertThat(fixture.goAwayWrites.get(), is(0));
        }
    }

    @Test
    void timeoutPreservesEarlierTransportOutcome() throws InterruptedException {
        try (var fixture = new Fixture(true, true, false, ConnectionOutcome.LOCAL_CLOSE)) {
            fixture.start();
            await(fixture.aborted, "an earlier outcome cannot suppress physical abort");
            fixture.awaitFinished();
            assertThat(fixture.outcome.get(), is(ConnectionOutcome.LOCAL_CLOSE));
        }
    }

    @Test
    void timeoutPreservesEarlierPeerGoAwayOutcome() throws InterruptedException {
        try (var fixture = new Fixture(true, true, true, null)) {
            fixture.start();
            await(fixture.outcomePublished, "peer GOAWAY must select its outcome before expiry");
            assertThat(fixture.outcome.get(), is(ConnectionOutcome.REMOTE_CLOSE));
            await(fixture.aborted, "deadline must still abort blocked terminal DATA during grace");
            fixture.awaitFinished();
            assertThat(fixture.outcome.get(), is(ConnectionOutcome.REMOTE_CLOSE));
            assertThat(HttpTransportObserverSupport.isTimeout(fixture.writeFailure.get()), is(true));
        }
    }

    @Test
    void normalGraceLetsStalledTerminalDataComplete() throws InterruptedException {
        try (var fixture = new Fixture(true, false, true, null, Duration.ofDays(1))) {
            fixture.start();
            await(fixture.outcomePublished, "peer GOAWAY starts normal terminal-write grace");
            fixture.awaitGraceWait();
            fixture.outbound.get().incrementStreamWindowSize(1);
            fixture.awaitFinished();
            assertThat(fixture.writeFailure.get(), is(nullValue()));
            assertThat(List.copyOf(fixture.streamOutcomes), is(List.of(StreamOutcome.COMPLETED, StreamOutcome.COMPLETED)));
            assertThat(fixture.outcome.get(), is(ConnectionOutcome.REMOTE_CLOSE));
            assertThat("completed teardown must not abort the socket", fixture.abortCalls.get(), is(0));
            assertThat(assertThrows(Http2Exception.class, fixture.outbound.get()::blockTillUpdate).code(),
                       is(Http2ErrorCode.CANCEL));
        }
    }

    @Test
    void failedGraceSetupStillClosesNativeWaitsAndRetiresDeadline() throws InterruptedException {
        try (var fixture = new Fixture(true, false, true, null, Duration.ofDays(1))) {
            fixture.failGrace.set(true);
            fixture.start();
            await(fixture.outcomePublished, "peer GOAWAY must start teardown");
            fixture.awaitFinished();
            assertThat(fixture.readerFailure.get(), instanceOf(IllegalStateException.class));
            assertThat(fixture.readerFailure.get().getMessage(), is("test grace configuration failure"));
            assertThat(fixture.writeFailure.get() instanceof Http2Exception, is(true));
            assertThat(((Http2Exception) fixture.writeFailure.get()).code(), is(Http2ErrorCode.CANCEL));
            assertThat("failed grace setup must not abort the socket", fixture.abortCalls.get(), is(0));
            assertThat(assertThrows(Http2Exception.class, fixture.outbound.get()::blockTillUpdate).code(),
                       is(Http2ErrorCode.CANCEL));
        }
    }

    @Test
    void rawAbortDoesNotWaitForGoAwayObservationLock() throws InterruptedException {
        try (var fixture = new Fixture(true, true, false, null)) {
            fixture.holdFirstCut.set(true);
            fixture.start();
            await(fixture.firstCutEntered, "DATA must own writer serialization before registering its timeout");
            Thread goAway = Thread.ofVirtual().unstarted(() -> {
                try {
                    // A normal GOAWAY takes the same locks without arming a separate abort deadline.
                    fixture.connection.writeGoAwayAndFinish(Http2ErrorCode.NO_ERROR, "competing close");
                } catch (RuntimeException _) {
                    // Timeout closes the writer while GOAWAY is queued behind the partial DATA write.
                }
            });
            fixture.competingGoAway.set(goAway);
            goAway.start();
            try {
                awaitGoAwayWriterWait(goAway);
                assertThat("expiry is not armed while the first cut is held", fixture.abortCalls.get(), is(0));
                fixture.releaseFirstCut.countDown();
                await(fixture.aborted, "raw abort must not wait for GOAWAY's observation or writer locks");
                assertThat("raw abort must occur while GOAWAY still holds observation serialization",
                           fixture.goAwayBlockedAtAbort.get(), is(true));
                fixture.awaitFinished();
                assertThat(goAway.join(Duration.ofSeconds(5)), is(true));
                assertThat(fixture.outcome.get(), is(ConnectionOutcome.TIMEOUT));
                assertThat("the timeout must physically abort the socket", fixture.abortCalls.get(), greaterThan(0));
            } finally {
                fixture.releaseFirstCut.countDown();
                fixture.aborted.countDown();
                assertThat(goAway.join(Duration.ofSeconds(5)), is(true));
            }
        }
    }

    private static void awaitGoAwayWriterWait(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.isAlive() && System.nanoTime() < deadline) {
            if (isGoAwayWriterWait(thread)) {
                return;
            }
            // The stack establishes lock ownership and contention; polling only paces observation.
            Thread.sleep(1);
        }
        throw new AssertionError("GOAWAY did not hold observation serialization while waiting for the writer: "
                                         + thread.getState());
    }

    private static boolean isGoAwayWriterWait(Thread thread) {
        boolean observation = false;
        boolean writer = false;
        boolean lockWait = false;
        for (StackTraceElement frame : thread.getStackTrace()) {
            observation |= frame.getClassName().equals(Http2TransportObservation.class.getName())
                    && frame.getMethodName().equals("connectionClosing");
            writer |= frame.getClassName().equals(Http2ConnectionWriter.class.getName())
                    && frame.getMethodName().equals("lock");
            lockWait |= frame.getClassName().equals(ReentrantLock.class.getName())
                    && frame.getMethodName().equals("lockInterruptibly");
        }
        return thread.getState() == Thread.State.WAITING && observation && writer && lockWait;
    }

    private static byte[] request(int streamId) {
        Http2Headers headers = Http2Headers.create(WritableHeaders.create())
                .method(Method.GET).path("/watchdog").scheme("http").authority("localhost");
        BufferData data = BufferData.growing(128);
        headers.write(Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                      Http2HuffmanEncoder.create(), data);
        return BufferData.create(Http2FrameHeader.create(data.available(), Http2FrameTypes.HEADERS,
                                                        Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS
                                                                                            | Http2Flag.END_OF_STREAM),
                                                        streamId).write(), data).readBytes();
    }

    private static void await(CountDownLatch latch, String message) {
        boolean interrupted = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try {
            while (true) {
                try {
                    assertThat(message, latch.await(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS), is(true));
                    return;
                } catch (InterruptedException _) {
                    // Model platform socket I/O that needs raw close, not just reader/writer interruption.
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final CountDownLatch partialWrite = new CountDownLatch(1);
        private final CountDownLatch aborted = new CountDownLatch(1);
        private final CountDownLatch siblingDone = new CountDownLatch(1);
        private final CountDownLatch outcomePublished = new CountDownLatch(1);
        private final CountDownLatch terminalAdmitted = new CountDownLatch(1);
        private final CountDownLatch peerGoAwaySelected = new CountDownLatch(1);
        private final CountDownLatch creditWaitEntered = new CountDownLatch(1);
        private final CountDownLatch firstCutEntered = new CountDownLatch(1);
        private final CountDownLatch releaseFirstCut = new CountDownLatch(1);
        private final AtomicInteger goAwayWrites = new AtomicInteger();
        private final AtomicInteger abortCalls = new AtomicInteger();
        private final AtomicBoolean failGrace = new AtomicBoolean();
        private final AtomicBoolean holdFirstCut = new AtomicBoolean();
        private final AtomicReference<Thread> competingGoAway = new AtomicReference<>();
        private final AtomicReference<Boolean> goAwayBlockedAtAbort = new AtomicReference<>();
        private final AtomicReference<ConnectionOutcome> outcome = new AtomicReference<>();
        private final AtomicReference<Throwable> writeFailure = new AtomicReference<>();
        private final AtomicReference<Throwable> readerFailure = new AtomicReference<>();
        private final AtomicReference<FlowControl.Outbound> outbound = new AtomicReference<>();
        private final AtomicReference<FlowControl.Outbound> siblingOutbound = new AtomicReference<>();
        private final Queue<StreamOutcome> streamOutcomes = new ConcurrentLinkedQueue<>();
        private final Queue<Thread> streamThreads = new ConcurrentLinkedQueue<>();
        private final Http2Connection connection;
        private Thread readerThread;

        private Fixture(boolean observed, boolean blockPartial, boolean peerGoAway, ConnectionOutcome earlierOutcome) {
            this(observed, blockPartial, peerGoAway, earlierOutcome, Duration.ofMillis(500));
        }

        private Fixture(boolean observed,
                        boolean blockPartial,
                        boolean peerGoAway,
                        ConnectionOutcome earlierOutcome,
                        Duration flowTimeout) {
            outcome.set(earlierOutcome);
            Queue<byte[]> input = new ConcurrentLinkedQueue<>();
            input.add(request(1));
            input.add(request(3));
            if (peerGoAway) {
                var goAway = new Http2GoAway(3, Http2ErrorCode.NO_ERROR, "done")
                        .toFrameData(Http2Settings.create(), 0, Http2Flag.NoFlags.create());
                input.add(BufferData.create(goAway.header().write(), goAway.data()).readBytes());
            }
            DataReader reader = DataReader.create(() -> {
                byte[] bytes = input.poll();
                if (bytes == null) {
                    await(aborted, "reader must wait for raw socket abort");
                    return null;
                }
                Http2FrameHeader header = Http2FrameHeader.create(BufferData.create(bytes));
                if (header.streamId() == 3) {
                    await(siblingDone, "successful sibling must finish before stalled stream starts");
                }
                if (header.type() == Http2FrameType.GO_AWAY) {
                    await(terminalAdmitted, "peer GOAWAY must follow terminal-write admission");
                }
                return bytes;
            });
            DataWriter writer = mock(DataWriter.class);
            doAnswer(invocation -> {
                BufferData bytes = invocation.<BufferData>getArgument(0).copy();
                Http2FrameHeader header = Http2FrameHeader.create(bytes);
                if (header.type() == Http2FrameType.DATA && header.streamId() == 3) {
                    partialWrite.countDown();
                    if (blockPartial) {
                        await(aborted, "partial DATA must remain blocked until raw abort");
                        throw new UncheckedIOException(new SocketException("socket aborted during partial DATA"));
                    }
                } else if (header.type() == Http2FrameType.GO_AWAY) {
                    goAwayWrites.incrementAndGet();
                }
                return null;
            }).when(writer).writeNow(any(BufferData.class));
            ConnectionContext context = mock(ConnectionContext.class,
                                             withSettings().extraInterfaces(ConnectionObservationContext.class));
            ConnectionObservationContext observationContext = (ConnectionObservationContext) context;
            ConnectionObservation observation = ConnectionObservation.noop();
            if (observed) {
                observation = mock(ConnectionObservation.class);
                when(observation.streamOpened(Direction.BIDIRECTIONAL, Initiator.REMOTE)).thenReturn(streamOutcomes::add);
            }
            when(observationContext.httpTransportObservation()).thenReturn(observation);
            doAnswer(invocation -> {
                outcome.compareAndSet(null, invocation.getArgument(0));
                if (invocation.getArgument(0) == ConnectionOutcome.REMOTE_CLOSE) {
                    peerGoAwaySelected.countDown();
                }
                outcomePublished.countDown();
                return null;
            }).when(observationContext).httpTransportOutcome(any(ConnectionOutcome.class));
            doAnswer(_ -> {
                Thread goAway = competingGoAway.get();
                if (goAway != null) {
                    // Teardown may repeat the idempotent abort after the watchdog releases the blocked writer.
                    goAwayBlockedAtAbort.compareAndSet(null, isGoAwayWriterWait(goAway));
                }
                abortCalls.incrementAndGet();
                aborted.countDown();
                return null;
            }).when(context).abortSocket();
            when(context.dataReader()).thenReturn(reader);
            when(context.dataWriter()).thenReturn(writer);
            when(context.router()).thenReturn(Router.empty());
            when(context.sniContext()).thenReturn(Optional.empty());
            when(context.proxyProtocolData()).thenReturn(Optional.empty());
            PeerInfo peerInfo = mock(PeerInfo.class);
            when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
            when(context.remotePeer()).thenReturn(peerInfo);
            ListenerConfig listenerConfig = spy(ListenerConfig.builder()
                                                       .shutdownGracePeriod(Duration.ofSeconds(10)).build());
            doAnswer(_ -> {
                if (peerGoAway && !blockPartial) {
                    await(creditWaitEntered, "grace setup follows registered fragment credit wait");
                }
                if (failGrace.get()) {
                    throw new IllegalStateException("test grace configuration failure");
                }
                return peerGoAway ? Duration.ofDays(1) : Duration.ofSeconds(10);
            }).when(listenerConfig).shutdownGracePeriod();
            var listener = Http2TestFixtures.listenerContext(listenerConfig);
            when(listener.directHandlers()).thenReturn(DirectHandlers.create());
            when(context.listenerContext()).thenReturn(listener);
            ExecutorService executor = mock(ExecutorService.class);
            doAnswer(invocation -> {
                streamThreads.add(Thread.ofPlatform().start(invocation.getArgument(0)));
                return null;
            }).when(executor).submit(any(Runnable.class));
            when(context.executor()).thenReturn(executor);
            Http2SubProtocolSelector selector = (_, _, _, streamWriter, streamId, _, _, flowControl, _, _) -> {
                var handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
                when(handler.streamState()).thenReturn(Http2StreamState.CLOSED);
                doAnswer(_ -> {
                    if (streamId == 1) {
                        siblingOutbound.set(flowControl.outbound());
                        streamWriter.writeHeaders(Http2Headers.create(WritableHeaders.create()).status(Status.OK_200),
                                                  streamId,
                                                  Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS
                                                                                      | Http2Flag.END_OF_STREAM),
                                                  flowControl.outbound());
                        siblingDone.countDown();
                    } else {
                        outbound.set(flowControl.outbound());
                        streamWriter.writeHeaders(Http2Headers.create(WritableHeaders.create()).status(Status.OK_200),
                                                  streamId, Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                                  flowControl.outbound());
                        try {
                            FlowControl.Outbound writeFlow = flowControl.outbound();
                            if (peerGoAway || holdFirstCut.get()) {
                                FlowControl.Outbound nativeFlow = writeFlow;
                                writeFlow = mock(FlowControl.Outbound.class, delegatesTo(nativeFlow));
                                AtomicBoolean firstCut = new AtomicBoolean(true);
                                doAnswer(invocation -> {
                                    if (firstCut.compareAndSet(true, false)) {
                                        // Admission precedes cut; the watchdog is registered only after cut returns.
                                        if (peerGoAway) {
                                            terminalAdmitted.countDown();
                                            await(peerGoAwaySelected, "peer GOAWAY must select its outcome before registration");
                                        }
                                        if (holdFirstCut.get()) {
                                            firstCutEntered.countDown();
                                            await(releaseFirstCut, "competing GOAWAY must hold observation serialization");
                                        }
                                    }
                                    return nativeFlow.cut(invocation.getArgument(0));
                                }).when(writeFlow).cut(any(Http2FrameData.class));
                                doAnswer(_ -> {
                                    creditWaitEntered.countDown();
                                    nativeFlow.blockTillUpdate();
                                    return null;
                                }).when(writeFlow).blockTillUpdate();
                            }
                            streamWriter.writeData(new Http2FrameData(Http2FrameHeader.create(2, Http2FrameTypes.DATA,
                                                                                             Http2Flag.DataFlags.create(
                                                                                                     Http2Flag.END_OF_STREAM),
                                                                                             streamId),
                                                                      BufferData.create(new byte[] {1, 2})),
                                                   writeFlow);
                        } catch (RuntimeException failure) {
                            writeFailure.set(failure);
                        }
                    }
                    return null;
                }).when(handler).init();
                return new SubProtocolResult(true, handler);
            };
            connection = new Http2Connection(context,
                                            Http2Config.builder().flowControlTimeout(flowTimeout).build(),
                                            List.of(selector));
            connection.clientSettings(Http2Settings.builder().add(Http2Setting.INITIAL_WINDOW_SIZE, 1L).build());
        }

        @Override
        public void close() throws InterruptedException {
            releaseFirstCut.countDown();
            aborted.countDown();
            siblingDone.countDown();
            partialWrite.countDown();
            terminalAdmitted.countDown();
            peerGoAwaySelected.countDown();
            creditWaitEntered.countDown();
            connection.close(true);
            awaitFinished();
        }

        private void start() {
            readerThread = Thread.ofVirtual().start(() -> {
                try {
                    connection.handle(mock(Limit.class));
                } catch (Exception failure) {
                    // Match ConnectionHandler's first-wins classification after protocol teardown.
                    readerFailure.set(failure);
                    outcome.compareAndSet(null, ConnectionOutcome.ERROR);
                }
            });
        }

        private void awaitFinished() throws InterruptedException {
            assertThat("connection reader must finish", readerThread.join(Duration.ofSeconds(5)), is(true));
            for (Thread thread : streamThreads) {
                assertThat("stream writer must finish", thread.join(Duration.ofSeconds(5)), is(true));
            }
        }

        private void awaitGraceWait() {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                assertThat("connection reader must remain active until grace is observed", readerThread.isAlive(), is(true));
                if (readerThread.getState() == Thread.State.TIMED_WAITING) {
                    boolean stopping = false;
                    boolean conditionWait = false;
                    for (StackTraceElement frame : readerThread.getStackTrace()) {
                        stopping |= frame.getClassName().equals(Http2TransportObservation.class.getName())
                                && frame.getMethodName().equals("stop");
                        conditionWait |= frame.getMethodName().equals("awaitNanos");
                    }
                    if (stopping && conditionWait) {
                        return;
                    }
                }
                Thread.yield();
            }
            throw new AssertionError("connection reader must enter the terminal-write grace wait");
        }
    }
}
