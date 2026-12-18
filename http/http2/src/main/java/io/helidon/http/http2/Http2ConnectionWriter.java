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
 * The DATA buffer requirements of {@link Http2StreamWriter} apply to all DATA writes.
 */
public class Http2ConnectionWriter implements Http2StreamWriter {
    // Do not let a peer-raised maximum frame size enlarge either payload in a response batch.
    private static final int MAX_BATCHED_FRAME_PAYLOAD_LENGTH = Http2Setting.MAX_FRAME_SIZE.defaultValue().intValue();
    private static final Runnable NO_OP = () -> { };
    private static final int DEFAULT_HEADER_TABLE_SIZE = Http2Setting.HEADER_TABLE_SIZE.defaultValue().intValue();
    private static final int NO_PENDING_HEADER_TABLE_SIZE = -1;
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
        this(ctx, writer, sendFrameListeners, null, false);
    }

    /**
     * Creates a writer with independent deadlines for stalled DATA fragments.
     * Bind the native server connection controller before creating any of its streams. Outbound wrappers supplied to
     * write operations must delegate to streams of this same controller. Fully credited fragments have no deadline.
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
    public boolean tryWrite(Http2FrameData frame, Runnable beforeWrite) {
        Objects.requireNonNull(frame);
        Objects.requireNonNull(beforeWrite);
        if (!streamLock.tryLock()) {
            return false;
        }
        writeAndUnlock(frame, beforeWrite, NO_OP);
        return true;
    }

    /**
     * Writes a RST_STREAM frame after waiting interruptibly for frame serialization, checking its eligibility under the lock.
     * The frame must identify a positive stream ID and contain exactly four payload bytes. Invalid arguments are rejected
     * before acquiring the frame serialization lock or invoking {@code beforeWrite}.
     * Rejecting a reset in {@code beforeWrite} does not terminate the writer. A failure while publishing the frame
     * terminates the writer because the transport may have already published part of it.
     *
     * @param frame RST_STREAM frame to write
     * @param beforeWrite action to invoke after acquiring the frame serialization lock and before writing
     * @throws NullPointerException if the frame, its header or data, or the action is null
     * @throws IllegalArgumentException if the frame is not a RST_STREAM for a positive stream ID with a four-byte payload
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
            throw new IllegalArgumentException("Expected a RST_STREAM for a positive stream ID with a four-byte payload");
        }
        lock();
        writeAndUnlock(frame, beforeWrite, NO_OP);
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

    /**
     * Binds a stream to this writer and its original outbound controller. Callers must bind each stream ID only once,
     * including after retirement; retired IDs are not retained as tombstones.
     * The returned writer validates IDs and controller identity. Its raw write accepts DATA and RST_STREAM only;
     * use its headers methods for HPACK encoding. Combined headers and DATA preserve the interface's byte count
     * and flow control, without guaranteeing transport batching.
     * A reset runs synchronously on the caller; suppression throws {@link Http2Exception} with code CANCEL.
     * End observation runs after successful transport and accounting, outside outermost writer serialization.
     *
     * @param streamId positive stream ID
     * @param outbound original outbound controller, also supplied to the returned writer's methods
     * @param onEndStreamWritten end observation, or a no-op when none is needed
     * @return bound stream writer
     */
    @Api.Internal
    public Http2StreamWriter streamWriter(int streamId, FlowControl.Outbound outbound, Runnable onEndStreamWritten) {
        requireStreamId(streamId);
        Objects.requireNonNull(outbound);
        Objects.requireNonNull(onEndStreamWritten);
        ConcurrentHashMap<Integer, BoundStream> registry = streams;
        if (registry == null) {
            registry = new ConcurrentHashMap<>();
            if (!STREAMS.compareAndSet(this, null, registry)) {
                registry = streams;
            }
        }
        BoundStream stream = new BoundStream(streamId, outbound, onEndStreamWritten);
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
        for (Http2FrameData f : splitData(frame, dataFrameSize(flowControl))) {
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
        Objects.requireNonNull(frame);
        Objects.requireNonNull(flowControl);
        Objects.requireNonNull(context);
        Objects.requireNonNull(beforeCut);
        Objects.requireNonNull(beforeFinalFrame);
        throwIfTerminalFailure();
        DataWriteGuards<T> guards = new DataWriteGuards<>(context, beforeCut, beforeFinalFrame);
        for (Http2FrameData f : splitData(frame, dataFrameSize(flowControl))) {
            splitAndWriteFragment(f, flowControl, false, 0, false, guards);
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
        return writeHeadersInternal(headers, streamId, flags, dataFrame, flowControl, onEndStreamFrameWritten);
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
     * Handles an expired DATA fragment after the writer has become terminal. Called once on an independent thread,
     * without writer serialization or lifecycle locks, even if ordinary writer close has already started.
     * Implementations should abort their transport before attempting potentially blocking cleanup. The default
     * implementation only closes the data writer and cannot guarantee a physical transport abort.
     * This hook must only abort the transport and request shutdown. It must not directly or indirectly invoke
     * {@link #connectionClosed()} or wait for shutdown of this or another connection. This restriction also applies
     * to the data writer's close operation used by the default implementation. An independent connection owner
     * performs final shutdown and waits for timeout callbacks after this hook returns.
     *
     * @param failure flow-control timeout with a {@link java.util.concurrent.TimeoutException} cause
     */
    protected void flowControlTimedOut(Http2Exception failure) {
        Objects.requireNonNull(failure);
        writer.close();
    }

    /**
     * Retires stalled fragments and releases native flow-control waits on final connection shutdown.
     * Invoke after graceful terminal writes have drained, outside writer and stream locks. An expiry that has already
     * won retains its abort obligation; this method waits for its timeout hook. Only an independent connection owner
     * may invoke this method, never a timeout hook or code whose completion is required by a timeout hook.
     * Also aborts all bound stream writers, including retired streams awaiting reset, without waiting for transport.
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

    private static void runEndStreamCallback(Http2FrameData frame, Runnable onEndStreamFrameWritten) {
        if (frame.header().type() == Http2FrameType.DATA
                && frame.header().flags(Http2FrameTypes.DATA).endOfStream()) {
            onEndStreamFrameWritten.run();
        }
    }

    private static int frameBytes(Http2FrameData frame) {
        return frame.header().length() + Http2FrameHeader.LENGTH;
    }

    private static void requireStreamId(int streamId) {
        if (streamId <= 0) {
            throw new IllegalArgumentException("Expected a positive stream ID");
        }
    }

    private static Http2FrameData[] splitData(Http2FrameData frame, int size) {
        int length = frame.header().length();
        if (length <= size || length == 0 || size <= 0 || frame.header().type() != Http2FrameType.DATA) {
            return frame.split(size);
        }
        boolean endOfStream = frame.header().flags(Http2FrameTypes.DATA).endOfStream();
        int count = length / size + (length % size == 0 ? 0 : 1);
        Http2FrameData[] fragments = new Http2FrameData[count];
        // Capture every mutable source range before any DATA listener or transport callback can reenter the writer.
        for (int i = 0; i < count; i++) {
            int fragmentLength = Math.min(size, length - i * size);
            BufferData data = new Http2DataSlice(BufferData.readOnlySlice(frame.data(), fragmentLength));
            int flags = endOfStream && i == count - 1 ? Http2Flag.END_OF_STREAM : 0;
            Http2FrameHeader header = Http2FrameHeader.create(fragmentLength,
                                                              Http2FrameTypes.DATA,
                                                              Http2Flag.DataFlags.create(flags),
                                                              frame.header().streamId());
            fragments[i] = new Http2FrameData(header, data);
        }
        return fragments;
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

    private int writeHeadersInternal(Http2Headers headers,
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
        HeaderDataWriteState observation = null;
        // Executed on stream thread
        int dataLength = dataFrame.header().length();
        int maxFrameSize = flowControl.maxFrameSize();
        if (maxFrameSize <= 0 || dataLength > maxFrameSize || dataLength > MAX_BATCHED_FRAME_PAYLOAD_LENGTH) {
            return writeHeaders(headers, streamId, flags, flowControl)
                    + writeDataAfterHeaders(dataFrame, flowControl, onEndStreamFrameWritten);
        }

        int bytesWritten;
        Http2FrameData[] splitFrames;
        boolean separateData;
        lock();
        Http2Headers.DynamicTable tableSnapshot = pendingHeaderTableSize == NO_PENDING_HEADER_TABLE_SIZE
                ? null
                : outboundDynamicTable.copy();
        try {
            splitFrames = flowControl.cut(dataFrame);
            separateData = watchdog != null && splitFrames.length != 1;
            if (separateData && splitFrames.length == 2) {
                dataFrame = new Http2FrameData(dataFrame.header(),
                                              BufferData.create(splitFrames[0].data(), splitFrames[1].data()));
            }
            if (!separateData && splitFrames.length != 1) {
                observation = new HeaderDataWriteState(flowControl);
                observation.start();
                if (splitFrames.length == 2
                        && flowControl.getRemainingWindowSize() < splitFrames[0].header().length()) {
                    dataFrame = new Http2FrameData(dataFrame.header(),
                                                  BufferData.create(splitFrames[0].data(), splitFrames[1].data()));
                    splitFrames = new Http2FrameData[0];
                }
            }
            boolean creditReserved = watchdog != null && splitFrames.length == 1;
            if (creditReserved) {
                flowControl.decrementWindowSize(dataLength);
            }
            try {
                if (separateData) {
                    bytesWritten = noLockWriteHeaders(headers, streamId, flags, maxFrameSize);
                } else {
                    Http2FrameData writableFrame = switch (splitFrames.length) {
                    case 1 -> dataFrame;
                    case 2 -> splitFrames[0];
                    default -> null;
                    };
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
                            bytesWritten += noLockWriteData(dataFrame, flowControl, creditReserved);
                        } else if (splitFrames.length == 2) {
                            bytesWritten += noLockWriteData(splitFrames[0], flowControl, creditReserved);
                        }
                    } else {
                        if (batch == null) {
                            if (writableFrame != null) {
                                bytesWritten += noLockWriteData(writableFrame, flowControl, creditReserved);
                            }
                        } else {
                            if (writableFrame != null) {
                                noLockFrameBuffers(writableFrame, batch, 2);
                            }
                            BufferData batchData = BufferData.create(batch);
                            if (writableFrame != null && !creditReserved) {
                                flowControl.decrementWindowSize(writableFrame.header().length());
                            }
                            writer.writeNow(batchData);
                            clearPendingHeaderTableSizeUpdates();
                            if (writableFrame != null) {
                                bytesWritten += frameBytes(writableFrame);
                            }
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

        if (separateData) {
            return bytesWritten + writeDataAfterHeaders(dataFrame, flowControl, onEndStreamFrameWritten);
        }
        if (splitFrames.length == 1) {
            runEndStreamCallback(dataFrame, onEndStreamFrameWritten);
        } else {
            Http2FrameData remainingFrame = splitFrames.length == 2 ? splitFrames[1] : dataFrame;
            if (flowControl instanceof FlowControlImpl.Outbound nativeFlowControl) {
                nativeFlowControl.blockTillUpdate(observation.stallStartedNanos);
            } else {
                flowControl.blockTillUpdate();
            }
            bytesWritten += splitAndWriteFragment(remainingFrame, flowControl, true,
                                                  observation.stallStartedNanos, observation.stalled);
            runEndStreamCallback(dataFrame, onEndStreamFrameWritten);
        }
        return bytesWritten;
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
        lock();
        writeAndUnlock(frame, NO_OP, afterWrite);
    }

    // Entered with frame serialization held; releases it before clearing this write's reset fence.
    private void writeAndUnlock(Http2FrameData frame, Runnable beforeWrite, Runnable afterWrite) {
        boolean reset = false;
        long fenceGeneration = -1;
        try {
            reset = frame.header().type() == Http2FrameType.RST_STREAM;
            throwIfTerminalFailure();
            // Eligibility failures reject this write without terminating the connection.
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

    private int writeDataAfterHeaders(Http2FrameData frame,
                                      FlowControl.Outbound flowControl,
                                      Runnable onEndStreamFrameWritten) {
        int written = 0;
        for (Http2FrameData f : splitData(frame, dataFrameSize(flowControl))) {
            written += splitAndWriteFragment(f, flowControl, true);
        }
        runEndStreamCallback(frame, onEndStreamFrameWritten);
        return written;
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
            // Physical abort must precede native wait and pending-update cleanup locks.
            connectionFlowControl.connectionClosed();
            clearWindowUpdates();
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
        // writeNow consumes the frame before returning, while streamLock still protects the batch.
        // Read-only DATA can share its backing bytes; other sources retain the defensive-copy fallback.
        BufferData data;
        if (frame.header().type() == Http2FrameType.DATA) {
            BufferData source = frame.data();
            data = source instanceof Http2DataSlice slice
                    ? slice.readOnlySlice(slice.available())
                    : BufferData.readOnlySlice(source, source.available());
        } else {
            data = frame.data().copy();
        }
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
        int written = splitAndWriteFragment(frame, flowControl, terminateOnFailure);
        runEndStreamCallback(frame, onEndStreamFrameWritten);
        return written;
    }

    private int splitAndWriteFragment(Http2FrameData frame,
                                      FlowControl.Outbound flowControl,
                                      boolean terminateOnFailure) {
        return splitAndWriteFragment(frame, flowControl, terminateOnFailure, 0, false);
    }

    private int splitAndWriteFragment(Http2FrameData frame,
                                      FlowControl.Outbound flowControl,
                                      boolean terminateOnFailure,
                                      long stallStartedNanos,
                                      boolean stalled) {
        return splitAndWriteFragment(frame, flowControl, terminateOnFailure,
                                     stallStartedNanos, stalled, null);
    }

    private <T> int splitAndWriteFragment(Http2FrameData frame,
                                          FlowControl.Outbound flowControl,
                                          boolean terminateOnFailure,
                                          long stallStartedNanos,
                                          boolean stalled,
                                          DataWriteGuards<T> guards) {
        int written = 0;
        Http2FrameData currFrame = frame;
        FlowControlImpl.Outbound nativeFlowControl = flowControl instanceof FlowControlImpl.Outbound outbound ? outbound : null;
        boolean connectionWakeupPending = stalled;
        FlowControlWatchdog.Fragment fragment = null;
        try {
            while (true) {
                Http2FrameData[] splitFrames;
                lock();
                try {
                    if (guards != null) {
                        guards.beforeCut.accept(guards.context);
                    }
                    if (fragment != null) {
                        fragment.check();
                    }
                    if (stalled && nativeFlowControl != null) {
                        nativeFlowControl.checkServerStallTimeout(stallStartedNanos);
                    }
                    splitFrames = nativeFlowControl != null
                            ? currFrame.cutRetainingRemainder(flowControl.getRemainingWindowSize())
                            : flowControl.cut(currFrame);
                    if (splitFrames.length != 1 && !stalled) {
                        stallStartedNanos = System.nanoTime();
                        if (nativeFlowControl != null && watchdog == null) {
                            nativeFlowControl.checkServerStallTimeout(stallStartedNanos);
                        }
                        if (watchdog != null) {
                            try {
                                fragment = watchdog.start(frame.header().streamId(), stallStartedNanos,
                                                          flowControl, terminalFailure, this::expireFlowControl);
                            } catch (RuntimeException | Error failure) {
                                // Registration rolls back on worker startup failure; the bound writer cannot continue.
                                failWriter(failure);
                                throw failure;
                            }
                            if (fragment == null) {
                                flowControl.getRemainingWindowSize();
                                throw new IllegalStateException("Flow-control stream is not registered");
                            }
                        }
                        stalled = true;
                        if (fragment != null) {
                            fragment.check();
                        }
                        if (nativeFlowControl != null) {
                            nativeFlowControl.checkServerStallTimeout(stallStartedNanos);
                        }
                        // Recheck credit before publishing a partial frame.
                        if (splitFrames.length == 2
                                && flowControl.getRemainingWindowSize() < splitFrames[0].header().length()) {
                            currFrame = new Http2FrameData(currFrame.header(),
                                                          BufferData.create(splitFrames[0].data(), splitFrames[1].data()));
                            continue;
                        }
                    }
                    if (splitFrames.length == 1 && guards != null
                            && currFrame.header().flags(Http2FrameTypes.DATA).endOfStream()) {
                        guards.beforeFinalFrame.accept(guards.context);
                    }
                    if (fragment != null) {
                        fragment.check();
                    }
                    // Keep stream cancellation outside the fatal frame-write handler.
                    try {
                        if (splitFrames.length == 1) {
                            // windows are wide enough
                            written += noLockWriteData(currFrame, flowControl);
                            connectionWakeupPending = false;
                            if (fragment != null) {
                                fragment.complete();
                            }
                            break;
                        } else if (splitFrames.length == 2) {
                            // write send-able part and block until window update with the rest
                            written += noLockWriteData(splitFrames[0], flowControl);
                            connectionWakeupPending = false;
                        }
                    } catch (Throwable t) {
                        if (terminateOnFailure && watchdog == null) {
                            failWriter(t);
                        }
                        throw t;
                    }
                } finally {
                    unlock();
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
            if (fragment != null) {
                if (e instanceof FlowControlTimeoutException && fragment.failure() == null) {
                    // Preserve native/decorated cancellation if it won before expiry.
                    flowControl.getRemainingWindowSize();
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
        }
        return written;
    }

    private int dataFrameSize(FlowControl.Outbound flowControl) {
        return watchdog == null ? flowControl.maxFrameSize()
                : Math.min(MAX_BATCHED_FRAME_PAYLOAD_LENGTH, flowControl.maxFrameSize());
    }

    private int noLockWriteData(Http2FrameData frame, FlowControl.Outbound flowControl) {
        return noLockWriteData(frame, flowControl, false);
    }

    private int noLockWriteData(Http2FrameData frame, FlowControl.Outbound flowControl, boolean creditReserved) {
        if (watchdog != null) {
            // Cancellation before reservation/publication is stream-local, including decorated controllers.
            if (!creditReserved) {
                flowControl.decrementWindowSize(frame.header().length());
            }
            try {
                writer.writeNow(noLockFrameBuffer(frame));
                applyAcknowledgedHeaderTableSizeUpdates(frame.header());
            } catch (Throwable t) {
                // Preparation can fail after reserving credit, so the writer must not be reused.
                failWriter(t);
                throw t;
            }
            return frameBytes(frame);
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
        return frameBytes(frame);
    }


    private record DataWriteGuards<T>(T context,
                                      Consumer<? super T> beforeCut,
                                      Consumer<? super T> beforeFinalFrame) {
    }

    private final class HeaderDataWriteState {
        private final FlowControl.Outbound flowControl;
        private long stallStartedNanos;
        private boolean stalled;

        private HeaderDataWriteState(FlowControl.Outbound flowControl) {
            this.flowControl = flowControl;
        }

        private void start() {
            stallStartedNanos = System.nanoTime();
            if (flowControl instanceof FlowControlImpl.Outbound nativeFlowControl) {
                nativeFlowControl.checkServerStallTimeout(stallStartedNanos);
            }
            stalled = true;
        }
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
        private final FlowControl.Outbound outbound;
        private final Runnable onEnd;
        private final DataWriteGuards<BoundStream> guards =
                new DataWriteGuards<>(this, BoundStream::checkWritable, BoundStream::beginEnd);
        private volatile int state;
        private volatile Thread endWriter;
        private volatile CompletableFuture<Void> endCompletion;
        private volatile Reset reset;

        private BoundStream(int streamId, FlowControl.Outbound outbound, Runnable onEnd) {
            this.streamId = streamId;
            this.outbound = outbound;
            this.onEnd = onEnd;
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
                    outbound.streamClosed();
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
            try {
                int written = 0;
                throwIfTerminalFailure();
                for (Http2FrameData part : splitData(frame, dataFrameSize(outbound))) {
                    written += splitAndWriteFragment(part, outbound, false, 0, false, guards);
                }
                success = true;
                return written;
            } finally {
                if (mayFinish) {
                    finishEnd(success);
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

        private void checkWritable() {
            if (state != OPEN) {
                throw rejectedPublication();
            }
        }

        private void beginEnd() {
            if (!STATE.compareAndSet(this, OPEN, WRITING)) {
                throw rejectedPublication();
            }
            endWriter = Thread.currentThread();
        }

        private Http2Exception rejectedPublication() {
            // Preserve native closure identity for the client's failure translation.
            outbound.getRemainingWindowSize();
            if ((state & (RESET_NEEDED | RETIRED | ABORTED)) != 0) {
                // Intent can become visible before its owner records native closure. Finish that idempotent step;
                // a competing final write alone must not close the controller.
                outbound.streamClosed();
                outbound.getRemainingWindowSize();
            }
            return cancelled();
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
                    outbound.streamClosed();
                    operation.complete(false, null);
                } else {
                    if (decision == REQUIRED) {
                        outbound.streamClosed();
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
                    outbound.streamClosed();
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
                            outbound.streamClosed();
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
