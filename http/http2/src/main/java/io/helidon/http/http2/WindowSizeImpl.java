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

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;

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
                    strategy.windowUpdateWriter().accept(streamId, new Http2WindowUpdate(update));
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

        private final ReentrantLock updateLock = new ReentrantLock(true);
        private final Condition updated = updateLock.newCondition();
        private final ConnectionFlowControl.Type type;
        private final int streamId;
        private final long timeoutNanos;
        private int waiters;
        private volatile boolean hasWaiters;
        private volatile boolean connectionClosed;
        private volatile boolean streamClosed;
        private Map<FlowControlImpl.Outbound, ConnectionWaiters> connectionWaiters;

        Outbound(ConnectionFlowControl.Type type, int streamId, ConnectionFlowControl connectionFlowControl) {
            super(type, streamId, connectionFlowControl.initialWindowSize());
            this.type = type;
            this.streamId = streamId;
            this.timeoutNanos = connectionFlowControl.timeout().toNanos();
        }

        @Override
        public long incrementWindowSize(int increment) {
            long remaining = super.incrementWindowSize(increment);
            if (remaining > 0) {
                signalWaiterIfWindowAvailable();
            }
            if (LOGGER_OUTBOUND.isLoggable(DEBUG)) {
                LOGGER_OUTBOUND.log(DEBUG, String.format("%s OFC STR %d: +%d(%d)", type, streamId, increment, remaining));
            }
            return remaining;
        }

        @Override
        public void resetWindowSize(int size) {
            updateLock.lock();
            try {
                super.resetWindowSize(size);
                if (getRemainingWindowSize() > 0) {
                    signalWaiter();
                }
            } finally {
                updateLock.unlock();
            }
        }

        @Override
        public int decrementWindowSize(int decrement) {
            int remaining = super.decrementWindowSize(decrement);
            if (remaining > 0) {
                signalWaiterIfWindowAvailable();
            }
            return remaining;
        }

        @Override
        public void triggerUpdate() {
            updateLock.lock();
            try {
                signalWaiter();
            } finally {
                updateLock.unlock();
            }
        }

        @Override
        public void blockTillUpdate() {
            blockTillUpdate(System.nanoTime());
            // Standalone waiters observe available credit without consuming it.
            signalWaiterIfWindowAvailable();
        }

        void blockTillUpdate(long waitStartedNanos) {
            blockTillUpdate(waitStartedNanos, null);
        }

        void blockTillUpdate(long waitStartedNanos, FlowControlImpl.Outbound streamFlowControl) {
            try {
                while (true) {
                    long remainingAfterWait;
                    updateLock.lock();
                    waiters++;
                    hasWaiters = true;
                    try {
                        // Observe closure before the native failure so cancellation retains its original exception.
                        boolean flowControlClosed = connectionClosed || streamClosed;
                        if (streamFlowControl != null) {
                            streamFlowControl.checkFailure();
                        }
                        if (flowControlClosed) {
                            throw new Http2Exception(Http2ErrorCode.CANCEL,
                                                     "Flow control closed while waiting for a window update.");
                        }
                        long remainingNanos = timeoutNanos - (System.nanoTime() - waitStartedNanos);
                        if (remainingNanos <= 0) {
                            debugLog("%s OFC STR %d: Window depleted, waiting for update time-out.", null);
                            throw new FlowControlTimeoutException();
                        }
                        if (getRemainingWindowSize() > 0) {
                            return;
                        }
                        if (streamId == 0 && streamFlowControl != null) {
                            if (connectionWaiters == null) {
                                connectionWaiters = new LinkedHashMap<>();
                            }
                            ConnectionWaiters streamWaiters = connectionWaiters.get(streamFlowControl);
                            if (streamWaiters == null) {
                                streamWaiters = new ConnectionWaiters(updateLock.newCondition());
                                connectionWaiters.put(streamFlowControl, streamWaiters);
                            }
                            streamWaiters.active++;
                            try {
                                remainingAfterWait = streamWaiters.updated.awaitNanos(remainingNanos);
                            } finally {
                                if (--streamWaiters.active == 0) {
                                    connectionWaiters.remove(streamFlowControl);
                                }
                            }
                        } else {
                            remainingAfterWait = updated.awaitNanos(remainingNanos);
                        }
                    } finally {
                        waiters--;
                        hasWaiters = waiters != 0;
                        updateLock.unlock();
                    }
                    debugLog("%s OFC STR %d: Window depleted, waiting for update.", null);
                    if (remainingAfterWait <= 0 && streamFlowControl != null) {
                        streamFlowControl.checkFailure();
                    }
                }
            } catch (RuntimeException e) {
                signalWaiterIfWindowAvailable();
                throw e;
            } catch (InterruptedException e) {
                signalWaiterIfWindowAvailable();
                debugLog("%s OFC STR %d: Window depleted, waiting for update interrupted.", e);
                Thread.currentThread().interrupt();
                throw new Http2Exception(Http2ErrorCode.FLOW_CONTROL, "Flow control update wait interrupted.");
            }
        }

        void connectionClosed() {
            connectionClosed = true;
            signalAllWaiters();
        }

        void streamClosed() {
            streamClosed = true;
            signalAllWaiters();
        }

        void signalAllWaiters() {
            if (!hasWaiters) {
                return;
            }
            updateLock.lock();
            try {
                updated.signalAll();
                if (connectionWaiters != null) {
                    connectionWaiters.values().forEach(waitersForStream -> waitersForStream.updated.signalAll());
                }
            } finally {
                updateLock.unlock();
            }
        }

        void signalWaiter(FlowControlImpl.Outbound streamFlowControl) {
            if (!hasWaiters) {
                return;
            }
            updateLock.lock();
            try {
                ConnectionWaiters waitersForStream = connectionWaiters == null ? null : connectionWaiters.get(streamFlowControl);
                if (waitersForStream != null) {
                    waitersForStream.updated.signalAll();
                }
            } finally {
                updateLock.unlock();
            }
        }

        void signalWaiterIfWindowAvailable() {
            if (!hasWaiters) {
                return;
            }
            updateLock.lock();
            try {
                if (getRemainingWindowSize() > 0) {
                    signalWaiter();
                }
            } finally {
                updateLock.unlock();
            }
        }

        private void signalWaiter() {
            updated.signal();
            if (connectionWaiters != null && !connectionWaiters.isEmpty()) {
                var entry = connectionWaiters.entrySet().iterator().next();
                FlowControlImpl.Outbound stream = entry.getKey();
                ConnectionWaiters waitersForStream = entry.getValue();
                // A stream with multiple waiting writers must not monopolize successive credit updates.
                connectionWaiters.remove(stream);
                connectionWaiters.put(stream, waitersForStream);
                waitersForStream.updated.signal();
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

        private static final class ConnectionWaiters {
            private final Condition updated;
            private int active;

            private ConnectionWaiters(Condition updated) {
                this.updated = updated;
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
                Batching::new
        };
        private final BiConsumer<Integer, Http2WindowUpdate> windowUpdateWriter;

        private Strategy(BiConsumer<Integer, Http2WindowUpdate> windowUpdateWriter) {
            this.windowUpdateWriter = windowUpdateWriter;
        }

        // Strategy implementation factory
        private static Strategy create(Context context, int streamId, BiConsumer<Integer, Http2WindowUpdate> windowUpdateWriter) {
            return CREATORS[Type.select(context).ordinal()]
                    .create(context, streamId, windowUpdateWriter);
        }

        abstract int claimUpdate(ConnectionFlowControl.Type type, int streamId, int increment);

        BiConsumer<Integer, Http2WindowUpdate> windowUpdateWriter() {
            return windowUpdateWriter;
        }

        private enum Type {
            /**
             * Simple WINDOW_UPDATE strategy.
             * Sends update frames as soon as buffer space is restored.
             */
            SIMPLE,
            /**
             * Batched buffer space strategy.
             * Returns credit in half-window batches.
             */
            BATCHED;

            private static Type select(Context context) {
                // Small windows need immediate credit so one stream cannot hold up another stream's response.
                return context.maxFrameSize * 4 <= context.initialWindowSize ? BATCHED : SIMPLE;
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
                super(windowUpdateWriter);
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
         * Batched buffer space strategy.
         * Returns credit in half-window batches.
         */
        private static final class Batching extends Strategy {

            private static final AtomicIntegerFieldUpdater<Batching> DELAYED_INCREMENT =
                    AtomicIntegerFieldUpdater.newUpdater(Batching.class, "delayedIncrement");

            private final int watermark;
            private volatile int delayedIncrement;

            private Batching(Context context, int streamId, BiConsumer<Integer, Http2WindowUpdate> windowUpdateWriter) {
                super(windowUpdateWriter);
                this.delayedIncrement = 0;
                this.watermark = context.initialWindowSize() / 2;
            }

            @Override
            int claimUpdate(ConnectionFlowControl.Type type, int streamId, int increment) {
                int pendingIncrement = DELAYED_INCREMENT.addAndGet(this, increment);
                if (LOGGER_INBOUND.isLoggable(DEBUG)) {
                    LOGGER_INBOUND.log(DEBUG, String.format("%s IFC STR %d: Deferred WINDOW_UPDATE %d, total %d, watermark %d",
                                                            type, streamId, increment, pendingIncrement, watermark));
                }
                while (pendingIncrement > watermark) {
                    // Claim the batch before writing so concurrent consumers cannot return the same credit twice.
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
