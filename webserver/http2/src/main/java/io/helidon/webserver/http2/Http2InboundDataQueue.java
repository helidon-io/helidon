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

import java.util.ArrayDeque;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import io.helidon.common.buffers.BufferData;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameTypes;

/**
 * Non-blocking connection-to-stream DATA handoff with a shared connection budget.
 */
final class Http2InboundDataQueue {
    private static final DataFrame TERMINATING_FRAME =
            new DataFrame(Http2FrameHeader.create(0,
                                                  Http2FrameTypes.DATA,
                                                  Http2Flag.DataFlags.create(Http2Flag.DataFlags.END_OF_STREAM),
                                                  0), BufferData.empty());
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition dataAvailable = lock.newCondition();
    private final ArrayDeque<DataFrame> queue = new ArrayDeque<>();
    private final InboundDataBudget budget;
    private DataFrame inFlight;
    private boolean finished;
    private boolean terminalDelivered;
    private boolean aborted;
    private boolean eventPending;

    Http2InboundDataQueue(InboundDataBudget budget) {
        this.budget = budget;
    }

    OfferResult offer(Http2FrameHeader header, BufferData data) {
        lock.lock();
        try {
            if (finished || aborted) {
                return OfferResult.CLOSED;
            }
            if (!budget.tryAcquire(header.length())) {
                return OfferResult.BUDGET_EXHAUSTED;
            }
            queue.add(new DataFrame(header, data));
            dataAvailable.signal();
            return OfferResult.ACCEPTED;
        } finally {
            lock.unlock();
        }
    }

    DataFrame take() throws InterruptedException {
        return (DataFrame) take(false);
    }

    StreamEvent takeEvent() throws InterruptedException {
        return take(true);
    }

    void requestEvent() {
        lock.lock();
        try {
            if (!aborted) {
                eventPending = true;
                dataAvailable.signal();
            }
        } finally {
            lock.unlock();
        }
    }

    void complete(DataFrame frame, Runnable consumed) {
        lock.lock();
        try {
            if (inFlight != frame) {
                return;
            }
            // Clearing inFlight is the completion linearization point. Completion owns the stream-credit callback
            // once it claims the frame; an abort that claimed it first leaves inFlight clear and suppresses the
            // callback. Run the callback outside this lock because it may acquire the connection writer lock.
            inFlight = null;
            budget.release(1, frame.flowControlLength());
        } finally {
            lock.unlock();
        }
        consumed.run();
    }

    void finish() {
        lock.lock();
        try {
            finished = true;
            dataAvailable.signalAll();
        } finally {
            lock.unlock();
        }
    }

    long abortAndDrain() {
        lock.lock();
        try {
            if (aborted) {
                return 0;
            }
            aborted = true;
            eventPending = false;
            long discarded = 0;
            int permits = 0;
            if (inFlight != null) {
                discarded = inFlight.flowControlLength();
                inFlight = null;
                permits++;
            }
            DataFrame frame;
            while ((frame = queue.poll()) != null) {
                discarded += frame.flowControlLength();
                permits++;
            }
            if (permits > 0) {
                budget.release(permits, discarded);
            }
            dataAvailable.signalAll();
            return discarded;
        } finally {
            lock.unlock();
        }
    }

    private StreamEvent take(boolean includeEvents) throws InterruptedException {
        lock.lockInterruptibly();
        try {
            while (true) {
                if (aborted) {
                    return null;
                }
                if (includeEvents && eventPending) {
                    eventPending = false;
                    return ControlEvent.PENDING;
                }
                if (!queue.isEmpty()) {
                    DataFrame frame = queue.remove();
                    inFlight = frame;
                    return frame;
                }
                if (finished && !terminalDelivered) {
                    terminalDelivered = true;
                    return TERMINATING_FRAME;
                }
                dataAvailable.await();
            }
        } finally {
            lock.unlock();
        }
    }

    enum ControlEvent implements StreamEvent {
        PENDING
    }

    enum OfferResult {
        ACCEPTED,
        CLOSED,
        BUDGET_EXHAUSTED
    }

    sealed interface StreamEvent permits DataFrame, ControlEvent {
    }

    record DataFrame(Http2FrameHeader header, BufferData data) implements StreamEvent {
        int flowControlLength() {
            return header.length();
        }
    }
}
