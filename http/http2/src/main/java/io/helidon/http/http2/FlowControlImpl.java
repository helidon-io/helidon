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

        private final WindowSize.Inbound connectionWindowSize;
        private final WindowSizeImpl.Inbound streamWindowSize;
        private final ConnectionFlowControl.Type type;

        Inbound(ConnectionFlowControl.Type type,
                int streamId,
                int streamInitialWindowSize,
                int streamMaxFrameSize,
                WindowSize.Inbound connectionWindowSize,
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
            if (streamWindowSize.windowUpdateWriter() instanceof ConnectionFlowControl.WindowUpdateWriter batchWriter
                    && connectionWindowSize instanceof WindowSizeImpl.Inbound connectionWindow) {
                int connectionIncrement = connectionWindow.incrementAndClaimUpdate(increment);
                int streamIncrement = streamWindowSize.incrementAndClaimUpdate(increment);
                if (connectionIncrement > 0 || streamIncrement > 0) {
                    batchWriter.write(streamId(), connectionIncrement, streamIncrement);
                }
                return;
            }
            // Return shared credit before a stream-specific update can block progress on other streams.
            long conRemaining = connectionWindowSize.incrementWindowSize(increment);
            if (LOGGER_OUTBOUND.isLoggable(DEBUG)) {
                LOGGER_INBOUND.log(DEBUG, String.format("%s IFC STR 0: +%d(%d)", type, increment, conRemaining));
            }
            long strRemaining = streamWindowSize.incrementWindowSize(increment);
            if (LOGGER_OUTBOUND.isLoggable(DEBUG)) {
                LOGGER_INBOUND.log(DEBUG, String.format("%s IFC STR %d: +%d(%d)", type, streamId(), increment, strRemaining));
            }
        }

    }

    static class Outbound extends FlowControlImpl implements FlowControl.Outbound {

        private final ConnectionFlowControl.Type type;
        private final ConnectionFlowControl connectionFlowControl;
        private final WindowSizeImpl.Outbound streamWindowSize;
        private final long timeoutNanos;
        private volatile Http2Exception failure;

        Outbound(ConnectionFlowControl.Type type,
                 int streamId,
                 ConnectionFlowControl connectionFlowControl) {
            super(streamId);
            this.type = type;
            this.connectionFlowControl = connectionFlowControl;
            this.streamWindowSize = new WindowSizeImpl.Outbound(type, streamId, connectionFlowControl);
            this.timeoutNanos = connectionFlowControl.timeout().toNanos();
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
        public int maxFrameSize() {
            return connectionFlowControl.maxFrameSize();
        }

        @Override
        public int getRemainingWindowSize() {
            checkFailure();
            return super.getRemainingWindowSize();
        }

        void cancel(Http2Exception failure) {
            this.failure = failure;
            streamWindowSize.signalAllWaiters();
            connectionFlowControl.signalAllOutboundWaiters();
        }

        void checkFailure() {
            Http2Exception failure = this.failure;
            if (failure != null) {
                throw failure;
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

    }

}
