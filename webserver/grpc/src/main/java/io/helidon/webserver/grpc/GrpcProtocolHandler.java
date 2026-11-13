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

package io.helidon.webserver.grpc;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import io.helidon.common.buffers.BufferData;
import io.helidon.grpc.core.GrpcHeadersUtil;
import io.helidon.http.Header;
import io.helidon.http.HeaderName;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.Headers;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.FlowControl;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.http.http2.Http2StreamWriter;
import io.helidon.http.http2.Http2WindowUpdate;
import io.helidon.http.http2.StreamFlowControl;
import io.helidon.metrics.api.Counter;
import io.helidon.metrics.api.DistributionSummary;
import io.helidon.metrics.api.MeterRegistry;
import io.helidon.metrics.api.MetricsFactory;
import io.helidon.metrics.api.Tag;
import io.helidon.metrics.api.Timer;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ServerConnectionException;
import io.helidon.webserver.http2.spi.Http2SubProtocolSelector;

import io.grpc.Attributes;
import io.grpc.Codec;
import io.grpc.Compressor;
import io.grpc.CompressorRegistry;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Decompressor;
import io.grpc.DecompressorRegistry;
import io.grpc.Drainable;
import io.grpc.Grpc;
import io.grpc.KnownLength;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.Status;

import static io.helidon.http.HeaderNames.CONTENT_TYPE;
import static io.helidon.http.http2.Http2Flag.DataFlags;
import static io.helidon.http.http2.Http2Flag.END_OF_HEADERS;
import static io.helidon.http.http2.Http2Flag.END_OF_STREAM;
import static io.helidon.http.http2.Http2Flag.HeaderFlags;
import static io.helidon.http.http2.Http2StreamState.CLOSED;
import static io.helidon.http.http2.Http2StreamState.HALF_CLOSED_LOCAL;
import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.ERROR;

class GrpcProtocolHandler<REQ, RES> implements Http2SubProtocolSelector.SubProtocolHandler {
    private static final System.Logger LOGGER = System.getLogger(GrpcProtocolHandler.class.getName());
    private static final String MAX_MESSAGE_SIZE_EXCEEDED = "gRPC message exceeds maximum configured size";
    private static final HexFormat HEX = HexFormat.of().withUpperCase();

    private static final HeaderName GRPC_TIMEOUT = HeaderNames.create("grpc-timeout");
    private static final HeaderName GRPC_ENCODING = HeaderNames.create("grpc-encoding");
    private static final HeaderName GRPC_ACCEPT_ENCODING = HeaderNames.create("grpc-accept-encoding");
    private static final Header GRPC_CONTENT_TYPE = HeaderValues.createCached(CONTENT_TYPE, "application/grpc");
    private static final Header GRPC_ENCODING_IDENTITY = HeaderValues.createCached(GRPC_ENCODING, "identity");

    private static final DataFlags DATA_FLAGS_ZERO = DataFlags.create(0);

    private static final DecompressorRegistry DECOMPRESSOR_REGISTRY = DecompressorRegistry.getDefaultInstance();
    private static final CompressorRegistry COMPRESSOR_REGISTRY = CompressorRegistry.getDefaultInstance();

    private static final int GRPC_HEADER_SIZE = 5;
    private static final int INITIAL_BUFFER_SIZE = 16 * 1024;

    private static final ScheduledThreadPoolExecutor DEADLINE_EXECUTOR = new GrpcDeadlineExecutor();
    private static final ThreadFactory TRANSPORT_CANCELLATION_THREADS = Thread.ofVirtual()
            .name("helidon-grpc-server-transport-cancel-", 0)
            .factory();

    private final ConnectionContext connectionContext;
    private final Http2Headers headers;
    private final Http2StreamWriter streamWriter;
    private final int streamId;
    private final GrpcRouteHandler<REQ, RES> route;
    private final ReentrantLock inboundLock = new ReentrantLock();
    private final Condition inboundChanged = inboundLock.newCondition();
    private final StreamFlowControl flowControl;
    private final GrpcConfig grpcConfig;
    private final GrpcProtocolSelector.Metrics metrics;

    private final AtomicReference<CallState> callState = new AtomicReference<>(CallState.OPEN);
    private final ReentrantLock responseLock = new ReentrantLock();
    private final AtomicReference<CancellableOutbound> pendingWrite = new AtomicReference<>();
    private volatile Context.CancellableContext callContext;
    private volatile GrpcServerCall serverCall;
    private volatile ServerCall.Listener<REQ> listener;
    private volatile Runnable streamEventNotifier = () -> { };
    private BufferData entityBytes;
    private BufferData readBufferData = BufferData.create(INITIAL_BUFFER_SIZE);
    private BufferData unreadBufferData;
    private long entityBytesLeft;
    private boolean entityCompressed;
    private Compressor compressor;
    private Decompressor decompressor;
    private boolean identityCompressor;
    private long bytesReceived;
    private MethodMetrics methodMetrics;
    private long startMillis;
    private int numMessages;
    private boolean readyPending;
    private boolean halfClosePending;
    private boolean inboundDraining;
    private boolean listenerTerminated;
    private boolean streamCloseDelivered;
    private ListenerTerminal terminalPending;
    private Runnable streamCloseListener;
    private REQ pendingRequest;
    private long messagesQueued;
    private long messagesDelivered;

    private volatile boolean callCancelled;
    private final AtomicReference<Http2StreamState> currentStreamState = new AtomicReference<>();

    GrpcProtocolHandler(ConnectionContext connectionContext,
                        Http2Headers headers,
                        Http2StreamWriter streamWriter,
                        int streamId,
                        StreamFlowControl flowControl,
                        Http2StreamState currentStreamState,
                        GrpcRouteHandler<REQ, RES> route,
                        GrpcConfig grpcConfig,
                        GrpcProtocolSelector.Metrics metrics) {
        this.connectionContext = connectionContext;
        this.headers = headers;
        this.streamWriter = streamWriter;
        this.streamId = streamId;
        this.flowControl = flowControl;
        this.currentStreamState.set(currentStreamState);
        this.route = route;
        this.grpcConfig = grpcConfig;
        this.metrics = metrics;
    }

    @Override
    public void init() {
        try {
            if (callClosed()) {
                return;
            }
            GrpcServerCall serverCall = createServerCall();
            this.serverCall = serverCall;
            Headers httpHeaders = headers.httpHeaders();

            Context context = Context.current()
                    .withValue(ServerContextKeys.CONNECTION_CONTEXT, new GrpcConnectionContextImpl(connectionContext));
            if (httpHeaders.contains(GRPC_TIMEOUT)) {
                long timeoutNanos;
                try {
                    timeoutNanos = GrpcHeadersUtil.decodeTimeout(httpHeaders.get(GRPC_TIMEOUT).asString().get());
                } catch (IllegalArgumentException _) {
                    serverCall.close(Status.INVALID_ARGUMENT.withDescription("Invalid grpc-timeout header"), new Metadata());
                    return;
                }
                callContext = context.withDeadlineAfter(timeoutNanos, TimeUnit.NANOSECONDS, DEADLINE_EXECUTOR);
            } else {
                callContext = context.withCancellation();
            }
            if (callClosed()) {
                cancelContext(Status.CANCELLED.asRuntimeException());
                return;
            }
            callContext.addListener(_ -> {
                CancellableOutbound write = pendingWrite.get();
                if (write != null) {
                    write.cancel();
                }
                if (!callClosed()) {
                    callCancelled = true;
                    inboundLock.lock();
                    try {
                        readyPending = false;
                        pendingRequest = null;
                        halfClosePending = false;
                        numMessages = 0;
                        inboundChanged.signalAll();
                    } finally {
                        inboundLock.unlock();
                    }
                    streamEventNotifier.run();
                }
            }, Runnable::run);
            if (callContext.isCancelled()) {
                serverCall.close(Contexts.statusFromCancelled(callContext), new Metadata());
                return;
            }

            // setup compression
            initCompression(serverCall, httpHeaders);
            if (callClosed()) {
                return;
            }

            // init metrics
            if (grpcConfig.enableMetrics()) {
                initMetrics();
                startMillis = System.currentTimeMillis();
                methodMetrics.callStarted.increment();
            }

            inboundLock.lock();
            try {
                inboundDraining = true;
            } finally {
                inboundLock.unlock();
            }
            try {
                if (!callClosed()) {
                    listener = Contexts.interceptCall(callContext, serverCall, GrpcHeadersUtil.toMetadata(headers),
                                                      route.callHandler());
                }
                inboundLock.lock();
                try {
                    if (!callClosed() && !callContext.isCancelled() && !listenerTerminated && terminalPending == null) {
                        readyPending = true;
                    }
                    bytesReceived = 0L;
                } finally {
                    inboundLock.unlock();
                }
            } finally {
                inboundLock.lock();
                try {
                    inboundDraining = false;
                } finally {
                    inboundLock.unlock();
                }
            }
            serverCall.closeCancelled();
            flushQueue();
        } catch (CloseConnectionException e) {
            cancelContext(e);
            throw e;
        } catch (Throwable e) {
            cancelContext(e);
            if (isPeerCancellation(e)) {
                throw new ServerConnectionException("gRPC call cancelled by remote peer", e);
            }
            LOGGER.log(ERROR, "Failed to initialize grpc protocol handler", e);
            throw e;
        }
    }

    @Override
    public Http2StreamState streamState() {
        return currentStreamState.get();
    }

    @Override
    public void onStreamEvent(Runnable notifier) {
        streamEventNotifier = Objects.requireNonNull(notifier);
        if (callContext != null && callContext.isCancelled() && !callClosed()) {
            notifier.run();
        }
    }

    @Override
    public void streamEvent() {
        GrpcServerCall call = serverCall;
        if (call != null) {
            call.closeCancelled();
        }
    }

    @Override
    public void onStreamClosed(Runnable listener) {
        boolean deliver;
        inboundLock.lock();
        try {
            streamCloseListener = Objects.requireNonNull(listener);
            deliver = currentStreamState.get() == CLOSED && !streamCloseDelivered;
            if (deliver) {
                streamCloseDelivered = true;
            }
        } finally {
            inboundLock.unlock();
        }
        if (deliver) {
            listener.run();
        }
    }

    @Override
    public void close() {
        close(false);
    }

    @Override
    public void streamFinished() {
        close(false);
        inboundLock.lock();
        try {
            // Transport teardown can reach this runner before a concurrent reset cancels terminal publication.
            while (callState.get() == CallState.COMPLETING) {
                inboundChanged.awaitUninterruptibly();
            }
        } finally {
            inboundLock.unlock();
        }
        if (callState.get() == CallState.CANCELLED) {
            try {
                cancelContext(Status.CANCELLED.asRuntimeException());
            } finally {
                scheduleTerminal(ListenerTerminal.CANCEL);
            }
        }
    }

    private void updateStreamState(Http2StreamState next) {
        Http2StreamState state = currentStreamState.updateAndGet(current -> nextStreamState(current, next));
        Runnable listener = null;
        if (state == CLOSED) {
            inboundLock.lock();
            try {
                if (!streamCloseDelivered && streamCloseListener != null) {
                    streamCloseDelivered = true;
                    listener = streamCloseListener;
                }
            } finally {
                inboundLock.unlock();
            }
        }
        if (listener != null) {
            listener.run();
        }
    }

    /**
     * An RST stream frame was received, or the HTTP/2 connection closed before initialization completed.
     * Proper synchronization is required because this may run on the connection or stream thread.
     *
     * @param rstStream RST stream frame
     */
    @Override
    public void rstStream(Http2RstStream rstStream) {
        close(true);
    }

    @Override
    public void windowUpdate(Http2WindowUpdate update) {
    }

    /**
     * Data received from HTTP/2 layer. Data may contain a partial gRPC request
     * or more than one request, making logic a bit more difficult.
     *
     * @param header frame header
     * @param data   frame data
     */
    @Override
    public void data(Http2FrameHeader header, BufferData data) {
        try {
            Http2StreamState state = currentStreamState.get();
            if (state == Http2StreamState.CLOSED) {
                return;
            }
            if (state == Http2StreamState.HALF_CLOSED_LOCAL) {
                if (header.flags(Http2FrameTypes.DATA).endOfStream()) {
                    updateStreamState(Http2StreamState.HALF_CLOSED_REMOTE);
                }
                return;
            }

            // check for any unread data received before
            BufferData newData;
            if (unreadBufferData != null) {
                newData = BufferData.create(unreadBufferData, data);
                unreadBufferData = null;
            } else {
                newData = data;
            }

            // process 0 or more requests from data
            while (newData.available() > 0) {
                // start of new request?
                if (entityBytes == null) {
                    if (newData.available() >= GRPC_HEADER_SIZE) {
                        int compressionFlag = newData.read();
                        if (compressionFlag != 0 && compressionFlag != 1) {
                            closeOnException(Status.INTERNAL
                                                     .withDescription("Invalid gRPC compression flag: " + compressionFlag)
                                                     .asRuntimeException(),
                                             header);
                            return;
                        }
                        entityCompressed = (compressionFlag == 1);
                        entityBytesLeft = newData.readUnsignedInt32();
                        int maxReadBufferSize = grpcConfig.maxReadBufferSize();
                        if (entityBytesLeft > maxReadBufferSize) {
                            var exception = Status.RESOURCE_EXHAUSTED
                                    .withDescription(MAX_MESSAGE_SIZE_EXCEEDED)
                                    .asRuntimeException();
                            LOGGER.log(DEBUG, MAX_MESSAGE_SIZE_EXCEEDED
                                    + ", maximum bytes: " + maxReadBufferSize
                                    + ", declared message bytes: " + entityBytesLeft
                                    + ", data bytes: " + data.available());
                            closeOnException(exception, header);
                            return;
                        }
                        entityBytes = allocateReadBuffer((int) entityBytesLeft);
                    } else {
                        unreadBufferData = newData;
                        return;     // need more for gRPC header
                    }
                }

                // append data to current entity
                int writableNow = (int) Math.min(entityBytesLeft, newData.available());
                entityBytes.write(newData, writableNow);
                entityBytesLeft -= writableNow;

                // is the entity complete?
                if (entityBytesLeft == 0) {
                    // fail if compressed and no decompressor
                    if (entityCompressed && decompressor == null) {
                        throw Status.INTERNAL.withDescription("Compressed gRPC message without a request decompressor")
                                .asRuntimeException();
                    }

                    // read and possibly decompress data
                    bytesReceived += entityBytes.available();
                    InputStream is = new BufferDataInputStream(entityBytes);
                    REQ request = route.method().parseRequest(entityCompressed ? decompressor.decompress(is) : is);
                    entityCompressed = false;
                    long messageSequence = 0;
                    inboundLock.lock();
                    try {
                        if (!callClosed() && !callCancelled && !listenerTerminated && terminalPending == null) {
                            if (pendingRequest != null) {
                                throw new IllegalStateException("Previous gRPC request is still pending");
                            }
                            pendingRequest = request;
                            messageSequence = ++messagesQueued;
                        }
                    } finally {
                        inboundLock.unlock();
                    }
                    flushQueue();

                    if (messageSequence == 0) {
                        entityBytes = null;
                        break;
                    }

                    inboundLock.lock();
                    try {
                        while (messagesDelivered < messageSequence
                                && !listenerTerminated
                                && !callClosed()
                                && !callCancelled
                                && terminalPending == null) {
                            inboundChanged.await();
                        }
                        if (messagesDelivered < messageSequence) {
                            entityBytes = null;
                            break;
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new ServerConnectionException("Interrupted while waiting for gRPC message demand", e);
                    } finally {
                        inboundLock.unlock();
                    }
                    entityBytes = null;
                }
            }

            // if EOS then half close remote
            if (header.flags(Http2FrameTypes.DATA).endOfStream()) {
                inboundLock.lock();
                try {
                    if (!callClosed() && !callCancelled && !listenerTerminated && terminalPending == null) {
                        halfClosePending = true;
                    }
                } finally {
                    inboundLock.unlock();
                }
                flushQueue();
                updateStreamState(Http2StreamState.HALF_CLOSED_REMOTE);
                // update metrics
                if (grpcConfig.enableMetrics()) {
                    methodMetrics.recvMessageSize.record(bytesReceived);
                }
            }
        } catch (CloseConnectionException e) {
            throw e;
        } catch (Exception e) {
            if (isPeerCancellation(e)) {
                throw new ServerConnectionException("gRPC call cancelled by remote peer", e);
            }
            closeOnException(e, header);
            LOGGER.log(ERROR, "Failed to process grpc request, data bytes: " + data.available(), e);
        }
    }

    BufferData allocateReadBuffer(int length) {
        readBufferData.reset();
        int capacity = readBufferData.capacity();
        if (length > capacity) {
            readBufferData = BufferData.create(length);
        }
        return readBufferData;
    }

    void initCompression(ServerCall<REQ, RES> serverCall, Headers httpHeaders) {
        if (grpcConfig.enableCompression()) {
            // check for encoding and respond using same algorithm
            if (httpHeaders.contains(GRPC_ENCODING)) {
                Header grpcEncoding = httpHeaders.get(GRPC_ENCODING);
                String encoding = grpcEncoding.asString().get();
                decompressor = DECOMPRESSOR_REGISTRY.lookupDecompressor(encoding);
                compressor = COMPRESSOR_REGISTRY.lookupCompressor(encoding);

                // report encoding not supported
                if (decompressor == null || compressor == null) {
                    Metadata metadata = new Metadata();
                    Set<String> encodings = DECOMPRESSOR_REGISTRY.getAdvertisedMessageEncodings();
                    metadata.put(Metadata.Key.of(GRPC_ACCEPT_ENCODING.defaultCase(), Metadata.ASCII_STRING_MARSHALLER),
                                 String.join(",", encodings));
                    serverCall.close(Status.UNIMPLEMENTED, metadata);
                    updateStreamState(Http2StreamState.CLOSED);  // stops processing
                    return;
                }
            } else if (httpHeaders.contains(GRPC_ACCEPT_ENCODING)) {
                Header acceptEncoding = httpHeaders.get(GRPC_ACCEPT_ENCODING);

                // check for matching encoding
                for (String encoding : acceptEncoding.allValues()) {
                    compressor = COMPRESSOR_REGISTRY.lookupCompressor(encoding);
                    if (compressor != null) {
                        break;      // response encoding does not select the request decompressor
                    }
                }
            }
        }

        // special handling for identity compressor
        identityCompressor = (compressor == null || compressor instanceof Codec.Identity);
    }

    boolean identityCompressor() {
        return identityCompressor;
    }

    private boolean isPeerCancellation(Throwable throwable) {
        return callCancelled && Status.fromThrowable(throwable).getCode() == Status.Code.CANCELLED;
    }

    private void closeOnException(Throwable throwable, Http2FrameHeader header) {
        if (header.flags(Http2FrameTypes.DATA).endOfStream()) {
            updateStreamState(Http2StreamState.HALF_CLOSED_REMOTE);
        }

        ServerCall<REQ, RES> call = serverCall;
        if (call != null && currentStreamState.get() != CLOSED) {
            Metadata trailers = Status.trailersFromThrowable(throwable);
            call.close(Status.fromThrowable(throwable), trailers == null ? new Metadata() : trailers);
        }
    }

    private void writeHeaders(Http2Headers http2Headers, HeaderFlags flags) {
        try {
            streamWriter.writeHeaders(http2Headers, streamId, flags, outboundFlowControl());
        } catch (UncheckedIOException e) {
            throw new ServerConnectionException("Failed to write grpc response headers", e);
        }
    }

    private void writeData(Http2FrameData frameData) {
        if (callContext == null || callContext.getDeadline() == null) {
            streamWriter.writeData(frameData, outboundFlowControl());
            return;
        }
        var outbound = new CancellableOutbound(outboundFlowControl());
        pendingWrite.set(outbound);
        if (callContext.isCancelled() || callClosed()) {
            outbound.cancel();
        }
        boolean interrupted = Thread.currentThread().isInterrupted();
        try {
            streamWriter.writeData(frameData, outbound);
        } catch (CancellationException e) {
            if (!outbound.cancelled) {
                throw e;
            }
            // The deadline handler sends the final status after the writer exits.
        } catch (Http2Exception e) {
            if (!outbound.cancelled || e.code() != Http2ErrorCode.CANCEL || e.getCause() != null) {
                throw e;
            }
            // Native fragment checks can observe our cancellation before the outbound wrapper does.
            // Let the deadline handler publish its status without an additional HTTP/2 reset.
        } finally {
            pendingWrite.compareAndSet(outbound, null);
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private boolean callClosed() {
        return callState.get() != CallState.OPEN;
    }

    private FlowControl.Outbound outboundFlowControl() {
        return flowControl == null ? FlowControl.Outbound.NOOP : flowControl.outbound();
    }

    private void cancelContext(Throwable cause) {
        cancelPendingOperations();
        Context.CancellableContext context = callContext;
        if (context != null) {
            context.cancel(cause);
        }
    }

    private void cancelPendingOperations() {
        try {
            CancellableOutbound write = pendingWrite.get();
            if (write != null) {
                write.cancel();
            }
        } finally {
            inboundLock.lock();
            try {
                readyPending = false;
                pendingRequest = null;
                halfClosePending = false;
                numMessages = 0;
                inboundChanged.signalAll();
            } finally {
                inboundLock.unlock();
            }
        }
    }

    private void addNumMessages(int n) {
        inboundLock.lock();
        try {
            if (!callClosed() && !callCancelled && !listenerTerminated && terminalPending == null) {
                numMessages += n;
            }
        } finally {
            inboundLock.unlock();
        }
    }

    private void flushQueue() {
        inboundLock.lock();
        try {
            if (inboundDraining || listener == null || listenerTerminated) {
                return;
            }
            inboundDraining = true;
        } finally {
            inboundLock.unlock();
        }

        boolean finished = false;
        try {
            while (true) {
                REQ request = null;
                boolean ready = false;
                boolean halfClose = false;
                ListenerTerminal terminal = null;
                inboundLock.lock();
                try {
                    if (terminalPending != null) {
                        terminal = terminalPending;
                        terminalPending = null;
                        listenerTerminated = true;
                        readyPending = false;
                        pendingRequest = null;
                        halfClosePending = false;
                        numMessages = 0;
                        inboundChanged.signalAll();
                    } else if (readyPending) {
                        readyPending = false;
                        ready = true;
                    } else if (pendingRequest != null && numMessages > 0) {
                        numMessages--;
                        request = pendingRequest;
                        pendingRequest = null;
                    } else if (pendingRequest == null && halfClosePending) {
                        halfClosePending = false;
                        halfClose = true;
                    } else {
                        inboundDraining = false;
                        finished = true;
                        return;
                    }
                } finally {
                    inboundLock.unlock();
                }
                if (terminal == ListenerTerminal.CANCEL) {
                    listener.onCancel();
                    return;
                } else if (terminal == ListenerTerminal.COMPLETE) {
                    listener.onComplete();
                    return;
                } else if (ready) {
                    listener.onReady();
                } else if (request != null) {
                    try {
                        listener.onMessage(request);
                    } finally {
                        inboundLock.lock();
                        try {
                            messagesDelivered++;
                            inboundChanged.signalAll();
                        } finally {
                            inboundLock.unlock();
                        }
                    }
                } else if (halfClose) {
                    listener.onHalfClose();
                }
            }
        } finally {
            if (!finished) {
                inboundLock.lock();
                try {
                    inboundDraining = false;
                } finally {
                    inboundLock.unlock();
                }
            }
        }
    }

    private void scheduleTerminal(ListenerTerminal terminal) {
        inboundLock.lock();
        try {
            if (!listenerTerminated
                    && (terminalPending == null || terminal == ListenerTerminal.CANCEL)) {
                terminalPending = terminal;
                readyPending = false;
                pendingRequest = null;
                halfClosePending = false;
                numMessages = 0;
                inboundChanged.signalAll();
            }
        } finally {
            inboundLock.unlock();
        }
        flushQueue();
    }

    /**
     * Ensures that if moving to a HALF_CLOSE state we can reach the CLOSED state
     * if already on the other HALF_CLOSE state. Reaching CLOSED state is necessary
     * for {@code io.helidon.webserver.http2.Http2ConnectionStreams} to remove
     * streams from its map.
     *
     * @param desiredStreamState desired new state
     * @return actual next state
     */
    static Http2StreamState nextStreamState(Http2StreamState currentStreamState,
                                            Http2StreamState desiredStreamState) {
        if (currentStreamState == Http2StreamState.CLOSED) {
            return Http2StreamState.CLOSED;
        }
        return switch (desiredStreamState) {
            case HALF_CLOSED_LOCAL -> currentStreamState == Http2StreamState.HALF_CLOSED_REMOTE
                    ? Http2StreamState.CLOSED
                    : Http2StreamState.HALF_CLOSED_LOCAL;
            case HALF_CLOSED_REMOTE -> currentStreamState == Http2StreamState.HALF_CLOSED_LOCAL
                    ? Http2StreamState.CLOSED
                    : Http2StreamState.HALF_CLOSED_REMOTE;
            default -> desiredStreamState;
        };
    }

    GrpcServerCall createServerCall() {
        return new GrpcServerCall();
    }

    private void close(boolean peerReset) {
        // Normal END_STREAM cleanup may close the sub-protocol while terminal headers are still being written.
        // Only a peer reset can cancel that terminal publication.
        boolean cancelled = callState.compareAndSet(CallState.OPEN, CallState.CANCELLED)
                || (peerReset && callState.compareAndSet(CallState.COMPLETING, CallState.CANCELLED));
        if (cancelled) {
            callCancelled = true;
            // An active service callback can wait for Context cancellation, preventing streamFinished from running.
            if (callContext != null) {
                TRANSPORT_CANCELLATION_THREADS.newThread(() -> cancelContext(Status.CANCELLED.asRuntimeException())).start();
            }
        }
        // Publish cancellation before waking the stream runner for application cleanup.
        try {
            updateStreamState(CLOSED);
        } finally {
            if (cancelled) {
                cancelPendingOperations();
            }
        }
    }

    /**
     * Initializes gRPC server metrics for the method being invoked. Note that
     * duration and size metrics are currently recorded only for successful calls,
     * using the ok tag. If a call fails, it will only increment the number
     * of started calls, but not record any of the other metrics.
     */
    private void initMetrics() {
        String methodName = route.method().getFullMethodName();
        methodMetrics = metrics.methodMetrics().computeIfAbsent(methodName, name -> {
            GrpcProtocolSelector.MetricsOwner owner = metrics.owner().get();
            MetricsFactory metricsFactory = owner.factory();
            MeterRegistry meterRegistry = owner.registry();

            Tag okTag = metricsFactory.tagCreate("grpc.status", "OK");
            Tag grpcMethod = metricsFactory.tagCreate("grpc.method", name);

            Counter callStarted = meterRegistry.getOrCreate(
                    metricsFactory.counterBuilder("grpc.server.call.started")
                            .tags(List.of(grpcMethod))
                            .origin(GrpcRouting.class.getName()));

            Timer callDuration = meterRegistry.getOrCreate(
                    metricsFactory.timerBuilder("grpc.server.call.duration")
                            .baseUnit(Timer.BaseUnits.MILLISECONDS)
                            .tags(List.of(grpcMethod, okTag))
                            .origin(GrpcRouting.class.getName()));

            DistributionSummary sentMessageSize = meterRegistry.getOrCreate(
                    metricsFactory.distributionSummaryBuilder(
                                    "grpc.server.call.sent_total_compressed_message_size",
                                    metricsFactory.distributionStatisticsConfigBuilder())
                            .tags(List.of(grpcMethod, okTag))
                            .origin(GrpcRouting.class.getName()));

            DistributionSummary recvMessageSize = meterRegistry.getOrCreate(
                    metricsFactory.distributionSummaryBuilder(
                                    "grpc.server.call.rcvd_total_compressed_message_size",
                                    metricsFactory.distributionStatisticsConfigBuilder())
                            .tags(List.of(grpcMethod, okTag))
                            .origin(GrpcRouting.class.getName()));

            return new MethodMetrics(callStarted, callDuration, sentMessageSize, recvMessageSize);
        });
    }

    static String encodeStatusDescription(String description) {
        int length = description.length();
        for (int i = 0; i < length; i++) {
            if (requiresStatusEscape(description.charAt(i), i, length)) {
                return percentEncodeStatusBytes(description.getBytes(StandardCharsets.UTF_8));
            }
        }
        return description;
    }

    private static boolean requiresStatusEscape(int value, int index, int length) {
        // gRPC permits spaces, but HTTP/2 field values cannot start or end with one.
        return value < ' ' || value > '~' || value == '%' || (value == ' ' && (index == 0 || index == length - 1));
    }

    private static String percentEncodeStatusBytes(byte[] bytes) {
        StringBuilder encoded = new StringBuilder(bytes.length);
        for (int i = 0; i < bytes.length; i++) {
            int b = Byte.toUnsignedInt(bytes[i]);
            if (requiresStatusEscape(b, i, bytes.length)) {
                encoded.append('%');
                HEX.toHexDigits(encoded, bytes[i]);
            } else {
                encoded.append((char) b);
            }
        }
        return encoded.toString();
    }

    private enum ListenerTerminal {
        CANCEL,
        COMPLETE
    }

    private enum CallState {
        OPEN,
        COMPLETING,
        COMPLETED,
        CANCELLED
    }

    record MethodMetrics(Counter callStarted,
                         Timer callDuration,
                         DistributionSummary sentMessageSize,
                         DistributionSummary recvMessageSize) { }

    /**
     * An input stream that can return its length. gRPC parsers can use this extra
     * knowledge for optimizations. It can also copy a byte array directly on a
     * single read.
     */
    static class BufferDataInputStream extends InputStream implements KnownLength, Drainable {
        private final BufferData bufferData;

        BufferDataInputStream(BufferData bufferData) {
            this.bufferData = bufferData;
        }

        @Override
        public int read() {
            // BufferData.read() throws when exhausted; InputStream requires -1 at EOF
            return bufferData.available() > 0 ? bufferData.read() : -1;
        }

        @Override
        public int read(byte[] b) {
            Objects.requireNonNull(b);
            if (b.length == 0) {
                return 0;
            }
            // BufferData.read(byte[]) returns 0 when exhausted; InputStream requires -1 at EOF
            return bufferData.available() == 0 ? -1 : bufferData.read(b);
        }

        @Override
        public int read(byte[] b, int off, int len) {
            Objects.checkFromIndexSize(off, len, Objects.requireNonNull(b).length);
            if (len == 0) {
                return 0;
            }
            // BufferData.read(byte[],int,int) returns 0 when exhausted; InputStream requires -1 at EOF
            return bufferData.available() == 0 ? -1 : bufferData.read(b, off, len);
        }

        @Override
        public int available() {
            return bufferData.available();
        }

        @Override
        public int drainTo(OutputStream target) {
            int count = bufferData.available();
            bufferData.writeTo(target);
            return count;
        }

        @Override
        public long skip(long n) {
            // advance readPosition directly; avoids the default read()-in-a-loop
            if (n <= 0) {
                return 0;
            }
            int toSkip = (int) Math.min(bufferData.available(), n);
            bufferData.skip(toSkip);
            return toSkip;
        }

        @Override
        public byte[] readAllBytes() {
            // single exact-size allocation; avoids the default growing-array loop
            return bufferData.readBytes();
        }
    }

    private static final class CancellableOutbound implements FlowControl.Outbound {
        private final FlowControl.Outbound delegate;

        private volatile boolean cancelled;

        private CancellableOutbound(FlowControl.Outbound delegate) {
            this.delegate = delegate;
        }

        @Override
        public void decrementWindowSize(int decrement) {
            delegate.decrementWindowSize(decrement);
        }

        @Override
        public void resetStreamWindowSize(int size) {
            delegate.resetStreamWindowSize(size);
        }

        @Override
        public int getRemainingWindowSize() {
            if (cancelled) {
                throw new CancellationException();
            }
            return delegate.getRemainingWindowSize();
        }

        @Override
        public long incrementStreamWindowSize(int increment) {
            return delegate.incrementStreamWindowSize(increment);
        }

        @Override
        public Http2FrameData[] cut(Http2FrameData frame) {
            if (cancelled) {
                throw new CancellationException();
            }
            return delegate.cut(frame);
        }

        @Override
        public void blockTillUpdate() {
            if (cancelled) {
                throw new CancellationException();
            }
            try {
                delegate.blockTillUpdate();
            } catch (RuntimeException e) {
                if (!cancelled) {
                    throw e;
                }
            }
            if (cancelled) {
                throw new CancellationException();
            }
        }

        @Override
        public int maxFrameSize() {
            return delegate.maxFrameSize();
        }

        private void cancel() {
            cancelled = true;
            // Retire only this stream's waits; never interrupt the caller or close shared connection credit.
            delegate.streamClosed();
        }
    }

    private final class GrpcServerCall extends ServerCall<REQ, RES> {

        private long bytesSent;
        private boolean headersSent;
        private BufferData writeBufferData = BufferData.growing(INITIAL_BUFFER_SIZE);

        @Override
        public void request(int numMessages) {
            addNumMessages(numMessages);
            flushQueue();
        }

        @Override
        public void sendHeaders(Metadata headers) {
            responseLock.lock();
            try {
                if (callClosed() || callCancelled) {
                    return;
                }
                // prepare response headers
                WritableHeaders<?> writable = WritableHeaders.create();
                GrpcHeadersUtil.updateHeaders(writable, headers);
                writable.set(GRPC_CONTENT_TYPE);

                // set encoding header based on negotiation
                if (compressor == null) {
                    writable.set(GRPC_ENCODING_IDENTITY);
                } else {
                    writable.set(HeaderValues.createCached(GRPC_ENCODING, compressor.getMessageEncoding()));
                }

                // write headers frame
                Http2Headers http2Headers = Http2Headers.create(writable);
                http2Headers.status(io.helidon.http.Status.OK_200);
                writeHeaders(http2Headers, HeaderFlags.create(END_OF_HEADERS));
                headersSent = true;
            } finally {
                responseLock.unlock();
                closeCancelled();
            }
        }

        @Override
        public void sendMessage(RES message) {
            if (callClosed() || callCancelled) {
                return;
            }
            try (InputStream inputStream = route.method().streamResponse(message)) {
                // prepare buffer for writing
                BufferData bufferData;
                if (identityCompressor && inputStream instanceof KnownLength knownLength) {
                    int bytesLength = knownLength.available();
                    bufferData = allocateWriteBuffer(GRPC_HEADER_SIZE + bytesLength);
                    bufferData.write(0);        // 0 for identity compressor
                    bufferData.writeUnsignedInt32(bytesLength);
                    bufferData.readFrom(inputStream);
                } else {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    if (identityCompressor) {
                        inputStream.transferTo(baos);
                    } else {
                        try (OutputStream os = compressor.compress(baos)) {
                            inputStream.transferTo(os);
                        }
                    }
                    byte[] bytes = baos.toByteArray();
                    bufferData = allocateWriteBuffer(GRPC_HEADER_SIZE + bytes.length);
                    bufferData.write(identityCompressor ? 0 : 1);
                    bufferData.writeUnsignedInt32(bytes.length);
                    bufferData.write(bytes);
                }

                // create data frame, EOS sent in close with trailers
                int writeLength = bufferData.available();
                Http2FrameHeader header = Http2FrameHeader.create(writeLength,
                                                                  Http2FrameTypes.DATA,
                                                                  DATA_FLAGS_ZERO,
                                                                  streamId);

                responseLock.lock();
                try {
                    if (!callClosed() && !callCancelled) {
                        writeData(new Http2FrameData(header, bufferData));
                        bytesSent += writeLength;
                    }
                } finally {
                    responseLock.unlock();
                    closeCancelled();
                }
            } catch (UncheckedIOException e) {
                throw new ServerConnectionException("Failed to write grpc response data", e);
            } catch (IOException e) {
                callCancelled = true;
                cancelContext(e);
                scheduleTerminal(ListenerTerminal.CANCEL);
                LOGGER.log(ERROR, "Failed to respond to grpc request: " + route.method(), e);
            }
        }

        @Override
        public void close(Status status, Metadata trailers) {
            close(status, trailers, false);
        }

        @Override
        public boolean isCancelled() {
            return callCancelled || currentStreamState.get() == Http2StreamState.CLOSED;
        }

        @Override
        public Attributes getAttributes() {
            // gRPC security reads peer addresses from the standard gRPC transport attributes.
            return Attributes.newBuilder()
                    .set(Grpc.TRANSPORT_ATTR_REMOTE_ADDR, connectionContext.remotePeer().address())
                    .set(Grpc.TRANSPORT_ATTR_LOCAL_ADDR, connectionContext.localPeer().address()).build();
        }

        @Override
        public MethodDescriptor<REQ, RES> getMethodDescriptor() {
            return route.method();
        }

        private void closeCancelled() {
            if (callContext != null && callContext.isCancelled() && !callClosed()) {
                close(Contexts.statusFromCancelled(callContext), new Metadata(), true);
            }
        }

        private void close(Status status, Metadata trailers, boolean cancellation) {
            boolean closed = false;
            boolean completionFinalized = false;
            // Let Context notify its remaining listeners while an inline response write is active.
            // That response operation retries cancellation after releasing its lock and completing its frame.
            if (cancellation && responseLock.isHeldByCurrentThread()) {
                return;
            }
            if (!responseLock.tryLock()) {
                if (cancellation) {
                    return;
                }
                responseLock.lock();
            }
            try {
                boolean cancelled = callContext != null && callContext.isCancelled();
                if (!callState.compareAndSet(CallState.OPEN, cancelled ? CallState.CANCELLED : CallState.COMPLETING)) {
                    return;
                }
                closed = true;
                if (cancelled) {
                    status = Contexts.statusFromCancelled(callContext);
                    callCancelled = true;
                }
                // Security interceptors can reject the call before startCall returns a listener.
                Http2StreamState closeState = listener == null ? CLOSED : HALF_CLOSED_LOCAL;
                WritableHeaders<?> writable = WritableHeaders.create();
                if (!headersSent) {
                    writable.set(GRPC_CONTENT_TYPE);
                }
                GrpcHeadersUtil.updateHeaders(writable, trailers);
                writable.set(HeaderValues.create(GrpcStatus.STATUS_NAME, status.getCode().value()));
                String description = status.getDescription();
                if (description != null) {
                    writable.set(HeaderValues.create(GrpcStatus.MESSAGE_NAME, encodeStatusDescription(description)));
                }

                // write headers frame with trailers and EOS
                Http2Headers http2Headers = Http2Headers.create(writable);
                if (!headersSent) {
                    http2Headers.status(io.helidon.http.Status.OK_200);
                }
                boolean trailersWritten = false;
                try {
                    writeHeaders(http2Headers, HeaderFlags.create(END_OF_HEADERS | END_OF_STREAM));
                    trailersWritten = true;
                } catch (CloseConnectionException e) {
                    callCancelled = true;
                    callState.set(CallState.CANCELLED);
                } catch (RuntimeException | Error e) {
                    callCancelled = true;
                    callState.set(CallState.CANCELLED);
                    throw e;
                } finally {
                    callState.compareAndSet(CallState.COMPLETING, CallState.COMPLETED);
                    completionFinalized = true;
                    updateStreamState(closeState);
                }
                // A concurrent reset can cancel the listener after successful terminal publication.
                if (trailersWritten && status.isOk() && methodMetrics != null) {
                    methodMetrics.sentMessageSize.record(bytesSent);
                    methodMetrics.callDuration.record(Duration.ofMillis(System.currentTimeMillis() - startMillis));
                }
            } finally {
                responseLock.unlock();
                if (closed && !completionFinalized) {
                    callState.compareAndSet(CallState.COMPLETING, CallState.COMPLETED);
                }
                if (closed) {
                    cancelContext(null);
                    scheduleTerminal(callState.get() == CallState.CANCELLED
                            ? ListenerTerminal.CANCEL : ListenerTerminal.COMPLETE);
                }
            }
        }

        private BufferData allocateWriteBuffer(int length) {
            writeBufferData.reset();
            int capacity = writeBufferData.capacity();
            if (length > capacity) {
                writeBufferData = BufferData.create(length);
            }
            return writeBufferData;
        }
    }
}
