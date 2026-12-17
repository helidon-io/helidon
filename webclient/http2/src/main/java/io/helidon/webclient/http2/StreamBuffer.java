/*
 * Copyright (c) 2023, 2026 Oracle and/or its affiliates.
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

package io.helidon.webclient.http2;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2Headers;

class StreamBuffer {

    private final Lock streamLock = new ReentrantLock();
    private final Semaphore dequeSemaphore = new Semaphore(1);
    private final Queue<InboundItem> buffer = new ArrayDeque<>();
    private final Http2ClientStream stream;
    private final int streamId;
    private final AtomicInteger unprocessedDataLength = new AtomicInteger();
    private volatile RuntimeException failure;

    StreamBuffer(Http2ClientStream stream, int streamId) {
        this.stream = stream;
        this.streamId = streamId;
    }

    InboundItem poll(Duration timeout) {
        return poll(timeout, false);
    }

    // Preserve queued payload-bearing frames. A zero timeout probes only framing already available.
    InboundItem pollFraming(Duration timeout) {
        return poll(timeout, true);
    }

    private InboundItem poll(Duration timeout, boolean framingOnly) {
        RuntimeException failure = this.failure;
        if (failure != null) {
            throw failure;
        }
        try {
            // Block deque thread when queue is empty
            // avoid CPU burning
            if (!dequeSemaphore.tryAcquire(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                if (framingOnly && timeout.isZero()) {
                    return null;
                }
                throw new StreamTimeoutException(stream, streamId, timeout);
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException("Interrupted while waiting for data", e);
        }
        try {
            streamLock.lock();
            failure = this.failure;
            if (failure != null) {
                throw failure;
            }
            InboundItem item = buffer.peek();
            if (framingOnly && Http2ClientStream.hasPayload(item)) {
                // Leave payload queued so cancellation returns its flow-control credit.
                dequeSemaphore.release();
                return item;
            }
            return buffer.poll();
        } finally {
            streamLock.unlock();
        }
    }

    boolean push(Http2FrameData frameData) {
        return push(new InboundData(frameData));
    }

    void pushTrailers(Http2Headers headers, boolean endOfStream) {
        push(new InboundTrailers(headers, endOfStream));
    }

    void fail(RuntimeException failure) {
        try {
            streamLock.lock();
            if (this.failure == null) {
                this.failure = failure;
            }
        } finally {
            streamLock.unlock();
            dequeSemaphore.release();
        }
    }

    RuntimeException failure() {
        return failure;
    }

    int failAndDiscard(RuntimeException failure) {
        int discardedDataLength;
        try {
            streamLock.lock();
            if (this.failure == null) {
                this.failure = failure;
            }
            discardedDataLength = unprocessedDataLength.getAndSet(0);
            buffer.clear();
        } finally {
            streamLock.unlock();
            dequeSemaphore.release();
        }
        return discardedDataLength;
    }

    void dataProcessed(int dataLength) {
        unprocessedDataLength.addAndGet(-dataLength);
    }

    private boolean push(InboundItem item) {
        try {
            streamLock.lock();
            if (failure != null) {
                return false;
            }
            buffer.add(item);
            if (item instanceof InboundData inboundData) {
                unprocessedDataLength.addAndGet(inboundData.frameData().header().length());
            }
        } finally {
            streamLock.unlock();
        }
        // Release deque threads only after accepting the item.
        dequeSemaphore.release();
        return true;
    }

    sealed interface InboundItem permits InboundData, InboundTrailers {
    }

    record InboundData(Http2FrameData frameData) implements InboundItem {
    }

    record InboundTrailers(Http2Headers trailers, boolean endOfStream) implements InboundItem {
    }
}
