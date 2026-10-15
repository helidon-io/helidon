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
import java.util.function.Consumer;

import io.helidon.common.Api;
import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.SocketContext;

/**
 * HTTP/2 connection writer.
 */
@Api.Internal
public class Http2ConnectionWriter implements Http2StreamWriter {
    // Do not let a peer-raised maximum frame size enlarge either payload in a response batch.
    private static final int MAX_BATCHED_FRAME_PAYLOAD_LENGTH = Http2Setting.MAX_FRAME_SIZE.defaultValue().intValue();
    private static final Runnable NO_OP = () -> { };
    private static final int DEFAULT_HEADER_TABLE_SIZE = Http2Setting.HEADER_TABLE_SIZE.defaultValue().intValue();
    private static final int NO_PENDING_HEADER_TABLE_SIZE = -1;
    private static final int NO_RESET_STREAM = -1;

    private final DataWriter writer;

    private final ReentrantLock streamLock = new ReentrantLock(true);
    private final Lock windowUpdateLock = new ReentrantLock();
    private final Map<Integer, Long> pendingWindowUpdates = new LinkedHashMap<>();
    private final AtomicBoolean windowUpdateWriteScheduled = new AtomicBoolean();
    private final AtomicReference<Throwable> terminalFailure = new AtomicReference<>();
    private final AtomicBoolean writerCloseStarted = new AtomicBoolean();
    private final SocketContext ctx;
    private final Http2FrameListener listener;
    private final Http2Headers.DynamicTable outboundDynamicTable;
    private final Http2HuffmanEncoder responseHuffman;
    private final BufferData headerBuffer = BufferData.growing(512);
    // Guarded by streamLock.
    private int minimumPendingHeaderTableSize = Integer.MAX_VALUE;
    private int pendingHeaderTableSize = NO_PENDING_HEADER_TABLE_SIZE;
    private int minimumUnacknowledgedHeaderTableSize = Integer.MAX_VALUE;
    private int unacknowledgedHeaderTableSize = NO_PENDING_HEADER_TABLE_SIZE;
    private long unacknowledgedProtocolMaxHeaderTableSize = NO_PENDING_HEADER_TABLE_SIZE;
    // Guarded by windowUpdateLock. The generation prevents an older reset from clearing a newer reset's fence.
    private int resetStreamId = NO_RESET_STREAM;
    private long resetGeneration;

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
        if (frame.header().type() != Http2FrameType.WINDOW_UPDATE) {
            lockedWrite(frame);
            return;
        }

        // The common path stays synchronous. Only hand off when another frame is holding the serialization lock
        // during a blocking transport write, otherwise an inbound flow-control callback could stop duplex progress.
        boolean locked = false;
        int streamId = frame.header().streamId();
        try {
            windowUpdateLock.lock();
            try {
                throwIfTerminalFailure();
                if (streamId != 0 && streamId == resetStreamId) {
                    return;
                }
                locked = streamLock.tryLock(0, TimeUnit.NANOSECONDS);
                if (!locked) {
                    Http2WindowUpdate windowUpdate = Http2WindowUpdate.create(frame.data());
                    pendingWindowUpdates.merge(streamId, (long) windowUpdate.windowSizeIncrement(), Long::sum);
                }
            } finally {
                windowUpdateLock.unlock();
            }
        } catch (InterruptedException e) {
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
                noLockWrite(frame);
            } catch (Throwable t) {
                failWriter(t);
                throw t;
            } finally {
                unlock();
            }
            return;
        }
        scheduleWindowUpdateWrite();
    }

    /**
     * Attempts to write a frame without waiting for another frame write to finish.
     *
     * @param frame frame to write
     * @param beforeWrite action to invoke after acquiring the frame serialization lock and before writing
     * @return {@code true} if the frame was written, {@code false} if another frame write is in progress
     */
    @Api.Internal
    public boolean tryWrite(Http2FrameData frame, Runnable beforeWrite) {
        Objects.requireNonNull(frame);
        Objects.requireNonNull(beforeWrite);
        if (!streamLock.tryLock()) {
            return false;
        }
        boolean reset = frame.header().type() == Http2FrameType.RST_STREAM;
        long fenceGeneration = -1;
        try {
            throwIfTerminalFailure();
            beforeWrite.run();
            try {
                if (reset) {
                    List<Http2FrameData> windowUpdates = new ArrayList<>();
                    fenceGeneration = beginResetWrite(frame.header().streamId(), windowUpdates);
                    for (Http2FrameData windowUpdate : windowUpdates) {
                        noLockWrite(windowUpdate);
                    }
                }
                noLockWrite(frame);
            } catch (Throwable t) {
                if (reset) {
                    failWriter(t);
                }
                throw t;
            }
            return true;
        } finally {
            unlock();
            if (reset) {
                endResetWrite(fenceGeneration);
            }
        }
    }

    /**
     * Discards stream WINDOW_UPDATE frames that were queued before a peer reset.
     * An update already being written remains in flight.
     *
     * @param streamId peer-reset stream ID
     */
    @Api.Internal
    public void discardPendingWindowUpdates(int streamId) {
        if (streamId <= 0) {
            throw new IllegalArgumentException("Expected a positive stream ID");
        }
        windowUpdateLock.lock();
        try {
            pendingWindowUpdates.remove(streamId);
        } finally {
            windowUpdateLock.unlock();
        }
    }

    @Override
    public void writeData(Http2FrameData frame, FlowControl.Outbound flowControl) {
        writeData(frame, flowControl, NO_OP);
    }

    /**
     * Write a frame with flow control and notify when an {@code END_STREAM}
     * data frame has been written and accounted for.
     *
     * @param frame                   data frame
     * @param flowControl             outbound flow control
     * @param onEndStreamFrameWritten action to run after the {@code END_STREAM}
     *                                data frame is written and accounted for
     * @return number of bytes written
     */
    public int writeData(Http2FrameData frame, FlowControl.Outbound flowControl, Runnable onEndStreamFrameWritten) {
        Objects.requireNonNull(frame);
        Objects.requireNonNull(flowControl);
        Objects.requireNonNull(onEndStreamFrameWritten);
        throwIfTerminalFailure();
        int written = 0;
        for (Http2FrameData f : frame.split(flowControl.maxFrameSize())) {
            written += splitAndWrite(f, flowControl, onEndStreamFrameWritten);
        }
        return written;
    }

    /**
     * Write client DATA with checks performed under frame serialization, without wrapping its flow controller.
     * The final-frame check runs only after the entire frame has outbound credit.
     *
     * @param frame data frame
     * @param flowControl outbound flow control
     * @param context state passed to the checks
     * @param beforeCut check before attempting each flow-control cut
     * @param beforeFinalFrame check before writing a fully writable {@code END_STREAM} frame
     * @param <T> type of the state passed to the checks
     */
    @Api.Internal
    public <T> void writeDataGuarded(Http2FrameData frame,
                                    FlowControl.Outbound flowControl,
                                    T context,
                                    Consumer<? super T> beforeCut,
                                    Consumer<? super T> beforeFinalFrame) {
        writeDataGuarded(frame, flowControl, context, beforeCut, beforeFinalFrame, NO_OP);
    }

    /**
     * Write client DATA with checks performed under frame serialization, and notify after the final frame is published.
     * The final-frame check runs only after the entire frame has outbound credit. The completion callback runs after
     * the frame is written and accounted for, outside writer serialization.
     *
     * @param frame data frame
     * @param flowControl outbound flow control
     * @param context state passed to the checks
     * @param beforeCut check before attempting each flow-control cut
     * @param beforeFinalFrame check before writing a fully writable {@code END_STREAM} frame
     * @param onEndStreamFrameWritten action to run after writing the {@code END_STREAM} frame
     * @param <T> type of the state passed to the checks
     */
    @Api.Internal
    public <T> void writeDataGuarded(Http2FrameData frame,
                                    FlowControl.Outbound flowControl,
                                    T context,
                                    Consumer<? super T> beforeCut,
                                    Consumer<? super T> beforeFinalFrame,
                                    Runnable onEndStreamFrameWritten) {
        Objects.requireNonNull(frame);
        Objects.requireNonNull(flowControl);
        Objects.requireNonNull(context);
        Objects.requireNonNull(beforeCut);
        Objects.requireNonNull(beforeFinalFrame);
        Objects.requireNonNull(onEndStreamFrameWritten);
        throwIfTerminalFailure();
        for (Http2FrameData f : frame.split(flowControl.maxFrameSize())) {
            splitAndWrite(f, flowControl, onEndStreamFrameWritten, false, context, beforeCut, beforeFinalFrame);
        }
    }

    @Override
    public int writeHeaders(Http2Headers headers, int streamId, Http2Flag.HeaderFlags flags, FlowControl.Outbound flowControl) {
        return writeHeaders(headers, streamId, flags, flowControl, NO_OP);
    }

    /**
     * Write headers and notify when an {@code END_STREAM} headers frame has
     * been written.
     *
     * @param headers                   headers
     * @param streamId                  stream ID
     * @param flags                     flags to use
     * @param flowControl               flow control
     * @param onEndStreamFrameWritten   action to run after the {@code END_STREAM}
     *                                  headers frame is written
     * @return number of bytes written
     */
    public int writeHeaders(Http2Headers headers,
                            int streamId,
                            Http2Flag.HeaderFlags flags,
                            FlowControl.Outbound flowControl,
                            Runnable onEndStreamFrameWritten) {
        Objects.requireNonNull(headers);
        Objects.requireNonNull(flags);
        Objects.requireNonNull(flowControl);
        Objects.requireNonNull(onEndStreamFrameWritten);
        // this is executing in the thread of the stream
        // we must enforce parallelism of exactly 1, to make sure the dynamic table is updated
        // and then immediately written

        int maxFrameSize = flowControl.maxFrameSize();

        int written;
        lock();
        Http2Headers.DynamicTable tableSnapshot = pendingHeaderTableSize == NO_PENDING_HEADER_TABLE_SIZE
                ? null
                : outboundDynamicTable.copy();
        try {
            try {
                written = noLockWriteHeaders(headers, streamId, flags, maxFrameSize);
            } catch (Throwable t) {
                if (tableSnapshot != null && pendingHeaderTableSize != NO_PENDING_HEADER_TABLE_SIZE) {
                    outboundDynamicTable.restore(tableSnapshot);
                }
                failWriter(t);
                throw t;
            }
        } finally {
            unlock();
        }
        if (flags.endOfStream()) {
            onEndStreamFrameWritten.run();
        }
        return written;
    }

    @Override
    public int writeHeaders(Http2Headers headers,
                            int streamId,
                            Http2Flag.HeaderFlags flags,
                            Http2FrameData dataFrame,
                            FlowControl.Outbound flowControl) {
        return writeHeaders(headers, streamId, flags, dataFrame, flowControl, NO_OP);
    }

    /**
     * Write headers and entity, and notify when an {@code END_STREAM} data
     * frame has been written and accounted for.
     *
     * @param headers                   headers
     * @param streamId                  stream ID
     * @param flags                     header flags
     * @param dataFrame                 data frame
     * @param flowControl               flow control
     * @param onEndStreamFrameWritten   action to run after the {@code END_STREAM}
     *                                  data frame is written and accounted for
     * @return number of bytes written
     */
    public int writeHeaders(Http2Headers headers,
                            int streamId,
                            Http2Flag.HeaderFlags flags,
                            Http2FrameData dataFrame,
                            FlowControl.Outbound flowControl,
                            Runnable onEndStreamFrameWritten) {
        Objects.requireNonNull(headers);
        Objects.requireNonNull(flags);
        Objects.requireNonNull(dataFrame);
        Objects.requireNonNull(flowControl);
        Objects.requireNonNull(onEndStreamFrameWritten);
        // Executed on stream thread
        int dataLength = dataFrame.header().length();
        int maxFrameSize = flowControl.maxFrameSize();
        if (maxFrameSize <= 0 || dataLength > maxFrameSize || dataLength > MAX_BATCHED_FRAME_PAYLOAD_LENGTH) {
            return writeHeaders(headers, streamId, flags, flowControl)
                    + writeDataAfterHeaders(dataFrame, flowControl, onEndStreamFrameWritten);
        }

        int bytesWritten;
        Http2FrameData[] splitFrames;
        lock();
        Http2Headers.DynamicTable tableSnapshot = pendingHeaderTableSize == NO_PENDING_HEADER_TABLE_SIZE
                ? null
                : outboundDynamicTable.copy();
        try {
            splitFrames = flowControl.cut(dataFrame);
            Http2FrameData writableFrame = switch (splitFrames.length) {
            case 1 -> dataFrame;
            case 2 -> splitFrames[0];
            default -> null;
            };
            try {
                noLockEncodeHeaders(headers);
                BufferData[] batch = writableFrame != null
                        && headerBuffer.available() <= maxFrameSize
                        && headerBuffer.available() <= MAX_BATCHED_FRAME_PAYLOAD_LENGTH
                        ? new BufferData[4]
                        : null;
                bytesWritten = noLockWriteEncodedHeaders(streamId, flags, maxFrameSize, batch);
                if (windowUpdateWriteScheduled.get()) {
                    if (batch != null) {
                        writer.writeNow(BufferData.create(batch[0], batch[1]));
                        clearPendingHeaderTableSizeUpdates();
                    }
                    noLockDrainWindowUpdates();
                    if (splitFrames.length == 1) {
                        bytesWritten += noLockWriteData(dataFrame, flowControl);
                    } else if (splitFrames.length == 2) {
                        bytesWritten += noLockWriteData(splitFrames[0], flowControl);
                    }
                } else {
                    if (batch == null) {
                        if (writableFrame != null) {
                            bytesWritten += noLockWriteData(writableFrame, flowControl);
                        }
                    } else {
                        if (writableFrame != null) {
                            noLockFrameBuffers(writableFrame, batch, 2);
                        }
                        BufferData batchData = BufferData.create(batch);
                        if (writableFrame != null) {
                            flowControl.decrementWindowSize(writableFrame.header().length());
                        }
                        writer.writeNow(batchData);
                        clearPendingHeaderTableSizeUpdates();
                        if (writableFrame != null) {
                            bytesWritten += frameBytes(writableFrame);
                        }
                    }
                }
            } catch (Throwable t) {
                if (tableSnapshot != null && pendingHeaderTableSize != NO_PENDING_HEADER_TABLE_SIZE) {
                    outboundDynamicTable.restore(tableSnapshot);
                }
                failWriter(t);
                throw t;
            }
        } finally {
            unlock();
        }

        if (splitFrames.length == 1) {
            runEndStreamCallback(dataFrame, onEndStreamFrameWritten);
        } else {
            Http2FrameData remainingFrame = splitFrames.length == 2 ? splitFrames[1] : dataFrame;
            flowControl.blockTillUpdate();
            bytesWritten += splitAndWrite(remainingFrame, flowControl, NO_OP, true);
            runEndStreamCallback(dataFrame, onEndStreamFrameWritten);
        }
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
            unlock();
        }
    }

    private static void runEndStreamCallback(Http2FrameData frame, Runnable onEndStreamFrameWritten) {
        if (frame.header().type() == Http2FrameType.DATA
                && frame.header().flags(Http2FrameTypes.DATA).endOfStream()) {
            onEndStreamFrameWritten.run();
        }
    }

    private int writeDataAfterHeaders(Http2FrameData frame,
                                      FlowControl.Outbound flowControl,
                                      Runnable onEndStreamFrameWritten) {
        int written = 0;
        for (Http2FrameData f : frame.split(flowControl.maxFrameSize())) {
            written += splitAndWrite(f, flowControl, NO_OP, true);
        }
        runEndStreamCallback(frame, onEndStreamFrameWritten);
        return written;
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

    private void lockedWrite(Http2FrameData frame) {
        boolean reset = frame.header().type() == Http2FrameType.RST_STREAM;
        long fenceGeneration = -1;
        lock();
        try {
            if (reset) {
                List<Http2FrameData> windowUpdates = new ArrayList<>();
                fenceGeneration = beginResetWrite(frame.header().streamId(), windowUpdates);
                for (Http2FrameData windowUpdate : windowUpdates) {
                    noLockWrite(windowUpdate);
                }
            }
            noLockWrite(frame);
        } catch (Throwable t) {
            if (reset) {
                failWriter(t);
            }
            throw t;
        } finally {
            unlock();
            if (reset) {
                endResetWrite(fenceGeneration);
            }
        }
    }

    private long beginResetWrite(int streamId, List<Http2FrameData> windowUpdates) {
        windowUpdateLock.lock();
        try {
            resetStreamId = streamId;
            long generation = ++resetGeneration;
            Http2FrameData windowUpdate;
            while ((windowUpdate = pollWindowUpdateNoLock(streamId)) != null) {
                windowUpdates.add(windowUpdate);
            }
            return generation;
        } finally {
            windowUpdateLock.unlock();
        }
    }

    private void endResetWrite(long fenceGeneration) {
        windowUpdateLock.lock();
        try {
            if (resetGeneration == fenceGeneration) {
                resetStreamId = NO_RESET_STREAM;
            }
        } finally {
            windowUpdateLock.unlock();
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
                unlock();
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
        if (terminalFailure.compareAndSet(null, failure)) {
            clearWindowUpdates();
        }
        closeFailedWriter();
    }

    private void closeFailedWriter() {
        Throwable failure = terminalFailure.get();
        if (failure == null || streamLock.isHeldByCurrentThread() || !writerCloseStarted.compareAndSet(false, true)) {
            return;
        }
        // Connection cleanup may acquire stream locks held by callbacks waiting for this writer.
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
            throw new IllegalStateException("Interrupted", e);
        }
        try {
            throwIfTerminalFailure();
        } catch (Throwable t) {
            unlock();
            throw t;
        }
    }

    private void unlock() {
        streamLock.unlock();
        // Reentrant writes must release their outermost lock before closing the connection.
        closeFailedWriter();
    }

    private void noLockWrite(Http2FrameData frame) {
        writer.writeNow(noLockFrameBuffer(frame));
        applyAcknowledgedHeaderTableSizeUpdates(frame.header());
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
        // writeNow consumes the frame before returning, while streamLock still protects the batch.
        // Read-only DATA can share its backing bytes; other sources retain the defensive-copy fallback.
        BufferData data = frame.header().type() == Http2FrameType.DATA
                ? BufferData.readOnlySlice(frame.data(), frame.data().available())
                : frame.data().copy();
        listener.frame(ctx, frame.header().streamId(), data);
        return data;
    }

    private int noLockWriteHeaders(Http2Headers headers,
                                   int streamId,
                                   Http2Flag.HeaderFlags flags,
                                   int maxFrameSize) {
        noLockEncodeHeaders(headers);
        return noLockWriteEncodedHeaders(streamId, flags, maxFrameSize, null);
    }

    private void noLockEncodeHeaders(Http2Headers headers) {
        headerBuffer.clear();
        writePendingHeaderTableSizeUpdates();
        headers.write(outboundDynamicTable, responseHuffman, headerBuffer);
    }

    private int noLockWriteEncodedHeaders(int streamId,
                                          Http2Flag.HeaderFlags flags,
                                          int maxFrameSize,
                                          BufferData[] batch) {
        int written = 0;

        // Fast path when headers fits within the SETTINGS_MAX_FRAME_SIZE
        if (headerBuffer.available() <= maxFrameSize) {
            Http2FrameHeader frameHeader = Http2FrameHeader.create(headerBuffer.available(),
                                                                   Http2FrameTypes.HEADERS,
                                                                   flags,
                                                                   streamId);
            written += frameHeader.length();
            written += Http2FrameHeader.LENGTH;

            noLockWrite(new Http2FrameData(frameHeader, headerBuffer), batch);
            return written;
        }

        // Split header frame to smaller continuation frames RFC 9113 §6.10
        BufferData[] fragments = Http2Headers.split(headerBuffer, maxFrameSize);

        // First header fragment
        BufferData fragment = fragments[0];
        Http2FrameHeader frameHeader;
        frameHeader = Http2FrameHeader.create(fragment.available(),
                                              Http2FrameTypes.HEADERS,
                                              Http2Flag.HeaderFlags.create(flags.endOfStream()
                                                                                   ? Http2Flag.END_OF_STREAM
                                                                                   : 0),
                                              streamId);
        written += frameHeader.length();
        written += Http2FrameHeader.LENGTH;
        noLockWrite(new Http2FrameData(frameHeader, fragment), batch);

        // Header continuation fragments in the middle
        for (int i = 1; i < fragments.length - 1; i++) {
            fragment = fragments[i];
            frameHeader = Http2FrameHeader.create(fragment.available(),
                                                  Http2FrameTypes.CONTINUATION,
                                                  Http2Flag.ContinuationFlags.create(0),
                                                  streamId);
            written += frameHeader.length();
            written += Http2FrameHeader.LENGTH;
            noLockWrite(new Http2FrameData(frameHeader, fragment), batch);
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
        noLockWrite(new Http2FrameData(frameHeader, fragment), batch);
        return written;
    }

    private void noLockWrite(Http2FrameData frame, BufferData[] batch) {
        if (batch == null) {
            noLockWrite(frame);
            clearPendingHeaderTableSizeUpdates();
        } else {
            noLockFrameBuffers(frame, batch, 0);
        }
    }

    private void noLockDrainWindowUpdates() {
        try {
            int count = pendingWindowUpdateCount();
            Http2FrameData frame;
            for (int i = 0; i < count && (frame = pollWindowUpdate()) != null; i++) {
                noLockWrite(frame);
            }
        } catch (Throwable t) {
            failWriter(t);
            throw t;
        }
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

    private int splitAndWrite(Http2FrameData frame,
                              FlowControl.Outbound flowControl,
                              Runnable onEndStreamFrameWritten) {
        return splitAndWrite(frame, flowControl, onEndStreamFrameWritten, false);
    }

    private int splitAndWrite(Http2FrameData frame,
                              FlowControl.Outbound flowControl,
                              Runnable onEndStreamFrameWritten,
                              boolean terminateOnFailure) {
        return splitAndWrite(frame, flowControl, onEndStreamFrameWritten, terminateOnFailure, null, null, null);
    }

    private <T> int splitAndWrite(Http2FrameData frame,
                                  FlowControl.Outbound flowControl,
                                  Runnable onEndStreamFrameWritten,
                                  boolean terminateOnFailure,
                                  T context,
                                  Consumer<? super T> beforeCut,
                                  Consumer<? super T> beforeFinalFrame) {
        int written = 0;
        Http2FrameData currFrame = frame;
        while (true) {
            Http2FrameData[] splitFrames;
            lock();
            try {
                if (beforeCut != null) {
                    beforeCut.accept(context);
                }
                splitFrames = flowControl.cut(currFrame);
                if (splitFrames.length == 1) {
                    // windows are wide enough
                    if (beforeFinalFrame != null && currFrame.header().flags(Http2FrameTypes.DATA).endOfStream()) {
                        beforeFinalFrame.accept(context);
                    }
                    written += noLockWriteData(currFrame, flowControl);
                    break;
                } else if (splitFrames.length == 2) {
                    // write send-able part and block until window update with the rest
                    written += noLockWriteData(splitFrames[0], flowControl);
                }
            } catch (Throwable t) {
                if (terminateOnFailure) {
                    failWriter(t);
                }
                throw t;
            } finally {
                unlock();
            }
            if (splitFrames.length == 0) {
                // block until window update
                flowControl.blockTillUpdate();
            } else if (splitFrames.length == 2) {
                flowControl.blockTillUpdate();
                currFrame = splitFrames[1];
            }
        }
        runEndStreamCallback(frame, onEndStreamFrameWritten);
        return written;
    }

    private int noLockWriteData(Http2FrameData frame, FlowControl.Outbound flowControl) {
        BufferData data = noLockFrameBuffer(frame);
        // The peer can replenish credit as soon as DATA is visible, before the transport write returns.
        flowControl.decrementWindowSize(frame.header().length());
        try {
            writer.writeNow(data);
            applyAcknowledgedHeaderTableSizeUpdates(frame.header());
        } catch (Throwable t) {
            // A failed write may have published bytes; keep their reservation and terminate the writer.
            failWriter(t);
            throw t;
        }
        return frameBytes(frame);
    }

    private static int frameBytes(Http2FrameData frame) {
        return frame.header().length() + Http2FrameHeader.LENGTH;
    }

}
