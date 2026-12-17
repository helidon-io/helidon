/*
 * Copyright (c) 2022, 2026 Oracle and/or its affiliates.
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

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

import static java.lang.System.Logger.Level.DEBUG;

/**
 * Window size container, used with {@link FlowControl}.
 */
abstract class WindowSizeImpl implements WindowSize {

    private static final System.Logger LOGGER_INBOUND = System.getLogger(FlowControl.class.getName() + ".ifc");
    private static final System.Logger LOGGER_OUTBOUND = System.getLogger(FlowControl.class.getName() + ".ofc");

    private final ConnectionFlowControl.Type type;
    private final int streamId;
    private final AtomicInteger remainingWindowSize;
    private int windowSize;

    private WindowSizeImpl(ConnectionFlowControl.Type type, int streamId, int initialWindowSize) {
        this.type = type;
        this.streamId = streamId;
        this.windowSize = initialWindowSize;
        this.remainingWindowSize = new AtomicInteger(initialWindowSize);
    }

    @Override
    public void resetWindowSize(int size) {
        // When the value of SETTINGS_INITIAL_WINDOW_SIZE changes,
        // a receiver MUST adjust the size of all stream flow-control windows that
        // it maintains by the difference between the new value and the old value
        int previousWindowSize = windowSize;
        remainingWindowSize.updateAndGet(o -> {
            long newSize = (long) o + size - previousWindowSize;
            if (newSize > MAX_WIN_SIZE) {
                throw new Http2Exception(Http2ErrorCode.FLOW_CONTROL, "Window size too big.");
            }
            return (int) newSize;
        });
        windowSize = size;
        if (LOGGER_OUTBOUND.isLoggable(DEBUG)) {
            LOGGER_OUTBOUND.log(DEBUG, String.format("%s OFC STR %d: Recv INITIAL_WINDOW_SIZE %d(%d)",
                                                     type, streamId, windowSize, remainingWindowSize.get()));
        }
    }

    @Override
    public long incrementWindowSize(int increment) {
        int remaining = remainingWindowSize
                .getAndUpdate(r -> r < 0 || MAX_WIN_SIZE - r > increment
                        ? increment + r
                        : MAX_WIN_SIZE);

        return (long) remaining + increment;
    }

    @Override
    public int decrementWindowSize(int decrement) {
        return remainingWindowSize.updateAndGet(operand -> operand - decrement);
    }

    @Override
    public int getRemainingWindowSize() {
        return remainingWindowSize.get();
    }

    @Override
    public String toString() {
        return String.valueOf(remainingWindowSize.get());
    }

    /**
     * Inbound window size container.
     */
    static final class Inbound extends WindowSizeImpl implements WindowSize.Inbound {

        private final Strategy strategy;
        private final ConnectionFlowControl.Type type;
        private final int streamId;

        Inbound(ConnectionFlowControl.Type type,
                int streamId,
                int initialWindowSize,
                int maxFrameSize,
                BiConsumer<Integer, Http2WindowUpdate> windowUpdateWriter) {
            super(type, streamId, initialWindowSize);
            this.type = type;
            this.streamId = streamId;
            // Strategy selection based on initialWindowSize and maxFrameSize
            this.strategy = Strategy.create(new Strategy.Context(maxFrameSize, initialWindowSize), streamId, windowUpdateWriter);
        }

        @Override
        public long incrementWindowSize(int increment) {
            // 6.9
            // A receiver MUST treat the receipt of a WINDOW_UPDATE frame
            // with a flow-control window increment of 0 as a stream error
            if (increment > 0) {
                long result = super.incrementWindowSize(increment);
                int update = strategy.claimUpdate(this.type, this.streamId, increment);
                if (update > 0) {
                    // A callback can publish before failing; do not replay its claimed credit.
                    strategy.windowUpdateWriter().accept(strategy.streamId(), new Http2WindowUpdate(update));
                }
                return result;
            }
            return super.getRemainingWindowSize();
        }

    }

    /**
     * Outbound window size container.
     */
    static final class Outbound extends WindowSizeImpl implements WindowSize.Outbound {

        private final ReentrantLock updateLock = new ReentrantLock();
        private final Condition updated = updateLock.newCondition();
        private final ConnectionFlowControl.Type type;
        private final int streamId;
        private final long timeoutMillis;
        private final ConnectionFlowControl connectionFlowControl;
        private boolean connectionClosed;
        private volatile boolean streamClosed;
        private Set<ConnectionWindowWaiter> connectionWindowWaiters;

        Outbound(ConnectionFlowControl.Type type, int streamId, ConnectionFlowControl connectionFlowControl) {
            super(type, streamId, connectionFlowControl.initialWindowSize());
            this.type = type;
            this.streamId = streamId;
            this.timeoutMillis = connectionFlowControl.timeout().toMillis();
            this.connectionFlowControl = connectionFlowControl;
        }

        @Override
        public long incrementWindowSize(int increment) {
            long remaining;
            updateLock.lock();
            try {
                remaining = super.incrementWindowSize(increment);
                updated.signalAll();
                signalConnectionWindowWaiters();
            } finally {
                updateLock.unlock();
            }
            if (LOGGER_OUTBOUND.isLoggable(DEBUG)) {
                LOGGER_OUTBOUND.log(DEBUG,
                                    String.format("%s OFC STR %d: +%d(%d)", type, streamId, increment, remaining));
            }
            return remaining;
        }

        @Override
        public void resetWindowSize(int size) {
            updateLock.lock();
            try {
                super.resetWindowSize(size);
                updated.signalAll();
                signalConnectionWindowWaiters();
            } finally {
                updateLock.unlock();
            }
        }

        @Override
        public int decrementWindowSize(int decrement) {
            return super.decrementWindowSize(decrement);
        }

        @Override
        public void triggerUpdate() {
            updateLock.lock();
            try {
                updated.signalAll();
                signalConnectionWindowWaiters();
            } finally {
                updateLock.unlock();
            }
        }

        void connectionClosed() {
            updateLock.lock();
            try {
                // Client streams share a connection window and each reports the same connection closure.
                if (connectionClosed) {
                    return;
                }
                connectionClosed = true;
                updated.signalAll();
                signalConnectionWindowWaiters();
            } finally {
                updateLock.unlock();
            }
        }

        void streamClosed() {
            updateLock.lock();
            try {
                streamClosed = true;
                updated.signalAll();
            } finally {
                updateLock.unlock();
            }
        }

        boolean isStreamClosed() {
            return streamClosed;
        }

        ConnectionWindowWaiter createConnectionWindowWaiter(BooleanSupplier streamClosed) {
            return new ConnectionWindowWaiter(updateLock.newCondition(), streamClosed);
        }

        void triggerUpdate(ConnectionWindowWaiter waiter) {
            updateLock.lock();
            try {
                waiter.updated.signalAll();
            } finally {
                updateLock.unlock();
            }
        }

        @Override
        public void blockTillUpdate() {
            blockTillUpdate(null);
        }

        void blockTillUpdate(ConnectionWindowWaiter connectionWindowWaiter) {
            var startTime = System.nanoTime();
            long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            try {
                while (true) {
                    boolean timedOut;
                    boolean waiting;
                    updateLock.lock();
                    try {
                        if (connectionClosed) {
                            throw new Http2Exception(Http2ErrorCode.CANCEL,
                                                     "Connection closed while waiting for a flow control update.");
                        }
                        if (streamClosed
                                || (connectionWindowWaiter != null
                                && connectionWindowWaiter.streamClosed.getAsBoolean())) {
                            throw new Http2Exception(Http2ErrorCode.CANCEL,
                                                     "Stream closed while waiting for a flow control update.");
                        }
                        // Updates acquire this lock, so the predicate check and await enrollment are atomic.
                        int remainingWindowSize = getRemainingWindowSize();
                        long elapsedNanos = System.nanoTime() - startTime;
                        if (elapsedNanos >= timeoutNanos) {
                            timedOut = true;
                            waiting = false;
                        } else if (remainingWindowSize > 0) {
                            return;
                        } else {
                            timedOut = false;
                            long remainingNanos = timeoutNanos - elapsedNanos;
                            Condition waitCondition = updated;
                            if (connectionWindowWaiter != null) {
                                register(connectionWindowWaiter);
                                waitCondition = connectionWindowWaiter.updated;
                            }
                            try {
                                var _ = waitCondition.await(remainingNanos, TimeUnit.NANOSECONDS);
                            } finally {
                                if (connectionWindowWaiter != null) {
                                    unregister(connectionWindowWaiter);
                                }
                            }
                            waiting = getRemainingWindowSize() < 1;
                        }
                    } finally {
                        updateLock.unlock();
                    }
                    if (timedOut) {
                        debugLog("%s OFC STR %d: Window depleted, waiting for update time-out.", null);
                        if (connectionFlowControl.watchdogBound()) {
                            throw new Http2Exception(Http2ErrorCode.FLOW_CONTROL, "Flow control update wait time-out.",
                                                     new TimeoutException("Flow control update wait time-out."));
                        }
                        throw new Http2Exception(Http2ErrorCode.FLOW_CONTROL, "Flow control update wait time-out.");
                    }
                    if (waiting) {
                        debugLog("%s OFC STR %d: Window depleted, waiting for update.", null);
                    }
                }
            } catch (InterruptedException e) {
                debugLog("%s OFC STR %d: Window depleted, waiting for update interrupted.", e);
                throw new Http2Exception(Http2ErrorCode.FLOW_CONTROL, "Flow control update wait interrupted.");
            }
        }

        private void register(ConnectionWindowWaiter waiter) {
            if (waiter.activeBlocks++ == 0) {
                if (connectionWindowWaiters == null) {
                    connectionWindowWaiters = new HashSet<>();
                }
                connectionWindowWaiters.add(waiter);
            }
        }

        private void unregister(ConnectionWindowWaiter waiter) {
            if (--waiter.activeBlocks == 0) {
                connectionWindowWaiters.remove(waiter);
            }
        }

        private void signalConnectionWindowWaiters() {
            if (connectionWindowWaiters != null) {
                connectionWindowWaiters.forEach(waiter -> waiter.updated.signalAll());
            }
        }

        private void debugLog(String message, Exception e) {
            if (LOGGER_OUTBOUND.isLoggable(DEBUG)) {
                if (e != null) {
                    LOGGER_OUTBOUND.log(DEBUG, String.format(message, type, streamId), e);
                } else {
                    LOGGER_OUTBOUND.log(DEBUG, String.format(message, type, streamId));
                }
            }
        }

        static final class ConnectionWindowWaiter {
            private final Condition updated;
            private final BooleanSupplier streamClosed;
            private int activeBlocks;

            private ConnectionWindowWaiter(Condition updated, BooleanSupplier streamClosed) {
                this.updated = updated;
                this.streamClosed = streamClosed;
            }
        }
    }

    /**
     * Inbound window size container with flow control turned off.
     */
    public static final class InboundNoop implements WindowSize.Inbound {

        private static final int WIN_SIZE_WATERMARK = MAX_WIN_SIZE / 2;
        private final int streamId;
        private final BiConsumer<Integer, Http2WindowUpdate> windowUpdateWriter;
        private int delayedIncrement;

        InboundNoop(int streamId, BiConsumer<Integer, Http2WindowUpdate> windowUpdateWriter) {
            this.streamId = streamId;
            this.windowUpdateWriter = windowUpdateWriter;
            this.delayedIncrement = 0;
        }

        @Override
        public long incrementWindowSize(int increment) {
            // Send WINDOW_UPDATE frame joined for at least 1/2 of the maximum space
            delayedIncrement += increment;
            if (delayedIncrement > WIN_SIZE_WATERMARK) {
                windowUpdateWriter.accept(streamId, new Http2WindowUpdate(delayedIncrement));
                delayedIncrement = 0;
            }
            return getRemainingWindowSize();
        }

        @Override
        public void resetWindowSize(int size) {
        }

        @Override
        public int decrementWindowSize(int decrement) {
            return MAX_WIN_SIZE;
        }

        @Override
        public int getRemainingWindowSize() {
            return MAX_WIN_SIZE;
        }

        @Override
        public String toString() {
            return String.valueOf(MAX_WIN_SIZE);
        }

    }

    abstract static class Strategy {

        // Strategy Type to instance mapping array
        private static final StrategyConstructor[] CREATORS = new StrategyConstructor[] {
                Simple::new,
                Bisection::new
        };
        private final Context context;
        private final int streamId;
        private final BiConsumer<Integer, Http2WindowUpdate> windowUpdateWriter;

        private Strategy(Context context, int streamId, BiConsumer<Integer, Http2WindowUpdate> windowUpdateWriter) {
            this.context = context;
            this.streamId = streamId;
            this.windowUpdateWriter = windowUpdateWriter;
        }

        abstract int claimUpdate(ConnectionFlowControl.Type type, int streamId, int increment);

        Context context() {
            return context;
        }

        int streamId() {
            return this.streamId;
        }

        BiConsumer<Integer, Http2WindowUpdate> windowUpdateWriter() {
            return windowUpdateWriter;
        }

        // Strategy implementation factory
        private static Strategy create(Context context, int streamId, BiConsumer<Integer, Http2WindowUpdate> windowUpdateWriter) {
            return CREATORS[Type.select(context).ordinal()]
                    .create(context, streamId, windowUpdateWriter);
        }

        private enum Type {
            /**
             * Simple WINDOW_UPDATE strategy.
             * Sends update frames as soon as buffer space is restored.
             */
            SIMPLE,
            /**
             * Buffer space bisection strategy.
             * Returns credit once more than half of the initial window has been restored.
             */
            BISECTION;

            private static Type select(Context context) {
                // Bisection strategy requires at least 4 frames to be placed inside window
                return context.maxFrameSize * 4 <= context.initialWindowSize ? BISECTION : SIMPLE;
            }

        }

        private interface StrategyConstructor {
            Strategy create(Context context, int streamId, BiConsumer<Integer, Http2WindowUpdate> windowUpdateWriter);
        }

        private record Context(
                int maxFrameSize,
                int initialWindowSize) {
        }

        /**
         * Simple update strategy.
         * Sends update frames as soon as buffer space is restored.
         */
        private static final class Simple extends Strategy {

            private Simple(Context context, int streamId, BiConsumer<Integer, Http2WindowUpdate> windowUpdateWriter) {
                super(context, streamId, windowUpdateWriter);
            }

            @Override
            int claimUpdate(ConnectionFlowControl.Type type, int streamId, int increment) {
                if (LOGGER_INBOUND.isLoggable(DEBUG)) {
                    LOGGER_INBOUND.log(DEBUG, String.format("%s IFC STR %d: Send WINDOW_UPDATE %s", type, streamId, increment));
                }
                return increment;
            }

        }

        /**
         * Buffer space bisection strategy.
         * Claims returned credit once it exceeds half of the initial window.
         */
        private static final class Bisection extends Strategy {

            private static final AtomicIntegerFieldUpdater<Bisection> DELAYED_INCREMENT =
                    AtomicIntegerFieldUpdater.newUpdater(Bisection.class, "delayedIncrement");

            private final int watermark;
            private volatile int delayedIncrement;

            private Bisection(Context context, int streamId, BiConsumer<Integer, Http2WindowUpdate> windowUpdateWriter) {
                super(context, streamId, windowUpdateWriter);
                this.delayedIncrement = 0;
                this.watermark = context().initialWindowSize() / 2;
            }

            @Override
            int claimUpdate(ConnectionFlowControl.Type type, int streamId, int increment) {
                int pendingIncrement = DELAYED_INCREMENT.addAndGet(this, increment);
                if (LOGGER_INBOUND.isLoggable(DEBUG)) {
                    LOGGER_INBOUND.log(DEBUG, String.format("%s IFC STR %d: Deferred WINDOW_UPDATE %d, total %d, watermark %d",
                                                            type, streamId, increment, pendingIncrement, watermark));
                }
                while (pendingIncrement > watermark) {
                    // Claim before invoking the writer, so overlapping returns cannot publish the same credit twice.
                    if (DELAYED_INCREMENT.compareAndSet(this, pendingIncrement, 0)) {
                        if (LOGGER_INBOUND.isLoggable(DEBUG)) {
                            LOGGER_INBOUND.log(DEBUG, String.format("%s IFC STR %d: Send WINDOW_UPDATE %d, watermark %d",
                                                                    type, streamId, pendingIncrement, watermark));
                        }
                        return pendingIncrement;
                    }
                    pendingIncrement = delayedIncrement;
                }
                return 0;
            }

        }

    }

}
