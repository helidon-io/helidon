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
    // The first close publishes its failure (if any) to readers outside the lock.
    private RuntimeException failure;
    private volatile boolean closed;

    StreamBuffer(Http2ClientStream stream, int streamId) {
        this.stream = stream;
        this.streamId = streamId;
    }

    InboundItem poll(Duration timeout) {
        checkFailure();
        try {
            // Block deque thread when queue is empty
            // avoid CPU burning
            if (!dequeSemaphore.tryAcquire(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new StreamTimeoutException(stream, streamId, timeout);
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException("Interrupted while waiting for data", e);
        }
        try {
            streamLock.lock();
            checkFailure();
            return buffer.poll();
        } finally {
            streamLock.unlock();
        }
    }

    void checkFailure() {
        if (closed) {
            if (failure != null) {
                throw failure;
            }
            throw new IllegalStateException("Response closed");
        }
    }

    boolean push(Http2FrameData frameData) {
        return push(new InboundData(frameData));
    }

    void pushTrailers(Http2Headers headers, boolean endOfStream) {
        push(new InboundTrailers(headers, endOfStream));
    }

    void fail(RuntimeException failure) {
        close(failure, false);
    }

    int failAndDiscard(RuntimeException failure) {
        return close(failure, true);
    }

    int closeAndDiscard() {
        return close(null, true);
    }

    private int close(RuntimeException failure, boolean discard) {
        streamLock.lock();
        try {
            if (!closed) {
                this.failure = failure;
                closed = true;
            }
            if (!discard) {
                return 0;
            }
            buffer.clear();
            return unprocessedDataLength.getAndSet(0);
        } finally {
            streamLock.unlock();
            dequeSemaphore.release();
        }
    }

    void dataProcessed(int dataLength) {
        unprocessedDataLength.addAndGet(-dataLength);
    }

    private boolean push(InboundItem item) {
        try {
            streamLock.lock();
            if (closed) {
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

    boolean hasUnprocessedData() {
        return unprocessedDataLength.get() != 0;
    }

    sealed interface InboundItem permits InboundData, InboundTrailers {
    }

    record InboundData(Http2FrameData frameData) implements InboundItem {
    }

    record InboundTrailers(Http2Headers trailers, boolean endOfStream) implements InboundItem {
    }
}
