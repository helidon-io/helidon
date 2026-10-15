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

package io.helidon.webclient.http2;

import java.io.UncheckedIOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import io.helidon.common.Api;
import io.helidon.common.buffers.BufferData;
import io.helidon.common.socket.SocketContext;
import io.helidon.http.HeaderValues;
import io.helidon.http.Headers;
import io.helidon.http.HttpTransportObserver.StreamObservation;
import io.helidon.http.HttpTransportObserver.StreamOutcome;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameListener;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2Ping;
import io.helidon.http.http2.Http2Priority;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2Stream;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.http.http2.Http2WindowUpdate;
import io.helidon.http.http2.StreamFlowControl;
import io.helidon.http.http2.WindowSize;
import io.helidon.webclient.api.ReleasableResource;

import static java.lang.System.Logger.Level.DEBUG;

/**
 * Represents an HTTP/2 client stream.
 */
@Api.Internal
public class Http2ClientStream implements Http2Stream, ReleasableResource {

    private static final System.Logger LOGGER = System.getLogger(Http2ClientStream.class.getName());
    private static final Set<Http2StreamState> NON_CANCELABLE = Set.of(Http2StreamState.CLOSED, Http2StreamState.IDLE);
    // Http2Headers.create(...) clones the supplied basis headers, so one shared empty basis is sufficient.
    private static final Http2Headers EMPTY_INBOUND_HEADER_DECODE_BASIS = Http2Headers.create(WritableHeaders.create());
    private static final int RESET_UNCOMMITTED = 0;
    private static final int RESET_PEER = 1;
    private static final int RESET_COMMITTED = 2;
    private static final VarHandle OUTBOUND_END_STATE;
    private static final VarHandle DEFERRED_RESET_STATE;
    private static final Consumer<Http2ClientStream> CHECK_BEFORE_DATA_CUT = Http2ClientStream::checkBeforeDataCut;
    private static final Consumer<Http2ClientStream> BEGIN_OUTBOUND_END_WRITE = Http2ClientStream::beginOutboundEndWrite;

    static {
        try {
            OUTBOUND_END_STATE = MethodHandles.lookup()
                    .findVarHandle(Http2ClientStream.class, "outboundEndState", OutboundEndState.class);
            DEFERRED_RESET_STATE = MethodHandles.lookup()
                    .findVarHandle(Http2ClientStream.class, "deferredResetState", int.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final Http2ClientConnection connection;
    private final Http2Settings serverSettings;
    private final SocketContext ctx;
    private final Duration timeout;
    private final Http2ClientConfig http2ClientConfig;
    private final LockingStreamIdSequence streamIdSeq;
    private final Http2FrameListener sendListener;
    private final Http2FrameListener recvListener;
    private final Http2Settings settings = Http2Settings.create();
    private final AtomicBoolean reservationReleased = new AtomicBoolean();
    private final ReentrantLock inboundStateLock = new ReentrantLock();
    private final Condition inboundStateChanged = inboundStateLock.newCondition();
    private final CompletableFuture<Headers> trailers = new CompletableFuture<>();
    private volatile boolean closed;

    private volatile Http2StreamState state = Http2StreamState.IDLE;
    private volatile ReadState readState = ReadState.INIT;
    private Http2Headers currentHeaders;
    private RuntimeException inboundFailure;
    private volatile RuntimeException connectionFailure;
    // accessed from stream thread an connection thread
    private volatile StreamFlowControl flowControl;
    // Wire completion is independent of whether the response semantics permit content.
    private boolean hasEntity;
    private boolean headRequest;
    private boolean responseNoContent;
    private boolean continue100Received;
    private volatile boolean inboundEndQueued;
    private volatile boolean locallyReset;
    private volatile OutboundEndState outboundEndState = OutboundEndState.OPEN;
    private volatile Thread outboundEndWriter;
    // Allocated only when a late invalid update must wait for an already selected final write.
    private volatile CompletableFuture<Void> outboundEndCompletion;
    // Guarded by inboundStateLock. Wire-complete input can outlive an outbound reset.
    private boolean preserveQueuedInbound;
    // Guarded by inboundStateLock; suppress further credit after a reader-deferred invalid update.
    private boolean windowUpdateFailurePending;
    // Guarded by inboundStateLock; repeated peer resets must not launch repeated close workers.
    private boolean peerResetCloseScheduled;
    // Peer RST and writer commitment race through DEFERRED_RESET_STATE without acquiring inboundStateLock on the writer.
    private volatile int deferredResetState;

    // streamId and buffer can only be created when we are locked in the stream id sequence
    private int streamId;
    private StreamBuffer buffer;
    private volatile StreamObservation transportObservation;
    private boolean transportLocalEnd;
    private boolean transportRemoteEnd;

    /**
     * Create a new HTTP/2 client stream.
     *
     * @param connection client connection
     * @param serverSettings server settings
     * @param ctx socket context
     * @param http2StreamConfig stream configuration
     * @param http2ClientConfig client configuration
     * @param streamIdSeq stream ID sequence
     * @param sendListener listener for sent frames
     * @param recvListener listener for received frames
     */
    protected Http2ClientStream(Http2ClientConnection connection,
                                Http2Settings serverSettings,
                                SocketContext ctx,
                                Http2StreamConfig http2StreamConfig,
                                Http2ClientConfig http2ClientConfig,
                                LockingStreamIdSequence streamIdSeq,
                                Http2FrameListener sendListener,
                                Http2FrameListener recvListener) {
        this.connection = connection;
        this.serverSettings = serverSettings;
        this.ctx = ctx;
        this.timeout = http2StreamConfig.readTimeout();
        this.http2ClientConfig = http2ClientConfig;
        this.streamIdSeq = streamIdSeq;
        this.sendListener = sendListener;
        this.recvListener = recvListener;
    }

    /**
     * Create a new HTTP/2 client stream.
     *
     * @param connection client connection
     * @param serverSettings server settings
     * @param ctx socket context
     * @param http2StreamConfig stream configuration
     * @param http2ClientConfig client configuration
     * @param streamIdSeq stream ID sequence
     * @param http2Client HTTP/2 client
     */
    protected Http2ClientStream(Http2ClientConnection connection,
                                Http2Settings serverSettings,
                                SocketContext ctx,
                                Http2StreamConfig http2StreamConfig,
                                Http2ClientConfig http2ClientConfig,
                                LockingStreamIdSequence streamIdSeq,
                                Http2ClientImpl http2Client) {
        this(connection,
             serverSettings,
             ctx,
             http2StreamConfig,
             http2ClientConfig,
             streamIdSeq,
             http2Client.sendListener(),
             http2Client.recvListener());
    }

    @Override
    public int streamId() {
        return streamId;
    }

    @Override
    public Http2StreamState streamState() {
        return state;
    }

    @Override
    public void headers(Http2Headers headers, boolean endOfStream) {
        inboundStateLock.lock();
        try {
            headersLocked(headers, endOfStream);
            inboundStateChanged.signalAll();
        } finally {
            inboundStateLock.unlock();
        }
    }

    @Override
    public boolean rstStream(Http2RstStream rstStream) {
        boolean deferredClose = false;
        inboundStateLock.lock();
        try {
            if (windowUpdateFailurePending) {
                if (peerResetCloseScheduled) {
                    return false;
                }
                peerResetCloseScheduled = true;
                // The invalid update already decided whether to preserve or fail inbound data.
                DEFERRED_RESET_STATE.compareAndSet(this, RESET_UNCOMMITTED, RESET_PEER);
                locallyReset = true;
                preserveQueuedInbound = inboundEndQueued;
                // Retire asynchronously; queued response DATA/trailers still need to be readable.
                state = Http2StreamState.CLOSED;
                // Settle the peer outcome before deferred cleanup can close the observation as cancelled.
                remoteReset(rstStream.errorCode());
                inboundStateChanged.signalAll();
                deferredClose = true;
            }
        } finally {
            inboundStateLock.unlock();
        }
        if (deferredClose) {
            // The peer has closed this stream; queued updates must not follow its RST on the wire.
            connection.writer().discardPendingWindowUpdates(streamId);
            // Closing can retire the connection and publish GOAWAY; do that away from the frame reader.
            deferWindowUpdateFailure(() -> {
                flowControl.outbound().streamClosed();
                close();
            });
            return false;
        }
        if (state == Http2StreamState.IDLE) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                     "Received RST_STREAM for stream "
                                             + streamId + " in IDLE state");
        }
        remoteReset(rstStream.errorCode());
        state = Http2StreamState.checkAndGetState(this.state,
                                                 Http2FrameType.RST_STREAM,
                                                 false,
                                                 false,
                                                 false);
        // Cancel queued DATA and wake credit waiters before retirement can acquire the writer.
        locallyReset = true;
        StreamFlowControl streamFlowControl = flowControl;
        if (streamFlowControl != null) {
            streamFlowControl.outbound().streamClosed();
        }
        releaseReservation();
        connection.writer().discardPendingWindowUpdates(streamId);
        close();
        StreamBuffer buffer = this.buffer;
        if (buffer != null) {
            buffer.fail(new Http2Exception(rstStream.errorCode(), "Reset of " + streamId + " stream received"));
        }
        return false;
    }

    @Override
    public void windowUpdate(Http2WindowUpdate windowUpdate) {
        applyWindowUpdate(windowUpdate, false);
    }

    /**
     * Handles a peer update without waiting for outbound reset publication on the connection reader.
     *
     * @param windowUpdate received update
     */
    void windowUpdateFromReader(Http2WindowUpdate windowUpdate) {
        applyWindowUpdate(windowUpdate, true);
    }

    @Override
    public void data(Http2FrameHeader header, BufferData data, boolean endOfStream) {
        inboundStateLock.lock();
        try {
            throwIfInboundFailed();
            if (!preserveQueuedInbound) {
                updateState(Http2StreamState.checkAndGetState(this.state, header.type(), false, endOfStream, false));
            }
            readState = readState.check(endOfStream ? ReadState.END : ReadState.DATA);
            if (endOfStream) {
                remoteEnd();
            }
            buffer.dataProcessed(header.length());
            incrementInboundWindowSizeLocked(header.length());
        } finally {
            inboundStateLock.unlock();
        }
    }

    @Override
    public void priority(Http2Priority http2Priority) {
    }

    @Override
    public StreamFlowControl flowControl() {
        return flowControl;
    }

    @Override
    public void closeResource() {
        close();
    }

    void connectionClosed(RuntimeException failure) {
        connectionClosed(failure, true);
    }

    void connectionClosedBeforeRegistration(RuntimeException failure) {
        connectionClosed(failure, false);
    }

    void completeTrailersFailure() {
        RuntimeException failure;
        inboundStateLock.lock();
        try {
            failure = inboundFailure;
            if (failure == null) {
                return;
            }
        } finally {
            inboundStateLock.unlock();
        }
        trailers.completeExceptionally(failure);
    }

    void recordConnectionFailure(RuntimeException failure) {
        inboundStateLock.lock();
        try {
            if (connectionFailure == null) {
                connectionFailure = failure;
            }
            signalOutboundEndCompletion();
        } finally {
            inboundStateLock.unlock();
        }
    }

    void trailers(Http2Headers headers, boolean endOfStream) {
        inboundStateLock.lock();
        try {
            trailersLocked(headers, endOfStream);
            inboundStateChanged.signalAll();
        } finally {
            inboundStateLock.unlock();
        }
    }

    /**
     * Future that shall be completed once trailers are received.
     *
     * @return the completable future
     */
    public CompletableFuture<Headers> trailers() {
        return trailers;
    }

    /**
     * Determines whether the response can expose an entity. HEAD and 304 responses
     * have no entity even when empty DATA frames are needed to end the stream.
     *
     * @return {@code true} if entity expected, {@code false} otherwise.
     */
    public boolean hasEntity() {
        inboundStateLock.lock();
        try {
            return hasEntity && !responseNoContent;
        } finally {
            inboundStateLock.unlock();
        }
    }

    /**
     * Cancels this client stream.
     */
    public void cancel() {
        reset(Http2ErrorCode.CANCEL);
    }

    /**
     * Resets this client stream.
     *
     * @param errorCode HTTP/2 error code to send
     */
    void reset(Http2ErrorCode errorCode) {
        inboundStateLock.lock();
        try {
            if (!prepareResetLocked()) {
                return;
            }
        } finally {
            inboundStateLock.unlock();
        }
        publishReset(errorCode);
    }

    void resetAndClose(Http2ErrorCode errorCode) {
        close(false);
        try {
            reset(errorCode);
        } finally {
            if (transportObservation != null && !connection.transportClosed()) {
                closeObservation(StreamOutcome.CANCELLED);
            }
        }
    }

    void remoteReset(Http2ErrorCode errorCode) {
        closeObservation(errorCode == Http2ErrorCode.REFUSED_STREAM ? StreamOutcome.REJECTED : StreamOutcome.RESET);
    }

    void incrementInboundWindowSize(int increment) {
        inboundStateLock.lock();
        try {
            incrementInboundWindowSizeLocked(increment);
        } finally {
            inboundStateLock.unlock();
        }
    }

    private void incrementInboundWindowSizeLocked(int increment) {
        if (state == Http2StreamState.CLOSED || closed) {
            connection.flowControl().incrementInboundConnectionWindowSize(increment);
        } else {
            flowControl.inbound().incrementWindowSize(increment);
        }
    }

    /**
     * Closes the stream and releases its reserved peer-concurrency slot.
     * Waiting callers are signaled so response-header waits do not block forever
     * after local cancellation or connection shutdown.
     */
    public void close() {
        close(true);
    }

    /**
     * Push data or header frame in to stream buffer.
     *
     * @param frameData data or header frame
     */
    void push(Http2FrameData frameData) {
        if (LOGGER.isLoggable(DEBUG)) {
            ctx.log(LOGGER, DEBUG, "%d: received frame of type %s, pushing to buffer", streamId, frameData.header().type());
        }

        if ((frameData.header().flags() & Http2Flag.END_OF_STREAM) != 0) {
            remoteEnd();
        }
        if (!buffer.push(frameData)) {
            // Admission already debited this frame, but a concurrent failure disposed of the buffer.
            connection.flowControl().incrementInboundConnectionWindowSize(frameData.header().length());
        }
    }

    boolean prepareInboundData(Http2FrameData frameData) {
        int flags = frameData.header().flags();
        boolean endOfStream = (flags & Http2Flag.END_OF_STREAM) == Http2Flag.END_OF_STREAM;
        ReadState currentReadState = readState;

        if (closed || locallyReset) {
            return false;
        }
        if (inboundEndQueued || currentReadState != ReadState.DATA) {
            throw invalidInboundDataState(currentReadState);
        }
        if (responseNoContent && dataContentLength(frameData) != 0) {
            failResponseContent();
            return false;
        }
        if (!endOfStream) {
            return true;
        }

        inboundStateLock.lock();
        try {
            if (closed || locallyReset) {
                return false;
            }
            currentReadState = readState;
            if (inboundEndQueued || currentReadState != ReadState.DATA) {
                throw invalidInboundDataState(currentReadState);
            }
            Http2StreamState nextState = Http2StreamState.checkAndGetState(state,
                                                                           frameData.header().type(),
                                                                           false,
                                                                           endOfStream,
                                                                           false);
            inboundEndQueued = true;
            if (nextState == Http2StreamState.CLOSED || state == Http2StreamState.HALF_CLOSED_LOCAL) {
                releaseReservation();
            }
            return true;
        } finally {
            inboundStateLock.unlock();
        }
    }

    /**
     * Push decoded trailers into the stream buffer behind any earlier DATA frames.
     *
     * @param headers decoded trailer headers
     * @param endOfStream whether the trailer block ended the stream
     */
    void pushTrailers(Http2Headers headers, boolean endOfStream) {
        if (inboundEndQueued) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                     "Received trailers after inbound stream end was queued");
        }
        if (!endOfStream) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                     "Received trailers without END_STREAM");
        }
        Http2StreamState nextState = Http2StreamState.checkAndGetState(state,
                                                                       Http2FrameType.HEADERS,
                                                                       false,
                                                                       true,
                                                                       true);
        inboundEndQueued = true;
        if (nextState == Http2StreamState.CLOSED || state == Http2StreamState.HALF_CLOSED_LOCAL) {
            releaseReservation();
        }
        buffer.pushTrailers(headers, endOfStream);
        remoteEnd();
    }

    BufferData read(int i) {
        return read();
    }

    void finishNoContent() {
        if (!responseNoContent) {
            return;
        }
        // Bodyless responses still have to receive END_STREAM before they can be closed.
        while (expectsEntityData()) {
            readOne(timeout);
        }
        inboundStateLock.lock();
        try {
            throwIfInboundFailed();
        } finally {
            inboundStateLock.unlock();
        }
    }

    /**
     * Reads a buffer data from the stream.
     *
     * @return the buffer data
     */
    public BufferData read() {
        while (expectsEntityData()) {
            Http2FrameData frameData = readOne(timeout);
            if (frameData != null) {
                return frameData.data();
            }
        }
        return BufferData.empty();
    }

    Status waitFor100Continue(Duration readContinueTimeout) {
        Duration effectiveReadContinueTimeout = readContinueTimeout == null
                ? http2ClientConfig.readContinueTimeout()
                : readContinueTimeout;
        inboundStateLock.lock();
        try {
            throwIfInboundFailed();
            long remainingNanos = effectiveReadContinueTimeout.toNanos();
            while (readState == ReadState.CONTINUE_100_HEADERS && !closed) {
                if (remainingNanos <= 0) {
                    // Timeout, continue as if it was received.
                    readState = readState.check(ReadState.HEADERS);
                    LOGGER.log(DEBUG, "Server didn't respond within 100 Continue timeout in "
                            + effectiveReadContinueTimeout
                            + ", sending data.");
                    return Status.CONTINUE_100;
                }
                remainingNanos = inboundStateChanged.awaitNanos(remainingNanos);
                throwIfInboundFailed();
            }
            throwIfInboundFailed();
            if (currentHeaders != null) {
                return currentHeaders.status();
            }
            if (!closed && continue100Received) {
                return Status.CONTINUE_100;
            }
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for 100 Continue response", e);
        } finally {
            inboundStateLock.unlock();
        }
    }

    /**
     * Writes HTTP2 headers to the stream.
     *
     * @param http2Headers the headers
     * @param endOfStream  end of stream marker
     */
    public void writeHeaders(Http2Headers http2Headers, boolean endOfStream) {
        http2Headers.validateRequest();
        if (protocolConfig().validateRequestHeaders()) {
            validateRegularHeaders(http2Headers.httpHeaders());
        }
        inboundStateLock.lock();
        try {
            updateState(Http2StreamState.checkAndGetState(this.state, Http2FrameType.HEADERS, true, endOfStream, true));
            this.headRequest = http2Headers.method() == Method.HEAD;
            this.readState = readState.check(http2Headers.httpHeaders().containsToken(HeaderValues.EXPECT_100)
                                                     ? ReadState.CONTINUE_100_HEADERS
                                                     : ReadState.HEADERS);
            inboundStateChanged.signalAll();
        } finally {
            inboundStateLock.unlock();
        }
        Http2Flag.HeaderFlags flags;
        if (endOfStream) {
            flags = Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM);
        } else {
            flags = Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS);
        }

        boolean success = false;
        boolean finalWriteStarted = false;
        try {
            // Keep ascending streamId order among concurrent streams
            // §5.1.1 - The identifier of a newly established stream MUST be numerically
            //          greater than all streams that the initiating endpoint has opened or reserved.
            this.streamId = streamIdSeq.lockAndNext();
            this.buffer = new StreamBuffer(this, streamId);

            this.flowControl = connection.flowControl().createStreamFlowControl(
                    streamId,
                    WindowSize.DEFAULT_WIN_SIZE,
                    WindowSize.DEFAULT_MAX_FRAME_SIZE);
            transportObservation = connection.observeStream();
            // this must be done after we create the flow control, as it may be used from another thread
            this.connection.addStream(streamId, this);
            this.connection.updateLastStreamId(streamId);

            sendListener.headers(ctx, streamId, http2Headers);
            if (endOfStream) {
                beginOutboundEndWrite();
                finalWriteStarted = true;
            }
            // First call to the server-starting stream, needs to be increasing sequence of odd numbers
            if (endOfStream && transportObservation != null) {
                connection.writer().writeHeaders(http2Headers, streamId, flags, flowControl.outbound(), this::localEnd);
            } else {
                connection.writer().writeHeaders(http2Headers, streamId, flags, flowControl.outbound());
            }
            success = true;
        } finally {
            if (finalWriteStarted) {
                finishOutboundEndWrite(success);
            }
            if (!success) {
                closeObservation(StreamOutcome.ERROR);
                // Undo stream registration and the reserved concurrency slot if the open/write path fails.
                close();
            }
            streamIdSeq.unlock();
        }
    }

    /**
     * Writes a buffer data into the stream.
     *
     * @param entityBytes buffer data
     * @param endOfStream end of stream marker
     */
    public void writeData(BufferData entityBytes, boolean endOfStream) {
        Http2FrameHeader frameHeader = Http2FrameHeader.create(entityBytes.available(),
                                                               Http2FrameTypes.DATA,
                                                               Http2Flag.DataFlags.create(endOfStream
                                                                                                  ? Http2Flag.END_OF_STREAM
                                                                                                  : 0),
                                                               streamId);
        Http2FrameData frameData = new Http2FrameData(frameHeader, entityBytes);
        sendListener.frameHeader(ctx, streamId, frameHeader);
        sendListener.frame(ctx, streamId, entityBytes);
        write(frameData, frameData.header().flags(Http2FrameTypes.DATA).endOfStream());
    }

    /**
     * Sends PING frame to server. Can be used to check if connection is healthy.
     */
    public void sendPing() {
        try {
            connection.writer().write(Http2Ping.create().toFrameData());
        } catch (UncheckedIOException e) {
            connection.transportFailed(e);
            closeObservation(StreamOutcome.ERROR);
            throw e;
        }
    }

    /**
     * Reads headers from this stream.
     *
     * @return the headers
     */
    public Http2Headers readHeaders() {
        return readHeaders(timeout);
    }

    Http2Headers readHeaders(Duration timeout) {
        inboundStateLock.lock();
        try {
            throwIfInboundFailed();
            long remainingNanos = timeout.toNanos();
            while (readState == ReadState.HEADERS && !closed) {
                if (remainingNanos <= 0) {
                    throw new StreamTimeoutException(this, streamId, timeout);
                }
                remainingNanos = inboundStateChanged.awaitNanos(remainingNanos);
                throwIfInboundFailed();
            }
            throwIfInboundFailed();
            if (currentHeaders == null) {
                throw new IllegalStateException("No final response headers received");
            }
            return currentHeaders;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for response headers", e);
        } finally {
            inboundStateLock.unlock();
        }
    }

    /**
     * Returns the socket context associated with the stream.
     *
     * @return the socket context
     */
    public SocketContext ctx() {
        return ctx;
    }

    Http2ClientProtocolConfig protocolConfig() {
        return http2ClientConfig.protocolConfig();
    }

    Duration readTimeout() {
        return timeout;
    }

    /**
     * Reads an HTTP2 frame from the stream.
     *
     * @param pollTimeout timeout
     * @return the data frame
     */
    public Http2FrameData readOne(Duration pollTimeout) {
        StreamBuffer.InboundItem inboundItem = buffer.poll(pollTimeout);

        if (inboundItem != null) {
            return switch (inboundItem) {
            case StreamBuffer.InboundData inboundData -> {
                Http2FrameData frameData = inboundData.frameData();
                recvListener.frameHeader(ctx, streamId, frameData.header());
                recvListener.frame(ctx, streamId, frameData.data());

                switch (frameData.header().type()) {
                case DATA:
                    int flags = frameData.header().flags();
                    boolean endOfStream = (flags & Http2Flag.END_OF_STREAM) == Http2Flag.END_OF_STREAM;
                    data(frameData.header(), frameData.data(), endOfStream);
                    yield frameData;
                default:
                    LOGGER.log(DEBUG, "Dropping frame " + frameData.header() + " expected header or data.");
                    yield null;
                }
            }
            case StreamBuffer.InboundTrailers inboundTrailers -> {
                inboundStateLock.lock();
                try {
                    trailersLocked(inboundTrailers.trailers(), inboundTrailers.endOfStream());
                    inboundStateChanged.signalAll();
                } finally {
                    inboundStateLock.unlock();
                }
                yield null;
            }
            };
        }
        return null;
    }

    /**
     * Returns the base headers to use when decoding the next inbound header block.
     * Informational responses and final responses must not inherit regular headers
     * from earlier response blocks. HPACK dynamic-table state is maintained by the
     * connection, so a fresh semantic header set is sufficient for each block.
     *
     * @return base headers for the next inbound decode
     */
    Http2Headers inboundHeaderDecodeBasis() {
        return EMPTY_INBOUND_HEADER_DECODE_BASIS;
    }

    /**
     * Applies a fully decoded inbound header block received on the connection thread.
     * The block is routed according to the current inbound read state:
     * informational headers, final response headers, or trailers.
     *
     * @param headers decoded headers
     * @param endOfStream whether the decoded block also ended the stream
     */
    void inboundHeaders(Http2Headers headers, boolean endOfStream) {
        inboundStateLock.lock();
        try {
            // A locally closed or reset stream must not publish late headers, but the connection
            // thread still decodes them to keep HPACK state aligned for other streams.
            if (closed || locallyReset) {
                return;
            }
            boolean trailerBlock = readState == ReadState.DATA || readState == ReadState.TRAILERS;
            if (trailerBlock && !endOfStream) {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                         "Received trailers without END_STREAM");
            }
            try {
                if (readState == ReadState.CONTINUE_100_HEADERS || readState == ReadState.HEADERS) {
                    headers.validateResponse();
                    if (protocolConfig().validateResponseHeaders()) {
                        validateRegularHeaders(headers.httpHeaders());
                    }
                } else if (trailerBlock) {
                    headers.validateTrailers();
                }
            } catch (Http2Exception e) {
                if (trailerBlock) {
                    int discardedDataLength = buffer.failAndDiscard(e);
                    try {
                        failInboundLocked(e, false);
                        reset(e.code());
                        incrementInboundWindowSizeLocked(discardedDataLength);
                    } finally {
                        Thread.startVirtualThread(this::completeTrailersFailure);
                    }
                } else {
                    failInboundLocked(e);
                    reset(e.code());
                }
                inboundStateChanged.signalAll();
                return;
            }
            switch (readState) {
            case CONTINUE_100_HEADERS -> continue100Locked(headers, endOfStream);
            case HEADERS -> {
                if (isInformational(headers)) {
                    // The client may have timed out waiting for 100 Continue and sent the request body already.
                    // Late informational headers still precede the final response.
                    continue100Locked(headers, endOfStream);
                } else {
                    headersLocked(headers, endOfStream);
                }
            }
            case DATA, TRAILERS -> pushTrailers(headers, endOfStream);
            default -> throw new Http2Exception(Http2ErrorCode.STREAM_CLOSED,
                                                "Received HEADERS in invalid response read state " + readState);
            }
            inboundStateChanged.signalAll();
        } finally {
            inboundStateLock.unlock();
        }
    }

    private void connectionClosed(RuntimeException failure, boolean notifyConnectionFlowControl) {
        recordConnectionFailure(failure);
        RuntimeException actualFailure;
        StreamBuffer streamBuffer;
        boolean inboundComplete;
        inboundStateLock.lock();
        try {
            actualFailure = connectionFailure;
            inboundComplete = readState == ReadState.END || inboundEndQueued;
            if (inboundComplete) {
                streamBuffer = null;
            } else {
                if (inboundFailure == null) {
                    inboundFailure = actualFailure;
                }
                actualFailure = inboundFailure;
                streamBuffer = buffer;
                inboundStateChanged.signalAll();
            }
        } finally {
            inboundStateLock.unlock();
        }
        StreamFlowControl streamFlowControl = flowControl;
        if (notifyConnectionFlowControl && streamFlowControl != null) {
            streamFlowControl.outbound().connectionClosed();
        }
        if (inboundComplete) {
            return;
        }
        if (streamBuffer != null) {
            streamBuffer.fail(actualFailure);
        }
        close(false);
    }

    /**
     * Fails inbound reads waiting on this stream.
     *
     * @param failure failure that should be observed by inbound readers
     */
    void failInbound(Http2Exception failure) {
        inboundStateLock.lock();
        try {
            failInboundLocked(failure);
            inboundStateChanged.signalAll();
        } finally {
            inboundStateLock.unlock();
        }
    }

    /**
     * Determines whether the caller should keep polling for inbound {@code DATA}
     * frames. Once final headers or trailers mark the response complete, reads
     * stop even if no explicit empty data frame is received.
     *
     * @return {@code true} when entity data is still expected
     */
    private boolean expectsEntityData() {
        inboundStateLock.lock();
        try {
            throwIfInboundFailed();
            return (preserveQueuedInbound || state == Http2StreamState.OPEN || state == Http2StreamState.HALF_CLOSED_LOCAL)
                    && readState != ReadState.END
                    && hasEntity;
        } finally {
            inboundStateLock.unlock();
        }
    }

    /**
     * Applies the final non-trailer response headers and advances the inbound
     * stream state to either body reads or end-of-stream.
     *
     * @param headers decoded response headers
     * @param endOfStream whether the headers also closed the remote side
     */
    private void headersLocked(Http2Headers headers, boolean endOfStream) {
        Http2StreamState nextState =
                Http2StreamState.checkAndGetState(this.state, Http2FrameType.HEADERS, false, endOfStream, true);
        if (endOfStream && (nextState == Http2StreamState.CLOSED || state == Http2StreamState.HALF_CLOSED_LOCAL)) {
            releaseReservation();
        }
        updateState(nextState);
        readState = readState.check(endOfStream ? ReadState.END : ReadState.DATA);
        this.currentHeaders = headers;
        this.continue100Received = false;
        this.responseNoContent = headRequest || headers.status() == Status.NOT_MODIFIED_304;
        this.hasEntity = !endOfStream;
        if (endOfStream) {
            remoteEnd();
        }
    }

    /**
     * Applies informational headers received while the caller is still waiting
     * on {@code Expect: 100-continue}. A final non-informational response can also arrive
     * in this state, so this method must handle both cases.
     *
     * @param headers decoded informational or final headers
     * @param endOfStream whether the headers also closed the remote side
     */
    private void continue100Locked(Http2Headers headers, boolean endOfStream) {
        if (!isInformational(headers)) {
            headersLocked(headers, endOfStream);
            return;
        }
        if (headers.status() == Status.SWITCHING_PROTOCOLS_101) {
            Http2Exception failure = new Http2Exception(Http2ErrorCode.PROTOCOL,
                                                        "HTTP/2 response must not use 101 Switching Protocols");
            failInboundLocked(failure);
            reset(failure.code());
            return;
        }
        if (endOfStream) {
            Http2Exception failure = new Http2Exception(Http2ErrorCode.PROTOCOL,
                                                        "Informational response must not end the stream");
            failInboundLocked(failure);
            reset(failure.code());
            return;
        }

        // No stream state check as informational responses are an exception.
        if (headers.status() == Status.CONTINUE_100) {
            this.continue100Received = true;
            // After 100 continue normal headers are expected.
            readState = readState.check(ReadState.HEADERS);
        } else {
            // Other informational headers do not satisfy an Expect: 100-continue wait.
        }
    }

    /**
     * Publishes inbound trailers and completes the trailers future once the
     * remote side finishes the response.
     *
     * @param headers decoded trailer headers
     * @param endOfStream trailers must always close the remote side
     */
    private void trailersLocked(Http2Headers headers, boolean endOfStream) {
        throwIfInboundFailed();
        if (currentHeaders.status() == Status.NOT_MODIFIED_304) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Received trailers on a 304 response");
        }
        if (!preserveQueuedInbound) {
            Http2StreamState nextState =
                    Http2StreamState.checkAndGetState(this.state, Http2FrameType.HEADERS, false, endOfStream, true);
            if (endOfStream && (nextState == Http2StreamState.CLOSED || state == Http2StreamState.HALF_CLOSED_LOCAL)) {
                releaseReservation();
            }
            updateState(nextState);
        }
        readState = readState.check(ReadState.END);
        hasEntity = false;
        remoteEnd();
        trailers.complete(headers.httpHeaders());
    }

    private void throwIfInboundFailed() {
        RuntimeException failure = inboundFailure;
        if (failure != null) {
            throw failure;
        }
    }

    private void failInboundLocked(Http2Exception failure) {
        failInboundLocked(failure, true);
    }

    private void failInboundLocked(Http2Exception failure, boolean completeTrailers) {
        failInboundBufferLocked(failure);
        if (completeTrailers) {
            trailers.completeExceptionally(failure);
        }
        close(false);
    }

    private static int dataContentLength(Http2FrameData frameData) {
        int length = frameData.data().available();
        if (frameData.header().flags(Http2FrameTypes.DATA).padded()) {
            if (length == 0 || (frameData.data().get(0) & 0xFF) >= length) {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Invalid DATA padding");
            }
            length -= (frameData.data().get(0) & 0xFF) + 1;
        }
        return length;
    }

    private static void validateRegularHeaders(Headers headers) {
        for (var header : headers) {
            try {
                header.validate();
            } catch (IllegalArgumentException e) {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL, e.getMessage(), e);
            }
        }
    }

    private static boolean isInformational(Http2Headers headers) {
        return headers.status().family() == Status.Family.INFORMATIONAL;
    }

    private void failInboundBufferLocked(Http2Exception failure) {
        inboundFailure = failure;
        StreamBuffer buffer = this.buffer;
        if (buffer != null) {
            buffer.fail(failure);
        }
    }

    private void write(Http2FrameData frameData, boolean endOfStream) {
        updateState(Http2StreamState.checkAndGetState(this.state,
                                                      frameData.header().type(),
                                                      true,
                                                      endOfStream,
                                                      false));
        boolean success = false;
        try {
            if (endOfStream && transportObservation != null) {
                connection.writer().writeDataGuarded(frameData,
                                                     flowControl().outbound(),
                                                     this,
                                                     CHECK_BEFORE_DATA_CUT,
                                                     BEGIN_OUTBOUND_END_WRITE,
                                                     this::localEnd);
            } else {
                connection.writer().writeDataGuarded(frameData,
                                                     flowControl().outbound(),
                                                     this,
                                                     CHECK_BEFORE_DATA_CUT,
                                                     BEGIN_OUTBOUND_END_WRITE);
            }
            success = true;
        } catch (Http2Exception e) {
            if (e.code() == Http2ErrorCode.CANCEL) {
                RuntimeException failure = connectionFailure;
                if (failure != null) {
                    throw failure;
                }
            }
            throw e;
        } catch (RuntimeException e) {
            closeObservation(StreamOutcome.ERROR);
            throw e;
        } finally {
            if (endOfStream) {
                finishOutboundEndWrite(success);
            }
        }
    }

    private void localEnd() {
        if (transportObservation == null) {
            return;
        }
        inboundStateLock.lock();
        try {
            transportLocalEnd = true;
            if (transportRemoteEnd) {
                transportObservation.close(StreamOutcome.COMPLETED);
            }
        } finally {
            inboundStateLock.unlock();
        }
    }

    private void remoteEnd() {
        if (transportObservation == null) {
            return;
        }
        inboundStateLock.lock();
        try {
            transportRemoteEnd = true;
            if (transportLocalEnd) {
                transportObservation.close(StreamOutcome.COMPLETED);
            }
        } finally {
            inboundStateLock.unlock();
        }
    }

    private void closeObservation(StreamOutcome outcome) {
        if (transportObservation == null) {
            return;
        }
        inboundStateLock.lock();
        try {
            transportObservation.close(outcome);
        } finally {
            inboundStateLock.unlock();
        }
    }

    private void close(boolean completeObservation) {
        inboundStateLock.lock();
        try {
            if (closed) {
                return;
            }
            // Stream state advances before a local terminal write. If the response already ended, let the write's
            // completion callback or failure settle the exchange even when the caller closes its response first.
            if (completeObservation && transportObservation != null && !connection.transportClosed()
                    && !(transportRemoteEnd && !locallyReset
                            && (state == Http2StreamState.CLOSED || state == Http2StreamState.HALF_CLOSED_LOCAL))) {
                closeObservation(StreamOutcome.CANCELLED);
            }
            closed = true;
            inboundStateChanged.signalAll();
            signalOutboundEndCompletion();
        } finally {
            inboundStateLock.unlock();
        }

        if (streamId != 0) {
            connection.removeStream(streamId);
        }
        // A slot is reserved before request HEADERS are written, so every close must release it.
        releaseReservation();
    }

    private void updateState(Http2StreamState newState) {
        this.state = newState;
        if (newState == Http2StreamState.CLOSED) {
            releaseReservation();
        }
    }

    private void checkBeforeDataCut() {
        if (locallyReset) {
            throw new Http2Exception(Http2ErrorCode.CANCEL, "Stream " + streamId + " has been reset");
        }
    }

    private void releaseReservation() {
        if (reservationReleased.compareAndSet(false, true)) {
            connection.releaseReservedStream();
        }
    }

    private Http2Exception invalidInboundDataState(ReadState currentReadState) {
        return new Http2Exception(Http2ErrorCode.PROTOCOL,
                                  "Received DATA frame in invalid response read state " + currentReadState);
    }

    private void failResponseContent() {
        var failure = new Http2Exception(Http2ErrorCode.PROTOCOL, "Received content on a HEAD or 304 response");
        inboundStateLock.lock();
        try {
            inboundFailure = failure;
            int discardedDataLength = buffer.failAndDiscard(failure);
            try {
                reset(Http2ErrorCode.PROTOCOL);
            } finally {
                close();
                connection.flowControl().incrementInboundConnectionWindowSize(discardedDataLength);
                inboundStateChanged.signalAll();
            }
        } finally {
            inboundStateLock.unlock();
        }
    }

    private boolean prepareResetLocked() {
        // Called with inboundStateLock held; publishing the frame is a separate operation.
        if (NON_CANCELABLE.contains(state)) {
            return false;
        }
        Http2StreamState nextState = Http2StreamState.checkAndGetState(state,
                                                                      Http2FrameType.RST_STREAM,
                                                                      true,
                                                                      false,
                                                                      false);
        locallyReset = true;
        state = nextState;
        outboundEndState = OutboundEndState.RESET;
        signalOutboundEndCompletion();
        return true;
    }

    private boolean prepareWindowUpdateResetLocked() {
        // A final DATA write can still be waiting for credit after the protocol state becomes CLOSED.
        if (state == Http2StreamState.CLOSED && !locallyReset) {
            locallyReset = true;
            return true;
        }
        return prepareResetLocked();
    }

    private void beginOutboundEndWrite() {
        if (!OUTBOUND_END_STATE.compareAndSet(this, OutboundEndState.OPEN, OutboundEndState.WRITING)) {
            throw new Http2Exception(Http2ErrorCode.CANCEL, "Stream " + streamId + " has been reset");
        }
        outboundEndWriter = Thread.currentThread();
    }

    private void finishOutboundEndWrite(boolean success) {
        if (outboundEndWriter != Thread.currentThread()) {
            return;
        }
        outboundEndWriter = null;
        OUTBOUND_END_STATE.compareAndSet(this,
                                         OutboundEndState.WRITING,
                                         success ? OutboundEndState.PUBLISHED : OutboundEndState.FAILED);
        signalOutboundEndCompletion();
    }

    private void signalOutboundEndCompletion() {
        CompletableFuture<Void> completion = outboundEndCompletion;
        if (completion != null) {
            // Deferred callbacks only schedule a worker; no writer operation runs inline under an inbound lock.
            completion.complete(null);
        }
    }

    private void awaitOutboundEndCompletion(CompletableFuture<Void> completion) {
        try {
            completion.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for final stream frame", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("Failed while waiting for final stream frame", e.getCause());
        }
    }

    private void publishReset(Http2ErrorCode errorCode) {
        Http2RstStream rstStream = new Http2RstStream(errorCode);
        Http2FrameData frameData = rstStream.toFrameData(settings, streamId, Http2Flag.NoFlags.create());
        try {
            sendListener.frameHeader(ctx, streamId, frameData.header());
            sendListener.frame(ctx, streamId, rstStream);
            connection.writer().write(frameData);
            closeObservation(StreamOutcome.RESET);
        } catch (UncheckedIOException e) {
            closeObservation(StreamOutcome.ERROR);
            // We consider this to be a marker that the connection is already closed.
            ctx.log(LOGGER, DEBUG, "Exception during stream cancel", e);
        } catch (RuntimeException e) {
            closeObservation(StreamOutcome.ERROR);
            throw e;
        } finally {
            releaseReservation();
        }
    }

    private void publishDeferredReset(Http2ErrorCode errorCode) {
        Http2RstStream rstStream = new Http2RstStream(errorCode);
        Http2FrameData frameData = rstStream.toFrameData(settings, streamId, Http2Flag.NoFlags.create());
        try {
            if (deferredResetCancelled()) {
                return;
            }
            while (true) {
                if (deferredResetCancelled()) {
                    return;
                }
                if (connection.writer().tryWrite(frameData, this::ensureDeferredResetAllowed)) {
                    // A peer reset can cancel this write while it waits for serialization.
                    // Notify listeners only for a frame that was actually published, outside the writer lock.
                    sendListener.frameHeader(ctx, streamId, frameData.header());
                    sendListener.frame(ctx, streamId, rstStream);
                    closeObservation(StreamOutcome.RESET);
                    return;
                }
                if (Thread.currentThread().isInterrupted()) {
                    throw new IllegalStateException("Interrupted while publishing stream reset");
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
        } catch (DeferredResetCancelledException _) {
            // The peer reset the stream before the writer could publish our reset.
        } catch (UncheckedIOException e) {
            closeObservation(StreamOutcome.ERROR);
            ctx.log(LOGGER, DEBUG, "Exception during stream cancel", e);
        } catch (RuntimeException e) {
            closeObservation(StreamOutcome.ERROR);
            throw e;
        } finally {
            releaseReservation();
        }
    }

    private boolean deferredResetCancelled() {
        return deferredResetState == RESET_PEER || connectionFailure != null;
    }

    private void ensureDeferredResetAllowed() {
        // Called only after acquiring the writer lock. A peer RST that commits first cancels this frame.
        if (connectionFailure != null
                || !DEFERRED_RESET_STATE.compareAndSet(this, RESET_UNCOMMITTED, RESET_COMMITTED)) {
            throw new DeferredResetCancelledException();
        }
    }

    private boolean preserveResponseOnWindowUpdateFailure() {
        // Called with inboundStateLock held.
        return state == Http2StreamState.CLOSED || readState == ReadState.END || inboundEndQueued;
    }

    private void applyWindowUpdate(Http2WindowUpdate windowUpdate, boolean fromReader) {
        inboundStateLock.lock();
        try {
            if (windowUpdateFailurePending) {
                return;
            }
            this.state = Http2StreamState.checkAndGetState(this.state,
                                                           Http2FrameType.WINDOW_UPDATE,
                                                           false,
                                                           false,
                                                           false);
        } finally {
            inboundStateLock.unlock();
        }

        int increment = windowUpdate.windowSizeIncrement();

        //6.9/2
        if (increment == 0) {
            failWindowUpdate(Http2ErrorCode.PROTOCOL,
                             "Received WINDOW_UPDATE with zero increment for stream " + streamId,
                             fromReader);
            return;
        }
        //6.9.1/3
        if (flowControl.outbound().incrementStreamWindowSize(increment) > WindowSize.MAX_WIN_SIZE) {
            failWindowUpdate(Http2ErrorCode.FLOW_CONTROL,
                             "WINDOW_UPDATE exceeds maximum window size for stream " + streamId,
                             fromReader);
        }
    }

    private void failWindowUpdate(Http2ErrorCode errorCode, String message, boolean fromReader) {
        Http2Exception failure = new Http2Exception(errorCode, message);
        boolean reset = false;
        boolean preserveResponse = false;
        boolean deferred = false;
        while (true) {
            CompletableFuture<Void> pendingEnd = null;
            inboundStateLock.lock();
            try {
                if (closed || locallyReset || connectionFailure != null) {
                    flowControl.outbound().streamClosed();
                    return;
                }
                // Preserve received input independently from an unfinished request's need for a reset.
                preserveResponse = preserveResponseOnWindowUpdateFailure();
                if (fromReader) {
                    // Snapshot the wire-order decision before processing another frame on this connection.
                    windowUpdateFailurePending = true;
                }
                deferred = windowUpdateFailurePending;
                if (preserveResponse) {
                    OutboundEndState endState = outboundEndState;
                    if (endState == OutboundEndState.WRITING) {
                        pendingEnd = outboundEndCompletion;
                        if (pendingEnd == null) {
                            pendingEnd = new CompletableFuture<>();
                            outboundEndCompletion = pendingEnd;
                        }
                        // Completion can race registration without taking the inbound lock.
                        if (outboundEndState != OutboundEndState.WRITING) {
                            continue;
                        }
                    } else if (endState == OutboundEndState.OPEN || endState == OutboundEndState.FAILED) {
                        if (!OUTBOUND_END_STATE.compareAndSet(this, endState, OutboundEndState.RESET)) {
                            continue;
                        }
                        reset = prepareWindowUpdateResetLocked();
                        preserveQueuedInbound = reset && inboundEndQueued;
                    }
                } else {
                    inboundFailure = failure;
                    reset = prepareResetLocked();
                    // Wake inbound readers before reset publication can block on the connection writer.
                    if (buffer != null) {
                        buffer.fail(failure);
                    }
                    inboundStateChanged.signalAll();
                }
            } finally {
                inboundStateLock.unlock();
            }
            if (pendingEnd == null) {
                break;
            }
            // Selection happens after DATA obtains credit. Never wait while retaining the inbound lock.
            if (fromReader) {
                // Completion can occur under the inbound or writer lock. Its callback only starts a worker.
                pendingEnd.thenRun(() -> deferWindowUpdateFailure(
                        () -> failWindowUpdate(errorCode, message, false)));
                return;
            }
            awaitOutboundEndCompletion(pendingEnd);
        }

        if (fromReader) {
            boolean publishReset = reset;
            boolean preserve = preserveResponse;
            deferWindowUpdateFailure(() -> finishWindowUpdateFailure(failure, publishReset, preserve, true));
        } else {
            finishWindowUpdateFailure(failure, reset, preserveResponse, deferred);
        }
    }

    private void deferWindowUpdateFailure(Runnable continuation) {
        Thread.ofVirtual()
                .name("helidon-http2-window-update-" + streamId)
                .inheritInheritableThreadLocals(false)
                .start(() -> {
                    try {
                        continuation.run();
                    } catch (Throwable t) {
                        connection.failFrameProcessing(t);
                    }
                });
    }

    private void finishWindowUpdateFailure(Http2Exception failure,
                                           boolean reset,
                                           boolean preserveResponse,
                                           boolean deferred) {
        try {
            if (reset && connectionFailure == null) {
                if (deferred) {
                    publishDeferredReset(failure.code());
                } else {
                    publishReset(failure.code());
                }
            }
        } finally {
            cleanupWindowUpdateFailure(failure, reset, preserveResponse);
        }
    }

    private void cleanupWindowUpdateFailure(Http2Exception failure, boolean reset, boolean preserveResponse) {
        int discardedDataLength = 0;
        inboundStateLock.lock();
        try {
            if (!preserveResponse && buffer != null) {
                discardedDataLength = buffer.failAndDiscard(failure);
            }
            flowControl.outbound().streamClosed();
            inboundStateChanged.signalAll();
        } finally {
            inboundStateLock.unlock();
            // Retain discarded credit even if cancelling outbound writes or signaling readers failed.
            restoreCreditAndRetire(discardedDataLength, reset, preserveResponse);
        }
    }

    private void restoreCreditAndRetire(int discardedDataLength, boolean reset, boolean preserveResponse) {
        // Credit publication and retirement can write frames, so neither may retain the inbound lock.
        try {
            if (discardedDataLength != 0) {
                connection.flowControl().incrementInboundConnectionWindowSize(discardedDataLength);
            }
        } finally {
            try {
                if (!preserveResponse || reset) {
                    close();
                }
            } finally {
                if (!preserveResponse) {
                    Thread.startVirtualThread(this::completeTrailersFailure);
                }
            }
        }
    }

    private enum OutboundEndState {
        OPEN,
        WRITING,
        PUBLISHED,
        FAILED,
        RESET
    }

    enum ReadState {
        END,
        TRAILERS(END),
        DATA(TRAILERS, END),
        HEADERS(DATA, TRAILERS, END),
        CONTINUE_100_HEADERS(HEADERS, DATA, END),
        INIT(CONTINUE_100_HEADERS, HEADERS);

        private final Set<ReadState> allowedTransitions;

        ReadState(ReadState... allowedTransitions) {
            this.allowedTransitions = Set.of(allowedTransitions);
        }

        ReadState check(ReadState newState) {
            if (this == newState || allowedTransitions.contains(newState)) {
                return newState;
            }
            throw new IllegalStateException("Transition from " + this + " to " + newState + " is not allowed!");
        }
    }

    private static final class DeferredResetCancelledException extends RuntimeException {
    }
}
