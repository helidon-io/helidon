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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
public class Http2ConnectionWriter implements Http2StreamWriter {
    private static final int DEFAULT_HEADER_TABLE_SIZE = Http2Setting.HEADER_TABLE_SIZE.defaultValue().intValue();
    private static final int NO_PENDING_HEADER_TABLE_SIZE = -1;
    private static final Runnable NO_OP = () -> { };
    private static final int NO_RESET_STREAM = -1;
    private static final VarHandle STREAMS;

    static {
        try {
            STREAMS = MethodHandles.lookup().findVarHandle(Http2ConnectionWriter.class, "streams", ConcurrentHashMap.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final DataWriter writer;

    private final ReentrantLock streamLock = new ReentrantLock(true);
    private final Lock windowUpdateLock = new ReentrantLock();
    private final Map<Integer, Long> pendingWindowUpdates = new LinkedHashMap<>();
    private final AtomicBoolean windowUpdateWriteScheduled = new AtomicBoolean();
    private final AtomicReference<Throwable> terminalFailure = new AtomicReference<>();
    private final AtomicBoolean writerCloseStarted = new AtomicBoolean();
    private final AtomicBoolean timeoutAbortStarted = new AtomicBoolean();
    private final ConnectionFlowControl connectionFlowControl;
    private final FlowControlWatchdog watchdog;
    private final SocketContext ctx;
    private final Http2FrameListener listener;
    private final Http2Headers.DynamicTable outboundDynamicTable;
    private final Http2HuffmanEncoder responseHuffman;
    private final BufferData headerBuffer = BufferData.growing(512);
    private volatile ConcurrentHashMap<Integer, BoundStream> streams;
    private volatile boolean streamsClosed;
    // Guarded by streamLock.
    private List<Runnable> afterWrites;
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
        this(ctx, writer, sendFrameListeners, null, false);
    }

    /**
     * Creates a writer with independently bounded stalled DATA fragments of at most 16,384 bytes.
     * Bind the native server connection controller before creating any streams. Outbound wrappers must delegate
     * to streams of this controller. Fully credited writes do not start a deadline.
     *
     * @param ctx connection context
     * @param writer data writer
     * @param sendFrameListeners send frame listeners
     * @param connectionFlowControl native server connection flow control
     */
    protected Http2ConnectionWriter(SocketContext ctx,
                                    DataWriter writer,
                                    List<Http2FrameListener> sendFrameListeners,
                                    ConnectionFlowControl connectionFlowControl) {
        this(Objects.requireNonNull(ctx), Objects.requireNonNull(writer), Objects.requireNonNull(sendFrameListeners),
             Objects.requireNonNull(connectionFlowControl), true);
    }

    private Http2ConnectionWriter(SocketContext ctx,
                                  DataWriter writer,
                                  List<Http2FrameListener> sendFrameListeners,
                                  ConnectionFlowControl connectionFlowControl,
                                  boolean bound) {
        this.ctx = ctx;
        this.listener = Http2FrameListener.create(sendFrameListeners);
        this.writer = writer;
        this.connectionFlowControl = connectionFlowControl;
        this.watchdog = bound ? connectionFlowControl.bindWatchdog() : null;

        // initial size is based on our settings, then updated with client settings
        this.outboundDynamicTable = Http2Headers.DynamicTable.create(DEFAULT_HEADER_TABLE_SIZE);
        this.responseHuffman = Http2HuffmanEncoder.create();
    }

    @Override
    public void write(Http2FrameData frame) {
        Objects.requireNonNull(frame);
        if (frame.header().type() == Http2FrameType.WINDOW_UPDATE) {
            writeWindowUpdatesInternal(frame, null);
        } else {
            lockedWrite(frame, NO_OP);
        }
    }

    /**
     * Attempts to write a frame without waiting for another frame write to finish.
     * Rejecting a frame in {@code beforeWrite} does not terminate the writer. A failure while publishing the frame
     * terminates the writer because the transport may have already published part of it.
     *
     * @param frame frame to write
     * @param beforeWrite action to invoke after acquiring the frame serialization lock and before writing
     * @return {@code true} if the frame was written, {@code false} if another frame write is in progress
     */
    @Api.Internal
    boolean tryWrite(Http2FrameData frame, Runnable beforeWrite) {
        Objects.requireNonNull(frame);
        Objects.requireNonNull(beforeWrite);
        boolean reset = frame.header().type() == Http2FrameType.RST_STREAM;
        if (!streamLock.tryLock()) {
            return false;
        }
        writeAndUnlock(frame, reset, beforeWrite, NO_OP);
        return true;
    }

    @Override
    public void writeData(Http2FrameData frame, FlowControl.Outbound flowControl) {
        Objects.requireNonNull(frame);
        Objects.requireNonNull(flowControl);
        for (Http2FrameData f : frame.split(dataFragmentSize(flowControl))) {
            splitAndWrite(f, flowControl, null);
        }
    }

    /**
     * Writes a reset after waiting interruptibly for frame serialization, checking its eligibility under the lock.
     * Rejecting the reset in {@code beforeWrite} leaves the writer usable. A failure while publishing queued credit
     * or the reset terminates the writer because the transport may have already published part of a frame.
     *
     * @param frame RST_STREAM frame with a positive stream ID and exactly four declared and available payload bytes
     * @param beforeWrite action to invoke after acquiring the frame serialization lock and before writing
     * @throws NullPointerException if the frame, its header or data, or the action is {@code null}
     * @throws IllegalArgumentException if the frame is not a RST_STREAM for a positive stream ID with four bytes of data
     * @throws IllegalStateException if interrupted while waiting, with {@link java.lang.InterruptedException} as its cause
     *                               and the thread's interrupted status preserved, or if the writer has already failed
     */
    @Api.Internal
    void writeResetGuarded(Http2FrameData frame, Runnable beforeWrite) {
        Objects.requireNonNull(frame);
        Http2FrameHeader header = Objects.requireNonNull(frame.header());
        BufferData data = Objects.requireNonNull(frame.data());
        Objects.requireNonNull(beforeWrite);
        if (header.type() != Http2FrameType.RST_STREAM
                || header.streamId() <= 0
                || header.length() != Integer.BYTES
                || data.available() != Integer.BYTES) {
            throw new IllegalArgumentException("Expected a RST_STREAM frame for a positive stream ID with four bytes of data");
        }
        lock();
        writeAndUnlock(frame, true, beforeWrite, () -> boundResetWritten(header.streamId()));
    }

    /**
     * Discards stream WINDOW_UPDATE frames that were queued before a peer reset.
     * An update already being written remains in flight.
     *
     * @param streamId peer-reset stream ID
     */
    @Api.Internal
    void discardPendingWindowUpdates(int streamId) {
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

    /**
     * Binds a stream to this writer and its flow-control owner. Callers must bind each stream ID only once,
     * including after retirement; retired IDs are not retained as tombstones.
     * The returned writer validates IDs and controller identity. Its raw write accepts DATA and RST_STREAM only;
     * use its headers methods for HPACK encoding. Combined headers and DATA preserve the interface's byte count
     * and flow control, without guaranteeing transport batching.
     * A reset runs synchronously on the caller; suppression throws {@link Http2Exception} with code CANCEL.
     * End observation runs after successful transport and accounting, outside outermost writer serialization.
     *
     * @param streamId positive stream ID
     * @param flowControl owner whose outbound controller is also supplied to the returned writer's methods
     * @param onEndStreamWritten end observation, or a no-op when none is needed
     * @return bound stream writer
     */
    @Api.Internal
    public Http2StreamWriter streamWriter(int streamId, StreamFlowControl flowControl, Runnable onEndStreamWritten) {
        return bindStreamWriter(streamId, flowControl, onEndStreamWritten, null);
    }

    /**
     * Bind a stream with transport-owned cancellation when its DATA credit expires.
     * The callback must only request stream retirement and must not wait for I/O.
     *
     * @param streamId positive stream ID
     * @param flowControl stream's outbound controller owner
     * @param onEndStreamWritten successful final-write notification
     * @param onStreamTimeout stream-only abort signal
     * @return bound stream writer
     */
    @Api.Internal
    public Http2StreamWriter streamWriter(int streamId,
                                         StreamFlowControl flowControl,
                                         Runnable onEndStreamWritten,
                                         Consumer<Http2Exception> onStreamTimeout) {
        return bindStreamWriter(streamId, flowControl, onEndStreamWritten, Objects.requireNonNull(onStreamTimeout));
    }

    private Http2StreamWriter bindStreamWriter(int streamId,
                                              StreamFlowControl flowControl,
                                              Runnable onEndStreamWritten,
                                              Consumer<Http2Exception> onStreamTimeout) {
        requireStreamId(streamId);
        Objects.requireNonNull(flowControl);
        Objects.requireNonNull(onEndStreamWritten);
        ConcurrentHashMap<Integer, BoundStream> registry = streams;
        if (registry == null) {
            registry = new ConcurrentHashMap<>();
            if (!STREAMS.compareAndSet(this, null, registry)) {
                registry = streams;
            }
        }
        BoundStream stream = new BoundStream(streamId, flowControl, onEndStreamWritten, onStreamTimeout);
        if (registry.putIfAbsent(streamId, stream) != null) {
            throw new IllegalStateException("Stream is already bound: " + streamId);
        }
        if (streamsClosed) {
            stream.close(true);
        }
        return stream;
    }

    /**
     * Records reset intent without waiting for transport serialization and publishes on an owned worker.
     * A conditional reset waits for selected final publication and skips a successfully completed request.
     * Returned stages protect internal completion from caller mutation. Repeated equivalent requests share the result.
     * A forced reset supersedes an uncommitted conditional request; the superseded request completes with false.
     *
     * @param streamId positive bound stream ID
     * @param code reset error code
     * @param onlyIfUnfinished whether successful final publication suppresses the reset
     * @return true after publication, false after suppression, or exceptional completion with the original failure
     */
    @Api.Internal
    public CompletionStage<Boolean> resetStream(int streamId, Http2ErrorCode code, boolean onlyIfUnfinished) {
        requireStreamId(streamId);
        Objects.requireNonNull(code);
        ConcurrentHashMap<Integer, BoundStream> registry = streams;
        BoundStream stream = registry == null ? null : registry.get(streamId);
        return stream == null ? CompletableFuture.completedStage(false) : stream.reset(code, onlyIfUnfinished);
    }

    /**
     * Retires a bound stream and releases native credit waits. Ordinary retirement preserves an already required
     * reset; abort suppresses uncommitted reset and discards pending stream WINDOW_UPDATEs. Neither operation waits
     * for transport or interrupts a synchronous caller or committed IO. Selected final writes may finish.
     *
     * @param streamId positive bound stream ID
     * @param abort whether to abort pending reset publication
     */
    @Api.Internal
    public void closeStream(int streamId, boolean abort) {
        requireStreamId(streamId);
        ConcurrentHashMap<Integer, BoundStream> registry = streams;
        BoundStream stream = registry == null ? null : registry.get(streamId);
        if (stream != null) {
            stream.close(abort);
        }
        if (abort) {
            discardPendingWindowUpdates(streamId);
        }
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
    <T> void writeDataGuarded(Http2FrameData frame,
                             FlowControl.Outbound flowControl,
                             T context,
                             Consumer<? super T> beforeCut,
                             Consumer<? super T> beforeFinalFrame) {
        Objects.requireNonNull(frame);
        Objects.requireNonNull(flowControl);
        Objects.requireNonNull(context);
        Objects.requireNonNull(beforeCut);
        Objects.requireNonNull(beforeFinalFrame);
        throwIfTerminalFailure();
        for (Http2FrameData part : frame.split(dataFragmentSize(flowControl))) {
            splitAndWrite(part, flowControl, null, context, beforeCut, beforeFinalFrame);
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
            failWriter(t);
            throw t;
        } finally {
            unlock();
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
            unlock();
        }
    }

    /**
     * Write DATA using an explicit observer belonging to this write invocation.
     * The observer is shared by the invocation's fragments and is notified on the writing thread.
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
        for (Http2FrameData f : frame.split(dataFragmentSize(flowControl))) {
            splitAndWrite(f, flowControl, observer);
        }
    }

    /**
     * Publishes a reset and records it before releasing the frame serialization lock.
     * The action may write a following PING reentrantly, without allowing another writer to interleave
     * frames. It runs only after the reset was written successfully.
     *
     * @param frame RST_STREAM frame to write
     * @param afterWrite reset publication action to run while the frame serialization lock is still held
     */
    @Api.Internal
    protected void writeReset(Http2FrameData frame, Runnable afterWrite) {
        Objects.requireNonNull(frame);
        Objects.requireNonNull(afterWrite);
        if (frame.header().type() != Http2FrameType.RST_STREAM) {
            throw new IllegalArgumentException("Expected a RST_STREAM frame");
        }
        lockedWrite(frame, afterWrite);
    }

    /**
     * Publishes connection and stream WINDOW_UPDATE frames in that order, using one buffer when written directly.
     * The pair is queued when another write holds the serialization lock, preserving duplex
     * progress. Pending credit is coalesced per stream and published without waiting for additional credit.
     *
     * @param connectionUpdate connection WINDOW_UPDATE frame
     * @param streamUpdate stream WINDOW_UPDATE frame
     */
    @Api.Internal
    protected void writeWindowUpdates(Http2FrameData connectionUpdate, Http2FrameData streamUpdate) {
        Objects.requireNonNull(connectionUpdate);
        Objects.requireNonNull(streamUpdate);
        if (connectionUpdate.header().type() != Http2FrameType.WINDOW_UPDATE
                || connectionUpdate.header().streamId() != 0
                || streamUpdate.header().type() != Http2FrameType.WINDOW_UPDATE
                || streamUpdate.header().streamId() <= 0) {
            throw new IllegalArgumentException("Expected connection and stream WINDOW_UPDATE frames");
        }
        writeWindowUpdatesInternal(connectionUpdate, streamUpdate);
    }

    /**
     * Handles a fragment timeout after terminal failure publication, on an independent thread and outside writer locks.
     * Called once even if ordinary writer close has started. Overrides should physically abort the transport before
     * requesting shutdown. Overrides must not directly or indirectly wait for connection shutdown, including calling
     * {@link #connectionClosed()} on this or another connection. The default only closes the data writer.
     *
     * @param failure flow-control failure with a {@link java.util.concurrent.TimeoutException} cause
     */
    protected void flowControlTimedOut(Http2Exception failure) {
        Objects.requireNonNull(failure);
        writer.close();
    }

    /**
     * Retires the native connection's deadlines and wakes its outbound waiters on final shutdown.
     * Invoke after allowed terminal writes, outside writer and stream locks, from the external connection owner.
     * Waits for won timeout callbacks and must not be called from a timeout callback.
     * Also aborts bound stream writers, including retired streams awaiting reset.
     * Overrides on bound writers must delegate to {@code super.connectionClosed()} outside writer and stream locks.
     */
    protected void connectionClosed() {
        streamsClosed = true;
        ConcurrentHashMap<Integer, BoundStream> registry = streams;
        if (registry != null) {
            registry.values().forEach(stream -> stream.close(true));
        }
        if (watchdog != null) {
            connectionFlowControl.connectionClosed();
            watchdog.awaitExpired();
        }
    }

    /**
     * Observe the lifetime of a bound stream DATA write.
     *
     * @param streamId bound stream
     * @return action to call when the write returns, including on failure
     */
    protected Runnable boundDataWriteStarted(int streamId) {
        return NO_OP;
    }

    /**
     * Observe successful publication of a bound reset under shared writer serialization.
     *
     * @param streamId reset stream
     */
    protected void boundResetWritten(int streamId) {
    }

    private static void requireStreamId(int streamId) {
        if (streamId <= 0) {
            throw new IllegalArgumentException("Expected a positive stream ID");
        }
    }

    private void afterWrite(Runnable completion) {
        if (!streamLock.isHeldByCurrentThread()) {
            completion.run();
            return;
        }
        if (afterWrites == null) {
            afterWrites = new ArrayList<>();
        }
        afterWrites.add(completion);
    }

    private void completeWrites(List<Runnable> pending) {
        if (pending == null) {
            return;
        }
        Throwable failure = terminalFailure.get();
        Throwable callbackFailure = null;
        for (Runnable completion : pending) {
            try {
                completion.run();
            } catch (RuntimeException | Error t) {
                if (failure != null) {
                    if (failure != t) {
                        failure.addSuppressed(t);
                    }
                } else if (callbackFailure == null) {
                    callbackFailure = t;
                } else if (callbackFailure != t) {
                    callbackFailure.addSuppressed(t);
                }
            }
        }
        if (callbackFailure instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (callbackFailure instanceof Error error) {
            throw error;
        }
    }

    private int dataFragmentSize(FlowControl.Outbound flowControl) {
        return watchdog == null ? flowControl.maxFrameSize()
                : Math.min(WindowSize.DEFAULT_MAX_FRAME_SIZE, flowControl.maxFrameSize());
    }

    private void expireFlowControl(Http2Exception failure) {
        terminalFailure.compareAndSet(null, failure);
        if (!timeoutAbortStarted.compareAndSet(false, true)) {
            return;
        }
        try {
            flowControlTimedOut(failure);
        } catch (Throwable hookFailure) {
            if (hookFailure != failure) {
                failure.addSuppressed(hookFailure);
            }
        } finally {
            // Physical abort must precede native-wait and pending-update cleanup locks.
            connectionFlowControl.connectionClosed();
            clearWindowUpdates();
        }
    }

    private void writeWindowUpdatesInternal(Http2FrameData first, Http2FrameData second) {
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
                unlock();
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
        lock();
        writeAndUnlock(frame, reset, NO_OP, afterWrite);
    }

    private void writeAndUnlock(Http2FrameData frame, boolean reset, Runnable beforeWrite, Runnable afterWrite) {
        long fenceGeneration = -1;
        try {
            throwIfTerminalFailure();
            // Eligibility rejection must not terminate a healthy writer.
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
                afterWrite.run();
            } catch (Throwable t) {
                failWriter(t);
                throw t;
            }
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
            Thread.currentThread().interrupt();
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
        List<Runnable> pending = null;
        if (afterWrites != null && streamLock.getHoldCount() == 1) {
            pending = afterWrites;
            afterWrites = null;
        }
        streamLock.unlock();
        // Reentrant writes must release their outermost lock before closing the connection.
        try {
            closeFailedWriter();
        } finally {
            completeWrites(pending);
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
        splitAndWrite(frame, flowControl, observer, null, null, null);
    }

    private <T> int splitAndWrite(Http2FrameData frame,
                                  FlowControl.Outbound flowControl,
                                  DataWriteObserver observer,
                                  T context,
                                  Consumer<? super T> beforeCut,
                                  Consumer<? super T> beforeFinalFrame) {
        int written = 0;
        Http2FrameData currFrame = frame;
        FlowControlImpl.Outbound nativeFlowControl = flowControl instanceof FlowControlImpl.Outbound outbound ? outbound : null;
        boolean stalled = false;
        boolean completed = false;
        boolean connectionWakeupPending = false;
        long stallStartedNanos = 0;
        FlowControlWatchdog.Fragment fragment = null;
        try {
            while (true) {
                if (fragment != null) {
                    fragment.check();
                }
                Http2FrameData[] splitFrames;
                lock();
                try {
                    if (beforeCut != null) {
                        beforeCut.accept(context);
                    }
                    if (fragment != null) {
                        fragment.check();
                    } else if (stalled && nativeFlowControl != null) {
                        nativeFlowControl.checkServerStallTimeout(stallStartedNanos);
                    }
                    splitFrames = nativeFlowControl != null
                            ? currFrame.cutRetainingRemainder(flowControl.getRemainingWindowSize())
                            : flowControl.cut(currFrame);
                    if (splitFrames.length != 1 && !stalled) {
                        stallStartedNanos = System.nanoTime();
                        if (watchdog != null) {
                            try {
                                if (context instanceof BoundStream bound && bound.onStreamTimeout != null) {
                                    fragment = watchdog.start(bound.streamId, bound.streamFailure, bound::expireStream);
                                } else {
                                    fragment = watchdog.start(frame.header().streamId(), terminalFailure,
                                                              this::expireFlowControl);
                                }
                                stallStartedNanos = fragment.startedNanos();
                            } catch (Http2Exception e) {
                                // Preserve native typed cancellation if closure won between cut and registration.
                                flowControl.getRemainingWindowSize();
                                throw e;
                            } catch (RuntimeException | Error e) {
                                failWriter(e);
                                throw e;
                            }
                            fragment.check();
                        } else if (nativeFlowControl != null) {
                            nativeFlowControl.checkServerStallTimeout(stallStartedNanos);
                        }
                        if (observer != null) {
                            observer.stalled();
                        }
                        stalled = true;
                        if (fragment != null) {
                            fragment.check();
                        } else if (nativeFlowControl != null) {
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
                        if (beforeFinalFrame != null && currFrame.header().flags(Http2FrameTypes.DATA).endOfStream()) {
                            beforeFinalFrame.accept(context);
                        }
                        noLockWriteData(currFrame, flowControl);
                        written += Http2FrameHeader.LENGTH + currFrame.header().length();
                        connectionWakeupPending = false;
                        if (fragment != null) {
                            fragment.complete();
                        }
                        completed = true;
                        break;
                    } else if (splitFrames.length == 2) {
                        // write send-able part and block until window update with the rest
                        noLockWriteData(splitFrames[0], flowControl);
                        written += Http2FrameHeader.LENGTH + splitFrames[0].header().length();
                        connectionWakeupPending = false;
                    }
                } finally {
                    unlock();
                }
                if (splitFrames.length == 0 || splitFrames.length == 2) {
                    if (fragment != null) {
                        fragment.check();
                    }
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
            if (fragment != null) {
                if (e instanceof Http2Exception && e.getCause() instanceof TimeoutException) {
                    fragment.timedOut();
                }
                Http2Exception timeout = fragment.failure();
                if (timeout != null) {
                    throw timeout;
                }
            }
            throw e;
        } finally {
            if (fragment != null) {
                fragment.cancel();
            }
            if (stalled && observer != null) {
                observer.stallEnded(completed);
            }
        }
        return written;
    }

    private void noLockWriteData(Http2FrameData frame, FlowControl.Outbound flowControl) {
        if (watchdog != null) {
            // A rejected reservation is stream-local, as on the unbound path.
            flowControl.decrementWindowSize(frame.header().length());
            try {
                // Reserve before listeners can reenter the writer and consume shared connection credit.
                writer.writeNow(noLockFrameBuffer(frame));
                applyAcknowledgedHeaderTableSizeUpdates(frame.header());
            } catch (Throwable t) {
                // Preparation may fail after reservation; this writer must not be reused.
                failWriter(t);
                throw t;
            }
            return;
        }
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

    private final class BoundStream implements Http2StreamWriter {
        private static final int END_MASK = 3;
        private static final int OPEN = 0;
        private static final int WRITING = 1;
        private static final int PUBLISHED = 2;
        private static final int FAILED = 3;
        private static final int RESET_NEEDED = 4;
        private static final int RETIRED = 8;
        private static final int ABORTED = 16;
        private static final int WAIT = 0;
        private static final int REQUIRED = 1;
        private static final int SKIP = 2;
        private static final VarHandle STATE;
        private static final VarHandle RESET;
        private static final VarHandle END_COMPLETION;

        static {
            try {
                MethodHandles.Lookup lookup = MethodHandles.lookup();
                STATE = lookup.findVarHandle(BoundStream.class, "state", int.class);
                RESET = lookup.findVarHandle(BoundStream.class, "reset", Reset.class);
                END_COMPLETION = lookup.findVarHandle(BoundStream.class, "endCompletion", CompletableFuture.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        private final int streamId;
        private final StreamFlowControl flowControl;
        private final FlowControl.Outbound outbound;
        private final Runnable onEnd;
        private final Consumer<Http2Exception> onStreamTimeout;
        private final AtomicReference<Throwable> streamFailure = new AtomicReference<>();
        private volatile int state;
        private volatile Thread endWriter;
        private volatile CompletableFuture<Void> endCompletion;
        private volatile Reset reset;

        private BoundStream(int streamId,
                            StreamFlowControl flowControl,
                            Runnable onEnd,
                            Consumer<Http2Exception> onStreamTimeout) {
            this.streamId = streamId;
            this.flowControl = flowControl;
            this.outbound = Objects.requireNonNull(flowControl.outbound());
            this.onEnd = onEnd;
            this.onStreamTimeout = onStreamTimeout;
        }

        private void expireStream(Http2Exception failure) {
            flowControl.cancelOutbound(failure);
            onStreamTimeout.accept(failure);
        }

        @Override
        public void write(Http2FrameData frame) {
            validateFrame(frame);
            switch (frame.header().type()) {
            case DATA -> writeData(frame, outbound);
            case RST_STREAM -> {
                if (frame.header().length() != Integer.BYTES || frame.data().available() != Integer.BYTES) {
                    throw new IllegalArgumentException("Expected four-byte RST_STREAM payload");
                }
                Reset operation = new Reset(frame, false);
                if (registerReset(operation) != operation) {
                    throw cancelled();
                }
                if (decideReset(false) != REQUIRED) {
                    operation.complete(false, null);
                    throw cancelled();
                }
                try {
                    flowControl.closeOutbound();
                } catch (RuntimeException | Error failure) {
                    operation.complete(false, failure);
                    throw failure;
                }
                operation.publishSynchronously();
            }
            default -> throw new IllegalArgumentException("Bound raw write accepts only DATA and RST_STREAM");
            }
        }

        @Override
        public void writeData(Http2FrameData frame, FlowControl.Outbound flowControl) {
            writeDataCounted(frame, flowControl);
        }

        @Override
        public int writeHeaders(Http2Headers headers,
                                int id,
                                Http2Flag.HeaderFlags flags,
                                FlowControl.Outbound flowControl) {
            Objects.requireNonNull(headers);
            Objects.requireNonNull(flags);
            validateController(id, flowControl);
            // The local flag distinguishes rejection of a reentrant write from its already owned outer attempt.
            boolean mayFinish = endWriter != Thread.currentThread();
            boolean success = false;
            try {
                checkWritable();
                if (flags.endOfStream()) {
                    beginEnd();
                }
                int written = Http2ConnectionWriter.this.writeHeaders(headers, id, flags, outbound);
                success = true;
                return written;
            } finally {
                if (mayFinish) {
                    finishEnd(success);
                }
            }
        }

        @Override
        public int writeHeaders(Http2Headers headers,
                                int id,
                                Http2Flag.HeaderFlags flags,
                                Http2FrameData dataFrame,
                                FlowControl.Outbound flowControl) {
            Objects.requireNonNull(headers);
            Objects.requireNonNull(flags);
            validateController(id, flowControl);
            validateData(dataFrame);
            if (flags.endOfStream()) {
                throw new IllegalArgumentException("Headers preceding DATA must not carry END_STREAM");
            }
            return writeHeaders(headers, id, flags, flowControl) + writeDataCounted(dataFrame, flowControl);
        }

        private int writeDataCounted(Http2FrameData frame, FlowControl.Outbound flowControl) {
            validateData(frame);
            validateController(frame.header().streamId(), flowControl);
            boolean mayFinish = endWriter != Thread.currentThread();
            boolean success = false;
            Runnable writeFinished = boundDataWriteStarted(streamId);
            try {
                int written = 0;
                throwIfTerminalFailure();
                for (Http2FrameData part : frame.split(dataFragmentSize(outbound))) {
                    written += splitAndWrite(part, outbound, null, this,
                                             BoundStream::checkWritable, BoundStream::beginEnd);
                }
                success = true;
                return written;
            } finally {
                try {
                    if (mayFinish) {
                        finishEnd(success);
                    }
                } finally {
                    writeFinished.run();
                }
            }
        }

        private void validateFrame(Http2FrameData frame) {
            Objects.requireNonNull(frame);
            Objects.requireNonNull(frame.header());
            Objects.requireNonNull(frame.data());
            if (frame.header().streamId() != streamId) {
                throw new IllegalArgumentException("Frame does not belong to bound stream " + streamId);
            }
        }

        private void validateData(Http2FrameData frame) {
            validateFrame(frame);
            if (frame.header().type() != Http2FrameType.DATA) {
                throw new IllegalArgumentException("Expected DATA frame");
            }
        }

        private void validateController(int id, FlowControl.Outbound flowControl) {
            Objects.requireNonNull(flowControl);
            if (id != streamId || flowControl != outbound) {
                throw new IllegalArgumentException("Expected bound stream ID and original outbound controller");
            }
        }

        private Http2Exception cancelled() {
            return new Http2Exception(Http2ErrorCode.CANCEL, "Stream publication cancelled: " + streamId);
        }

        private Http2Exception rejected() {
            // Preserve an already published native or decorator failure without closing again.
            outbound.getRemainingWindowSize();
            if ((state & (RESET_NEEDED | RETIRED | ABORTED)) != 0) {
                // Cancellation state can become visible before its owner finishes native closure.
                flowControl.closeOutbound();
                outbound.getRemainingWindowSize();
            }
            return cancelled();
        }

        private void checkWritable() {
            if (streamFailure.get() instanceof Http2Exception failure) {
                throw failure;
            }
            if (state != OPEN) {
                throw rejected();
            }
        }

        private void beginEnd() {
            if (!STATE.compareAndSet(this, OPEN, WRITING)) {
                throw rejected();
            }
            endWriter = Thread.currentThread();
        }

        private void finishEnd(boolean success) {
            if (endWriter != Thread.currentThread()) {
                return;
            }
            if (streamLock.isHeldByCurrentThread()) {
                afterWrite(() -> finishEndNow(success));
            } else {
                finishEndNow(success);
            }
        }

        private void finishEndNow(boolean success) {
            boolean observed = false;
            try {
                if (success) {
                    onEnd.run();
                    observed = true;
                }
            } finally {
                endWriter = null;
                int outcome = observed ? PUBLISHED : FAILED;
                int previous;
                do {
                    previous = state;
                } while (!STATE.compareAndSet(this, previous, (previous & ~END_MASK) | outcome));
                CompletableFuture<Void> completion = endCompletion;
                if (completion != null) {
                    completion.complete(null);
                }
            }
        }

        private CompletableFuture<Void> endCompletion() {
            CompletableFuture<Void> completion = endCompletion;
            if (completion == null) {
                completion = new CompletableFuture<>();
                if (!END_COMPLETION.compareAndSet(this, null, completion)) {
                    completion = endCompletion;
                }
            }
            if ((state & END_MASK) != WRITING) {
                CompletableFuture<Void> ready = completion;
                afterWrite(() -> ready.complete(null));
            }
            return completion;
        }

        private Reset registerReset(Reset operation) {
            while (true) {
                Reset existing = reset;
                if (existing == null) {
                    if (RESET.compareAndSet(this, null, operation)) {
                        return operation;
                    }
                    continue;
                }
                ReentrantLock lifecycle = existing.lifecycle;
                lifecycle.lock();
                try {
                    if (reset != existing) {
                        continue;
                    }
                    if (operation.onlyIfUnfinished || !existing.onlyIfUnfinished || !existing.cancel()) {
                        return existing;
                    }
                    // Serialize replacement with old-worker completion and removal of a retired stream.
                    // This lock is allocated only for reset work, and shared before publishing its replacement.
                    operation.lifecycle = lifecycle;
                    if (RESET.compareAndSet(this, existing, operation)) {
                        return operation;
                    }
                } finally {
                    lifecycle.unlock();
                }
            }
        }

        private CompletionStage<Boolean> reset(Http2ErrorCode code, boolean onlyIfUnfinished) {
            Reset existing = reset;
            if (existing != null && (onlyIfUnfinished || !existing.onlyIfUnfinished)) {
                return existing.result.minimalCompletionStage();
            }
            BufferData payload = BufferData.create(Integer.BYTES);
            payload.writeInt32(code.code());
            Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(Integer.BYTES, Http2FrameTypes.RST_STREAM,
                    Http2Flag.NoFlags.create(), streamId), payload);
            Reset operation = new Reset(frame, onlyIfUnfinished);
            existing = registerReset(operation);
            if (existing != operation) {
                return existing.result.minimalCompletionStage();
            }
            try {
                int decision = decideReset(onlyIfUnfinished);
                if (decision == SKIP) {
                    flowControl.closeOutbound();
                    operation.complete(false, null);
                } else {
                    if (decision == REQUIRED) {
                        flowControl.closeOutbound();
                    }
                    operation.start();
                }
            } catch (RuntimeException | Error failure) {
                operation.complete(false, failure);
            }
            return operation.result.minimalCompletionStage();
        }

        private int decideReset(boolean onlyIfUnfinished) {
            int current;
            do {
                current = state;
                if ((current & ABORTED) != 0) {
                    return SKIP;
                }
                if ((current & RESET_NEEDED) != 0) {
                    return REQUIRED;
                }
                if ((current & RETIRED) != 0) {
                    return SKIP;
                }
                if (onlyIfUnfinished) {
                    if ((current & END_MASK) == WRITING) {
                        return WAIT;
                    }
                    if ((current & END_MASK) == PUBLISHED) {
                        return SKIP;
                    }
                }
            } while (!STATE.compareAndSet(this, current, current | RESET_NEEDED));
            return REQUIRED;
        }

        private void close(boolean abort) {
            int previous = (int) STATE.getAndBitwiseOr(this, RETIRED | (abort ? ABORTED : 0));
            try {
                if (abort || (previous & RESET_NEEDED) == 0) {
                    cancelReset();
                }
            } finally {
                try {
                    flowControl.closeOutbound();
                } finally {
                    if (abort) {
                        discardPendingWindowUpdates(streamId);
                    }
                    retireIfSettled();
                }
            }
        }

        private void cancelReset() {
            while (true) {
                Reset operation = reset;
                if (operation == null) {
                    return;
                }
                ReentrantLock lifecycle = operation.lifecycle;
                lifecycle.lock();
                try {
                    if (reset == operation) {
                        operation.cancel();
                        return;
                    }
                } finally {
                    lifecycle.unlock();
                }
            }
        }

        private void retireIfSettled() {
            while ((state & RETIRED) != 0) {
                Reset operation = reset;
                if (operation == null) {
                    streams.remove(streamId, this);
                    return;
                }
                ReentrantLock lifecycle = operation.lifecycle;
                lifecycle.lock();
                try {
                    if (reset != operation) {
                        continue;
                    }
                    if ((state & RESET_NEEDED) == 0 || operation.result.isDone()) {
                        // A settled, retired reset must not be replaced by work no longer reachable by shutdown.
                        STATE.getAndBitwiseOr(this, ABORTED);
                        streams.remove(streamId, this);
                    }
                    return;
                } finally {
                    lifecycle.unlock();
                }
            }
        }

        private final class Reset {
            private static final int UNCOMMITTED = 0;
            private static final int COMMITTED = 1;
            private static final int CANCELLED = 2;

            private final AtomicInteger commitment = new AtomicInteger(UNCOMMITTED);
            private final CompletableFuture<Boolean> result = new CompletableFuture<>();
            private final Http2FrameData frame;
            private final boolean onlyIfUnfinished;
            // Replacements inherit the same lock before they are installed in the volatile reset field.
            private ReentrantLock lifecycle = new ReentrantLock();
            private volatile Thread worker;

            private Reset(Http2FrameData frame, boolean onlyIfUnfinished) {
                this.frame = frame;
                this.onlyIfUnfinished = onlyIfUnfinished;
            }

            private void start() {
                try {
                    worker = Thread.ofVirtual().name("helidon-http2-reset-" + streamId)
                            .inheritInheritableThreadLocals(false).unstarted(this::run);
                    worker.start();
                } catch (RuntimeException | Error failure) {
                    complete(false, failure);
                }
            }

            private void run() {
                boolean published = false;
                Throwable failure = null;
                try {
                    if (commitment.get() != CANCELLED) {
                        int decision = decideReset(onlyIfUnfinished);
                        if (decision == WAIT) {
                            endCompletion().get();
                            decision = decideReset(onlyIfUnfinished);
                        }
                        if (commitment.get() != CANCELLED) {
                            flowControl.closeOutbound();
                            if (decision == REQUIRED) {
                                writeResetGuarded(frame, this::commit);
                                published = true;
                            }
                        }
                    }
                } catch (InterruptedException e) {
                    if (commitment.get() != CANCELLED) {
                        Thread.currentThread().interrupt();
                        failure = new IllegalStateException("Interrupted waiting for final publication", e);
                    }
                } catch (ExecutionException e) {
                    failure = e.getCause();
                } catch (RuntimeException | Error e) {
                    if (!suppressed(e)) {
                        failure = e;
                    }
                } finally {
                    lifecycle.lock();
                    try {
                        worker = null;
                        if (commitment.get() == CANCELLED) {
                            Thread.interrupted();
                        }
                    } finally {
                        lifecycle.unlock();
                    }
                    complete(published, failure);
                }
            }

            private void publishSynchronously() {
                try {
                    writeResetGuarded(frame, this::commit);
                } catch (RuntimeException | Error failure) {
                    if (failure.getCause() instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                    complete(false, failure);
                    throw failure;
                }
                complete(true, null);
            }

            private void commit() {
                if ((state & ABORTED) != 0) {
                    commitment.compareAndSet(UNCOMMITTED, CANCELLED);
                }
                if (!commitment.compareAndSet(UNCOMMITTED, COMMITTED)) {
                    throw cancelled();
                }
            }

            private boolean suppressed(Throwable failure) {
                return commitment.get() == CANCELLED
                        && ((failure instanceof Http2Exception exception && exception.code() == Http2ErrorCode.CANCEL)
                            || failure.getCause() instanceof InterruptedException);
            }

            private boolean cancel() {
                if (commitment.compareAndSet(UNCOMMITTED, CANCELLED)) {
                    Thread owned = worker;
                    if (owned != null && owned != Thread.currentThread()) {
                        owned.interrupt();
                    }
                }
                return commitment.get() == CANCELLED;
            }

            private void complete(boolean published, Throwable failure) {
                afterWrite(() -> {
                    lifecycle.lock();
                    try {
                        if (!published && failure == null && (state & (RESET_NEEDED | RETIRED)) == 0) {
                            RESET.compareAndSet(BoundStream.this, this, null);
                        }
                    } finally {
                        lifecycle.unlock();
                    }
                    if (failure == null) {
                        result.complete(published);
                    } else {
                        result.completeExceptionally(failure);
                    }
                    retireIfSettled();
                });
            }
        }
    }

}
