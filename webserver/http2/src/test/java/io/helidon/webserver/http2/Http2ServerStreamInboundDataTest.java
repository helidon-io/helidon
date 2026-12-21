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

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.common.buffers.BufferData;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.webserver.ConnectionContext;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class Http2ServerStreamInboundDataTest {
    private final ConnectionContext context = mock(ConnectionContext.class);

    @Test
    void waitingForEntityDataRegistersDemandUntilFrameArrives() throws Exception {
        var waiting = new CountDownLatch(1);
        doAnswer(_ -> {
            waiting.countDown();
            return null;
        }).when(context).readDemand(true);
        var queue = new Http2ServerStream.InboundDataQueue(new InboundDataBudget(1, 1), context);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var frame = executor.submit(() -> queue.take());
            try {
                assertThat("stream is waiting for input", waiting.await(5, TimeUnit.SECONDS), is(true));
                assertThat(queue.offer(header(1), BufferData.create(new byte[] {1})),
                           is(Http2ServerStream.InboundDataQueue.OfferResult.ACCEPTED));
                assertThat(frame.get(5, TimeUnit.SECONDS).flowControlLength(), is(1));
            } finally {
                queue.abortAndDrain();
            }
        }
        var order = inOrder(context);
        order.verify(context).readDemand(true);
        order.verify(context).readDemand(false);
        order.verifyNoMoreInteractions();
    }

    @Test
    void finalDataAllowsControlEventsWithoutFurtherReadDemand() throws Exception {
        var queue = new Http2ServerStream.InboundDataQueue(new InboundDataBudget(1, 1), context);
        var flags = Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM);
        var header = Http2FrameHeader.create(1, Http2FrameTypes.DATA, flags, 1);
        var data = BufferData.create(new byte[] {1});
        assertThat(queue.offer(header, data), is(Http2ServerStream.InboundDataQueue.OfferResult.ACCEPTED));

        var frame = (Http2ServerStream.DataFrame) queue.takeEvent();
        assertThat(frame.header(), sameInstance(header));
        assertThat(frame.data(), sameInstance(data));
        queue.complete(frame, () -> { });

        var next = new FutureTask<>(queue::takeEvent);
        Thread waiter = Thread.ofVirtual().start(next);
        try {
            awaitParkedWorker(waiter);
            queue.requestEvent();
            var event = next.get(5, TimeUnit.SECONDS);
            assertThat(event, notNullValue());
            assertThat(event, not(instanceOf(Http2ServerStream.DataFrame.class)));
            verifyNoMoreInteractions(context);
        } finally {
            queue.abortAndDrain();
        }
    }

    @Test
    void controlEventsDoNotConsumeDataBudgetOrRestoreCredit() throws InterruptedException {
        var budget = new InboundDataBudget(1, 8);
        var queue = new Http2ServerStream.InboundDataQueue(budget, context);
        assertThat(queue.offer(header(8), BufferData.create(new byte[8])),
                   is(Http2ServerStream.InboundDataQueue.OfferResult.ACCEPTED));
        for (int i = 0; i < 10_000; i++) {
            queue.requestEvent();
        }

        assertThat(queue.takeEvent(), not(instanceOf(Http2ServerStream.DataFrame.class)));
        assertThat(budget.availableFrames(), is(0));
        assertThat(budget.availableBytes(), is(0L));
        var frame = (Http2ServerStream.DataFrame) queue.takeEvent();
        assertThat(frame.flowControlLength(), is(8));
        queue.requestEvent();
        assertThat(queue.abortAndDrain(), is(8L));
        queue.requestEvent();
        assertThat(queue.takeEvent(), nullValue());
        var credited = new AtomicBoolean();
        queue.complete(frame, () -> credited.set(true));
        assertThat("abort suppresses stale DATA credit", credited.get(), is(false));
        assertThat(budget.availableFrames(), is(1));
        assertThat(budget.availableBytes(), is(8L));
    }

    @Test
    void frameBudgetIsConnectionWideNonBlockingAndPreservesFrames() throws InterruptedException {
        var budget = new InboundDataBudget(2, 100);
        var queue = new Http2ServerStream.InboundDataQueue(budget, context);
        var peerQueue = new Http2ServerStream.InboundDataQueue(budget, context);
        Http2FrameHeader firstHeader = header(8);
        BufferData firstData = BufferData.create(new byte[8]);
        Http2FrameHeader secondHeader = header(12);
        BufferData secondData = BufferData.create(new byte[12]);
        Http2FrameHeader thirdHeader = header(4);
        BufferData thirdData = BufferData.create(new byte[4]);

        assertThat(queue.offer(firstHeader, firstData), is(Http2ServerStream.InboundDataQueue.OfferResult.ACCEPTED));
        assertThat(peerQueue.offer(secondHeader, secondData),
                   is(Http2ServerStream.InboundDataQueue.OfferResult.ACCEPTED));
        assertThat(queue.offer(thirdHeader, thirdData),
                   is(Http2ServerStream.InboundDataQueue.OfferResult.BUDGET_EXHAUSTED));

        Http2ServerStream.DataFrame first = queue.take();
        assertThat(first.header(), sameInstance(firstHeader));
        assertThat(first.data(), sameInstance(firstData));
        queue.complete(first, () -> { });
        assertThat(budget.availableFrames(), is(1));
        assertThat(budget.availableBytes(), is(88L));
        assertThat(queue.offer(thirdHeader, thirdData), is(Http2ServerStream.InboundDataQueue.OfferResult.ACCEPTED));

        Http2ServerStream.DataFrame second = peerQueue.take();
        assertThat(second.header(), sameInstance(secondHeader));
        assertThat(second.data(), sameInstance(secondData));
        peerQueue.complete(second, () -> { });
        Http2ServerStream.DataFrame third = queue.take();
        assertThat(third.header(), sameInstance(thirdHeader));
        assertThat(third.data(), sameInstance(thirdData));
        queue.complete(third, () -> { });
        assertThat(budget.availableFrames(), is(2));
        assertThat(budget.availableBytes(), is(100L));
    }

    @Test
    void byteBudgetIsWeightedAndReleasedForPeers() {
        var budget = new InboundDataBudget(10, 8);
        var queue = new Http2ServerStream.InboundDataQueue(budget, context);
        var peerQueue = new Http2ServerStream.InboundDataQueue(budget, context);
        Http2FrameHeader fullBudget = header(8);
        Http2FrameHeader peerFrame = header(1);
        assertThat(queue.offer(fullBudget, BufferData.create(new byte[8])),
                   is(Http2ServerStream.InboundDataQueue.OfferResult.ACCEPTED));

        assertThat(peerQueue.offer(peerFrame, BufferData.create(new byte[1])),
                   is(Http2ServerStream.InboundDataQueue.OfferResult.BUDGET_EXHAUSTED));
        assertThat(queue.abortAndDrain(), is(8L));
        assertThat(peerQueue.offer(peerFrame, BufferData.create(new byte[1])),
                   is(Http2ServerStream.InboundDataQueue.OfferResult.ACCEPTED));

        assertThat(peerQueue.abortAndDrain(), is(1L));
        assertThat(budget.availableFrames(), is(10));
        assertThat(budget.availableBytes(), is(8L));
    }

    @Test
    void abortOwnsQueuedAndInFlightCredit() throws InterruptedException {
        var budget = new InboundDataBudget(2, 20);
        var queue = new Http2ServerStream.InboundDataQueue(budget, context);
        Http2FrameHeader first = header(8);
        Http2FrameHeader second = header(12);
        assertThat(queue.offer(first, BufferData.create(new byte[8])),
                   is(Http2ServerStream.InboundDataQueue.OfferResult.ACCEPTED));
        assertThat(queue.offer(second, BufferData.create(new byte[12])),
                   is(Http2ServerStream.InboundDataQueue.OfferResult.ACCEPTED));

        Http2ServerStream.DataFrame inFlight = queue.take();
        assertThat(queue.abortAndDrain(), is(20L));
        assertThat(budget.availableFrames(), is(2));
        assertThat(budget.availableBytes(), is(20L));

        AtomicBoolean consumed = new AtomicBoolean();
        queue.complete(inFlight, () -> consumed.set(true));
        assertThat(consumed.get(), is(false));
        assertThat(queue.abortAndDrain(), is(0L));
        assertThat(queue.offer(first, BufferData.create(new byte[8])),
                   is(Http2ServerStream.InboundDataQueue.OfferResult.CLOSED));
        assertThat(queue.take(), nullValue());
    }

    @Test
    void completionCallbackDoesNotHoldQueueLock() throws InterruptedException {
        var budget = new InboundDataBudget(1, 8);
        var queue = new Http2ServerStream.InboundDataQueue(budget, context);
        assertThat(queue.offer(header(8), BufferData.create(new byte[8])),
                   is(Http2ServerStream.InboundDataQueue.OfferResult.ACCEPTED));
        Http2ServerStream.DataFrame frame = queue.take();
        CountDownLatch callbackStarted = new CountDownLatch(1);
        CountDownLatch releaseCallback = new CountDownLatch(1);
        CountDownLatch completionFinished = new CountDownLatch(1);
        CountDownLatch abortFinished = new CountDownLatch(1);
        AtomicReference<Long> discarded = new AtomicReference<>();
        AtomicBoolean callbackInterrupted = new AtomicBoolean();
        Thread completion = Thread.ofVirtual().start(() -> {
            queue.complete(frame, () -> {
                callbackStarted.countDown();
                try {
                    releaseCallback.await();
                } catch (InterruptedException e) {
                    callbackInterrupted.set(true);
                    Thread.currentThread().interrupt();
                }
            });
            completionFinished.countDown();
        });

        assertThat(callbackStarted.await(5, TimeUnit.SECONDS), is(true));
        Thread abort = Thread.ofVirtual().start(() -> {
            discarded.set(queue.abortAndDrain());
            abortFinished.countDown();
        });
        try {
            assertThat("abort is not blocked by the completion callback",
                       abortFinished.await(5, TimeUnit.SECONDS),
                       is(true));
            assertThat(discarded.get(), is(0L));
            assertThat(completionFinished.getCount(), is(1L));
            assertThat(budget.availableFrames(), is(1));
            assertThat(budget.availableBytes(), is(8L));
        } finally {
            releaseCallback.countDown();
            completion.join();
            abort.join();
        }
        assertThat(callbackInterrupted.get(), is(false));
    }

    @Test
    void terminalIsDeliveredOnceAndAbortWakesWaiter() throws InterruptedException {
        var queue = new Http2ServerStream.InboundDataQueue(new InboundDataBudget(1, 1), context);
        queue.finish();

        Http2ServerStream.DataFrame terminal = queue.take();
        assertThat(terminal.flowControlLength(), is(0));
        assertThat(terminal.header().flags(Http2FrameTypes.DATA).endOfStream(), is(true));

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<Http2ServerStream.DataFrame> result = new AtomicReference<>();
        AtomicReference<InterruptedException> failure = new AtomicReference<>();
        Thread waiter = Thread.ofVirtual().start(() -> {
            started.countDown();
            try {
                result.set(queue.take());
            } catch (InterruptedException e) {
                failure.set(e);
            } finally {
                completed.countDown();
            }
        });

        try {
            assertThat(started.await(5, TimeUnit.SECONDS), is(true));
            awaitParkedWorker(waiter);
        } finally {
            assertThat(queue.abortAndDrain(), is(0L));
        }
        assertThat(completed.await(5, TimeUnit.SECONDS), is(true));
        waiter.join();
        assertThat(failure.get(), nullValue());
        assertThat(result.get(), nullValue());
        verifyNoMoreInteractions(context);
    }

    @Test
    void connectionWideAbortDrainsStreamsAndWakesWorkers() throws InterruptedException {
        var budget = new InboundDataBudget(2, 20);
        var firstQueue = new Http2ServerStream.InboundDataQueue(budget, context);
        var secondQueue = new Http2ServerStream.InboundDataQueue(budget, context);
        assertThat(firstQueue.offer(header(8), BufferData.create(new byte[8])),
                   is(Http2ServerStream.InboundDataQueue.OfferResult.ACCEPTED));
        assertThat(secondQueue.offer(header(12), BufferData.create(new byte[12])),
                   is(Http2ServerStream.InboundDataQueue.OfferResult.ACCEPTED));

        CountDownLatch framesTaken = new CountDownLatch(2);
        CountDownLatch workersExited = new CountDownLatch(2);
        AtomicReference<Http2ServerStream.DataFrame> firstResult = new AtomicReference<>();
        AtomicReference<Http2ServerStream.DataFrame> secondResult = new AtomicReference<>();
        Thread firstWorker = Thread.ofVirtual().start(() -> {
            try {
                firstQueue.take();
                framesTaken.countDown();
                firstResult.set(firstQueue.take());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                workersExited.countDown();
            }
        });
        Thread secondWorker = Thread.ofVirtual().start(() -> {
            try {
                secondQueue.take();
                framesTaken.countDown();
                secondResult.set(secondQueue.take());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                workersExited.countDown();
            }
        });

        assertThat("both workers retained one frame", framesTaken.await(5, TimeUnit.SECONDS), is(true));
        assertThat("workers wait for more DATA", workersExited.await(100, TimeUnit.MILLISECONDS), is(false));
        assertThat(firstQueue.abortAndDrain(), is(8L));
        assertThat(secondQueue.abortAndDrain(), is(12L));

        assertThat("workers exited", workersExited.await(5, TimeUnit.SECONDS), is(true));
        firstWorker.join();
        secondWorker.join();
        assertThat(firstResult.get(), nullValue());
        assertThat(secondResult.get(), nullValue());
        assertThat(budget.availableFrames(), is(2));
        assertThat(budget.availableBytes(), is(20L));
    }

    private static void awaitParkedWorker(Thread waiter) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        Thread.State observed = waiter.getState();
        while (observed != Thread.State.WAITING && observed != Thread.State.TERMINATED && System.nanoTime() < deadline) {
            Thread.sleep(1);
            observed = waiter.getState();
        }
        assertThat("stream worker parked after end-of-stream", observed, is(Thread.State.WAITING));
    }

    private Http2FrameHeader header(int length) {
        return Http2FrameHeader.create(length,
                                       Http2FrameTypes.DATA,
                                       Http2Flag.DataFlags.create(0),
                                       1);
    }
}
