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

import java.net.SocketTimeoutException;
import java.nio.channels.ClosedChannelException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import io.helidon.common.Api;
import io.helidon.common.buffers.BufferData;

/**
 * Enforces a deadline for each complete transport write.
 */
@Api.Internal
public final class WriteTimeoutSocket implements HelidonSocket {
    private static final Consumer<Runnable> CONTROL_WRITE = Runnable::run;

    private final HelidonSocket delegate;
    private final Consumer<BufferData> bufferWrite;
    private final long timeoutNanos;
    private final ScheduledExecutorService scheduler;
    private final Runnable recordTimeout;
    private final Runnable abort;
    private final LongSupplier nanoTime;
    private final ReentrantLock lock = new ReentrantLock();
    private final Write primaryWrite = new Write();
    private TimeoutCheck timeoutTask = new TimeoutCheck();
    private List<Write> overlappingWrites;
    private ScheduledFuture<?> timeoutFuture;
    private long scheduledDeadline;
    private Condition fallbackWakeup;
    private boolean primaryWriteActive;
    private boolean timedOut;
    private boolean closing;
    private boolean closed;

    private WriteTimeoutSocket(HelidonSocket delegate,
                               Duration timeout,
                               ScheduledExecutorService scheduler,
                               Runnable recordTimeout,
                               Runnable abort,
                               LongSupplier nanoTime) {
        this.delegate = Objects.requireNonNull(delegate);
        this.bufferWrite = delegate::write;
        this.timeoutNanos = Objects.requireNonNull(timeout).toNanos();
        if (timeoutNanos <= 0) {
            throw new IllegalArgumentException("Write timeout must be positive");
        }
        this.scheduler = Objects.requireNonNull(scheduler);
        this.recordTimeout = Objects.requireNonNull(recordTimeout);
        this.abort = Objects.requireNonNull(abort);
        this.nanoTime = Objects.requireNonNull(nanoTime);
        if (delegate instanceof TlsNioSocket tlsSocket) {
            tlsSocket.controlWriteGuard(this::writeControl);
        }
    }

    /**
     * Wrap a socket before its first use to enforce a deadline for each complete buffer write.
     * For NIO TLS sockets this also covers handshake and shutdown control buffers.
     *
     * @param delegate socket to wrap
     * @param timeout positive write timeout representable in nanoseconds
     * @param scheduler caller-owned scheduler for checking deadlines
     * @param recordTimeout synchronous callback to record expiry before aborting the connection
     * @param abort action to abort the underlying connection
     * @param nanoTime monotonic clock in nanoseconds
     * @return socket with per-write deadlines
     */
    public static HelidonSocket create(HelidonSocket delegate,
                                       Duration timeout,
                                       ScheduledExecutorService scheduler,
                                       Runnable recordTimeout,
                                       Runnable abort,
                                       LongSupplier nanoTime) {
        return new WriteTimeoutSocket(delegate, timeout, scheduler, recordTimeout, abort, nanoTime);
    }

    @Override
    public void write(BufferData buffer) {
        timedWrite(buffer, bufferWrite, false);
    }

    @Override
    public void close() {
        lock.lock();
        try {
            closing = true;
        } finally {
            lock.unlock();
        }
        boolean closeCompleted = false;
        try {
            // Keep the active write's deadline armed while graceful TLS closure waits for its writer.
            delegate.close();
            closeCompleted = true;
        } finally {
            lock.lock();
            try {
                if (closeCompleted || !hasActiveWrites()) {
                    closed = true;
                    stopTimer();
                }
            } finally {
                lock.unlock();
            }
        }
    }

    @Override
    public void idle() {
        delegate.idle();
    }

    @Override
    public boolean isConnected() {
        return delegate.isConnected();
    }

    @Override
    public byte[] get() {
        return delegate.get();
    }

    @Override
    public PeerInfo remotePeer() {
        return delegate.remotePeer();
    }

    @Override
    public PeerInfo localPeer() {
        return delegate.localPeer();
    }

    @Override
    public boolean isSecure() {
        return delegate.isSecure();
    }

    @Override
    public String socketId() {
        return delegate.socketId();
    }

    @Override
    public String childSocketId() {
        return delegate.childSocketId();
    }

    @Override
    public boolean protocolNegotiated() {
        return delegate.protocolNegotiated();
    }

    @Override
    public String protocol() {
        return delegate.protocol();
    }

    private void writeControl(Runnable send) {
        timedWrite(send, CONTROL_WRITE, true);
    }

    private <T> void timedWrite(T value, Consumer<T> action, boolean control) {
        Write write = beginWrite(control);
        RuntimeException failure = null;
        boolean expired;
        try {
            action.accept(value);
        } catch (RuntimeException e) {
            failure = e;
        } finally {
            expired = completeWrite(write);
        }
        if (expired) {
            throw timeoutException(failure);
        }
        if (failure != null) {
            throw failure;
        }
    }

    private SocketWriterException timeoutException(RuntimeException failure) {
        var exception = new SocketTimeoutException("Socket write exceeded " + Duration.ofNanos(timeoutNanos));
        if (failure != null) {
            exception.initCause(failure);
        }
        return new SocketWriterException(exception);
    }

    private Write beginWrite(boolean control) {
        long started = nanoTime.getAsLong();
        lock.lock();
        try {
            if (timedOut) {
                throw timeoutException(null);
            }
            if (closed || (closing && !control)) {
                throw new SocketWriterException(new ClosedChannelException());
            }
            armTimer(started + timeoutNanos);
            Write write;
            if (!primaryWriteActive) {
                write = primaryWrite;
                primaryWriteActive = true;
            } else {
                write = new Write();
                if (overlappingWrites == null) {
                    overlappingWrites = new ArrayList<>();
                }
                overlappingWrites.add(write);
            }
            write.started = started;
            return write;
        } finally {
            lock.unlock();
        }
    }

    private boolean completeWrite(Write write) {
        boolean shouldAbort = false;
        boolean expired;
        lock.lock();
        try {
            if (write == primaryWrite) {
                primaryWriteActive = false;
            } else {
                overlappingWrites.remove(write);
            }
            expired = timedOut || nanoTime.getAsLong() - write.started >= timeoutNanos;
            if (expired && !timedOut) {
                markTimedOut();
                shouldAbort = true;
                stopTimer();
            }
        } finally {
            lock.unlock();
        }
        if (shouldAbort) {
            abort.run();
        }
        return expired;
    }

    private void markTimedOut() {
        // Record the connection outcome before a returning writer can observe expiry.
        recordTimeout.run();
        timedOut = true;
    }

    private void armTimer(long deadline) {
        if (fallbackWakeup != null) {
            fallbackWakeup.signal();
        } else if (timeoutFuture == null) {
            scheduleTimeout(deadline);
        } else if (deadline - scheduledDeadline < 0) {
            // A write can sample its start first but acquire the lock second.
            timeoutFuture.cancel(false);
            timeoutFuture = null;
            timeoutTask = new TimeoutCheck();
            rearmTimeout(deadline);
        }
    }

    private void stopTimer() {
        if (timeoutFuture != null) {
            timeoutFuture.cancel(false);
            timeoutFuture = null;
        } else if (fallbackWakeup != null) {
            fallbackWakeup.signal();
        }
    }

    private void checkTimeout(TimeoutCheck check) {
        lock.lock();
        try {
            if (check != timeoutTask) {
                return;
            }
            timeoutFuture = null;
            if (closed || timedOut) {
                return;
            }
            if (!hasActiveWrites()) {
                return;
            }
            long now = nanoTime.getAsLong();
            long remaining = remainingWriteTime(now);
            if (remaining > 0) {
                rearmTimeout(now + remaining);
                return;
            }
            markTimedOut();
        } finally {
            lock.unlock();
        }
        // Closing a channel can linger. Keep the shared deadline scheduler available to other sockets.
        Thread.ofVirtual()
                .name("helidon-write-timeout-abort")
                .inheritInheritableThreadLocals(false)
                .start(abort);
    }

    private void rearmTimeout(long deadline) {
        try {
            scheduleTimeout(deadline);
        } catch (RejectedExecutionException _) {
            // Preserve active deadlines while the transport scheduler shuts down.
            fallbackWakeup = lock.newCondition();
            Thread.ofVirtual()
                    .name("helidon-write-timeout-fallback")
                    .inheritInheritableThreadLocals(false)
                    .start(this::runFallbackTimer);
        }
    }

    private void scheduleTimeout(long deadline) {
        scheduledDeadline = deadline;
        long delay = Math.max(0, deadline - nanoTime.getAsLong());
        timeoutFuture = scheduler.schedule(timeoutTask, delay, TimeUnit.NANOSECONDS);
    }

    private boolean hasActiveWrites() {
        return primaryWriteActive || (overlappingWrites != null && !overlappingWrites.isEmpty());
    }

    private long remainingWriteTime(long now) {
        long remaining = Long.MAX_VALUE;
        if (primaryWriteActive) {
            remaining = timeoutNanos - (now - primaryWrite.started);
        }
        if (overlappingWrites != null) {
            for (Write write : overlappingWrites) {
                remaining = Math.min(remaining, timeoutNanos - (now - write.started));
            }
        }
        return remaining;
    }

    private void runFallbackTimer() {
        boolean shouldAbort = false;
        lock.lock();
        try {
            while (!closed && !timedOut && hasActiveWrites()) {
                long remaining = remainingWriteTime(nanoTime.getAsLong());
                if (remaining <= 0) {
                    markTimedOut();
                    shouldAbort = true;
                    break;
                }
                fallbackWakeup.awaitNanos(remaining);
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        } finally {
            fallbackWakeup = null;
            lock.unlock();
        }
        if (shouldAbort) {
            abort.run();
        }
    }

    private static final class Write {
        private long started;
    }

    private final class TimeoutCheck implements Runnable {
        @Override
        public void run() {
            checkTimeout(this);
        }
    }
}
