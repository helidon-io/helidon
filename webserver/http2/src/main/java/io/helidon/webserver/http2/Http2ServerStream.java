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

package io.helidon.webserver.http2;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.net.SocketException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.concurrency.limits.Limit;
import io.helidon.common.concurrency.limits.LimitAlgorithm;
import io.helidon.common.socket.SocketWriterException;
import io.helidon.http.BadRequestException;
import io.helidon.http.DirectHandler;
import io.helidon.http.Header;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.Headers;
import io.helidon.http.HttpException;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Method;
import io.helidon.http.RequestException;
import io.helidon.http.ServerResponseHeaders;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentDecoder;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.http2.ConnectionFlowControl;
import io.helidon.http.http2.Http2ConnectionWriter;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2Priority;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2Stream;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.http.http2.Http2StreamWriter;
import io.helidon.http.http2.Http2WindowUpdate;
import io.helidon.http.http2.StreamFlowControl;
import io.helidon.http.http2.WindowSize;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ErrorHandling;
import io.helidon.webserver.Router;
import io.helidon.webserver.ServerConnectionException;
import io.helidon.webserver.SniContext;
import io.helidon.webserver.SniRequestSupport;
import io.helidon.webserver.http.DirectTransportRequest;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http2.spi.Http2SubProtocolSelector;
import io.helidon.webserver.http2.spi.SubProtocolResult;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.TRACE;

/**
 * Server HTTP/2 stream implementation.
 */
class Http2ServerStream extends Http2SubProtocolWriter implements Runnable, Http2Stream {
    private static final VarHandle COUNTED_ACTIVE;
    private static final DataFrame TERMINATING_FRAME =
            new DataFrame(Http2FrameHeader.create(0,
                                                  Http2FrameTypes.DATA,
                                                  Http2Flag.DataFlags.create(Http2Flag.DataFlags.END_OF_STREAM),
                                                  0), BufferData.empty());
    private static final Runnable NO_OP = () -> { };
    private static final long MAX_LOCALLY_RESET_STREAM_HEADER_BYTES = 64 * 1024;
    private static final int MAX_LOCALLY_RESET_STREAM_HEADER_BLOCKS = 64;
    private static final System.Logger LOGGER = System.getLogger(Http2Stream.class.getName());
    private static final Set<Http2StreamState> DATA_RECEIVABLE_STATES =
            Set.of(Http2StreamState.OPEN, Http2StreamState.HALF_CLOSED_LOCAL);

    static {
        try {
            COUNTED_ACTIVE = MethodHandles.lookup().findVarHandle(Http2ServerStream.class, "countedActive", boolean.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final ConnectionContext ctx;
    private final Http2Config http2Config;
    private final Header altSvcHeader;
    private final List<Http2SubProtocolSelector> subProviders;
    private final int streamId;
    private final Http2Settings serverSettings;
    private final Http2Settings clientSettings;
    private final Http2StreamWriter writer;
    private final Http2ConnectionWriter connectionWriter;
    private final Router router;
    private final Http2ConnectionChecks connectionAttackVectorMetrics;
    private final LocallyResetStreamTracker locallyResetStreamTracker;
    private final ConnectionFlowControl connectionFlowControl;
    private final InboundDataQueue inboundData;
    private final StreamFlowControl flowControl;
    private final Http2ConcurrentConnectionStreams streams;
    private final Http2StreamAdmissionGate streamAdmissionGate;
    private final HttpRouting routing;
    private final AtomicReference<Http2StreamWriteState> writeState = new AtomicReference<>(Http2StreamWriteState.INIT);
    private final AtomicBoolean subProtocolClosed = new AtomicBoolean();
    private final ReentrantLock resetCompletionLock = new ReentrantLock();
    private final ReentrantLock runnerLock = new ReentrantLock();
    private boolean wasLastDataFrame = false;
    private boolean hasEntity = true;
    private volatile Http2Headers headers;
    private volatile LocallyResetStreamState locallyResetStreamState;
    private volatile Http2Priority priority;
    private boolean remoteResetReceived;
    private volatile boolean resetStreamSent;
    private volatile boolean remoteCompleteAfterReset;
    private volatile boolean ignoreInboundDataAfterReset;
    private boolean windowUpdatesClosed;
    private volatile boolean discardRequestData;
    private volatile boolean connectionAborted;
    // Admission accounting is independent of protocol and terminal-write state.
    private volatile boolean countedActive;
    // used from this instance and from connection
    private volatile Http2StreamState state = Http2StreamState.IDLE;
    private volatile Http2SubProtocolSelector.SubProtocolHandler subProtocolHandler;
    private Thread runnerThread;
    private boolean subProtocolStarted;
    private boolean subProtocolTerminal;
    private Http2RstStream pendingSubProtocolReset;
    private long expectedLength = -1;
    private HttpPrologue prologue;
    private Http2TransportObservation.Stream transportObservation;
    // must be volatile, as it is accessed both from connection thread and from stream thread
    private volatile Limit requestLimit;
    private volatile boolean routingInProgress;
    private boolean handlerReturned;
    private boolean stopUploadAfterResponse;
    private boolean responsePublished;
    private volatile boolean routingInputReleased;

    /**
     * A new HTTP/2 server stream.
     *
     * @param ctx                   connection context
     * @param streams               connection streams
     * @param streamAdmissionGate   terminal stream write and new stream admission gate
     * @param routing               HTTP routing
     * @param http2Config           HTTP/2 configuration
     * @param subProviders          HTTP/2 sub protocol selectors
     * @param streamId              stream id
     * @param serverSettings        server settings
     * @param clientSettings        client settings
     * @param writer                writer
     * @param connectionFlowControl connection flow control
     * @param locallyResetStreamTracker stream reset lifecycle tracker
     * @param inboundDataBudget     connection-wide queued DATA budget
     */
    Http2ServerStream(ConnectionContext ctx,
                      Http2ConcurrentConnectionStreams streams,
                      Http2StreamAdmissionGate streamAdmissionGate,
                      LocallyResetStreamTracker locallyResetStreamTracker,
                      HttpRouting routing,
                      Http2Config http2Config,
                      List<Http2SubProtocolSelector> subProviders,
                      int streamId,
                      Http2Settings serverSettings,
                      Http2Settings clientSettings,
                      Http2StreamWriter writer,
                      ConnectionFlowControl connectionFlowControl,
                      InboundDataBudget inboundDataBudget,
                      Http2ConnectionChecks connectionAttackVectorMetrics) {
        this(ctx,
             streams,
             streamAdmissionGate,
             locallyResetStreamTracker,
             routing,
             http2Config,
             subProviders,
             streamId,
             serverSettings,
             clientSettings,
             writer,
             connectionFlowControl,
             inboundDataBudget,
             connectionAttackVectorMetrics,
             null);
    }

    Http2ServerStream(ConnectionContext ctx,
                      Http2ConcurrentConnectionStreams streams,
                      Http2StreamAdmissionGate streamAdmissionGate,
                      LocallyResetStreamTracker locallyResetStreamTracker,
                      HttpRouting routing,
                      Http2Config http2Config,
                      List<Http2SubProtocolSelector> subProviders,
                      int streamId,
                      Http2Settings serverSettings,
                      Http2Settings clientSettings,
                      Http2StreamWriter writer,
                      ConnectionFlowControl connectionFlowControl,
                      InboundDataBudget inboundDataBudget,
                      Http2ConnectionChecks connectionAttackVectorMetrics,
                      Header altSvcHeader) {
        this.ctx = ctx;
        this.streams = streams;
        this.streamAdmissionGate = Objects.requireNonNull(streamAdmissionGate);
        this.routing = routing;
        this.http2Config = http2Config;
        this.altSvcHeader = altSvcHeader;
        this.subProviders = subProviders;
        this.streamId = streamId;
        this.serverSettings = serverSettings;
        this.clientSettings = clientSettings;
        this.writer = writer;
        this.connectionWriter = writer instanceof Http2ConnectionWriter http2ConnectionWriter
                ? http2ConnectionWriter
                : null;
        this.router = ctx.router();
        this.connectionAttackVectorMetrics = connectionAttackVectorMetrics;
        this.locallyResetStreamTracker = Objects.requireNonNull(locallyResetStreamTracker);
        this.connectionFlowControl = connectionFlowControl;
        this.inboundData = new InboundDataQueue(inboundDataBudget);
        this.flowControl = connectionFlowControl.createStreamFlowControl(
                streamId,
                http2Config.initialWindowSize(),
                http2Config.maxFrameSize()
        );
    }

    /**
     * Check if data can be received on this stream.
     * This method is called from connection thread.
     *
     * @throws Http2Exception in case data cannot be received
     */
    public void checkDataReceivable() throws Http2Exception {
        if (resetStreamSent && ignoreInboundDataAfterReset) {
            return;
        }
        if (!DATA_RECEIVABLE_STATES.contains(state)) {
            resetCompletionLock.lock();
            try {
                if (resetStreamSent && ignoreInboundDataAfterReset) {
                    return;
                }
                if (!DATA_RECEIVABLE_STATES.contains(state)) {
                    throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Received data for stream "
                            + streamId + " in state " + state);
                }
            } finally {
                resetCompletionLock.unlock();
            }
        }
    }

    HeaderDisposition headerDisposition() {
        // A local reset publishes the discard flag before closing the stream. Read the volatile fields
        // in reverse order so a concurrent reset cannot pair an earlier false flag with CLOSED.
        Http2StreamState currentState = state;
        if (discardsInboundAfterReset()) {
            return HeaderDisposition.DISCARD;
        }
        return switch (currentState) {
        case IDLE -> HeaderDisposition.INITIAL;
        case OPEN, HALF_CLOSED_LOCAL -> HeaderDisposition.TRAILERS;
        case HALF_CLOSED_REMOTE, CLOSED -> throw new Http2Exception(Http2ErrorCode.STREAM_CLOSED,
                "Stream " + streamId + " received headers when stream is " + currentState);
        case RESERVED_LOCAL, RESERVED_REMOTE -> throw new Http2Exception(Http2ErrorCode.INTERNAL,
                "Unknown stream state, streamId: " + streamId + ", state: " + currentState);
        };
    }

    @Override
    public boolean rstStream(Http2RstStream rstStream) {
        if (state == Http2StreamState.IDLE) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                     "Received RST_STREAM for stream "
                                             + streamId + " in IDLE state");
        }
        boolean rapidReset;
        resetCompletionLock.lock();
        try {
            remoteResetReceived = true;
            if (transportObservation != null) {
                transportObservation.remoteReset();
            }
            rapidReset = writeState.getAndSet(Http2StreamWriteState.END) == Http2StreamWriteState.INIT;
        } finally {
            resetCompletionLock.unlock();
        }
        flowControl.outbound().streamClosed();
        if (ignoreInboundDataAfterReset) {
            remoteCompleteAfterReset();
        }
        Http2SubProtocolSelector.SubProtocolHandler handler = null;
        runnerLock.lock();
        try {
            state = Http2StreamState.CLOSED;
            if (!subProtocolTerminal) {
                subProtocolTerminal = true;
                if (subProtocolHandler == null) {
                    pendingSubProtocolReset = rstStream;
                } else {
                    handler = subProtocolHandler;
                }
            }
        } finally {
            runnerLock.unlock();
        }
        resetSubProtocol(handler, rstStream);
        abortInboundData();
        return rapidReset;
    }

    void abortConnection() {
        Http2SubProtocolSelector.SubProtocolHandler handler = null;
        Http2RstStream reset = null;
        Thread runner;
        runnerLock.lock();
        try {
            connectionAborted = true;
            state = Http2StreamState.CLOSED;
            writeState.set(Http2StreamWriteState.END);
            runner = runnerThread;
            if (!subProtocolTerminal) {
                subProtocolTerminal = true;
                if (subProtocolHandler == null) {
                    pendingSubProtocolReset = new Http2RstStream(Http2ErrorCode.CANCEL);
                } else {
                    handler = subProtocolHandler;
                    if (!subProtocolStarted) {
                        reset = new Http2RstStream(Http2ErrorCode.CANCEL);
                    }
                }
            }
        } finally {
            runnerLock.unlock();
        }
        if (runner != null) {
            runner.interrupt();
        }
        resetSubProtocol(handler, reset);
        closeSubProtocol(handler);
        inboundData.abortAndDrain();
    }

    @Override
    void closeFromLocal() {
        publishCloseFromLocal();
        cleanupAfterLocalClose();
    }

    @Override
    Http2StreamWriter delegate() {
        return writer;
    }

    @Override
    Http2ConnectionWriter connectionWriter() {
        return connectionWriter;
    }

    @Override
    void beginTerminalWrite() {
        if (transportObservation != null) {
            transportObservation.beginTerminalWrite();
        }
    }

    @Override
    void endTerminalWrite() {
        if (transportObservation != null) {
            transportObservation.endTerminalWrite();
        }
    }

    @Override
    void failPublication() {
        streamFailed();
        streamAdmissionGate.fail();
    }

    @Override
    void streamFailed() {
        if (transportObservation != null) {
            transportObservation.fail();
        }
    }

    @Override
    void terminalFrameWritten() {
        try {
            publishCloseFromLocal();
        } catch (RuntimeException | Error e) {
            streamAdmissionGate.fail();
            throw e;
        }
        streamAdmissionGate.completePublication();
    }

    @Override
    void writeSubProtocolReset(Http2FrameData frame, boolean trackedPublication) {
        if (!claimSubProtocolReset()) {
            return;
        }
        beginTerminalWrite();
        try {
            try {
                writer.write(frame);
            } catch (RuntimeException | Error e) {
                streamFailed();
                if (trackedPublication) {
                    streamAdmissionGate.fail();
                }
                throw e;
            } finally {
                flowControl.outbound().streamClosed();
                locallyResetStreamTracker.localComplete(streamId);
            }
            publishSubProtocolReset(trackedPublication);
        } finally {
            endTerminalWrite();
        }
    }

    @Override
    void cleanupAfterLocalClose() {
        if (state == Http2StreamState.CLOSED && !routingInProgress && !routingInputReleased) {
            abortInboundData();
        }
    }

    private void resetSubProtocol(Http2SubProtocolSelector.SubProtocolHandler handler, Http2RstStream reset) {
        if (handler != null && reset != null) {
            try {
                handler.rstStream(reset);
            } catch (Throwable _) {
                ctx.log(LOGGER, DEBUG, "Failed to cancel subprotocol for closing connection on stream %d", streamId);
            }
        }
    }

    private void cancelSubProtocol(Http2RstStream reset) {
        Http2SubProtocolSelector.SubProtocolHandler handler = null;
        runnerLock.lock();
        try {
            if (!subProtocolTerminal) {
                subProtocolTerminal = true;
                if (subProtocolHandler == null) {
                    pendingSubProtocolReset = reset;
                } else {
                    handler = subProtocolHandler;
                }
            }
        } finally {
            runnerLock.unlock();
        }
        resetSubProtocol(handler, reset);
    }

    @Override
    public void windowUpdate(Http2WindowUpdate windowUpdate) {
        try {
            //5.1/3
            if (state == Http2StreamState.IDLE) {
                String msg = "Received WINDOW_UPDATE for stream " + streamId + " in state IDLE";
                connectionAttackVectorMetrics.closeConnection(Http2ErrorCode.PROTOCOL, msg);
            }
            //6.9/2
            if (windowUpdate.windowSizeIncrement() == 0) {
                closeRejectedStream(Http2ErrorCode.PROTOCOL, true);
                return;
            }
            //6.9.1/3
            long size = flowControl.outbound().incrementStreamWindowSize(windowUpdate.windowSizeIncrement());
            if (size > WindowSize.MAX_WIN_SIZE || size < 0L) {
                closeRejectedStream(Http2ErrorCode.FLOW_CONTROL, true);
            }
        } catch (SocketWriterException | UncheckedIOException e) {
            throw new ServerConnectionException("Failed to write window update", e);
        }
    }

    // this method is called from connection thread and start the
    // thread o this stream
    @Override
    public void headers(Http2Headers headers, boolean endOfStream) {
        this.headers = headers;
        OptionalLong contentLength = headers.httpHeaders().contentLength();
        if (contentLength.isPresent()) {
            this.expectedLength = contentLength.getAsLong();
            if (expectedLength == 0) {
                hasEntity = false;
            }
        }
        if (endOfStream) {
            hasEntity = false;
            closeFromRemote();
        } else {
            this.state = Http2StreamState.OPEN;
        }
    }

    @Override
    public void data(Http2FrameHeader header, BufferData data, boolean endOfStream) {
        int dataLength = data.available();
        if (ignoreInboundDataAfterReset) {
            discardDataAfterReset(header.length());
            if (endOfStream) {
                remoteCompleteAfterReset();
            }
            return;
        }
        if (!DATA_RECEIVABLE_STATES.contains(state)) {
            if (state == Http2StreamState.CLOSED) {
                restoreDiscardedConnectionCredit(header.length());
            } else {
                incrementInboundWindowSize(header.length());
            }
            return;
        }
        if (expectedLength != -1 && expectedLength < dataLength) {
            resetProtocolError(header.length(), endOfStream);
            return;
        }
        if (expectedLength != -1) {
            expectedLength -= dataLength;
            if (endOfStream && expectedLength != 0) {
                resetProtocolError(header.length(), true);
                return;
            }
        }
        if (dataLength == 0) {
            incrementInboundWindowSize(header.length());
            if (endOfStream) {
                closeFromRemote();
            }
            return;
        }
        enqueueDataAfterPrecheck(header, data, endOfStream);
    }

    // Package-private overloads are deterministic rejection race test seams.
    void enqueueDataAfterPrecheck(Http2FrameHeader header, BufferData data, boolean endOfStream) {
        enqueueDataAfterPrecheck(header, data, endOfStream, NO_OP, NO_OP);
    }

    void enqueueDataAfterPrecheck(Http2FrameHeader header,
                                  BufferData data,
                                  boolean endOfStream,
                                  Runnable afterResetStateSnapshot) {
        enqueueDataAfterPrecheck(header, data, endOfStream, afterResetStateSnapshot, NO_OP);
    }

    void enqueueDataAfterPrecheck(Http2FrameHeader header,
                                  BufferData data,
                                  boolean endOfStream,
                                  Runnable afterResetStateSnapshot,
                                  Runnable afterDataOffer) {
        if (discardRequestData) {
            incrementInboundWindowSize(header.length());
            if (endOfStream) {
                closeFromRemote();
            }
            return;
        }
        boolean ignoringInboundDataSnapshot = ignoreInboundDataAfterReset;
        afterResetStateSnapshot.run();
        if (!endOfStream) {
            if (ignoringInboundDataSnapshot || ignoreInboundDataAfterReset) {
                discardDataAfterReset(header.length());
                return;
            }
            InboundDataQueue.OfferResult offerResult = inboundData.offer(header, data);
            if (offerResult == InboundDataQueue.OfferResult.ACCEPTED) {
                afterDataOffer.run();
            }
            restoreDiscardedConnectionCredit(header.length());
            if (offerResult == InboundDataQueue.OfferResult.CLOSED) {
                if (discardRequestData) {
                    incrementInboundStreamWindowSize(header.length());
                    return;
                }
                if (ignoreInboundDataAfterReset && !locallyResetStreamState().discardData(header.length())) {
                    throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM,
                                             "Too much data after stream reset.");
                }
                return;
            }
            if (offerResult == InboundDataQueue.OfferResult.BUDGET_EXHAUSTED) {
                closeRejectedStream(Http2ErrorCode.ENHANCE_YOUR_CALM, true, false);
                return;
            }
            if (!DATA_RECEIVABLE_STATES.contains(state)) {
                abortInboundData();
            }
            return;
        }

        boolean budgetExhausted = false;
        boolean discardLimitExceeded = false;
        resetCompletionLock.lock();
        try {
            boolean ignoringInboundData = ignoringInboundDataSnapshot || ignoreInboundDataAfterReset;
            if (ignoringInboundData) {
                discardLimitExceeded = !locallyResetStreamState().discardData(header.length());
                if (endOfStream) {
                    remoteCompleteAfterReset();
                }
            } else {
                InboundDataQueue.OfferResult offerResult = inboundData.offer(header, data);
                if (offerResult == InboundDataQueue.OfferResult.BUDGET_EXHAUSTED) {
                    budgetExhausted = true;
                } else if (offerResult == InboundDataQueue.OfferResult.CLOSED && discardRequestData) {
                    closeFromRemote();
                } else if (offerResult == InboundDataQueue.OfferResult.ACCEPTED) {
                    afterDataOffer.run();
                    if (!DATA_RECEIVABLE_STATES.contains(state)) {
                        abortInboundData();
                    } else {
                        if (state == Http2StreamState.HALF_CLOSED_LOCAL) {
                            state = Http2StreamState.CLOSED;
                            releaseClosedInput();
                        } else {
                            state = Http2StreamState.HALF_CLOSED_REMOTE;
                        }
                        if (transportObservation != null) {
                            transportObservation.remoteEnd();
                        }
                    }
                }
            }
        } finally {
            resetCompletionLock.unlock();
        }
        // The connection can accept more bytes as soon as the frame is queued, discarded, or rejected. Stream credit
        // remains withheld for an accepted frame until the application consumes it.
        restoreDiscardedConnectionCredit(header.length());
        if (discardLimitExceeded) {
            throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM,
                                     "Too much data after stream reset.");
        }
        if (budgetExhausted) {
            closeRejectedStream(Http2ErrorCode.ENHANCE_YOUR_CALM, true, endOfStream);
        }
    }

    @Override
    public void priority(Http2Priority http2Priority) {
        int i = http2Priority.streamId();
        if (i == this.streamId) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Stream depends on itself");
        }
        this.priority = http2Priority;
    }

    @Override
    public int streamId() {
        return streamId;
    }

    boolean activateCount() {
        return COUNTED_ACTIVE.compareAndSet(this, false, true);
    }

    boolean deactivateCount() {
        return COUNTED_ACTIVE.compareAndSet(this, true, false);
    }

    boolean countedActive() {
        return countedActive;
    }

    @Override
    public Http2StreamState streamState() {
        return state;
    }

    @Override
    public StreamFlowControl flowControl() {
        return this.flowControl;
    }

    boolean discardsInboundAfterReset() {
        return ignoreInboundDataAfterReset;
    }

    void headersAfterReset(boolean endOfStream, long headerBlockLength) {
        if (!locallyResetStreamState().discardHeaders(headerBlockLength)) {
            throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM,
                                     "Too many headers after stream reset.");
        }
        if (endOfStream) {
            remoteCompleteAfterReset();
        }
    }

    @Override
    public void run() {
        runnerLock.lock();
        try {
            if (connectionAborted || state == Http2StreamState.CLOSED) {
                return;
            }
            runnerThread = Thread.currentThread();
        } finally {
            runnerLock.unlock();
        }
        boolean completed = false;
        boolean connectionFailed = false;
        boolean resetSent = false;
        try {
            handle();
            completed = true;
        } catch (SocketWriterException e) {
            connectionFailed = true;
            throw e;
        } catch (UncheckedIOException e) {
            connectionFailed = e.getCause() instanceof SocketException;
            throw e;
        } catch (CloseConnectionException e) {
            Http2ErrorCode errorCode = e.getCause() instanceof Http2Exception h2Exception
                    ? h2Exception.code()
                    : Http2ErrorCode.STREAM_CLOSED;
            Http2RstStream rst = new Http2RstStream(errorCode);
            boolean sendReset = claimResetStreamSent();
            if (sendReset) {
                try {
                    resetSent = writeResetStream(rst, serverSettings);
                } catch (RuntimeException | Error writeFailure) {
                    connectionFailed = true;
                    if (!(e instanceof ServerConnectionException)) {
                        throw writeFailure;
                    }
                    if (writeFailure != e) {
                        e.addSuppressed(writeFailure);
                    }
                    throw e;
                }
            }
        } catch (RequestException e) {
            requestFailed();
            if (!handleRequestException(e)) {
                return;
            }
            completed = true;
        } catch (HttpException e) {
            if (!handleHttpException(e)) {
                return;
            }
            completed = true;
        } catch (Http2Exception e) {
            ctx.log(LOGGER, DEBUG, "Intentional HTTP/2 stream exception, code: %s, message: %s",
                    e.code(), e.getMessage());
            closeRejectedStream(e.code(), true);
            completed = true;
        } finally {
            try {
                if (!completed) {
                    streamFailed();
                }
                if (!completed && state != Http2StreamState.CLOSED) {
                    if (!connectionFailed && !resetSent) {
                        boolean sendReset = claimResetStreamSent();
                        if (sendReset) {
                            try {
                                resetSent = writeResetStream(new Http2RstStream(Http2ErrorCode.INTERNAL), serverSettings);
                            } catch (SocketWriterException | UncheckedIOException writeFailure) {
                                ctx.log(LOGGER, DEBUG, "Failed to reset stream %d after handler failure", streamId);
                            }
                        }
                    }
                    state = Http2StreamState.CLOSED;
                    streams.remove(this);
                }
                if (resetSent) {
                    locallyResetStreamTracker.localComplete(this.streamId);
                }
                if (resetSent && connectionWriter != null) {
                    streamAdmissionGate.completePublication();
                }
                if (state == Http2StreamState.CLOSED && !routingInputReleased) {
                    abortInboundData();
                }
                if (completed && subProtocolHandler == null && !routingInputReleased) {
                    releaseRequestAfterResponse();
                }
                headers = null;
            } catch (RuntimeException | Error e) {
                if (resetSent && connectionWriter != null) {
                    streamAdmissionGate.fail();
                }
                throw e;
            } finally {
                closeSubProtocol(subProtocolHandler);
                try {
                    if (subProtocolHandler != null) {
                        subProtocolHandler.streamFinished();
                    }
                } catch (Throwable e) {
                    LOGGER.log(System.Logger.Level.WARNING, "Failed to finish HTTP/2 sub-protocol handler", e);
                } finally {
                    runnerLock.lock();
                    try {
                        runnerThread = null;
                        if (!ignoreInboundDataAfterReset || subProtocolTerminal) {
                            subProtocolHandler = null;
                        }
                    } finally {
                        runnerLock.unlock();
                    }
                }
            }
        }
    }

    private boolean handleHttpException(HttpException exception) {
        requestFailed();
        DirectHandler.EventType eventType = exception instanceof BadRequestException
                ? DirectHandler.EventType.BAD_REQUEST
                : DirectHandler.EventType.OTHER;
        return handleRequestException(RequestException.builder()
                                              .cause(exception)
                                              .type(eventType)
                                              .message(exception.getMessage())
                                              .status(exception.status())
                                              .setKeepAlive(exception.keepAlive())
                                              .request(DirectTransportRequest.create(
                                                      prologue,
                                                      Http2ServerRequest.requestHeaders(headers)))
                                              .update(it -> exception.headers().forEach(it::header))
                                              .build());
    }

    private boolean handleRequestException(RequestException exception) {
        if (state == Http2StreamState.CLOSED || writeState.get() == Http2StreamWriteState.END) {
            return false;
        }
        ErrorHandling errorHandling = ctx.listenerContext()
                .config()
                .errorHandling();
        if (exception.status().code() != Status.INTERNAL_SERVER_ERROR_500.code()
                && LOGGER.isLoggable(DEBUG) && (exception.safeMessage() || errorHandling.logAllMessages())) {
            LOGGER.log(DEBUG, exception);
        }
        String message = null;
        if (errorHandling.includeEntity()) {
            message = exception.safeMessage()
                    ? exception.getMessage()
                    : "Bad request, see server log for more information";
        }

        DirectHandler handler = ctx.listenerContext()
                .directHandlers()
                .handler(exception.eventType());
        DirectHandler.TransportResponse response = handler.handle(exception.request(),
                                                                  exception.eventType(),
                                                                  exception.status(),
                                                                  exception.responseHeaders(),
                                                                  message);

        var responseEntity = response.entity();
        boolean headRequest = prologue.method() == Method.HEAD;
        boolean preserveHeadContentLength = responseEntity.isEmpty() && headRequest;
        Status responseStatus = response.status();
        boolean finalInformationalResponse = responseStatus.family() == Status.Family.INFORMATIONAL;
        if (finalInformationalResponse) {
            ctx.listenerContext().logError(LOGGER, ERROR,
                       "Attempt to send a final informational response. "
                               + "Server responded with Internal Server Error.");
            responseStatus = Status.INTERNAL_SERVER_ERROR_500;
        }
        ServerResponseHeaders headers = response.headers();
        int responseStatusCode = responseStatus.code();
        boolean noContentResponse = responseStatusCode == Status.NO_CONTENT_204.code();
        boolean noEntityResponse = finalInformationalResponse
                || noContentResponse
                || responseStatusCode == Status.RESET_CONTENT_205.code()
                || responseStatusCode == Status.NOT_MODIFIED_304.code();
        byte[] entity;
        if (noEntityResponse) {
            entity = BufferData.EMPTY_BYTES;
            if (noContentResponse) {
                headers.remove(HeaderNames.CONTENT_LENGTH);
            } else if (finalInformationalResponse || responseStatusCode == Status.RESET_CONTENT_205.code()) {
                headers.set(HeaderValues.CONTENT_LENGTH_ZERO);
            }
            headers.remove(HeaderNames.TRANSFER_ENCODING);
            headers.remove(HeaderNames.TRAILER);
        } else {
            byte[] responseEntityBytes = responseEntity.orElse(BufferData.EMPTY_BYTES);
            entity = headRequest ? BufferData.EMPTY_BYTES : responseEntityBytes;
            if (!preserveHeadContentLength) {
                headers.set(HeaderValues.create(HeaderNames.CONTENT_LENGTH, String.valueOf(responseEntityBytes.length)));
            }
        }
        Http2Headers http2Headers = Http2Headers.create(headers)
                .status(responseStatus);
        boolean resetRequestBody = prepareRejectedStream(false);
        AtomicBoolean rejectedStreamCompleted = new AtomicBoolean();
        Runnable completeRejectedStream = () -> completeRejectedResponse(resetRequestBody,
                                                                         rejectedStreamCompleted,
                                                                         true,
                                                                         Http2ErrorCode.NO_ERROR);
        if (connectionWriter != null) {
            beginTerminalWrite();
        }
        try {
            if (entity.length == 0) {
                Http2Flag.HeaderFlags flags =
                        Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM);
                if (connectionWriter == null) {
                    writer.writeHeaders(http2Headers, streamId, flags, flowControl.outbound());
                    completeRejectedResponse(resetRequestBody, rejectedStreamCompleted, false, Http2ErrorCode.NO_ERROR);
                } else {
                    connectionWriter.writeHeaders(http2Headers,
                                                  streamId,
                                                  flags,
                                                  flowControl.outbound(),
                                                  completeRejectedStream);
                }
            } else {
                Http2FrameHeader dataHeader = Http2FrameHeader.create(entity.length,
                                                                      Http2FrameTypes.DATA,
                                                                      Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                                                      streamId);
                if (connectionWriter == null) {
                    writer.writeHeaders(http2Headers,
                                        streamId,
                                        Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                        new Http2FrameData(dataHeader, BufferData.create(entity)),
                                        flowControl.outbound());
                    completeRejectedResponse(resetRequestBody, rejectedStreamCompleted, false, Http2ErrorCode.NO_ERROR);
                } else {
                    connectionWriter.writeHeaders(http2Headers,
                                                  streamId,
                                                  Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                                  new Http2FrameData(dataHeader, BufferData.create(entity)),
                                                  flowControl.outbound(),
                                                  completeRejectedStream);
                }
            }
        } catch (Http2Exception writeFailure) {
            streamFailed();
            try {
                if (rejectedStreamCompleted.compareAndSet(false, true)) {
                    boolean resetRequestBodyAfterFailure = prepareRejectedStream(true);
                    completeRejectedStream(writeFailure.code(), resetRequestBodyAfterFailure, true, false);
                }
            } catch (RuntimeException | Error cleanupFailure) {
                writeFailure.addSuppressed(cleanupFailure);
            }
            throw writeFailure;
        } catch (RuntimeException | Error writeFailure) {
            streamFailed();
            if (connectionWriter != null) {
                streamAdmissionGate.fail();
            }
            try {
                completeRejectedResponse(resetRequestBody, rejectedStreamCompleted, false, Http2ErrorCode.CANCEL);
            } catch (RuntimeException | Error cleanupFailure) {
                writeFailure.addSuppressed(cleanupFailure);
            }
            throw writeFailure;
        } finally {
            if (connectionWriter != null) {
                endTerminalWrite();
            }
        }
        if (!finalInformationalResponse && responseStatus.code() == Status.INTERNAL_SERVER_ERROR_500.code()
                && (exception.safeMessage() || errorHandling.logAllMessages())) {
            ctx.listenerContext().logError(LOGGER, System.Logger.Level.WARNING, "Internal server error", exception);
        }
        return true;
    }

    void closeFromRemote() {
        if (expectedLength != -1 && expectedLength != 0) {
            resetProtocolError(0, true);
            return;
        }
        resetCompletionLock.lock();
        try {
            if (ignoreInboundDataAfterReset) {
                remoteCompleteAfterReset();
                return;
            }
            if (state != Http2StreamState.CLOSED) {
                state = state == Http2StreamState.HALF_CLOSED_LOCAL
                        ? Http2StreamState.CLOSED
                        : Http2StreamState.HALF_CLOSED_REMOTE;
            }
            if (transportObservation != null) {
                transportObservation.remoteEnd();
            }
            if (state == Http2StreamState.CLOSED) {
                streams.remove(this);
            }
            // we need to notify that there is no data coming
            inboundData.finish();
            releaseClosedInput();
        } finally {
            resetCompletionLock.unlock();
        }
    }

    int writeHeaders(Http2Headers http2Headers, final boolean endOfStream) {
        writeState.updateAndGet(s -> {
            if (endOfStream) {
                return s.checkAndMove(Http2StreamWriteState.HEADERS_SENT)
                        .checkAndMove(Http2StreamWriteState.END);
            }
            return s.checkAndMove(Http2StreamWriteState.HEADERS_SENT);
        });

        Http2Flag.HeaderFlags flags;

        if (endOfStream) {
            flags = Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM);
        } else {
            flags = Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS);
        }

        try {
            return super.writeHeaders(http2Headers, streamId, flags, flowControl.outbound());
        } catch (UncheckedIOException e) {
            streamFailed();
            throw new ServerConnectionException("Failed to write headers", e);
        } catch (Http2Exception e) {
            throw e;
        } catch (RuntimeException e) {
            streamFailed();
            throw e;
        }
    }

    int writeHeadersWithData(Http2Headers http2Headers, int contentLength, BufferData bufferData, boolean endOfStream) {
        writeState.updateAndGet(s -> {
            Http2StreamWriteState newState = s.checkAndMove(Http2StreamWriteState.HEADERS_SENT)
                    .checkAndMove(Http2StreamWriteState.DATA_SENT);
            return endOfStream ? newState.checkAndMove(Http2StreamWriteState.END) : newState;
        });

        Http2FrameData frameData =
                new Http2FrameData(Http2FrameHeader.create(contentLength,
                                                           Http2FrameTypes.DATA,
                                                           Http2Flag.DataFlags.create(endOfStream ? Http2Flag.END_OF_STREAM : 0),
                                                           streamId),
                                   bufferData);
        try {
            if (endOfStream && connectionWriter != null) {
                return super.writeHeaders(http2Headers,
                                          streamId,
                                          Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                          frameData,
                                          flowControl.outbound());
            }
            return writer.writeHeaders(http2Headers,
                                       streamId,
                                       Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                       flowControl.outbound())
                    + writeDataFrame(frameData, endOfStream);
        } catch (UncheckedIOException e) {
            writeFailed(endOfStream);
            throw new ServerConnectionException("Failed to write headers", e);
        } catch (Http2Exception e) {
            throw e;
        } catch (RuntimeException e) {
            writeFailed(endOfStream);
            throw e;
        }
    }

    int writeData(BufferData bufferData, final boolean endOfStream) {
        writeState.updateAndGet(s -> {
            if (endOfStream) {
                return s.checkAndMove(Http2StreamWriteState.DATA_SENT)
                        .checkAndMove(Http2StreamWriteState.END);
            }
            return s.checkAndMove(Http2StreamWriteState.DATA_SENT);
        });

        Http2FrameData frameData =
                new Http2FrameData(Http2FrameHeader.create(bufferData.available(),
                                                           Http2FrameTypes.DATA,
                                                           Http2Flag.DataFlags.create(endOfStream ? Http2Flag.END_OF_STREAM : 0),
                                                           streamId),
                                   bufferData);

        try {
            return writeDataFrame(frameData, endOfStream);
        } catch (UncheckedIOException e) {
            writeFailed(endOfStream);
            throw new ServerConnectionException("Failed to write frame data", e);
        } catch (Http2Exception e) {
            throw e;
        } catch (RuntimeException e) {
            writeFailed(endOfStream);
            throw e;
        }
    }

    int writeTrailers(Http2Headers http2trailers) {
        writeState.updateAndGet(s -> s.checkAndMove(Http2StreamWriteState.TRAILERS_SENT));

        try {
            Http2Flag.HeaderFlags flags =
                    Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM);
            return super.writeHeaders(http2trailers, streamId, flags, flowControl.outbound());
        } catch (UncheckedIOException e) {
            streamFailed();
            throw new ServerConnectionException("Failed to write trailers", e);
        } catch (Http2Exception e) {
            throw e;
        } catch (RuntimeException e) {
            streamFailed();
            throw e;
        }
    }

    void write100Continue() {
        if (Http2StreamWriteState.EXPECTED_100 == writeState.getAndUpdate(s -> {
            if (Http2StreamWriteState.EXPECTED_100 == s) {
                return s.checkAndMove(Http2StreamWriteState.CONTINUE_100_SENT);
            }
            return s;
        })) {
            Header status = HeaderValues.createCached(Http2Headers.STATUS_NAME, 100);
            Http2Headers http2Headers = Http2Headers.create(WritableHeaders.create().add(status));
            try {
                writer.writeHeaders(http2Headers,
                                    streamId,
                                    Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                    flowControl.outbound());
            } catch (UncheckedIOException e) {
                streamFailed();
                throw new ServerConnectionException("Failed to write 100-Continue", e);
            } catch (Http2Exception e) {
                throw e;
            } catch (RuntimeException e) {
                streamFailed();
                throw e;
            }
        }
    }

    void requestLimit(Limit limit) {
        this.requestLimit = limit;
    }

    void resetProtocolError(int currentFrameLength, boolean endOfStream) {
        Http2RstStream rst = new Http2RstStream(Http2ErrorCode.PROTOCOL);
        boolean sendReset = false;
        boolean resetWritten = false;
        resetCompletionLock.lock();
        try {
            ignoreInboundDataAfterReset = true;
            state = Http2StreamState.CLOSED;
            writeState.updateAndGet(s -> s.checkAndMove(Http2StreamWriteState.END));
            sendReset = !resetStreamSent;
            if (sendReset) {
                resetStreamSent = true;
                locallyResetStreamTracker.add(this.streamId, locallyResetStreamState(), ResetReason.DEFENSIVE);
            }
            if (endOfStream) {
                locallyResetStreamTracker.remoteComplete(this.streamId);
            }
        } finally {
            resetCompletionLock.unlock();
        }
        try {
            if (currentFrameLength > 0) {
                discardDataAfterReset(currentFrameLength);
            }
            if (sendReset) {
                try {
                    resetWritten = writeResetStream(rst, clientSettings);
                } catch (SocketWriterException | UncheckedIOException e) {
                    throw new ServerConnectionException("Failed to write reset stream", e);
                }
                if (resetWritten) {
                    connectionAttackVectorMetrics.madeYouResetCheck();
                }
            }
        } finally {
            boolean trackedReset = resetWritten && connectionWriter != null;
            try {
                if (sendReset) {
                    cancelSubProtocol(rst);
                    locallyResetStreamTracker.localComplete(this.streamId);
                }
                streams.remove(this);
                if (trackedReset) {
                    streamAdmissionGate.completePublication();
                }
                abortInboundData();
            } catch (RuntimeException | Error e) {
                if (trackedReset) {
                    streamAdmissionGate.fail();
                }
                throw e;
            }
        }
    }

    void prologue(HttpPrologue prologue) {
        this.prologue = prologue;
    }

    void observe(Http2TransportObservation owner, boolean initiallyRemoteEnded) {
        if (transportObservation == null) {
            transportObservation = owner.openStream(initiallyRemoteEnded);
        }
    }

    void reject() {
        if (transportObservation != null) {
            transportObservation.rejected();
        }
    }

    private void writeFailed(boolean endOfStream) {
        streamFailed();
        if (endOfStream) {
            publishCloseFromLocal(false);
            cleanupAfterLocalClose();
        }
    }

    private int writeDataFrame(Http2FrameData frameData, boolean endOfStream) {
        if (connectionWriter == null) {
            writer.writeData(frameData, flowControl.outbound());
            if (endOfStream) {
                closeFromLocal();
            }
            return frameData.header().length() + Http2FrameHeader.LENGTH;
        }
        int written;
        if (endOfStream) {
            beginTerminalWrite();
        }
        try {
            written = connectionWriter.writeData(frameData,
                                                 flowControl.outbound(),
                                                 endOfStream ? this::terminalFrameWritten : NO_OP);
        } catch (Http2Exception e) {
            if (endOfStream) {
                streamFailed();
            }
            throw e;
        } catch (RuntimeException | Error e) {
            failPublication();
            throw e;
        } finally {
            if (endOfStream) {
                endTerminalWrite();
            }
        }
        if (endOfStream) {
            cleanupAfterLocalClose();
        }
        return written;
    }

    ConnectionContext connectionContext() {
        return this.ctx;
    }

    private void publishCloseFromLocal() {
        publishCloseFromLocal(true);
    }

    private void publishCloseFromLocal(boolean successfullyPublished) {
        boolean releaseInput;
        // The terminal fragment is complete before this callback. Retire its native outbound lifetime even when
        // the remote side remains open, and before observation callbacks can delay or fail stream cleanup.
        flowControl.outbound().streamClosed();
        resetCompletionLock.lock();
        try {
            if (state == Http2StreamState.HALF_CLOSED_REMOTE || state == Http2StreamState.CLOSED) {
                state = Http2StreamState.CLOSED;
                streams.deactivate(this);
            } else {
                state = Http2StreamState.HALF_CLOSED_LOCAL;
            }
            if (transportObservation != null) {
                transportObservation.localEnd();
            }
            responsePublished |= successfullyPublished;
            releaseClosedInput();
            releaseInput = claimRoutingInputRelease();
        } finally {
            resetCompletionLock.unlock();
        }
        if (releaseInput) {
            releaseRoutingInput();
        }
    }

    void handlerReturned() {
        if (!hasEntity) {
            return;
        }
        resetCompletionLock.lock();
        try {
            handlerReturned = true;
            releaseClosedInput();
        } finally {
            resetCompletionLock.unlock();
        }
    }

    // Called under resetCompletionLock. The handler may read after sending its response.
    // Once it returns and both sides have ended, enclosing filters must not pin the shared DATA budget.
    private void releaseClosedInput() {
        if (handlerReturned && responsePublished && state == Http2StreamState.CLOSED && !routingInputReleased) {
            routingInputReleased = true;
            abortInboundData();
        }
    }

    private void routingFinished(boolean stopUpload) {
        boolean releaseInput;
        resetCompletionLock.lock();
        try {
            routingInProgress = false;
            stopUploadAfterResponse = stopUpload;
            releaseInput = claimRoutingInputRelease();
        } finally {
            resetCompletionLock.unlock();
        }
        if (releaseInput) {
            releaseRoutingInput();
        }
    }

    private boolean claimRoutingInputRelease() {
        if (!stopUploadAfterResponse || !responsePublished || routingInputReleased) {
            return false;
        }
        routingInputReleased = true;
        return true;
    }

    private void releaseRoutingInput() {
        if (remoteAlreadyComplete()) {
            abortInboundData();
        } else if (prepareRejectedStream(false)) {
            completeRejectedStream(Http2ErrorCode.NO_ERROR, true, false, false, ResetReason.APPLICATION_RESPONSE);
        }
    }

    private void publishSubProtocolReset(boolean trackedPublication) {
        try {
            resetCompletionLock.lock();
            try {
                state = Http2StreamState.CLOSED;
                writeState.set(Http2StreamWriteState.END);
                if (transportObservation != null) {
                    transportObservation.localReset();
                }
            } finally {
                resetCompletionLock.unlock();
            }
            streams.remove(this);
        } catch (RuntimeException | Error e) {
            streamAdmissionGate.fail();
            throw e;
        }
        if (trackedPublication) {
            streamAdmissionGate.completePublication();
        }
        abortInboundData();
    }

    private boolean claimSubProtocolReset() {
        resetCompletionLock.lock();
        try {
            if (remoteResetReceived || resetStreamSent) {
                return false;
            }
            windowUpdatesClosed = true;
            ignoreInboundDataAfterReset = true;
            resetStreamSent = true;
            locallyResetStreamTracker.add(streamId, locallyResetStreamState(), ResetReason.DEFENSIVE);
            if (remoteCompleteAfterReset || remoteAlreadyComplete()) {
                locallyResetStreamTracker.remoteComplete(streamId);
            }
            return true;
        } finally {
            resetCompletionLock.unlock();
        }
    }

    private BufferData readEntityFromPipeline() {
        write100Continue();
        if (wasLastDataFrame) {
            return BufferData.empty();
        }

        DataFrame frame;
        try {
            frame = inboundData.take();
            if (frame == null) {
                if (connectionAborted) {
                    throw RequestException.builder().message("Connection closed while waiting for request data").build();
                }
                return BufferData.empty();
            }
            inboundData.complete(frame, () -> incrementInboundStreamWindowSize(frame.flowControlLength()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ServerConnectionException("Interrupted while waiting for request data", e);
        }

        if (frame.header().flags(Http2FrameTypes.DATA).endOfStream()) {
            wasLastDataFrame = true;
            resetCompletionLock.lock();
            try {
                if (state == Http2StreamState.CLOSED
                        && (remoteResetReceived || resetStreamSent || connectionAborted || ignoreInboundDataAfterReset)) {
                    throw RequestException.builder().message("Stream is closed.").build();
                }
            } finally {
                resetCompletionLock.unlock();
            }
        }
        return frame.data();
    }

    private void closeRejectedStream(Http2ErrorCode resetCode, boolean forceReset) {
        boolean resetRequestBody = prepareRejectedStream(forceReset);
        completeRejectedStream(resetCode, resetRequestBody, forceReset, false);
    }

    private void closeRejectedStream(Http2ErrorCode resetCode, boolean forceReset, boolean remoteEndOfStream) {
        boolean resetRequestBody = prepareRejectedStream(forceReset);
        completeRejectedStream(resetCode, resetRequestBody, forceReset, remoteEndOfStream);
    }

    private void completeRejectedResponse(boolean resetRequestBody,
                                          AtomicBoolean rejectedStreamCompleted,
                                          boolean trackedPublication,
                                          Http2ErrorCode resetCode) {
        publishCloseFromLocal();
        if (rejectedStreamCompleted.compareAndSet(false, true)) {
            completeRejectedStream(resetCode, resetRequestBody, false, false);
        }
        if (trackedPublication) {
            streamAdmissionGate.completePublication();
        }
    }

    private void completeRejectedStream(Http2ErrorCode resetCode,
                                        boolean resetRequestBody,
                                        boolean forceReset,
                                        boolean remoteEndOfStream) {
        completeRejectedStream(resetCode, resetRequestBody, forceReset, remoteEndOfStream, ResetReason.DEFENSIVE);
    }

    private void completeRejectedStream(Http2ErrorCode resetCode,
                                        boolean resetRequestBody,
                                        boolean forceReset,
                                        boolean remoteEndOfStream,
                                        ResetReason resetReason) {
        boolean sendReset = false;
        boolean resetWritten = false;
        try {
            resetCompletionLock.lock();
            try {
                writeState.updateAndGet(s -> s.checkAndMove(Http2StreamWriteState.END));
                boolean remoteAlreadyComplete = remoteEndOfStream || remoteAlreadyComplete();
                if (resetRequestBody
                        && !remoteResetReceived
                        && !resetStreamSent
                        && (forceReset || !remoteAlreadyComplete)) {
                    sendReset = true;
                    resetStreamSent = true;
                    if (!remoteEndOfStream) {
                        locallyResetStreamTracker.add(this.streamId, locallyResetStreamState(), resetReason);
                        if (remoteCompleteAfterReset || remoteAlreadyComplete) {
                            locallyResetStreamTracker.remoteComplete(this.streamId);
                        }
                    }
                } else if (resetReason == ResetReason.APPLICATION_RESPONSE
                        && remoteCompleteAfterReset && !remoteResetReceived && !resetStreamSent
                        && transportObservation != null) {
                    // The peer ended its upload while cleanup was being prepared, so no reset write will follow.
                    transportObservation.remoteEnd();
                }
            } finally {
                resetCompletionLock.unlock();
            }
            if (sendReset) {
                resetWritten = writeResetStream(resetCode, resetReason);
            }
        } finally {
            boolean trackedReset = resetWritten && connectionWriter != null;
            try {
                if (sendReset) {
                    cancelSubProtocol(new Http2RstStream(resetCode));
                    locallyResetStreamTracker.localComplete(this.streamId);
                }
                state = Http2StreamState.CLOSED;
                streams.remove(this);
                if (trackedReset) {
                    streamAdmissionGate.completePublication();
                }
            } catch (RuntimeException | Error e) {
                if (trackedReset) {
                    streamAdmissionGate.fail();
                }
                throw e;
            }
        }
    }

    private boolean claimResetStreamSent() {
        resetCompletionLock.lock();
        try {
            if (connectionAborted || remoteResetReceived || resetStreamSent) {
                return false;
            }
            resetStreamSent = true;
            if (!remoteAlreadyComplete()) {
                ignoreInboundDataAfterReset = true;
                locallyResetStreamTracker.add(streamId, locallyResetStreamState(), ResetReason.DEFENSIVE);
                if (remoteCompleteAfterReset) {
                    locallyResetStreamTracker.remoteComplete(streamId);
                }
            }
            return true;
        } finally {
            resetCompletionLock.unlock();
        }
    }

    private boolean remoteAlreadyComplete() {
        return wasLastDataFrame || state == Http2StreamState.HALF_CLOSED_REMOTE || state == Http2StreamState.CLOSED;
    }

    private boolean prepareRejectedStream(boolean forceReset) {
        resetCompletionLock.lock();
        try {
            boolean resetRequestBody = forceReset || !remoteAlreadyComplete();
            if (resetRequestBody) {
                locallyResetStreamState();
                ignoreInboundDataAfterReset = true;
            }
            abortInboundData();
            return resetRequestBody;
        } finally {
            resetCompletionLock.unlock();
        }
    }

    private void discardDataAfterReset(int length) {
        connectionFlowControl.incrementInboundConnectionWindowSize(length);
        if (!locallyResetStreamState().discardData(length)) {
            throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM,
                                     "Too much data after stream reset.");
        }
    }

    private LocallyResetStreamState locallyResetStreamState() {
        LocallyResetStreamState resetState = locallyResetStreamState;
        if (resetState == null) {
            resetCompletionLock.lock();
            try {
                resetState = locallyResetStreamState;
                if (resetState == null) {
                    long maxHeaderBytes = Math.max(http2Config.maxFrameSize(), MAX_LOCALLY_RESET_STREAM_HEADER_BYTES);
                    resetState = new LocallyResetStreamState(http2Config.initialWindowSize(), maxHeaderBytes);
                    locallyResetStreamState = resetState;
                }
            } finally {
                resetCompletionLock.unlock();
            }
        }
        return resetState;
    }

    private boolean writeResetStream(Http2ErrorCode resetCode, ResetReason resetReason) {
        Http2RstStream rst = new Http2RstStream(resetCode);
        boolean written;
        try {
            written = writeResetStream(rst, clientSettings, resetReason);
        } catch (SocketWriterException | UncheckedIOException e) {
            throw new ServerConnectionException("Failed to write reset stream", e);
        }
        if (written && resetReason == ResetReason.DEFENSIVE) {
            connectionAttackVectorMetrics.madeYouResetCheck();
        }
        return written;
    }

    private boolean writeResetStream(Http2RstStream reset, Http2Settings settings) {
        return writeResetStream(reset, settings, ResetReason.DEFENSIVE);
    }

    private boolean writeResetStream(Http2RstStream reset, Http2Settings settings, ResetReason resetReason) {
        if (connectionAborted) {
            return false;
        }
        resetCompletionLock.lock();
        try {
            windowUpdatesClosed = true;
        } finally {
            resetCompletionLock.unlock();
        }
        beginTerminalWrite();
        try {
            writer.write(reset.toFrameData(settings, streamId, Http2Flag.NoFlags.create()));
            if (transportObservation != null) {
                if (resetReason == ResetReason.APPLICATION_RESPONSE) {
                    transportObservation.responseCompleted();
                } else {
                    transportObservation.localReset();
                }
            }
            return true;
        } catch (RuntimeException | Error e) {
            streamFailed();
            if (connectionWriter != null) {
                streamAdmissionGate.fail();
            }
            if (connectionAborted && e instanceof IllegalStateException && e.getCause() instanceof InterruptedException) {
                // Connection teardown interrupts the runner, including a pending writer-lock acquisition.
                Thread.currentThread().interrupt();
                return false;
            }
            throw e;
        } finally {
            try {
                flowControl.outbound().streamClosed();
            } finally {
                endTerminalWrite();
            }
        }
    }

    private void remoteCompleteAfterReset() {
        resetCompletionLock.lock();
        try {
            closeIgnoredInboundDataFromRemote();
            remoteCompleteAfterReset = true;
            if (resetStreamSent) {
                locallyResetStreamTracker.remoteComplete(this.streamId);
            }
        } finally {
            resetCompletionLock.unlock();
        }
    }

    private void closeIgnoredInboundDataFromRemote() {
        if (state == Http2StreamState.HALF_CLOSED_LOCAL || state == Http2StreamState.CLOSED) {
            state = Http2StreamState.CLOSED;
        } else {
            state = Http2StreamState.HALF_CLOSED_REMOTE;
        }
    }

    private void restoreDiscardedConnectionCredit(int bytes) {
        if (bytes > 0) {
            connectionFlowControl.incrementInboundConnectionWindowSize(bytes);
        }
    }

    private void incrementInboundWindowSize(int increment) {
        resetCompletionLock.lock();
        try {
            if (windowUpdatesClosed) {
                connectionFlowControl.incrementInboundConnectionWindowSize(increment);
            } else {
                flowControl.inbound().incrementWindowSize(increment);
            }
        } finally {
            resetCompletionLock.unlock();
        }
    }

    private void incrementInboundStreamWindowSize(int increment) {
        resetCompletionLock.lock();
        try {
            if (!windowUpdatesClosed) {
                flowControl.inbound().incrementStreamWindowSize(increment);
            }
        } finally {
            resetCompletionLock.unlock();
        }
    }

    private void abortInboundData() {
        inboundData.abortAndDrain();
    }

    private void handle() {
        Headers httpHeaders = headers.httpHeaders();
        if (Method.CONNECT.equals(prologue.method())) {
            throw RequestException.builder()
                    .type(DirectHandler.EventType.OTHER)
                    .status(Status.NOT_IMPLEMENTED_501)
                    .request(DirectTransportRequest.create(prologue, httpHeaders))
                    .message("CONNECT is not supported over HTTP/2")
                    .safeMessage(true)
                    .build();
        }
        if (httpHeaders.containsToken(HeaderValues.EXPECT_100)) {
            writeState.updateAndGet(s -> s.checkAndMove(Http2StreamWriteState.EXPECTED_100));
        }
        ctx.sniContext().ifPresent(sniContext -> {
            String authority = headers.authority();
            if (authority == null) {
                throw SniRequestSupport.missingAuthority(prologue, httpHeaders);
            }
            SniContext.AuthorityCheck check;
            try {
                check = SniRequestSupport.checkAuthority(sniContext, authority);
            } catch (IllegalArgumentException e) {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL, e.getMessage(), e);
            }
            SniRequestSupport.validateAuthorityCheck(check, prologue, httpHeaders);
        });
        Http2SubProtocolSelector.SubProtocolHandler selectedSubProtocol = null;
        for (Http2SubProtocolSelector provider : subProviders) {
            SubProtocolResult subProtocolResult = provider.subProtocol(ctx,
                                                                       prologue,
                                                                       headers,
                                                                       this,
                                                                       streamId,
                                                                       serverSettings,
                                                                       clientSettings,
                                                                       flowControl,
                                                                       state, router);
            if (subProtocolResult.supported()) {
                selectedSubProtocol = subProtocolResult.subProtocol();
                break;
            }
        }
        if (selectedSubProtocol == null) {
            if (connectionAborted) {
                return;
            }
            ContentEncodingContext contentEncodingContext = ctx.listenerContext().contentEncodingContext();
            ContentDecoder decoder;
            if (contentEncodingContext.contentDecodingEnabled()) {
                if (httpHeaders.contains(HeaderNames.CONTENT_ENCODING)) {
                    String contentEncoding = httpHeaders.get(HeaderNames.CONTENT_ENCODING).get();
                    if (contentEncodingContext.contentDecodingSupported(contentEncoding)) {
                        decoder = contentEncodingContext.decoder(contentEncoding);
                    } else {
                        throw RequestException.builder()
                                .type(DirectHandler.EventType.OTHER)
                                .status(Status.UNSUPPORTED_MEDIA_TYPE_415)
                                .message("Unsupported content encoding")
                                .build();
                    }
                } else {
                    decoder = ContentDecoder.NO_OP;
                }
            } else {
                decoder = ContentDecoder.NO_OP;
            }
            LimitAlgorithm.Outcome outcome = requestLimit.tryAcquireOutcome(true);
            Http2ServerRequest request = Http2ServerRequest.create(ctx,
                                                                   routing.security(),
                                                                   prologue,
                                                                   headers,
                                                                   decoder,
                                                                   streamId,
                                                                   hasEntity,
                                                                   this::readEntityFromPipeline,
                                                                   outcome,
                                                                   ctx.listenerContext().config().maxPayloadSize(),
                                                                   http2Config.maxBufferedEntitySize().toBytes());
            Http2ServerResponse response;
            if (altSvcHeader == null) {
                response = new Http2ServerResponse(this, request, http2Config.validateResponseHeaders());
            } else {
                response = new Http2AltSvcServerResponse(this,
                                                         request,
                                                         http2Config.validateResponseHeaders(),
                                                         altSvcHeader);
            }
            routeRequest(request, response, outcome);
        } else {
            handleSubProtocol(selectedSubProtocol);
        }
    }

    private void routeRequest(Http2ServerRequest request,
                              Http2ServerResponse response,
                              LimitAlgorithm.Outcome outcome) {
        resetCompletionLock.lock();
        try {
            routingInProgress = true;
        } finally {
            resetCompletionLock.unlock();
        }
        Throwable failure = null;
        boolean stopUpload = false;
        try {
            try {
                if (outcome.disposition() == LimitAlgorithm.Outcome.Disposition.ACCEPTED) {
                    LimitAlgorithm.Outcome.Accepted accepted = (LimitAlgorithm.Outcome.Accepted) outcome;
                    LimitAlgorithm.Token permit = accepted.token();
                    boolean routingCompleted = false;
                    try {
                        if (transportObservation != null) {
                            transportObservation.applicationStarted();
                        }
                        routing.route(ctx, request, response);
                        routingCompleted = true;
                    } finally {
                        if (!routingCompleted) {
                            permit.dropped();
                        } else if (response.status() == Status.NOT_FOUND_404) {
                            permit.ignore();
                        } else {
                            switch (response.status().family()) {
                            case INFORMATIONAL:
                            case SUCCESSFUL:
                            case REDIRECTION:
                                permit.success();
                                break;
                            default:
                                permit.dropped();
                                break;
                            }
                        }
                    }
                    stopUpload = response.filterErrorHandled();
                } else {
                    ctx.log(LOGGER, TRACE, "Too many concurrent requests, rejecting request.");
                    requestFailed();
                    response.status(Status.SERVICE_UNAVAILABLE_503)
                            .send("Too Many Concurrent Requests");
                    response.commit();
                    stopUpload = true;
                }
            } catch (HttpException e) {
                if (!handleHttpException(e)) {
                    return;
                }
            }
        } catch (RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            try {
                if (failure == null && !stopUpload) {
                    routingFinished(false);
                    finishHttpRequest(request);
                } else {
                    finishRejectedRequest(request, stopUpload);
                }
            } catch (RuntimeException | Error cleanupFailure) {
                if (failure == null) {
                    throw cleanupFailure;
                }
                if (cleanupFailure != failure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
        }
    }

    private void finishRejectedRequest(Http2ServerRequest request, boolean stopUpload) {
        Throwable failure = null;
        try {
            routingFinished(stopUpload);
        } catch (RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            try {
                if (request.content() instanceof Http2ServerRequestEntity entity) {
                    entity.releaseDecoder();
                }
            } catch (RuntimeException | Error cleanupFailure) {
                streamFailed();
                if (failure == null) {
                    throw cleanupFailure;
                }
                if (cleanupFailure != failure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
        }
    }

    private void releaseRequestAfterResponse() {
        resetCompletionLock.lock();
        try {
            if (state == Http2StreamState.HALF_CLOSED_LOCAL) {
                discardRequestData = true;
                long drained = inboundData.abortAndDrain();
                if (drained > 0) {
                    incrementInboundStreamWindowSize(Math.toIntExact(drained));
                }
            } else if (state == Http2StreamState.CLOSED) {
                inboundData.abortAndDrain();
            }
        } finally {
            resetCompletionLock.unlock();
        }
    }

    private void consumeRequestAfterResponse(Http2ServerRequest request) {
        try {
            if (request.content() instanceof Http2ServerRequestEntity entity && !entity.consumed()) {
                try {
                    try (InputStream input = entity.inputStreamForConsumption()) {
                        try {
                            input.transferTo(OutputStream.nullOutputStream());
                        } catch (IOException | RuntimeException e) {
                            // Record the failure before the reset can complete the transport observation.
                            streamFailed();
                            closeRejectedStream(Http2ErrorCode.NO_ERROR, false);
                            throw e;
                        }
                    }
                    entity.finishTransportConsumption();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        } catch (RuntimeException | Error e) {
            streamFailed();
            throw e;
        } finally {
            closeRejectedStream(Http2ErrorCode.NO_ERROR, false);
        }
    }

    private void finishHttpRequest(Http2ServerRequest request) {
        if (state == Http2StreamState.CLOSED) {
            if (request.content() instanceof Http2ServerRequestEntity entity) {
                entity.releaseDecoder();
            }
            return;
        }
        Throwable failure = null;
        try {
            if (state == Http2StreamState.HALF_CLOSED_LOCAL) {
                if (hasEntity && ctx.listenerContext().config().maxPayloadSize() >= 0) {
                    consumeRequestAfterResponse(request);
                }
            } else if (state != Http2StreamState.CLOSED) {
                request.content().consume();
            }
        } catch (RequestException e) {
            if (state != Http2StreamState.CLOSED) {
                failure = e;
                throw e;
            }
        } catch (RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            if (request.content() instanceof Http2ServerRequestEntity entity) {
                try {
                    entity.releaseDecoder();
                } catch (RuntimeException | Error cleanupFailure) {
                    streamFailed();
                    if (state == Http2StreamState.HALF_CLOSED_LOCAL) {
                        try {
                            // Preserve the completed response if releasing a decoder or filter fails.
                            closeRejectedStream(Http2ErrorCode.NO_ERROR, false);
                        } catch (RuntimeException | Error resetFailure) {
                            if (resetFailure != cleanupFailure) {
                                cleanupFailure.addSuppressed(resetFailure);
                            }
                        }
                    }
                    if (failure == null) {
                        throw cleanupFailure;
                    }
                    if (cleanupFailure != failure) {
                        failure.addSuppressed(cleanupFailure);
                    }
                }
            }
        }
    }

    private void handleSubProtocol(Http2SubProtocolSelector.SubProtocolHandler selectedSubProtocol) {
        boolean closed;
        Http2RstStream pendingReset;
        runnerLock.lock();
        try {
            subProtocolHandler = selectedSubProtocol;
            pendingReset = pendingSubProtocolReset;
            pendingSubProtocolReset = null;
            closed = connectionAborted || state == Http2StreamState.CLOSED || subProtocolTerminal;
        } finally {
            runnerLock.unlock();
        }
        resetSubProtocol(selectedSubProtocol, pendingReset);
        if (closed) {
            closeSubProtocol(selectedSubProtocol);
            return;
        }
        selectedSubProtocol.onStreamClosed(() -> {
            runnerLock.lock();
            try {
                subProtocolTerminal = true;
                state = Http2StreamState.CLOSED;
            } finally {
                runnerLock.unlock();
            }
            streams.remove(this);
            abortInboundData();
        });
        selectedSubProtocol.onStreamEvent(inboundData::requestEvent);
        runnerLock.lock();
        try {
            if (connectionAborted || state == Http2StreamState.CLOSED || subProtocolTerminal) {
                return;
            }
            // Claim startup under the same lock as connection abort.
            subProtocolStarted = true;
        } finally {
            runnerLock.unlock();
        }
        if (transportObservation != null) {
            transportObservation.applicationStarted();
        }
        selectedSubProtocol.init();
        if (updateSubProtocolState(selectedSubProtocol)) {
            return;
        }
        while (this.state != Http2StreamState.CLOSED) {
            StreamEvent event;
            try {
                event = inboundData.takeEvent();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ServerConnectionException("Interrupted while waiting for subprotocol data", e);
            }
            if (event == null) {
                updateSubProtocolState(selectedSubProtocol);
                return;
            }
            if (this.state == Http2StreamState.CLOSED) {
                abortInboundData();
                return;
            }
            if (event == ControlEvent.PENDING) {
                selectedSubProtocol.streamEvent();
                updateSubProtocolState(selectedSubProtocol);
                continue;
            }
            DataFrame frame = (DataFrame) event;
            try {
                selectedSubProtocol.data(frame.header(), frame.data());
                updateSubProtocolState(selectedSubProtocol);
            } finally {
                if (this.state == Http2StreamState.CLOSED) {
                    abortInboundData();
                } else {
                    inboundData.complete(frame,
                                         () -> incrementInboundStreamWindowSize(frame.flowControlLength()));
                }
            }
        }
    }

    private void closeSubProtocol(Http2SubProtocolSelector.SubProtocolHandler handler) {
        if (handler != null && subProtocolClosed.compareAndSet(false, true)) {
            try {
                handler.close();
            } catch (Throwable e) {
                LOGGER.log(System.Logger.Level.WARNING, "Failed to close HTTP/2 sub-protocol handler", e);
            }
        }
    }

    private boolean updateSubProtocolState(Http2SubProtocolSelector.SubProtocolHandler handler) {
        Http2StreamState handlerState = handler.streamState();
        runnerLock.lock();
        try {
            if (connectionAborted || state == Http2StreamState.CLOSED || subProtocolTerminal) {
                state = Http2StreamState.CLOSED;
                return true;
            }
            state = handlerState;
            return handlerState == Http2StreamState.CLOSED;
        } finally {
            runnerLock.unlock();
        }
    }

    private void requestFailed() {
        if (transportObservation != null) {
            transportObservation.requestFailed();
        }
    }

    enum HeaderDisposition {
        INITIAL,
        TRAILERS,
        DISCARD
    }

    enum ResetReason {
        APPLICATION_RESPONSE,
        DEFENSIVE
    }

    private enum ControlEvent implements StreamEvent {
        PENDING
    }

    sealed interface StreamEvent permits DataFrame, ControlEvent {
    }

    interface LocallyResetStreamTracker {
        void add(int streamId, LocallyResetStreamState streamState, ResetReason reason);

        void localComplete(int streamId);

        void remoteComplete(int streamId);
    }

    static final class LocallyResetStreamState {
        private final long maxData;
        private final long maxHeaderBytes;
        private final AtomicLong discardedData = new AtomicLong();
        private final AtomicInteger discardedHeaderBlocks = new AtomicInteger();
        private final AtomicLong discardedHeaderBytes = new AtomicLong();

        LocallyResetStreamState(long maxData, long maxHeaderBytes) {
            this.maxData = maxData;
            this.maxHeaderBytes = maxHeaderBytes;
        }

        boolean discardData(int length) {
            return discardedData.addAndGet(length) <= maxData;
        }

        boolean discardHeaders(long length) {
            return discardedHeaderBlocks.incrementAndGet() <= MAX_LOCALLY_RESET_STREAM_HEADER_BLOCKS
                    && discardedHeaderBytes.addAndGet(length) <= maxHeaderBytes;
        }

        long discardedData() {
            return discardedData.get();
        }
    }

    /**
     * Non-blocking connection-to-stream handoff that preserves the original DATA frames.
     */
    static final class InboundDataQueue {
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition dataAvailable = lock.newCondition();
        private final ArrayDeque<DataFrame> queue = new ArrayDeque<>();
        private final InboundDataBudget budget;
        private DataFrame inFlight;
        private boolean finished;
        private boolean terminalDelivered;
        private boolean aborted;
        private boolean eventPending;

        InboundDataQueue(InboundDataBudget budget) {
            this.budget = budget;
        }

        OfferResult offer(Http2FrameHeader header, BufferData data) {
            lock.lock();
            try {
                if (finished || aborted) {
                    return OfferResult.CLOSED;
                }
                if (!budget.tryAcquire(header.length())) {
                    return OfferResult.BUDGET_EXHAUSTED;
                }
                queue.add(new DataFrame(header, data));
                dataAvailable.signal();
                return OfferResult.ACCEPTED;
            } finally {
                lock.unlock();
            }
        }

        DataFrame take() throws InterruptedException {
            return (DataFrame) take(false);
        }

        StreamEvent takeEvent() throws InterruptedException {
            return take(true);
        }

        void requestEvent() {
            lock.lock();
            try {
                if (!aborted) {
                    eventPending = true;
                    dataAvailable.signal();
                }
            } finally {
                lock.unlock();
            }
        }

        void complete(DataFrame frame, Runnable consumed) {
            lock.lock();
            try {
                if (inFlight != frame) {
                    return;
                }
                // Clearing inFlight is the completion linearization point. Completion owns the stream-credit callback
                // once it claims the frame; an abort that claimed it first leaves inFlight clear and suppresses the
                // callback. Run the callback outside this lock because it may acquire the connection writer lock.
                inFlight = null;
                budget.release(1, frame.flowControlLength());
            } finally {
                lock.unlock();
            }
            consumed.run();
        }

        void finish() {
            lock.lock();
            try {
                finished = true;
                dataAvailable.signalAll();
            } finally {
                lock.unlock();
            }
        }

        long abortAndDrain() {
            lock.lock();
            try {
                if (aborted) {
                    return 0;
                }
                aborted = true;
                eventPending = false;
                long discarded = 0;
                int permits = 0;
                if (inFlight != null) {
                    discarded = inFlight.flowControlLength();
                    inFlight = null;
                    permits++;
                }
                DataFrame frame;
                while ((frame = queue.poll()) != null) {
                    discarded += frame.flowControlLength();
                    permits++;
                }
                if (permits > 0) {
                    budget.release(permits, discarded);
                }
                dataAvailable.signalAll();
                return discarded;
            } finally {
                lock.unlock();
            }
        }

        private StreamEvent take(boolean includeEvents) throws InterruptedException {
            lock.lockInterruptibly();
            try {
                while (true) {
                    if (aborted) {
                        return null;
                    }
                    if (includeEvents && eventPending) {
                        eventPending = false;
                        return ControlEvent.PENDING;
                    }
                    if (!queue.isEmpty()) {
                        DataFrame frame = queue.remove();
                        inFlight = frame;
                        return frame;
                    }
                    if (finished && !terminalDelivered) {
                        terminalDelivered = true;
                        return TERMINATING_FRAME;
                    }
                    dataAvailable.await();
                }
            } finally {
                lock.unlock();
            }
        }

        enum OfferResult {
            ACCEPTED,
            CLOSED,
            BUDGET_EXHAUSTED
        }
    }

    record DataFrame(Http2FrameHeader header, BufferData data) implements StreamEvent {
        int flowControlLength() {
            return header.length();
        }
    }
}
