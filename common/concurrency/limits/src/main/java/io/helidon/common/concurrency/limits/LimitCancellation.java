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

package io.helidon.common.concurrency.limits;

import java.util.concurrent.locks.ReentrantLock;

import io.helidon.common.Api;

/**
 * Cancellation of a pending limit acquisition.
 * A cancellation can be shared by sequential acquisitions, with at most one acquisition waiting at a time.
 * Cancellation is permanent and interrupts the thread registered by the acquisition.
 * The acquiring thread retains its interrupt status according to the limit implementation.
 *
 * @see Limit#tryAcquireOutcome(LimitCancellation)
 */
@Api.Preview
public final class LimitCancellation {
    private final ReentrantLock lock = new ReentrantLock();
    private boolean cancelled;
    private Thread waiter;

    private LimitCancellation() {
    }

    /**
     * Create a cancellation for limit acquisitions.
     *
     * @return a new cancellation
     */
    public static LimitCancellation create() {
        return new LimitCancellation();
    }

    /**
     * Cancel pending and future waits. Repeated calls have no additional effect.
     * An acquisition can still return an accepted outcome when a permit is immediately available
     * or becomes available concurrently with cancellation.
     */
    public void cancel() {
        lock.lock();
        try {
            if (!cancelled) {
                cancelled = true;
                if (waiter != null) {
                    waiter.interrupt();
                }
            }
        } finally {
            lock.unlock();
        }
    }

    boolean register() {
        lock.lock();
        try {
            if (waiter != null) {
                throw new IllegalStateException("A limit acquisition is already registered");
            }
            if (cancelled) {
                return false;
            }
            waiter = Thread.currentThread();
            return true;
        } finally {
            lock.unlock();
        }
    }

    Registration register(Limit limit) {
        if (!register()) {
            throw new LimitException("Admission cancelled",
                                     LimitAlgorithm.Outcome.immediateRejection(limit.name(), limit.type()));
        }
        return new Registration();
    }

    void unregister() {
        lock.lock();
        try {
            waiter = null;
        } finally {
            lock.unlock();
        }
    }

    // Close before dispatch or on failure. A later close must leave subsequent acquisitions alone.
    final class Registration implements AutoCloseable {
        private boolean closed;

        @Override
        public void close() {
            lock.lock();
            try {
                if (!closed) {
                    closed = true;
                    waiter = null;
                }
            } finally {
                lock.unlock();
            }
        }
    }
}
