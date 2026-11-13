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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.SocketContext;
import io.helidon.http.http2.ConnectionFlowControl.Type;
import io.helidon.http.http2.Http2ConnectionWriter.DataWriteObserver;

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
    void latestExplicitCancellationWinsAndPreservesInboundCredit(Type type) {
        BiConsumer<Integer, Http2WindowUpdate> updates = (streamId, update) -> { };
        ConnectionFlowControl connection = switch (type) {
        case CLIENT -> ConnectionFlowControl.clientBuilder(updates).build();
        case SERVER -> ConnectionFlowControl.serverBuilder(updates).build();
        };
        StreamFlowControl stream = connection.createStreamFlowControl(1, 65535, 16384);
        StreamFlowControl sibling = connection.createStreamFlowControl(3, 65535, 16384);
        Http2Exception first = new Http2Exception(Http2ErrorCode.CANCEL, "Generic cancellation");
        ResetFailure reset = new ResetFailure();

        stream.cancelOutbound(first);
        assertThat(assertThrows(Http2Exception.class, stream.outbound()::getRemainingWindowSize), sameInstance(first));
        stream.cancelOutbound(reset);
        assertThrows(NullPointerException.class, () -> stream.cancelOutbound(null));

        assertThat(assertThrows(ResetFailure.class, stream.outbound()::getRemainingWindowSize), sameInstance(reset));
        assertThat(assertThrows(ResetFailure.class, stream.outbound()::blockTillUpdate), sameInstance(reset));
        stream.inbound().decrementWindowSize(1);
        stream.inbound().incrementWindowSize(1);
        assertThat(stream.inbound().getRemainingWindowSize(), is(65535));
        assertThat(sibling.outbound().getRemainingWindowSize(), is(65535));

        // Explicit callers own the final failure; there is no priority for a specific subtype or code.
        stream.cancelOutbound(first);
        assertThat(assertThrows(Http2Exception.class, stream.outbound()::getRemainingWindowSize), sameInstance(first));
        assertThat(assertThrows(Http2Exception.class, stream.outbound()::blockTillUpdate), sameInstance(first));
    }

    @ParameterizedTest(name = "{0}, depleted connection window={1}")
    @CsvSource({"CLIENT, true", "SERVER, true", "CLIENT, false", "SERVER, false"})
    @Timeout(30)
    void awakenedWriterCanObserveEarlierCancellation(Type type, boolean depletedConnection) throws Exception {
        BiConsumer<Integer, Http2WindowUpdate> updates = (streamId, update) -> { };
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
        Http2Exception first = new Http2Exception(Http2ErrorCode.CANCEL, "First cancellation");
        ResetFailure reset = new ResetFailure();
        FutureTask<Http2Exception> observed = new FutureTask<>(() ->
                assertThrows(Http2Exception.class, stream.outbound()::blockTillUpdate));
        Thread waiter = Thread.ofPlatform().unstarted(observed);

        try {
            waiter.start();
            awaitCreditWait(ManagementFactory.getThreadMXBean(), waiter);
            stream.cancelOutbound(first);
            assertThat(observed.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), sameInstance(first));

            stream.cancelOutbound(reset);

            assertThat(assertThrows(ResetFailure.class, stream.outbound()::getRemainingWindowSize), sameInstance(reset));
            assertThat(assertThrows(ResetFailure.class, stream.outbound()::blockTillUpdate), sameInstance(reset));
            assertThat(observed.get(), sameInstance(first));
        } finally {
            stopWaiters(List.of(waiter));
        }
    }

    @ParameterizedTest
    @EnumSource(Type.class)
    @Timeout(40)
    void cancellationPreservesUnrelatedConnectionCreditWaiters(Type type) throws Exception {
        assertCancellationPreservesUnrelatedWaiters(type);
    }

    @ParameterizedTest
    @EnumSource(Type.class)
    @Timeout(40)
    void connectionCreditRotatesBetweenStreamsWithMultipleWriters(Type type) throws Exception {
        BiConsumer<Integer, Http2WindowUpdate> updates = (streamId, update) -> { };
        var builder = switch (type) {
        case CLIENT -> ConnectionFlowControl.clientBuilder(updates);
        case SERVER -> ConnectionFlowControl.serverBuilder(updates);
        };
        ConnectionFlowControl connection = builder.blockTimeout(Duration.ofSeconds(40)).build();
        connection.outbound().decrementWindowSize(connection.outbound().getRemainingWindowSize());
        LinkedBlockingQueue<Http2FrameData> writtenFrames = new LinkedBlockingQueue<>();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData data = invocation.getArgument(0);
            Http2FrameHeader header = Http2FrameHeader.create(data);
            writtenFrames.add(new Http2FrameData(header, BufferData.create(data.readBytes())));
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = type == Type.SERVER
                ? new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of(), connection)
                : new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        StreamFlowControl first = connection.createStreamFlowControl(1, 65535, 16384);
        StreamFlowControl sibling = connection.createStreamFlowControl(3, 65535, 16384);
        List<StreamFlowControl> streams = List.of(first, sibling, first);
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
            writer.connectionClosed();
        }
    }

    @Test
    @Timeout(10)
    void cancellationTakesPrecedenceOverAnExpiredServerStall() {
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((streamId, update) -> { })
                .blockTimeout(Duration.ofSeconds(1))
                .build();
        StreamFlowControl stream = connection.createStreamFlowControl(1, 65535, 16384);
        stream.outbound().resetStreamWindowSize(0);
        Http2Exception cancellation = new Http2Exception(Http2ErrorCode.STREAM_CLOSED, "Stream was reset");
        DataWriteObserver observer = mock(DataWriteObserver.class);
        doAnswer(invocation -> {
            stream.cancelOutbound(cancellation);
            TimeUnit.MILLISECONDS.sleep(1100);
            return null;
        }).when(observer).stalled();
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), mock(DataWriter.class), List.of());

        Http2Exception failure = assertThrows(Http2Exception.class,
                                              () -> writer.writeData(dataFrame(1, new byte[] {42}),
                                                                     stream.outbound(),
                                                                     observer));

        assertThat("cancellation must not become a connection-closing flow-control timeout", failure, sameInstance(cancellation));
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
        Http2Exception cancellation = new Http2Exception(Http2ErrorCode.CANCEL, "Request upload cancelled");
        StallObserver cancelledObserver = new StallObserver(CANCELLED_WRITERS, false);
        StallObserver survivingObserver = new StallObserver(SURVIVING_WRITERS, true);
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
                                                               () -> writer.writeData(dataFrame(1, new byte[PAYLOAD_LENGTH]),
                                                                                      cancelledStream.outbound(),
                                                                                      cancelledObserver));
                        assertThat(failure, sameInstance(cancellation));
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
                        writer.writeData(dataFrame(streamId, payload), survivingStream.outbound(), survivingObserver);
                        return Thread.currentThread().isInterrupted();
                    }));
                }

                assertThat("every cancelled writer reached its flow-control stall",
                           cancelledObserver.stalled.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                           is(true));
                if (depletedConnection) {
                    assertThat("every surviving writer reached its connection-window stall",
                               survivingObserver.stalled.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                               is(true));
                    assertThat(writtenFrames, empty());
                } else {
                    awaitWriters(survivingWrites);
                }
                int creditBeforeCancellation = connection.outbound().getRemainingWindowSize();

                cancelledStream.cancelOutbound(cancellation);

                awaitWriters(cancelledWrites);
                assertThat(cancelledObserver.ended.get(), is(CANCELLED_WRITERS));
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
                    assertThat(survivingObserver.ended.get(), is(SURVIVING_WRITERS));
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

    private static void assertCancellationPreservesUnrelatedWaiters(Type type) throws Exception {
        BiConsumer<Integer, Http2WindowUpdate> updates = (streamId, update) -> { };
        var builder = switch (type) {
        case CLIENT -> ConnectionFlowControl.clientBuilder(updates);
        case SERVER -> ConnectionFlowControl.serverBuilder(updates);
        };
        ConnectionFlowControl connection = builder.blockTimeout(Duration.ofSeconds(40)).build();
        connection.outbound().decrementWindowSize(connection.outbound().getRemainingWindowSize());
        StreamFlowControl cancelled = connection.createStreamFlowControl(1, 65535, 16384);
        StreamFlowControl sibling = connection.createStreamFlowControl(3, 65535, 16384);
        StreamFlowControl otherSibling = connection.createStreamFlowControl(5, 65535, 16384);
        Http2Exception cancellation = new Http2Exception(Http2ErrorCode.CANCEL, "Cancel only stream 1");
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
                // This task has no other timed wait: TIMED_WAITING means it reached the native credit condition.
                awaitCreditWait(threads, waiter);
            }

            cancelled.cancelOutbound(cancellation);

            ExecutionException failure = assertThrows(ExecutionException.class,
                                                      () -> cancelledWait.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
            assertThat(failure.getCause(), sameInstance(cancellation));
            // Functional progress is separate from the signaling contract tested by Http2TargetedWakeupTest.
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

    private static final class ResetFailure extends Http2Exception {
        private ResetFailure() {
            super(Http2ErrorCode.STREAM_CLOSED, "Typed peer reset");
        }
    }

    private static final class StallObserver implements DataWriteObserver {
        private final CountDownLatch stalled;
        private final AtomicInteger ended = new AtomicInteger();
        private final boolean expectedCompletion;

        private StallObserver(int writerCount, boolean expectedCompletion) {
            this.stalled = new CountDownLatch(writerCount);
            this.expectedCompletion = expectedCompletion;
        }

        @Override
        public void stalled() {
            assertThat(Thread.currentThread().isVirtual(), is(true));
            stalled.countDown();
        }

        @Override
        public void stallEnded(boolean completed) {
            assertThat(completed, is(expectedCompletion));
            ended.incrementAndGet();
        }
    }
}
