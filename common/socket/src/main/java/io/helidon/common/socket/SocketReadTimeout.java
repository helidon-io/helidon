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

package io.helidon.common.socket;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Deadlines for blocking reads on one channel. A pending timer is reused across successive reads.
 */
final class SocketReadTimeout implements ReadableByteChannel {
    private static final System.Logger LOGGER = System.getLogger(SocketReadTimeout.class.getName());
    private static final ScheduledThreadPoolExecutor SCHEDULER = createScheduler();
    private static final ThreadFactory EXPIRY_THREADS = Thread.ofVirtual()
            .name("helidon-socket-read-expiry-", 0)
            .inheritInheritableThreadLocals(false)
            .factory();

    private final SocketChannel channel;
    private final long timeoutNanos;
    private final ReentrantLock readLock = new ReentrantLock();
    private final ReentrantLock stateLock = new ReentrantLock();

    private ScheduledFuture<?> timer;
    private long started;
    private boolean reading;
    private boolean atMessageBoundary;
    private int waitingStreams;
    private State state = State.OPEN;

    SocketReadTimeout(SocketChannel channel, Duration timeout) {
        this.channel = Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative()) {
            throw new IllegalArgumentException("Read timeout must not be negative");
        }
        this.timeoutNanos = TimeUnit.NANOSECONDS.convert(timeout);
    }

    static void configureNativeTimeout(Socket socket, Duration timeout) throws IOException {
        if (timeout.isNegative()) {
            throw new IllegalArgumentException("Read timeout must not be negative");
        }
        socket.setSoTimeout(timeout.isZero() ? 0 : Math.clamp(TimeUnit.MILLISECONDS.convert(timeout), 1, Integer.MAX_VALUE));
    }

    @Override
    public boolean isOpen() {
        stateLock.lock();
        try {
            return state == State.OPEN && channel.isOpen();
        } finally {
            stateLock.unlock();
        }
    }

    @Override
    public void close() throws IOException {
        stateLock.lock();
        try {
            if (state == State.OPEN) {
                stop(State.CLOSED);
                if (reading) {
                    channel.close();
                }
            }
        } finally {
            stateLock.unlock();
        }
    }

    @Override
    public int read(ByteBuffer buffer) throws IOException {
        return read(buffer, false);
    }

    int read(ByteBuffer buffer, boolean idleWait) throws IOException {
        // Serialize before arming so a second reader cannot replace the first reader's deadline.
        readLock.lock();
        try {
            startRead(idleWait);
            try {
                return channel.read(buffer);
            } finally {
                finishRead();
            }
        } finally {
            readLock.unlock();
        }
    }

    // The blocking socket reader owns its input stream. Only concurrent demand needs a timer here.
    int readNextMessage(InputStream input, byte[] buffer, int offset, int length) throws IOException {
        Socket socket = channel.socket();
        int timeout = socket.getSoTimeout();
        startRead(true);
        try {
            socket.setSoTimeout(0);
            return input.read(buffer, offset, length);
        } finally {
            try {
                finishRead();
            } finally {
                if (isOpen()) {
                    socket.setSoTimeout(timeout);
                }
            }
        }
    }

    // The socket owner takes care of transport shutdown after releasing the timer.
    void release() {
        stateLock.lock();
        try {
            if (state == State.OPEN) {
                stop(State.RELEASED);
            }
        } finally {
            stateLock.unlock();
        }
    }

    void readDemand(boolean waiting) {
        stateLock.lock();
        try {
            if (waiting) {
                waitingStreams++;
                if (waitingStreams == 1 && reading && atMessageBoundary && state == State.OPEN) {
                    // A stream needs data after the connection reader has already begun waiting.
                    arm();
                }
            } else {
                waitingStreams--;
            }
        } finally {
            stateLock.unlock();
        }
    }

    private static ScheduledThreadPoolExecutor createScheduler() {
        var threadFactory = Thread.ofPlatform()
                .daemon()
                .name("helidon-socket-read-timer")
                .inheritInheritableThreadLocals(false)
                .factory();
        var scheduler = new ScheduledThreadPoolExecutor(1, threadFactory);
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    private void startRead(boolean idleWait) throws IOException {
        stateLock.lock();
        try {
            if (state != State.OPEN) {
                throw new ClosedChannelException();
            }
            reading = true;
            atMessageBoundary = idleWait;
            if (!idleWait || waitingStreams > 0) {
                arm();
            }
        } finally {
            stateLock.unlock();
        }
    }

    private void arm() {
        started = System.nanoTime();
        if (timer == null && timeoutNanos != 0) {
            scheduleCheck();
        }
    }

    private void finishRead() throws IOException {
        stateLock.lock();
        try {
            reading = false;
            if (state == State.EXPIRED) {
                throw new SocketTimeoutException("Socket read timed out");
            }
            if (state == State.CLOSED) {
                throw new AsynchronousCloseException();
            }
        } finally {
            stateLock.unlock();
        }
    }

    private void stop(State reason) {
        state = reason;
        if (timer != null) {
            timer.cancel(false);
            timer = null;
        }
    }

    private void scheduleCheck() {
        // Keep the timer thread free to dispatch other sockets while a check takes the lock or closes the channel.
        long remaining = timeoutNanos - (System.nanoTime() - started);
        timer = SCHEDULER.schedule(() -> EXPIRY_THREADS.newThread(this::check).start(), remaining, TimeUnit.NANOSECONDS);
    }

    private void check() {
        stateLock.lock();
        try {
            timer = null;
            if (state != State.OPEN || !reading || (atMessageBoundary && waitingStreams == 0)) {
                return;
            }
            if (System.nanoTime() - started < timeoutNanos) {
                // A later read is pending. Its timeout starts from its own call to read().
                scheduleCheck();
                return;
            }
            state = State.EXPIRED;
            channel.close();
        } catch (IOException e) {
            LOGGER.log(System.Logger.Level.TRACE, "Failed to close a socket after its read timed out", e);
        } finally {
            stateLock.unlock();
        }
    }

    private enum State {
        OPEN,
        RELEASED,
        CLOSED,
        EXPIRED
    }
}
