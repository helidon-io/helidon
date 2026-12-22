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

package io.helidon.webserver;

import java.time.Duration;
import java.util.concurrent.locks.ReentrantLock;

import io.helidon.common.Api;
import io.helidon.webserver.spi.ServerConnection;

/**
 * Coordinates a protocol reader and its concurrent requests with the listener's idle sweep.
 * The first request starts with an active reader. Between requests, the listener can claim an idle connection
 * until the protocol reader acquires activity to process application data. Transport reads, including reads
 * of a partial TLS record, can occur during this idle interval. Admission and the idle claim use the same lock.
 */
@Api.Internal
public final class ConnectionActivity {
    private final ReentrantLock lock = new ReentrantLock();
    // The reader is active except while waiting for the first byte of the next message.
    private int active = 1;
    private long lastCompletion;
    private boolean completed;
    private boolean expired;
    // Used only by the reader and its synchronous data listener.
    private boolean readerWaiting;

    private ConnectionActivity() {
    }

    /**
     * Create activity tracking for a connection starting its first request.
     *
     * @return connection activity
     */
    public static ConnectionActivity create() {
        return new ConnectionActivity();
    }

    /**
     * Register work before processing input or handing a request to another thread.
     *
     * @return whether the connection is still accepting work
     */
    public boolean start() {
        lock.lock();
        try {
            if (expired) {
                return false;
            }
            active++;
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Record the completion of previously registered work.
     */
    public void finish() {
        finish(true);
    }

    /**
     * Wait for input at a protocol message boundary. The reader resumes ownership before it parses any bytes.
     *
     * @param ctx connection context
     * @param messageCompleted whether reaching this boundary completes a request or message
     * @return whether the reader can process the input
     */
    public boolean awaitInput(ConnectionContext ctx, boolean messageCompleted) {
        if (ctx.dataReader().available() > 0) {
            return true;
        }
        finish(messageCompleted);
        readerWaiting = true;
        boolean accepted;
        try {
            ctx.awaitNextMessage();
        } finally {
            accepted = resumeReader();
        }
        return accepted;
    }

    /**
     * Resume the reader when bytes arrive, before calling a receive listener.
     * The reader retains ownership when the enclosing message-boundary wait returns.
     *
     * @return whether the reader can process the input
     */
    public boolean resumeReader() {
        if (readerWaiting && start()) {
            readerWaiting = false;
        }
        return !readerWaiting;
    }

    /**
     * Current uninterrupted idle time.
     *
     * @return elapsed time since the last completion, or zero while processing a request
     */
    public Duration idleTime() {
        lock.lock();
        try {
            return elapsed();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Claim an idle connection for closure before its reader can resume processing.
     *
     * @param timeout allowed idle time
     * @param listener receives the close request while request admission is blocked
     * @return whether the connection was claimed
     */
    public boolean tryClaimIdleTimeout(Duration timeout, ServerConnection.IdleTimeoutListener listener) {
        lock.lock();
        try {
            if (active == 0 && completed && !expired && elapsed().compareTo(timeout) > 0) {
                expired = listener.closeRequest();
                return expired;
            }
            return false;
        } finally {
            lock.unlock();
        }
    }

    private void finish(boolean requestCompleted) {
        lock.lock();
        try {
            active--;
            if (requestCompleted) {
                completed = true;
                lastCompletion = System.nanoTime();
            }
        } finally {
            lock.unlock();
        }
    }

    private Duration elapsed() {
        return active == 0 && completed ? Duration.ofNanos(System.nanoTime() - lastCompletion) : Duration.ZERO;
    }
}
