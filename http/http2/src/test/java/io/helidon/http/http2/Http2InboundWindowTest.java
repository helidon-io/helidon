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

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.junit.jupiter.api.Assertions.assertAll;

class Http2InboundWindowTest {
    private static final int WAIT_SECONDS = 10;

    @ParameterizedTest
    @CsvSource({"0, 65536, 32769", "1, 65536, 32769"})
    void batchesSingleByteCreditAboveTheWindowThreshold(int streamId, int initialWindowSize, int batchSize) {
        List<Integer> updates = new ArrayList<>();
        WindowSize.Inbound window = window(streamId, initialWindowSize, updates);
        int watermark = batchSize - 1;

        for (int batch = 0; batch < 2; batch++) {
            window.decrementWindowSize(batchSize);
            for (int byteCount = 0; byteCount < watermark; byteCount++) {
                window.incrementWindowSize(1);
            }
            assertThat("single-byte reads must not each produce a WINDOW_UPDATE", updates, hasSize(batch));

            window.incrementWindowSize(1);

            assertThat("crossing the watermark must advertise all accumulated credit", updates, hasSize(batch + 1));
            assertThat("the advertised increment must equal the consumed bytes", updates.get(batch), is(batchSize));
            assertThat("returning the received bytes must restore the local window",
                       window.getRemainingWindowSize(), is(initialWindowSize));
        }
    }

    @ParameterizedTest
    @CsvSource({"0, 1", "0, 32767", "0, 32768", "0, 65535", "1, 1", "1, 32768", "1, 65535"})
    void immediatelyReturnsCreditBelowTheWindowThreshold(int streamId, int initialWindowSize) {
        List<Integer> updates = new ArrayList<>();
        WindowSize.Inbound window = window(streamId, initialWindowSize, updates);

        for (int byteCount = 0; byteCount < 3; byteCount++) {
            window.decrementWindowSize(1);
            window.incrementWindowSize(1);

            assertThat("small windows need immediate credit to keep the peer progressing", updates, hasSize(byteCount + 1));
            assertThat("the advertised increment must equal the consumed byte", updates.get(byteCount), is(1));
            assertThat(window.getRemainingWindowSize(), is(initialWindowSize));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 32_767, 32_768, 65_535})
    void doesNotWriteZeroCredit(int initialWindowSize) {
        List<Integer> updates = new ArrayList<>();
        WindowSize.Inbound window = window(0, initialWindowSize, updates);

        assertThat(window.incrementWindowSize(0), is((long) initialWindowSize));

        assertThat("HTTP/2 forbids zero-increment WINDOW_UPDATE frames", updates, empty());
        assertThat(window.getRemainingWindowSize(), is(initialWindowSize));
    }

    @Test
    @Timeout(30)
    void preservesConcurrentConnectionCreditWhileUpdateWriterIsBlocked() throws Exception {
        int initialWindow = 65_536;
        int firstBatch = initialWindow / 2 + 1;
        Queue<Integer> updates = new ConcurrentLinkedQueue<>();
        CountDownLatch firstUpdateEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstUpdate = new CountDownLatch(1);
        AtomicInteger updateCount = new AtomicInteger();
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((streamId, update) -> {
            assertThat("shared connection credit must target stream zero", streamId, is(0));
            updates.add(update.windowSizeIncrement());
            if (updateCount.incrementAndGet() == 1) {
                firstUpdateEntered.countDown();
                try {
                    assertThat("the first WINDOW_UPDATE writer must be released",
                               releaseFirstUpdate.await(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("The first WINDOW_UPDATE writer was interrupted", e);
                }
            }
        }).initialWindowSize(initialWindow).build();
        connection.decrementInboundConnectionWindowSize(initialWindow);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Future<Long> firstReturn = executor.submit(() -> connection.incrementInboundConnectionWindowSize(firstBatch));
            assertThat("the first consumer must reach the WINDOW_UPDATE writer",
                       firstUpdateEntered.await(WAIT_SECONDS, TimeUnit.SECONDS), is(true));

            Future<Long> concurrentReturn = executor.submit(() -> connection.incrementInboundConnectionWindowSize(1));
            concurrentReturn.get(WAIT_SECONDS, TimeUnit.SECONDS);
            List<Integer> updatesWhileBlocked = List.copyOf(updates);
            releaseFirstUpdate.countDown();
            firstReturn.get(WAIT_SECONDS, TimeUnit.SECONDS);

            // The first update permits two more received bytes, making a second complete batch available for return.
            connection.decrementInboundConnectionWindowSize(2);
            connection.incrementInboundConnectionWindowSize(firstBatch - 1);

            assertThat("a concurrent return must not advertise the batch already reserved by the blocked writer",
                       updatesWhileBlocked, contains(firstBatch));
            assertThat("the concurrent byte must survive the first write and be advertised exactly once",
                       updates, contains(firstBatch, firstBatch));
            assertThat("all received bytes must be restored to the connection window",
                       connection.inbound().getRemainingWindowSize(), is(initialWindow));
        } finally {
            releaseFirstUpdate.countDown();
            executor.shutdownNow();
            assertThat("all credit-return tasks must terminate",
                       executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
        }
    }

    @Test
    @Timeout(30)
    void returnsConnectionCreditBeforeABlockedStreamUpdate() throws Exception {
        ConnectionFlowControl peer = ConnectionFlowControl.clientBuilder((streamId, update) -> {
            throw new AssertionError("Unexpected peer receive-window update");
        }).initialWindowSize(8).build();
        StreamFlowControl sibling = peer.createStreamFlowControl(3, 8, WindowSize.DEFAULT_MAX_FRAME_SIZE);
        peer.outbound().decrementWindowSize(peer.outbound().getRemainingWindowSize());
        CountDownLatch streamUpdateEntered = new CountDownLatch(1);
        CountDownLatch releaseStreamUpdate = new CountDownLatch(1);
        ConnectionFlowControl receiver = ConnectionFlowControl.serverBuilder((streamId, update) -> {
            if (streamId == 0) {
                peer.outbound().incrementWindowSize(update.windowSizeIncrement());
            } else {
                assertThat(streamId, is(1));
                streamUpdateEntered.countDown();
                try {
                    assertThat("the stream update must be released",
                               releaseStreamUpdate.await(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Stream update writer interrupted", e);
                }
            }
        }).initialWindowSize(8).build();
        StreamFlowControl receivedStream = receiver.createStreamFlowControl(1, 8, WindowSize.DEFAULT_MAX_FRAME_SIZE);
        receivedStream.inbound().decrementWindowSize(1);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Future<?> creditReturn = executor.submit(() -> receivedStream.inbound().incrementWindowSize(1));
            assertThat("the stream-specific update reached its writer",
                       streamUpdateEntered.await(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
            assertThat("returned connection credit must be usable before the stream update completes",
                       sibling.outbound().getRemainingWindowSize(), is(1));
            releaseStreamUpdate.countDown();
            creditReturn.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } finally {
            releaseStreamUpdate.countDown();
            executor.shutdownNow();
            assertThat("the credit-return task must terminate",
                       executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
        }
    }

    @Test
    @Timeout(30)
    void preservesBatchSizeAndCreditUnderContention() throws Exception {
        int workerCount = 4;
        int framesPerWorker = 10_000;
        int frameSize = WindowSize.DEFAULT_MAX_FRAME_SIZE;
        int initialWindowSize = workerCount * frameSize;
        int watermark = initialWindowSize / 2;
        AtomicLong advertisedCredit = new AtomicLong();
        AtomicInteger updateCount = new AtomicInteger();
        AtomicInteger smallestIncrement = new AtomicInteger(Integer.MAX_VALUE);
        WindowSize.Inbound window = WindowSize.createInbound(ConnectionFlowControl.Type.SERVER,
                                                             0,
                                                             initialWindowSize,
                                                             frameSize,
                                                             (streamId, update) -> {
                                                                 assertThat(streamId, is(0));
                                                                 int increment = update.windowSizeIncrement();
                                                                 advertisedCredit.addAndGet(increment);
                                                                 updateCount.incrementAndGet();
                                                                 smallestIncrement.accumulateAndGet(increment, Math::min);
                                                             });
        CountDownLatch workersReady = new CountDownLatch(workerCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> workers = new ArrayList<>(workerCount);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            for (int worker = 0; worker < workerCount; worker++) {
                workers.add(executor.submit(() -> {
                    workersReady.countDown();
                    assertThat("all consumers must start together", start.await(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
                    for (int frame = 0; frame < framesPerWorker; frame++) {
                        assertThat("at most one frame per consumer may be awaiting consumption",
                                   window.decrementWindowSize(frameSize), greaterThanOrEqualTo(0));
                        window.incrementWindowSize(frameSize);
                    }
                    return framesPerWorker;
                }));
            }
            assertThat("every credit-return consumer must be ready",
                       workersReady.await(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
            start.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
            assertAll("all credit-return consumers must complete",
                      workers.stream().map(worker -> (Executable) () ->
                              assertThat(worker.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS),
                                         is(framesPerWorker))));

            long returnedCredit = (long) workerCount * framesPerWorker * frameSize;
            long pendingCredit = returnedCredit - advertisedCredit.get();
            assertThat("credit must not be advertised more than once", pendingCredit, greaterThanOrEqualTo(0L));
            assertThat("only a batch below the update threshold may remain pending",
                       pendingCredit, lessThanOrEqualTo((long) watermark));
            assertThat("all consumers must return their received bytes",
                       window.getRemainingWindowSize(), is(initialWindowSize));
            if (pendingCredit > 0) {
                int additionalCredit = (int) (watermark + 1 - pendingCredit);
                assertThat("the peer must have enough advertised credit for the final DATA",
                           (long) additionalCredit, lessThanOrEqualTo(initialWindowSize - pendingCredit));
                window.decrementWindowSize(additionalCredit);
                window.incrementWindowSize(additionalCredit);
                returnedCredit += additionalCredit;
            }

            assertThat("the consumers must produce WINDOW_UPDATE frames", updateCount.get(), greaterThan(0));
            assertThat("every advertised batch must still exceed the watermark under contention",
                       smallestIncrement.get(), greaterThan(watermark));
            assertThat("all returned credit, including the final pending batch, must be advertised exactly once",
                       advertisedCredit.get(), is(returnedCredit));
            assertThat(window.getRemainingWindowSize(), is(initialWindowSize));
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertThat("all contending credit-return tasks must terminate",
                       executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
        }
    }

    private static WindowSize.Inbound window(int streamId, int initialWindowSize, List<Integer> updates) {
        return WindowSize.createInbound(ConnectionFlowControl.Type.SERVER,
                                        streamId,
                                        initialWindowSize,
                                        WindowSize.DEFAULT_MAX_FRAME_SIZE,
                                        (updatedStreamId, update) -> {
                                            assertThat("credit must retain its stream id", updatedStreamId, is(streamId));
                                            updates.add(update.windowSizeIncrement());
                                        });
    }
}
