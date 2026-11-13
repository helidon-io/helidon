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

package io.helidon.http.http2;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.SocketContext;
import io.helidon.http.http2.ConnectionFlowControl.Type;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

class Http2FlowControlCancellationTest {
    private static final int CANCELLED_WRITERS = 128;
    private static final int SURVIVING_WRITERS = 8;
    private static final int PAYLOAD_LENGTH = 13;
    private static final Duration WAIT_TIMEOUT = Duration.ofSeconds(10);

    @ParameterizedTest
    @EnumSource(Type.class)
    @Timeout(30)
    void concurrentGenericClosureKeepsOneCancellation(Type type) throws Exception {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int attempt = 0; attempt < 100; attempt++) {
                    BiConsumer<Integer, Http2WindowUpdate> updates = (_, _) -> { };
                    ConnectionFlowControl connection = switch (type) {
                    case CLIENT -> ConnectionFlowControl.clientBuilder(updates).build();
                    case SERVER -> ConnectionFlowControl.serverBuilder(updates).build();
                    };
                    FlowControl.Outbound outbound = connection.createStreamFlowControl(1, 65535, 16384).outbound();
                    CountDownLatch start = new CountDownLatch(1);
                    Future<Http2Exception> streamClose = executor.submit(() -> {
                        assertThat(start.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                        outbound.streamClosed();
                        return assertThrows(Http2Exception.class, outbound::getRemainingWindowSize);
                    });
                    Future<Http2Exception> connectionClose = executor.submit(() -> {
                        assertThat(start.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                        outbound.connectionClosed();
                        return assertThrows(Http2Exception.class, outbound::getRemainingWindowSize);
                    });
                    start.countDown();
                    Http2Exception failure = streamClose.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                    assertThat(failure.code(), is(Http2ErrorCode.CANCEL));
                    assertThat(connectionClose.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), sameInstance(failure));
                    assertThat(assertThrows(Http2Exception.class, outbound::blockTillUpdate), sameInstance(failure));
                }
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Type.class)
    @Timeout(10)
    void streamClosurePreservesInboundAndSiblingCredit(Type type) {
        BiConsumer<Integer, Http2WindowUpdate> updates = (_, _) -> { };
        ConnectionFlowControl connection = switch (type) {
        case CLIENT -> ConnectionFlowControl.clientBuilder(updates).build();
        case SERVER -> ConnectionFlowControl.serverBuilder(updates).build();
        };
        StreamFlowControl stream = connection.createStreamFlowControl(1, 65535, 16384);
        StreamFlowControl sibling = connection.createStreamFlowControl(3, 65535, 16384);
        stream.outbound().streamClosed();

        Http2Exception failure = assertThrows(Http2Exception.class, stream.outbound()::getRemainingWindowSize);
        assertThat(failure.code(), is(Http2ErrorCode.CANCEL));
        assertThat(assertThrows(Http2Exception.class, stream.outbound()::blockTillUpdate), sameInstance(failure));
        stream.inbound().decrementWindowSize(1);
        stream.inbound().incrementWindowSize(1);
        assertThat(stream.inbound().getRemainingWindowSize(), is(65535));
        assertThat(sibling.outbound().getRemainingWindowSize(), is(65535));
        sibling.outbound().blockTillUpdate();
        sibling.outbound().decrementWindowSize(1);
        assertThat(sibling.outbound().getRemainingWindowSize(), is(65534));
    }

    @ParameterizedTest(name = "{0}, connection closes first={1}")
    @CsvSource({"CLIENT, true", "SERVER, true", "CLIENT, false", "SERVER, false"})
    @Timeout(10)
    void laterGenericClosurePreservesFirstCancellation(Type type, boolean connectionClosesFirst) {
        BiConsumer<Integer, Http2WindowUpdate> updates = (_, _) -> { };
        ConnectionFlowControl connection = switch (type) {
        case CLIENT -> ConnectionFlowControl.clientBuilder(updates).build();
        case SERVER -> ConnectionFlowControl.serverBuilder(updates).build();
        };
        StreamFlowControl stream = connection.createStreamFlowControl(1, 65535, 16384);
        if (connectionClosesFirst) {
            stream.outbound().connectionClosed();
        } else {
            stream.outbound().streamClosed();
        }
        Http2Exception failure = assertThrows(Http2Exception.class, stream.outbound()::getRemainingWindowSize);
        assertThat(failure.code(), is(Http2ErrorCode.CANCEL));

        stream.outbound().streamClosed();
        stream.outbound().connectionClosed();

        assertThat(assertThrows(Http2Exception.class, stream.outbound()::getRemainingWindowSize), sameInstance(failure));
        assertThat(assertThrows(Http2Exception.class, stream.outbound()::blockTillUpdate), sameInstance(failure));
    }

    @ParameterizedTest(name = "{0}, depleted connection window={1}, connection closed={2}")
    @CsvSource({"CLIENT, true, true", "SERVER, true, true", "CLIENT, false, true", "SERVER, false, true",
                "CLIENT, true, false", "SERVER, true, false", "CLIENT, false, false", "SERVER, false, false"})
    @Timeout(30)
    void awakenedWriterObservesStableGenericClosure(Type type,
                                                   boolean depletedConnection,
                                                   boolean connectionClosed) throws Exception {
        BiConsumer<Integer, Http2WindowUpdate> updates = (_, _) -> { };
        var builder = switch (type) {
        case CLIENT -> ConnectionFlowControl.clientBuilder(updates);
        case SERVER -> ConnectionFlowControl.serverBuilder(updates);
        };
        ConnectionFlowControl connection = builder.blockTimeout(Duration.ofSeconds(40)).build();
        StreamFlowControl stream = connection.createStreamFlowControl(1, 65535, 16384);
        if (depletedConnection) {
            connection.outbound().decrementWindowSize(connection.outbound().getRemainingWindowSize());
        } else {
            stream.outbound().resetStreamWindowSize(0);
        }
        FutureTask<Http2Exception> observed = new FutureTask<>(() ->
                assertThrows(Http2Exception.class, stream.outbound()::blockTillUpdate));
        Thread waiter = Thread.ofPlatform().unstarted(observed);

        try {
            waiter.start();
            awaitCreditWait(ManagementFactory.getThreadMXBean(), waiter);
            if (connectionClosed) {
                stream.outbound().connectionClosed();
            } else {
                stream.outbound().streamClosed();
            }
            Http2Exception failure = assertThrows(Http2Exception.class, stream.outbound()::getRemainingWindowSize);
            assertThat(failure.code(), is(Http2ErrorCode.CANCEL));
            assertThat(observed.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), sameInstance(failure));

            stream.outbound().streamClosed();
            stream.outbound().connectionClosed();

            assertThat(assertThrows(Http2Exception.class, stream.outbound()::getRemainingWindowSize), sameInstance(failure));
            assertThat(assertThrows(Http2Exception.class, stream.outbound()::blockTillUpdate), sameInstance(failure));
        } finally {
            stopWaiters(List.of(waiter));
        }
    }

    @ParameterizedTest
    @EnumSource(Type.class)
    @Timeout(40)
    void cancellationPreservesUnrelatedConnectionCreditWaiters(Type type) throws Exception {
        cancellationLeavesSiblingWaitersUsable(type);
    }

    @ParameterizedTest
    @EnumSource(Type.class)
    @Timeout(40)
    void cancellationSignalsOnlyTargetConnectionWaiters(Type type) throws Exception {
        var builder = switch (type) {
        case CLIENT -> ConnectionFlowControl.clientBuilder((_, _) -> { });
        case SERVER -> ConnectionFlowControl.serverBuilder((_, _) -> { });
        };
        ConnectionFlowControl connection = builder.blockTimeout(Duration.ofSeconds(60)).build();
        connection.outbound().resetWindowSize(0);
        List<SignalProbe> probes = List.of(new SignalProbe(type, 1, connection),
                                           new SignalProbe(type, 3, connection),
                                           new SignalProbe(type, 5, connection));
        List<Thread> waiters = new ArrayList<>();
        List<FutureTask<Http2Exception>> results = new ArrayList<>();
        try {
            for (SignalProbe probe : probes) {
                FutureTask<Http2Exception> result = new FutureTask<>(() ->
                        assertThrows(Http2Exception.class,
                                     () -> connection.blockTillOutboundUpdate(System.nanoTime(), probe)));
                Thread waiter = Thread.ofPlatform().unstarted(result);
                waiters.add(waiter);
                results.add(result);
                waiter.start();
                assertThat("the native wait must check its stream", probe.initialCheck.await(
                        WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                // checkFailure runs under the native update lock. Reacquiring it after the latch proves that
                // awaitNanos registered and released the lock. Resetting an already-zero window signals nothing.
                connection.outbound().resetWindowSize(0);
            }

            SignalProbe target = probes.getFirst();
            target.streamClosed();
            Http2Exception cancellation = results.getFirst().get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(cancellation.code(), is(Http2ErrorCode.CANCEL));
            assertThat(assertThrows(Http2Exception.class, target::getRemainingWindowSize), sameInstance(cancellation));
            assertThat(connection.outbound().getRemainingWindowSize(), is(0));

            // Keep credit zero; interrupt and await every sibling's completion before inspecting its checks.
            // An unsignalled condition waiter throws on interruption without another check.
            // If signal already transferred it (even if it has not run), ConditionObject returns normally and
            // restores interrupt status, so the native loop must checkFailure again before its next await.
            // Future completion and the joins below complete the observation; no timed absence or park counts are used.
            for (int i = 1; i < waiters.size(); i++) {
                waiters.get(i).interrupt();
            }
            for (int i = 1; i < results.size(); i++) {
                Http2Exception interrupted = results.get(i).get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(interrupted.code(), is(Http2ErrorCode.FLOW_CONTROL));
                assertThat(interrupted.getMessage(), is("Flow control update wait interrupted."));
            }
            stopWaiters(waiters);
            for (int i = 1; i < probes.size(); i++) {
                assertThat("cancellation must not signal sibling stream " + (i * 2 + 1),
                           probes.get(i).checks, is(1));
            }
            assertThat(connection.outbound().getRemainingWindowSize(), is(0));
        } finally {
            stopWaiters(waiters);
        }
    }

    @ParameterizedTest
    @EnumSource(Type.class)
    @Timeout(40)
    void connectionCreditRotatesBetweenStreamsWithMultipleWriters(Type type) throws Exception {
        BiConsumer<Integer, Http2WindowUpdate> updates = (_, _) -> { };
        var builder = switch (type) {
        case CLIENT -> ConnectionFlowControl.clientBuilder(updates);
        case SERVER -> ConnectionFlowControl.serverBuilder(updates);
        };
        ConnectionFlowControl connection = builder.blockTimeout(Duration.ofSeconds(40)).build();
        connection.outbound().decrementWindowSize(connection.outbound().getRemainingWindowSize());
        StreamFlowControl first = connection.createStreamFlowControl(1, 65535, 16384);
        StreamFlowControl sibling = connection.createStreamFlowControl(3, 65535, 16384);
        List<StreamFlowControl> streams = List.of(first, sibling, first);
        LinkedBlockingQueue<Http2FrameData> writtenFrames = new LinkedBlockingQueue<>();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData data = invocation.getArgument(0);
            Http2FrameHeader header = Http2FrameHeader.create(data);
            writtenFrames.add(new Http2FrameData(header, BufferData.create(data.readBytes())));
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        List<Thread> waiters = new ArrayList<>();
        List<Future<Boolean>> writes = new ArrayList<>();
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();

        try {
            for (int index = 0; index < streams.size(); index++) {
                StreamFlowControl stream = streams.get(index);
                int streamId = index == 1 ? 3 : 1;
                byte[] payload = {(byte) index};
                FutureTask<Boolean> result = new FutureTask<>(() -> {
                    writer.writeData(dataFrame(streamId, payload), stream.outbound());
                    return Thread.currentThread().isInterrupted();
                });
                Thread waiter = Thread.ofPlatform().unstarted(result);
                waiters.add(waiter);
                writes.add(result);
                waiter.start();
                // Positive stream credit leaves only the native connection condition as a timed wait.
                // Park A1, then B1, then A2 before granting any connection credit.
                awaitCreditWait(threads, waiter);
            }
            assertThat(writtenFrames, empty());

            for (int index = 0; index < writes.size(); index++) {
                connection.incrementOutboundConnectionWindowSize(1);
                Http2FrameData written = writtenFrames.poll(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat("each byte of connection credit must release a writer", written, notNullValue());
                assertThat(written.header().type(), is(Http2FrameType.DATA));
                assertThat("stream B must progress before the second writer of stream A",
                           written.header().streamId(), is(index == 1 ? 3 : 1));
                assertThat(written.data().readBytes(), is(new byte[] {(byte) index}));
                // The frame callback can precede credit accounting. Complete the actual write before the next grant.
                awaitWriters(List.of(writes.get(index)));
                assertThat(connection.outbound().getRemainingWindowSize(), is(0));
                for (int pending = index + 1; pending < writes.size(); pending++) {
                    assertThat("writers without connection credit must remain blocked", writes.get(pending).isDone(), is(false));
                }
            }
            assertThat(writtenFrames, empty());
        } finally {
            stopWaiters(waiters);
        }
    }

    @Test
    @Timeout(10)
    void cancellationTakesPrecedenceOverAnExpiredServerStall() {
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((_, _) -> { })
                .blockTimeout(Duration.ofSeconds(1))
                .build();
        StreamFlowControl stream = connection.createStreamFlowControl(1, 65535, 16384);
        stream.outbound().resetStreamWindowSize(0);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), mock(DataWriter.class), List.of());

        Http2Exception failure = assertThrows(Http2Exception.class,
                                              () -> writer.writeDataGuarded(dataFrame(1, new byte[] {42}),
                                                                            stream.outbound(), stream,
                                                                            current -> {
                                                                                current.outbound().streamClosed();
                                                                                try {
                                                                                    TimeUnit.MILLISECONDS.sleep(1100);
                                                                                } catch (InterruptedException e) {
                                                                                    throw new AssertionError(e);
                                                                                }
                                                                            }, _ -> { }));

        assertThat("cancellation must not become a connection-closing flow-control timeout",
                   failure.code(), is(Http2ErrorCode.CANCEL));
        assertThat(assertThrows(Http2Exception.class, stream.outbound()::getRemainingWindowSize), sameInstance(failure));
    }

    @ParameterizedTest(name = "{0}, depleted connection window={1}")
    @CsvSource({"CLIENT, true", "SERVER, true", "CLIENT, false", "SERVER, false"})
    @Timeout(45)
    void cancellationWakesSharedStreamWritersAndPreservesOtherStreams(Type type, boolean depletedConnection) throws Exception {
        BiConsumer<Integer, Http2WindowUpdate> unexpectedUpdate = (streamId, update) -> {
            throw new AssertionError("Unexpected inbound window update for stream " + streamId + ": " + update);
        };
        var builder = switch (type) {
        case CLIENT -> ConnectionFlowControl.clientBuilder(unexpectedUpdate);
        case SERVER -> ConnectionFlowControl.serverBuilder(unexpectedUpdate);
        };
        ConnectionFlowControl connection = builder.blockTimeout(Duration.ofSeconds(40)).build();
        StreamFlowControl cancelledStream = connection.createStreamFlowControl(1, 65535, 16384);
        if (depletedConnection) {
            connection.outbound().decrementWindowSize(connection.outbound().getRemainingWindowSize());
        } else {
            cancelledStream.outbound().resetStreamWindowSize(0);
        }
        int initialCredit = connection.outbound().getRemainingWindowSize();
        CountDownLatch cancelledStalled = new CountDownLatch(CANCELLED_WRITERS);
        CountDownLatch survivingStalled = new CountDownLatch(SURVIVING_WRITERS);
        Queue<Http2FrameData> writtenFrames = new ConcurrentLinkedQueue<>();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData data = invocation.getArgument(0);
            Http2FrameHeader header = Http2FrameHeader.create(data);
            writtenFrames.add(new Http2FrameData(header, BufferData.create(data.readBytes())));
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        List<Future<Boolean>> cancelledWrites = new ArrayList<>(CANCELLED_WRITERS);
        List<Future<Boolean>> survivingWrites = new ArrayList<>(SURVIVING_WRITERS);
        Map<Integer, byte[]> expectedPayloads = new HashMap<>();

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int index = 0; index < CANCELLED_WRITERS; index++) {
                    cancelledWrites.add(executor.submit(() -> {
                        Http2Exception failure = assertThrows(Http2Exception.class,
                                                               () -> writeAwaitingCredit(writer, dataFrame(1, new byte[PAYLOAD_LENGTH]),
                                                                                         cancelledStream.outbound(),
                                                                                         cancelledStalled));
                        assertThat(failure.code(), is(Http2ErrorCode.CANCEL));
                        assertThat(assertThrows(Http2Exception.class, cancelledStream.outbound()::getRemainingWindowSize),
                                   sameInstance(failure));
                        return Thread.currentThread().isInterrupted();
                    }));
                }
                for (int index = 0; index < SURVIVING_WRITERS; index++) {
                    int streamId = index * 2 + 3;
                    byte[] payload = new byte[PAYLOAD_LENGTH];
                    Arrays.fill(payload, (byte) streamId);
                    expectedPayloads.put(streamId, payload);
                    StreamFlowControl survivingStream = connection.createStreamFlowControl(streamId, 65535, 16384);
                    survivingWrites.add(executor.submit(() -> {
                        writeAwaitingCredit(writer, dataFrame(streamId, payload), survivingStream.outbound(), survivingStalled);
                        return Thread.currentThread().isInterrupted();
                    }));
                }

                assertThat("every cancelled writer reached its flow-control stall",
                           cancelledStalled.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                           is(true));
                if (depletedConnection) {
                    assertThat("every surviving writer reached its connection-window stall",
                               survivingStalled.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                               is(true));
                    assertThat(writtenFrames, empty());
                } else {
                    awaitWriters(survivingWrites);
                }
                int creditBeforeCancellation = connection.outbound().getRemainingWindowSize();

                cancelledStream.outbound().streamClosed();
                Http2Exception cancellation = assertThrows(Http2Exception.class,
                                                           cancelledStream.outbound()::getRemainingWindowSize);
                assertThat(cancellation.code(), is(Http2ErrorCode.CANCEL));

                awaitWriters(cancelledWrites);
                assertThat(connection.outbound().getRemainingWindowSize(), is(creditBeforeCancellation));
                Http2Exception subsequentFailure = assertThrows(Http2Exception.class,
                                                                 () -> writer.writeData(dataFrame(1, new byte[PAYLOAD_LENGTH]),
                                                                                        cancelledStream.outbound()));
                assertThat(subsequentFailure, sameInstance(cancellation));

                int expectedBytes = SURVIVING_WRITERS * PAYLOAD_LENGTH;
                if (depletedConnection) {
                    assertThat(writtenFrames, empty());
                    for (Future<Boolean> survivingWrite : survivingWrites) {
                        assertThat(survivingWrite.isDone(), is(false));
                    }
                    connection.incrementOutboundConnectionWindowSize(expectedBytes);
                    awaitWriters(survivingWrites);
                }

                assertThat(writtenFrames, hasSize(SURVIVING_WRITERS));
                Set<Integer> writtenStreams = new HashSet<>();
                int writtenBytes = 0;
                for (Http2FrameData frame : writtenFrames) {
                    assertThat(frame.header().type(), is(Http2FrameType.DATA));
                    assertThat(expectedPayloads, hasKey(frame.header().streamId()));
                    assertThat(frame.header().length(), is(PAYLOAD_LENGTH));
                    assertThat(frame.data().readBytes(), is(expectedPayloads.get(frame.header().streamId())));
                    writtenStreams.add(frame.header().streamId());
                    writtenBytes += frame.header().length();
                }
                assertThat(writtenStreams, is(expectedPayloads.keySet()));
                assertThat(writtenBytes, is(expectedBytes));
                assertThat(connection.outbound().getRemainingWindowSize(),
                           is(depletedConnection ? 0 : initialCredit - expectedBytes));
            } finally {
                executor.shutdownNow();
            }
        }
    }

    private static void cancellationLeavesSiblingWaitersUsable(Type type) throws Exception {
        BiConsumer<Integer, Http2WindowUpdate> updates = (_, _) -> { };
        var builder = switch (type) {
        case CLIENT -> ConnectionFlowControl.clientBuilder(updates);
        case SERVER -> ConnectionFlowControl.serverBuilder(updates);
        };
        ConnectionFlowControl connection = builder.blockTimeout(Duration.ofSeconds(40)).build();
        connection.outbound().decrementWindowSize(connection.outbound().getRemainingWindowSize());
        StreamFlowControl cancelled = connection.createStreamFlowControl(1, 65535, 16384);
        StreamFlowControl sibling = connection.createStreamFlowControl(3, 65535, 16384);
        StreamFlowControl otherSibling = connection.createStreamFlowControl(5, 65535, 16384);
        FutureTask<Boolean> cancelledWait = new FutureTask<>(() -> {
            cancelled.outbound().blockTillUpdate();
            return Thread.currentThread().isInterrupted();
        });
        Thread cancelledThread = Thread.ofPlatform().unstarted(cancelledWait);
        List<Thread> waiters = new ArrayList<>();
        List<Future<Boolean>> survivingWaits = new ArrayList<>();
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();

        try {
            waiters.add(cancelledThread);
            cancelledThread.start();
            awaitCreditWait(threads, cancelledThread);
            List<Runnable> creditWaits = List.of(sibling.outbound()::blockTillUpdate,
                                                otherSibling.outbound()::blockTillUpdate,
                                                connection.outbound()::blockTillUpdate);
            for (Runnable creditWait : creditWaits) {
                FutureTask<Boolean> result = new FutureTask<>(() -> {
                    creditWait.run();
                    return Thread.currentThread().isInterrupted();
                });
                Thread waiter = Thread.ofPlatform().unstarted(result);
                waiters.add(waiter);
                survivingWaits.add(result);
                waiter.start();
                // This task has no other timed wait; observe its native credit wait before cancelling the target.
                // This readiness check does not assert anything about later wakeups.
                awaitCreditWait(threads, waiter);
            }

            cancelled.outbound().streamClosed();
            Http2Exception cancellation = assertThrows(Http2Exception.class, cancelled.outbound()::getRemainingWindowSize);
            assertThat(cancellation.code(), is(Http2ErrorCode.CANCEL));

            ExecutionException failure = assertThrows(ExecutionException.class,
                                                      () -> cancelledWait.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
            assertThat(failure.getCause(), sameInstance(cancellation));
            // This is functional coverage only: siblings cannot complete without credit,
            // and must still complete normally after a later credit grant.
            for (Future<Boolean> survivingWait : survivingWaits) {
                assertThat(survivingWait.isDone(), is(false));
            }
            assertThat(connection.outbound().getRemainingWindowSize(), is(0));

            connection.incrementOutboundConnectionWindowSize(1);
            awaitWriters(survivingWaits);
            assertThat("standalone credit waits do not consume credit", connection.outbound().getRemainingWindowSize(), is(1));
        } finally {
            stopWaiters(waiters);
        }
    }

    private static ThreadInfo awaitCreditWait(ThreadMXBean threads, Thread waiter) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT_TIMEOUT.toNanos();
        ThreadInfo info;
        do {
            info = threads.getThreadInfo(waiter.threadId());
            if (info != null && info.getThreadState() == Thread.State.TIMED_WAITING) {
                return info;
            }
            TimeUnit.MILLISECONDS.sleep(1);
        } while (waiter.isAlive() && System.nanoTime() < deadline);
        assertThat("credit waiter must remain alive until cancellation or a credit update", info, notNullValue());
        assertThat("credit waiter must reach its timed condition wait", info.getThreadState(), is(Thread.State.TIMED_WAITING));
        return info;
    }

    private static void stopWaiters(List<Thread> waiters) throws InterruptedException {
        waiters.forEach(Thread::interrupt);
        long deadline = System.nanoTime() + WAIT_TIMEOUT.toNanos();
        for (Thread waiter : waiters) {
            waiter.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
            assertThat("credit waiter must terminate during cleanup", waiter.isAlive(), is(false));
        }
    }

    private static Http2FrameData dataFrame(int streamId, byte[] payload) {
        Http2FrameHeader header = Http2FrameHeader.create(payload.length,
                                                         Http2FrameTypes.DATA,
                                                         Http2Flag.DataFlags.create(0),
                                                         streamId);
        return new Http2FrameData(header, BufferData.create(payload));
    }

    private static void awaitWriters(List<Future<Boolean>> writes) throws Exception {
        long deadline = System.nanoTime() + WAIT_TIMEOUT.toNanos();
        for (Future<Boolean> write : writes) {
            assertThat("flow-control cancellation must not interrupt a writing thread",
                       write.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS),
                       is(false));
        }
    }

    private static void writeAwaitingCredit(Http2ConnectionWriter writer,
                                            Http2FrameData frame,
                                            FlowControl.Outbound outbound,
                                            CountDownLatch stalled) {
        var observed = new AtomicBoolean();
        writer.writeDataGuarded(frame, outbound, observed, first -> {
            if (outbound.getRemainingWindowSize() == 0 && first.compareAndSet(false, true)) {
                stalled.countDown();
            }
        }, _ -> { });
    }

    private static final class SignalProbe extends FlowControlImpl.Outbound {
        private final CountDownLatch initialCheck = new CountDownLatch(1);
        private int checks;

        private SignalProbe(Type type, int streamId, ConnectionFlowControl connection) {
            super(type, streamId, connection);
        }

        @Override
        void checkFailure() {
            checks++;
            initialCheck.countDown();
            super.checkFailure();
        }
    }

}
