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

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Objects;
import java.util.function.BiConsumer;

import static java.lang.System.Logger.Level.DEBUG;

abstract class FlowControlImpl implements FlowControl {

    private static final System.Logger LOGGER_INBOUND = System.getLogger(FlowControl.class.getName() + ".ifc");
    private static final System.Logger LOGGER_OUTBOUND = System.getLogger(FlowControl.class.getName() + ".ofc");

    private final int streamId;

    FlowControlImpl(int streamId) {
        this.streamId = streamId;
    }

    abstract WindowSize connectionWindowSize();

    abstract WindowSize streamWindowSize();

    @Override
    public void resetStreamWindowSize(int size) {
        streamWindowSize().resetWindowSize(size);
    }

    @Override
    public int getRemainingWindowSize() {
        return Math.max(0,
                        Integer.min(
                                connectionWindowSize().getRemainingWindowSize(),
                                streamWindowSize().getRemainingWindowSize()
                        )
        );
    }

    @Override
    public String toString() {
        return "FlowControlImpl{"
                + "streamId=" + streamId
                + ", connectionWindowSize=" + connectionWindowSize()
                + ", streamWindowSize=" + streamWindowSize()
                + '}';
    }

    protected int streamId() {
        return this.streamId;
    }

    static class Inbound extends FlowControlImpl implements FlowControl.Inbound {

        private final WindowSizeImpl.Inbound connectionWindowSize;
        private final WindowSizeImpl.Inbound streamWindowSize;
        private final ConnectionFlowControl.Type type;

        Inbound(ConnectionFlowControl.Type type,
                int streamId,
                int streamInitialWindowSize,
                int streamMaxFrameSize,
                WindowSizeImpl.Inbound connectionWindowSize,
                BiConsumer<Integer, Http2WindowUpdate> windowUpdateStreamWriter) {
            super(streamId);
            this.type = type;
            if (streamInitialWindowSize == 0) {
                throw new IllegalArgumentException("Window size in bytes for stream-level flow control was not set.");
            }
            Objects.requireNonNull(connectionWindowSize, "Window size in bytes for connection-level flow control was not set.");
            Objects.requireNonNull(windowUpdateStreamWriter, "Stream-level window update writer was not set.");
            this.connectionWindowSize = connectionWindowSize;
            this.streamWindowSize = new WindowSizeImpl.Inbound(type,
                                                               streamId,
                                                               streamInitialWindowSize,
                                                               streamMaxFrameSize,
                                                               windowUpdateStreamWriter);
        }

        @Override
        WindowSize connectionWindowSize() {
            return connectionWindowSize;
        }

        @Override
        WindowSize streamWindowSize() {
            return streamWindowSize;
        }

        @Override
        public void decrementWindowSize(int decrement) {
            long strRemaining = streamWindowSize().decrementWindowSize(decrement);
            if (LOGGER_OUTBOUND.isLoggable(DEBUG)) {
                LOGGER_INBOUND.log(DEBUG, String.format("%s IFC STR %d: -%d(%d)", type, streamId(), decrement, strRemaining));
            }
            long connRemaining = connectionWindowSize().decrementWindowSize(decrement);
            if (LOGGER_OUTBOUND.isLoggable(DEBUG)) {
                LOGGER_INBOUND.log(DEBUG, String.format("%s IFC STR 0: -%d(%d)", type, decrement, connRemaining));
            }
        }

        @Override
        public void incrementWindowSize(int increment) {
            // Restore and publish connection credit before stream credit, including when a callback fails.
            long conRemaining = connectionWindowSize.incrementWindowSize(increment);
            if (LOGGER_OUTBOUND.isLoggable(DEBUG)) {
                LOGGER_INBOUND.log(DEBUG, String.format("%s IFC STR 0: +%d(%d)", type, increment, conRemaining));
            }
            long strRemaining = streamWindowSize.incrementWindowSize(increment);
            if (LOGGER_OUTBOUND.isLoggable(DEBUG)) {
                LOGGER_INBOUND.log(DEBUG, String.format("%s IFC STR %d: +%d(%d)", type, streamId(), increment, strRemaining));
            }
        }

        @Override
        public void incrementStreamWindowSize(int increment) {
            long strRemaining = streamWindowSize.incrementWindowSize(increment);
            if (LOGGER_OUTBOUND.isLoggable(DEBUG)) {
                LOGGER_INBOUND.log(DEBUG, String.format("%s IFC STR %d: +%d(%d)", type, streamId(), increment, strRemaining));
            }
        }

    }

    static class Outbound extends FlowControlImpl implements FlowControl.Outbound {

        private static final Object CLOSED = new Object();
        private static final VarHandle FAILURE;

        static {
            try {
                FAILURE = MethodHandles.lookup().findVarHandle(FlowControlImpl.Outbound.class, "failure", Object.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        private final ConnectionFlowControl.Type type;
        private final ConnectionFlowControl connectionFlowControl;
        private final WindowSizeImpl.Outbound streamWindowSize;
        private final long timeoutNanos;
        // null, CLOSED, or the canonical exception observed by all failed operations on this stream.
        private volatile Object failure;
        // Intrusive native lifetime state, accessed only under the connection watchdog lock.
        private FlowControlImpl.Outbound watchdogPrevious;
        private FlowControlImpl.Outbound watchdogNext;
        // Historical registration survives unlinking, unlike current list membership.
        private boolean watchdogRegistered;
        // Published only after watchdog retirement bookkeeping completes.
        private volatile boolean watchdogRetired;
        // Created and accessed only under the connection watchdog's lock.
        private FlowControlWatchdog.Stream watchdogStream;

        Outbound(ConnectionFlowControl.Type type,
                 int streamId,
                 ConnectionFlowControl connectionFlowControl) {
            super(streamId);
            this.type = type;
            this.connectionFlowControl = connectionFlowControl;
            this.streamWindowSize = new WindowSizeImpl.Outbound(type, streamId, connectionFlowControl);
            this.timeoutNanos = connectionFlowControl.timeout().toNanos();
            connectionFlowControl.streamOpened(streamId, this);
        }

        @Override
        WindowSize connectionWindowSize() {
            return connectionFlowControl.outbound();
        }

        @Override
        WindowSize streamWindowSize() {
            return streamWindowSize;
        }

        @Override
        public void decrementWindowSize(int decrement) {
            long strRemaining = streamWindowSize().decrementWindowSize(decrement);
            if (LOGGER_OUTBOUND.isLoggable(DEBUG)) {
                LOGGER_OUTBOUND.log(DEBUG, String.format("%s OFC STR %d: -%d(%d)", type, streamId(), decrement, strRemaining));
            }

            long connRemaining = connectionWindowSize().decrementWindowSize(decrement);
            if (LOGGER_OUTBOUND.isLoggable(DEBUG)) {
                LOGGER_OUTBOUND.log(DEBUG, String.format("%s OFC STR 0: -%d(%d)", type, decrement, connRemaining));

            }
        }

        @Override
        public long incrementStreamWindowSize(int increment) {
            long remaining = streamWindowSize.incrementWindowSize(increment);
            if (LOGGER_OUTBOUND.isLoggable(DEBUG)) {
                LOGGER_OUTBOUND.log(DEBUG, String.format("%s OFC STR %d: +%d(%d)", type, streamId(), increment, remaining));
            }
            return remaining;
        }

        @Override
        public Http2FrameData[] cut(Http2FrameData frame) {
            return frame.cut(getRemainingWindowSize());
        }

        @Override
        public void blockTillUpdate() {
            // A standalone caller may have returned from an earlier wait without consuming connection credit.
            signalConnectionWaiterIfWindowAvailable();
            blockTillUpdate(type == ConnectionFlowControl.Type.SERVER ? System.nanoTime() : 0);
            // Standalone waiters observe both windows without consuming either.
            streamWindowSize.signalWaiterIfWindowAvailable();
            signalConnectionWaiterIfWindowAvailable();
        }

        @Override
        public void connectionClosed() {
            if (failure == null) {
                close(new Http2Exception(Http2ErrorCode.CANCEL, "Connection closed while waiting for a flow control update."));
            }
            connectionFlowControl.connectionClosed();
            streamWindowSize.connectionClosed();
        }

        @Override
        public void streamClosed() {
            connectionFlowControl.streamClosed(this);
            closeStreamWindow();
        }

        void publishClosure() {
            if (failure == null) {
                FAILURE.compareAndSet(this, null, CLOSED);
            }
        }

        void closeStreamWindow() {
            publishClosure();
            streamWindowSize.streamClosed();
            connectionFlowControl.signalOutboundWaiter(this);
        }

        FlowControlWatchdog.Stream watchdogStream(FlowControlWatchdog owner) {
            if (watchdogStream == null) {
                watchdogStream = new FlowControlWatchdog.Stream(owner);
            }
            return watchdogStream;
        }

        void cancelWatchdogStream() {
            if (watchdogStream != null) {
                watchdogStream.cancel();
            }
        }

        boolean belongsTo(ConnectionFlowControl owner) {
            return connectionFlowControl == owner;
        }

        FlowControlImpl.Outbound watchdogPrevious() {
            return watchdogPrevious;
        }

        void watchdogPrevious(FlowControlImpl.Outbound previous) {
            watchdogPrevious = previous;
        }

        FlowControlImpl.Outbound watchdogNext() {
            return watchdogNext;
        }

        void watchdogNext(FlowControlImpl.Outbound next) {
            watchdogNext = next;
        }

        boolean watchdogRegistered() {
            return watchdogRegistered;
        }

        void markWatchdogRegistered() {
            if (watchdogRegistered) {
                watchdogRetired = false;
            }
            watchdogRegistered = true;
        }

        boolean watchdogRetired() {
            return watchdogRetired;
        }

        void markWatchdogRetired() {
            watchdogRetired = true;
        }

        @Override
        public int maxFrameSize() {
            return connectionFlowControl.maxFrameSize();
        }

        @Override
        public int getRemainingWindowSize() {
            checkFailure();
            return super.getRemainingWindowSize();
        }

        void checkFailure() {
            Object failure = this.failure;
            if (failure != null) {
                if (failure == CLOSED) {
                    Http2Exception closed = new Http2Exception(Http2ErrorCode.CANCEL,
                                                               "Stream closed while waiting for a flow control update.");
                    failure = FAILURE.compareAndSet(this, CLOSED, closed) ? closed : this.failure;
                }
                throw (Http2Exception) failure;
            }
        }

        void blockTillUpdate(long waitStartedNanos) {
            boolean connectionWakeupPending = false;
            try {
                while (true) {
                    if (type == ConnectionFlowControl.Type.CLIENT) {
                        streamWindowSize.blockTillUpdate(System.nanoTime(), this);
                        connectionFlowControl.blockTillOutboundUpdate(System.nanoTime(), this);
                    } else {
                        streamWindowSize.blockTillUpdate(waitStartedNanos, this);
                        connectionFlowControl.blockTillOutboundUpdate(waitStartedNanos, this);
                    }
                    connectionWakeupPending = true;
                    if (streamWindowSize.getRemainingWindowSize() > 0) {
                        return;
                    }
                    signalConnectionWaiterIfWindowAvailable();
                    connectionWakeupPending = false;
                }
            } catch (RuntimeException | Error e) {
                // A failed connection wait must not strand other waiters on available stream credit.
                streamWindowSize.signalWaiterIfWindowAvailable();
                if (connectionWakeupPending) {
                    signalConnectionWaiterIfWindowAvailable();
                }
                throw e;
            }
        }

        void signalStreamWaiterIfWindowAvailable() {
            streamWindowSize.signalWaiterIfWindowAvailable();
        }

        void signalConnectionWaiterIfWindowAvailable() {
            connectionFlowControl.signalOutboundWaiterIfWindowAvailable();
        }

        void checkServerStallTimeout(long startedNanos) {
            checkFailure();
            if (type == ConnectionFlowControl.Type.SERVER && System.nanoTime() - startedNanos >= timeoutNanos) {
                throw new FlowControlTimeoutException();
            }
        }

        private void close(Http2Exception failure) {
            // Keep the native failure identity stable when stream and connection closure race.
            FAILURE.compareAndSet(this, null, failure);
            streamWindowSize.signalAllWaiters();
            connectionFlowControl.signalOutboundWaiter(this);
        }

    }

}
