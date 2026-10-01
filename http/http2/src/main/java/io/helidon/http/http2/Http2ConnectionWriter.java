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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import io.helidon.common.Api;
import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.SocketContext;

/**
 * HTTP/2 connection writer.
 */
public class Http2ConnectionWriter implements Http2StreamWriter {
    private static final int DEFAULT_HEADER_TABLE_SIZE = Http2Setting.HEADER_TABLE_SIZE.defaultValue().intValue();
    private static final int NO_PENDING_HEADER_TABLE_SIZE = -1;
    private static final Runnable NO_OP = () -> { };
    private static final int NO_RESET_STREAM = -1;

    private final DataWriter writer;

    private final Lock streamLock = new ReentrantLock(true);
    private final Lock windowUpdateLock = new ReentrantLock();
    private final Map<Integer, Long> pendingWindowUpdates = new LinkedHashMap<>();
    private final AtomicBoolean windowUpdateWriteScheduled = new AtomicBoolean();
    private final AtomicReference<Throwable> terminalFailure = new AtomicReference<>();
    private final SocketContext ctx;
    private final Http2FrameListener listener;
    private final Http2Headers.DynamicTable outboundDynamicTable;
    private final Http2HuffmanEncoder responseHuffman;
    private final BufferData headerBuffer = BufferData.growing(512);
    // Guarded by windowUpdateLock. The generation prevents an older reset from clearing a newer reset's fence.
    private int resetStreamId = NO_RESET_STREAM;
    private long resetGeneration;
    private int minimumPendingHeaderTableSize = Integer.MAX_VALUE;
    private int pendingHeaderTableSize = NO_PENDING_HEADER_TABLE_SIZE;
    private int minimumUnacknowledgedHeaderTableSize = Integer.MAX_VALUE;
    private int unacknowledgedHeaderTableSize = NO_PENDING_HEADER_TABLE_SIZE;
    private long unacknowledgedProtocolMaxHeaderTableSize = NO_PENDING_HEADER_TABLE_SIZE;

    /**
     * A new writer.
     *
     * @param ctx                connection context
     * @param writer             data writer
     * @param sendFrameListeners send frame listeners
     */
    public Http2ConnectionWriter(SocketContext ctx, DataWriter writer, List<Http2FrameListener> sendFrameListeners) {
        this.ctx = ctx;
        this.listener = Http2FrameListener.create(sendFrameListeners);
        this.writer = writer;

        // initial size is based on our settings, then updated with client settings
        this.outboundDynamicTable = Http2Headers.DynamicTable.create(DEFAULT_HEADER_TABLE_SIZE);
        this.responseHuffman = Http2HuffmanEncoder.create();
    }

    @Override
    public void write(Http2FrameData frame) {
        Objects.requireNonNull(frame);
        if (frame.header().type() == Http2FrameType.WINDOW_UPDATE) {
            writeWindowUpdates(frame, null);
        } else {
            lockedWrite(frame, NO_OP);
        }
    }

    @Override
    public void writeData(Http2FrameData frame, FlowControl.Outbound flowControl) {
        Objects.requireNonNull(frame);
        Objects.requireNonNull(flowControl);
        for (Http2FrameData f : frame.split(flowControl.maxFrameSize())) {
            splitAndWrite(f, flowControl, null);
        }
    }

    @Override
    public int writeHeaders(Http2Headers headers, int streamId, Http2Flag.HeaderFlags flags, FlowControl.Outbound flowControl) {
        // this is executing in the thread of the stream
        // we must enforce parallelism of exactly 1, to make sure the dynamic table is updated
        // and then immediately written

        int maxFrameSize = flowControl.maxFrameSize();

        lock();
        Http2Headers.DynamicTable tableSnapshot = pendingHeaderTableSize == NO_PENDING_HEADER_TABLE_SIZE
                ? null
                : outboundDynamicTable.copy();
        try {

            int written = 0;
            headerBuffer.clear();
            writePendingHeaderTableSizeUpdates();
            headers.write(outboundDynamicTable, responseHuffman, headerBuffer);

            // Fast path when headers fits within the SETTINGS_MAX_FRAME_SIZE
            if (headerBuffer.available() <= maxFrameSize) {
                Http2FrameHeader frameHeader = Http2FrameHeader.create(headerBuffer.available(),
                        Http2FrameTypes.HEADERS,
                        flags,
                        streamId);
                written += frameHeader.length();
                written += Http2FrameHeader.LENGTH;

                noLockWrite(new Http2FrameData(frameHeader, headerBuffer));
                clearPendingHeaderTableSizeUpdates();
                return written;
            }

            // Split header frame to smaller continuation frames RFC 9113 §6.10
            BufferData[] fragments = Http2Headers.split(headerBuffer, maxFrameSize);

            // First header fragment
            BufferData fragment = fragments[0];
            Http2FrameHeader frameHeader;
            frameHeader = Http2FrameHeader.create(fragment.available(),
                    Http2FrameTypes.HEADERS,
                    Http2Flag.HeaderFlags.create(flags.endOfStream() ? Http2Flag.END_OF_STREAM : 0),
                    streamId);
            written += frameHeader.length();
            written += Http2FrameHeader.LENGTH;
            noLockWrite(new Http2FrameData(frameHeader, fragment));
            clearPendingHeaderTableSizeUpdates();

            // Header continuation fragments in the middle
            for (int i = 1; i < fragments.length - 1; i++) {
                fragment = fragments[i];
                frameHeader = Http2FrameHeader.create(fragment.available(),
                        Http2FrameTypes.CONTINUATION,
                        Http2Flag.ContinuationFlags.create(0),
                        streamId);
                written += frameHeader.length();
                written += Http2FrameHeader.LENGTH;
                noLockWrite(new Http2FrameData(frameHeader, fragment));
            }

            // Last header continuation fragment
            fragment = fragments[fragments.length - 1];
            frameHeader = Http2FrameHeader.create(fragment.available(),
                    Http2FrameTypes.CONTINUATION,
                    // Last fragment needs to indicate the end of headers
                    Http2Flag.ContinuationFlags.create(Http2Flag.END_OF_HEADERS),
                    streamId);
            written += frameHeader.length();
            written += Http2FrameHeader.LENGTH;
            noLockWrite(new Http2FrameData(frameHeader, fragment));
            return written;
        } catch (Throwable t) {
            if (tableSnapshot != null && pendingHeaderTableSize != NO_PENDING_HEADER_TABLE_SIZE) {
                outboundDynamicTable.restore(tableSnapshot);
            }
            throw t;
        } finally {
            streamLock.unlock();
        }
    }

    @Override
    public int writeHeaders(Http2Headers headers,
                            int streamId,
                            Http2Flag.HeaderFlags flags,
                            Http2FrameData dataFrame,
                            FlowControl.Outbound flowControl) {
        // Executed on stream thread
        int bytesWritten = 0;
        bytesWritten += writeHeaders(headers, streamId, flags, flowControl);
        writeData(dataFrame, flowControl);
        bytesWritten += Http2FrameHeader.LENGTH;
        bytesWritten += dataFrame.header().length();

        return bytesWritten;
    }

    /**
     * Record an outbound header table size allowed by the peer. The change takes effect after the corresponding SETTINGS
     * acknowledgment is written. The encoder keeps its local default as an upper bound and writes any required HPACK
     * dynamic table size update at the beginning of the next header block.
     *
     * @param newSize maximum size accepted by the peer, in bytes
     * @throws InterruptedException in case we fail to lock on the stream
     */
    public void updateHeaderTableSize(long newSize) throws InterruptedException {
        if (newSize < 0) {
            throw new IllegalArgumentException("Header table size must be greater than or equal to zero");
        }
        streamLock.lockInterruptibly();
        try {
            int effectiveSize = (int) Math.min(DEFAULT_HEADER_TABLE_SIZE, newSize);
            minimumUnacknowledgedHeaderTableSize = Math.min(minimumUnacknowledgedHeaderTableSize, effectiveSize);
            unacknowledgedHeaderTableSize = effectiveSize;
            unacknowledgedProtocolMaxHeaderTableSize = newSize;
        } finally {
            streamLock.unlock();
        }
    }

    /**
     * Invoked when an outbound DATA frame cannot be fully written because flow-control windows do not have enough credit.
     *
     * @param streamId stream id
     */
    @Api.Internal
    protected void flowControlStalled(int streamId) {
    }

    /**
     * Invoked when a flow-control-stalled outbound DATA frame either has been fully written or its write has failed.
     *
     * @param streamId stream id
     * @param completed whether the complete DATA frame was written
     */
    @Api.Internal
    protected void flowControlStallEnded(int streamId, boolean completed) {
    }

    /**
     * Write DATA using an explicit observer belonging to this write invocation.
     * The observer is shared by the invocation's fragments and is notified on the writing thread.
     * This overload uses the supplied observer instead of the protected flow-control stall hooks.
     *
     * @param frame frame to write
     * @param flowControl outbound flow control
     * @param observer observer for this write invocation
     */
    @Api.Internal
    protected void writeData(Http2FrameData frame, FlowControl.Outbound flowControl, DataWriteObserver observer) {
        Objects.requireNonNull(frame);
        Objects.requireNonNull(flowControl);
        Objects.requireNonNull(observer);
        for (Http2FrameData f : frame.split(flowControl.maxFrameSize())) {
            splitAndWrite(f, flowControl, observer);
        }
    }

    /**
     * Writes a frame and runs an action before releasing the frame serialization lock.
     * The action may write a following control frame reentrantly, without allowing another
     * writer to interleave frames. It runs only after the first frame was written successfully.
     *
     * @param frame frame to write
     * @param afterWrite action to run while the frame serialization lock is still held
     */
    @Api.Internal
    protected void write(Http2FrameData frame, Runnable afterWrite) {
        Objects.requireNonNull(frame);
        Objects.requireNonNull(afterWrite);
        lockedWrite(frame, afterWrite);
    }

    /**
     * Write two frames together while holding the frame serialization lock.
     * When written directly, both frames are prepared in order and passed to the data writer as one buffer. This does
     * not wait for a future frame or perform outbound DATA flow control; callers must only supply frames already
     * eligible for writing.
     * A pair of WINDOW_UPDATE frames is queued when another write holds the serialization lock, preserving duplex
     * progress. Pending credit is coalesced per stream and published without waiting for additional credit.
     *
     * @param first first frame
     * @param second second frame
     */
    @Api.Internal
    protected void writeBatch(Http2FrameData first, Http2FrameData second) {
        Objects.requireNonNull(first);
        Objects.requireNonNull(second);
        if (first.header().type() == Http2FrameType.WINDOW_UPDATE
                && second.header().type() == Http2FrameType.WINDOW_UPDATE) {
            writeWindowUpdates(first, second);
            return;
        }
        lock();
        try {
            noLockWriteBatch(first, second);
        } catch (Throwable t) {
            failWriter(t);
            throw t;
        } finally {
            streamLock.unlock();
        }
    }

    private void writeWindowUpdates(Http2FrameData first, Http2FrameData second) {
        // The common path stays synchronous. Only hand off when another frame is holding the serialization lock
        // during a blocking transport write, otherwise an inbound flow-control callback could stop duplex progress.
        boolean locked;
        try {
            windowUpdateLock.lock();
            try {
                throwIfTerminalFailure();
                if (first.header().streamId() != 0 && first.header().streamId() == resetStreamId) {
                    first = null;
                }
                if (second != null && second.header().streamId() != 0 && second.header().streamId() == resetStreamId) {
                    second = null;
                }
                if (first == null && second == null) {
                    return;
                }
                locked = streamLock.tryLock(0, TimeUnit.NANOSECONDS);
                if (!locked) {
                    if (first != null) {
                        enqueueWindowUpdate(first);
                    }
                    if (second != null) {
                        enqueueWindowUpdate(second);
                    }
                }
            } finally {
                windowUpdateLock.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", e);
        }
        if (locked) {
            try {
                throwIfTerminalFailure();
                int count = pendingWindowUpdateCount();
                Http2FrameData pending;
                for (int i = 0; i < count && (pending = pollWindowUpdate()) != null; i++) {
                    noLockWrite(pending);
                }
                if (first != null && second != null) {
                    noLockWriteBatch(first, second);
                } else {
                    noLockWrite(first == null ? second : first);
                }
            } catch (Throwable t) {
                failWriter(t);
                throw t;
            } finally {
                streamLock.unlock();
            }
            return;
        }
        scheduleWindowUpdateWrite();
    }

    private void enqueueWindowUpdate(Http2FrameData frame) {
        Http2WindowUpdate update = Http2WindowUpdate.create(frame.data());
        pendingWindowUpdates.merge(frame.header().streamId(), (long) update.windowSizeIncrement(), Long::sum);
    }

    private void lockedWrite(Http2FrameData frame, Runnable afterWrite) {
        boolean reset = frame.header().type() == Http2FrameType.RST_STREAM;
        long fenceGeneration = -1;
        lock();
        try {
            if (reset) {
                List<Http2FrameData> windowUpdates = new ArrayList<>();
                windowUpdateLock.lock();
                try {
                    int streamId = frame.header().streamId();
                    resetStreamId = streamId;
                    fenceGeneration = ++resetGeneration;
                    Http2FrameData windowUpdate;
                    while ((windowUpdate = pollWindowUpdateNoLock(streamId)) != null) {
                        windowUpdates.add(windowUpdate);
                    }
                } finally {
                    windowUpdateLock.unlock();
                }
                for (Http2FrameData windowUpdate : windowUpdates) {
                    noLockWrite(windowUpdate);
                }
            }
            noLockWrite(frame);
            afterWrite.run();
        } catch (Throwable t) {
            failWriter(t);
            throw t;
        } finally {
            streamLock.unlock();
            if (reset) {
                windowUpdateLock.lock();
                try {
                    if (resetGeneration == fenceGeneration) {
                        resetStreamId = NO_RESET_STREAM;
                    }
                } finally {
                    windowUpdateLock.unlock();
                }
            }
        }
    }

    private void scheduleWindowUpdateWrite() {
        if (!hasPendingWindowUpdates() || !windowUpdateWriteScheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            Thread.ofVirtual()
                    .name("helidon-http2-window-update-" + ctx.socketId())
                    .start(this::drainWindowUpdates);
        } catch (RuntimeException | Error e) {
            windowUpdateWriteScheduled.set(false);
            failWriter(e);
            throw e;
        }
    }

    private void drainWindowUpdates() {
        try {
            lock();
            try {
                int count = pendingWindowUpdateCount();
                Http2FrameData frame;
                for (int i = 0; i < count && (frame = pollWindowUpdate()) != null; i++) {
                    noLockWrite(frame);
                }
            } catch (Throwable t) {
                // Publish the terminal state while still owning streamLock so a waiting writer cannot slip through.
                failWriter(t);
            } finally {
                streamLock.unlock();
            }
        } catch (Throwable t) {
            failWriter(t);
        } finally {
            windowUpdateWriteScheduled.set(false);
            if (hasPendingWindowUpdates()) {
                scheduleWindowUpdateWrite();
            }
        }
    }

    private Http2FrameData pollWindowUpdate() {
        windowUpdateLock.lock();
        try {
            if (pendingWindowUpdates.isEmpty()) {
                return null;
            }
            int streamId = pendingWindowUpdates.keySet().iterator().next();
            return pollWindowUpdateNoLock(streamId);
        } finally {
            windowUpdateLock.unlock();
        }
    }

    private Http2FrameData pollWindowUpdateNoLock(int streamId) {
        Long increment = pendingWindowUpdates.remove(streamId);
        if (increment == null) {
            return null;
        }
        int writeIncrement = (int) Math.min(increment, Integer.MAX_VALUE);
        if (increment > Integer.MAX_VALUE) {
            pendingWindowUpdates.put(streamId, increment - Integer.MAX_VALUE);
        }
        BufferData data = BufferData.create(4);
        data.writeInt32(writeIncrement);
        Http2FrameHeader header = Http2FrameHeader.create(4,
                                                           Http2FrameTypes.WINDOW_UPDATE,
                                                           Http2Flag.NoFlags.create(),
                                                           streamId);
        return new Http2FrameData(header, data);
    }

    private boolean hasPendingWindowUpdates() {
        windowUpdateLock.lock();
        try {
            return !pendingWindowUpdates.isEmpty();
        } finally {
            windowUpdateLock.unlock();
        }
    }

    private int pendingWindowUpdateCount() {
        windowUpdateLock.lock();
        try {
            return pendingWindowUpdates.size();
        } finally {
            windowUpdateLock.unlock();
        }
    }

    private void failWriter(Throwable failure) {
        if (!terminalFailure.compareAndSet(null, failure)) {
            return;
        }
        clearWindowUpdates();
        try {
            writer.close();
        } catch (Throwable closeFailure) {
            if (closeFailure != failure) {
                failure.addSuppressed(closeFailure);
            }
        }
    }

    private void clearWindowUpdates() {
        windowUpdateLock.lock();
        try {
            pendingWindowUpdates.clear();
        } finally {
            windowUpdateLock.unlock();
        }
    }

    private void throwIfTerminalFailure() {
        Throwable failure = terminalFailure.get();
        if (failure != null) {
            throw new IllegalStateException("HTTP/2 connection writer has failed", failure);
        }
    }

    private void lock() {
        try {
            streamLock.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", e);
        }
        try {
            throwIfTerminalFailure();
        } catch (Throwable t) {
            streamLock.unlock();
            throw t;
        }
    }

    private void writePendingHeaderTableSizeUpdates() {
        if (pendingHeaderTableSize == NO_PENDING_HEADER_TABLE_SIZE) {
            return;
        }
        if (minimumPendingHeaderTableSize < pendingHeaderTableSize) {
            headerBuffer.writeHpackInt(minimumPendingHeaderTableSize, 0b00100000, 5);
        }
        headerBuffer.writeHpackInt(pendingHeaderTableSize, 0b00100000, 5);
    }

    private void clearPendingHeaderTableSizeUpdates() {
        minimumPendingHeaderTableSize = Integer.MAX_VALUE;
        pendingHeaderTableSize = NO_PENDING_HEADER_TABLE_SIZE;
    }

    private void noLockWrite(Http2FrameData frame) {
        writer.writeNow(noLockFrameBuffer(frame));
        applyAcknowledgedHeaderTableSizeUpdates(frame.header());
    }

    private void noLockWriteBatch(Http2FrameData first, Http2FrameData second) {
        BufferData[] batch = new BufferData[4];
        noLockFrameBuffers(first, batch, 0);
        noLockFrameBuffers(second, batch, 2);
        writer.writeNow(BufferData.create(batch));
        applyAcknowledgedHeaderTableSizeUpdates(first.header());
        applyAcknowledgedHeaderTableSizeUpdates(second.header());
    }

    private BufferData noLockFrameBuffer(Http2FrameData frame) {
        BufferData headerData = noLockFrameHeader(frame);
        return frame.header().length() == 0 ? headerData : BufferData.create(headerData, noLockFrameData(frame));
    }

    private void noLockFrameBuffers(Http2FrameData frame, BufferData[] batch, int offset) {
        batch[offset] = noLockFrameHeader(frame);
        batch[offset + 1] = frame.header().length() == 0 ? BufferData.empty() : noLockFrameData(frame);
    }

    private BufferData noLockFrameHeader(Http2FrameData frame) {
        Http2FrameHeader frameHeader = frame.header();
        int streamId = frameHeader.streamId();
        listener.frameHeader(ctx, streamId, frameHeader);

        BufferData headerData = frameHeader.write();
        listener.frameHeader(ctx, streamId, headerData);

        return headerData;
    }

    private BufferData noLockFrameData(Http2FrameData frame) {
        BufferData data = frame.data().copy();
        listener.frame(ctx, frame.header().streamId(), data);
        return data;
    }

    private void applyAcknowledgedHeaderTableSizeUpdates(Http2FrameHeader frameHeader) {
        if (frameHeader.type() != Http2FrameType.SETTINGS
                || !frameHeader.flags(Http2FrameTypes.SETTINGS).ack()
                || unacknowledgedHeaderTableSize == NO_PENDING_HEADER_TABLE_SIZE) {
            return;
        }

        long previousSize = outboundDynamicTable.maxTableSize();
        outboundDynamicTable.protocolMaxTableSize(unacknowledgedProtocolMaxHeaderTableSize);
        if (minimumUnacknowledgedHeaderTableSize < previousSize) {
            outboundDynamicTable.maxTableSize(minimumUnacknowledgedHeaderTableSize);
        }
        if (unacknowledgedHeaderTableSize != outboundDynamicTable.maxTableSize()) {
            outboundDynamicTable.maxTableSize(unacknowledgedHeaderTableSize);
        }
        if (minimumUnacknowledgedHeaderTableSize != previousSize
                || unacknowledgedHeaderTableSize != previousSize) {
            minimumPendingHeaderTableSize = Math.min(minimumPendingHeaderTableSize,
                                                     minimumUnacknowledgedHeaderTableSize);
            pendingHeaderTableSize = unacknowledgedHeaderTableSize;
        }
        minimumUnacknowledgedHeaderTableSize = Integer.MAX_VALUE;
        unacknowledgedHeaderTableSize = NO_PENDING_HEADER_TABLE_SIZE;
        unacknowledgedProtocolMaxHeaderTableSize = NO_PENDING_HEADER_TABLE_SIZE;
    }

    private void splitAndWrite(Http2FrameData frame, FlowControl.Outbound flowControl, DataWriteObserver observer) {
        Http2FrameData currFrame = frame;
        int streamId = frame.header().streamId();
        FlowControlImpl.Outbound nativeFlowControl = flowControl instanceof FlowControlImpl.Outbound outbound ? outbound : null;
        boolean stalled = false;
        boolean completed = false;
        boolean connectionWakeupPending = false;
        long stallStartedNanos = 0;
        try {
            while (true) {
                Http2FrameData[] splitFrames;
                lock();
                try {
                    if (stalled && nativeFlowControl != null) {
                        nativeFlowControl.checkServerStallTimeout(stallStartedNanos);
                    }
                    splitFrames = nativeFlowControl != null
                            ? currFrame.cutRetainingRemainder(flowControl.getRemainingWindowSize())
                            : flowControl.cut(currFrame);
                    if (splitFrames.length != 1 && !stalled) {
                        stallStartedNanos = System.nanoTime();
                        if (nativeFlowControl != null) {
                            nativeFlowControl.checkServerStallTimeout(stallStartedNanos);
                        }
                        if (observer == null) {
                            flowControlStalled(streamId);
                        } else {
                            observer.stalled();
                        }
                        stalled = true;
                        if (nativeFlowControl != null) {
                            nativeFlowControl.checkServerStallTimeout(stallStartedNanos);
                        }
                        // A reentrant observer can consume credit selected before its callback.
                        if (splitFrames.length == 2
                                && flowControl.getRemainingWindowSize() < splitFrames[0].header().length()) {
                            currFrame = new Http2FrameData(currFrame.header(),
                                                          BufferData.create(splitFrames[0].data(), splitFrames[1].data()));
                            continue;
                        }
                    }
                    if (splitFrames.length == 1) {
                        // windows are wide enough
                        noLockWrite(currFrame);
                        flowControl.decrementWindowSize(currFrame.header().length());
                        connectionWakeupPending = false;
                        completed = true;
                        break;
                    } else if (splitFrames.length == 2) {
                        // write send-able part and block until window update with the rest
                        noLockWrite(splitFrames[0]);
                        flowControl.decrementWindowSize(splitFrames[0].header().length());
                        connectionWakeupPending = false;
                    }
                } finally {
                    streamLock.unlock();
                }
                if (splitFrames.length == 0 || splitFrames.length == 2) {
                    if (nativeFlowControl == null) {
                        flowControl.blockTillUpdate();
                    } else {
                        if (connectionWakeupPending) {
                            nativeFlowControl.signalConnectionWaiterIfWindowAvailable();
                            connectionWakeupPending = false;
                        }
                        nativeFlowControl.blockTillUpdate(stallStartedNanos);
                        connectionWakeupPending = true;
                    }
                    if (splitFrames.length == 2) {
                        currFrame = splitFrames[1];
                    }
                }
            }
        } catch (RuntimeException | Error e) {
            if (connectionWakeupPending && nativeFlowControl != null) {
                nativeFlowControl.signalStreamWaiterIfWindowAvailable();
                nativeFlowControl.signalConnectionWaiterIfWindowAvailable();
            }
            throw e;
        } finally {
            if (stalled) {
                if (observer == null) {
                    flowControlStallEnded(streamId, completed);
                } else {
                    observer.stallEnded(completed);
                }
            }
        }
    }

    /**
     * Observes flow-control stalls for one DATA write invocation without thread-local state.
     * Implementations holding mutable state must keep concurrent write invocations independent.
     */
    @Api.Internal
    public interface DataWriteObserver {
        /**
         * A fragment first encountered insufficient flow-control credit.
         */
        void stalled();

        /**
         * A stalled fragment completed or its write failed.
         * Invoked only if {@link #stalled()} returned normally.
         *
         * @param completed whether the complete fragment was written
         */
        void stallEnded(boolean completed);
    }
}
