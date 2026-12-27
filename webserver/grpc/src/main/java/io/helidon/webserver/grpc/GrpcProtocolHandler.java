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
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import io.helidon.common.LazyValue;
import io.helidon.common.buffers.BufferData;
import io.helidon.grpc.core.GrpcHeadersUtil;
import io.helidon.http.Header;
import io.helidon.http.HeaderName;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.Headers;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.FlowControl;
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
import io.helidon.metrics.api.Metrics;
import io.helidon.metrics.api.Tag;
import io.helidon.metrics.api.Timer;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ServerConnectionException;
import io.helidon.webserver.http2.spi.Http2ResetTask;
import io.helidon.webserver.http2.spi.Http2SubProtocolSelector;

import io.grpc.Attributes;
import io.grpc.Codec;
import io.grpc.Compressor;
import io.grpc.CompressorRegistry;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Decompressor;
import io.grpc.DecompressorRegistry;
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
import static io.helidon.metrics.api.Meter.Scope.VENDOR;
import static java.lang.System.Logger.Level.ERROR;

class GrpcProtocolHandler<REQ, RES> implements Http2SubProtocolSelector.SubProtocolHandler {
    private static final System.Logger LOGGER = System.getLogger(GrpcProtocolHandler.class.getName());

    private static final HeaderName GRPC_ENCODING = HeaderNames.create("grpc-encoding");
    private static final HeaderName GRPC_ACCEPT_ENCODING = HeaderNames.create("grpc-accept-encoding");
    private static final HeaderName GRPC_TIMEOUT = HeaderNames.create("grpc-timeout");
    private static final Header GRPC_CONTENT_TYPE = HeaderValues.createCached(CONTENT_TYPE, "application/grpc");
    private static final Header GRPC_ENCODING_IDENTITY = HeaderValues.createCached(GRPC_ENCODING, "identity");

    private static final DataFlags DATA_FLAGS_ZERO = DataFlags.create(0);

    private static final DecompressorRegistry DECOMPRESSOR_REGISTRY = DecompressorRegistry.getDefaultInstance();
    private static final CompressorRegistry COMPRESSOR_REGISTRY = CompressorRegistry.getDefaultInstance();

    private static final Tag OK_TAG = Tag.create("grpc.status", "OK");

    private static final LazyValue<Map<String, MethodMetrics>> METHOD_METRICS = LazyValue.create(ConcurrentHashMap::new);

    private static final int GRPC_HEADER_SIZE = 5;
    private static final int INITIAL_BUFFER_SIZE = 16 * 1024;

    private static final ScheduledThreadPoolExecutor DEADLINE_EXECUTOR = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("grpc-server-deadline", 0).factory()) {
        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            // Context cancellation can invoke application listeners. Keep them off the shared timer thread.
            return super.schedule(() -> Thread.startVirtualThread(command), delay, unit);
        }
    };

    static {
        DEADLINE_EXECUTOR.setRemoveOnCancelPolicy(true);
    }

    private final ConnectionContext connectionContext;
    private final Http2Headers headers;
    private volatile Http2StreamWriter streamWriter;
    private final int streamId;
    private final GrpcRouteHandler<REQ, RES> route;
    private final AtomicInteger numMessages = new AtomicInteger();
    private final LinkedBlockingQueue<REQ> listenerQueue = new LinkedBlockingQueue<>();
    private final StreamFlowControl flowControl;
    private final GrpcConfig grpcConfig;
    private final boolean cancellableWrites;
    private final AtomicReference<CallState> callState = new AtomicReference<>(CallState.OPEN);
    private final ReentrantLock responseLock = new ReentrantLock();
    private final ReentrantLock listenerLock = new ReentrantLock();
    private final AtomicReference<CompletableFuture<Boolean>> applicationAbort = new AtomicReference<>();
    private volatile Supplier<CompletionStage<Boolean>> transportReset;
    private final AtomicReference<CancellableOutbound> pendingWrite = new AtomicReference<>();
    private final AtomicReference<Http2StreamState> currentStreamState = new AtomicReference<>();

    private volatile ServerCall.Listener<REQ> listener;
    private volatile Context.CancellableContext callContext;
    private volatile boolean listenerNotificationReady;
    private boolean listenerNotified;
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

    private volatile boolean callCancelled;

    GrpcProtocolHandler(ConnectionContext connectionContext,
                        Http2Headers headers,
                        Http2StreamWriter streamWriter,
                        int streamId,
                        StreamFlowControl flowControl,
                        Http2StreamState currentStreamState,
                        GrpcRouteHandler<REQ, RES> route,
                        GrpcConfig grpcConfig) {
        this(connectionContext, headers, streamWriter, streamId, flowControl, currentStreamState, route, grpcConfig, false);
    }

    GrpcProtocolHandler(ConnectionContext connectionContext,
                        Http2Headers headers,
                        Http2StreamWriter streamWriter,
                        int streamId,
                        StreamFlowControl flowControl,
                        Http2StreamState currentStreamState,
                        GrpcRouteHandler<REQ, RES> route,
                        GrpcConfig grpcConfig,
                        boolean cancellableWrites) {
        this.connectionContext = connectionContext;
        this.headers = headers;
        this.streamWriter = streamWriter;
        this.streamId = streamId;
        this.flowControl = flowControl;
        this.currentStreamState.set(currentStreamState);
        this.route = route;
        this.grpcConfig = grpcConfig;
        this.cancellableWrites = cancellableWrites;
    }

    /**
     * Ensures that if moving to a HALF_CLOSE state we can reach the CLOSED state
     * if already on the other HALF_CLOSE state. Reaching CLOSED state is necessary
     * for {@link io.helidon.webserver.http2.Http2ConnectionStreams} to remove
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

    @Override
    public boolean wantsCancellableWrites() {
        // The deadline path currently passes a different outbound flow controller.
        return cancellableWrites
                && route.method().getType() == MethodDescriptor.MethodType.BIDI_STREAMING
                && Context.current().getDeadline() == null
                && !headers.httpHeaders().contains(GRPC_TIMEOUT);
    }

    @Override
    public void configureCancellableWrites(Http2StreamWriter writer, Supplier<CompletionStage<Boolean>> reset) {
        streamWriter = writer;
        transportReset = reset;
    }

    private CompletionStage<Boolean> abortTransport(Status cause) {
        CompletableFuture<Boolean> signal = new CompletableFuture<>();
        if (!applicationAbort.compareAndSet(null, signal)) {
            return applicationAbort.get().minimalCompletionStage();
        }

        CallState previous = callState.getAndUpdate(state -> state == CallState.COMPLETED ? state : CallState.CANCELLED);
        if (previous == CallState.COMPLETED) {
            signal.complete(false);
            return signal.minimalCompletionStage();
        }

        callCancelled = true;
        CompletionStage<Boolean> retired;
        try {
            retired = transportReset.get();
            currentStreamState.updateAndGet(current -> nextStreamState(current, CLOSED));
        } catch (RuntimeException | Error failure) {
            signal.completeExceptionally(failure);
            return signal.minimalCompletionStage();
        }
        Http2ResetTask.run(retired,
                           cleanup -> Thread.ofVirtual().inheritInheritableThreadLocals(false).start(cleanup),
                           () -> {
                               cancelContext(cause.asRuntimeException());
                               listenerNotificationReady = true;
                               notifyListener();
                           },
                           failure -> LOGGER.log(ERROR, "Failed to notify gRPC transport cancellation", failure))
                .whenComplete((written, failure) -> {
                    if (failure == null) {
                        signal.complete(written);
                    } else {
                        signal.completeExceptionally(failure);
                    }
                });
        return signal.minimalCompletionStage();
    }

    @Override
    public void init() {
        try {
            if (callClosed()) {
                return;
            }
            ServerCall<REQ, RES> serverCall = createServerCall();
            Headers httpHeaders = headers.httpHeaders();

            Context context = Context.current()
                    .withValue(ServerContextKeys.CONNECTION_CONTEXT, new GrpcConnectionContextImpl(connectionContext))
                    .withValue(GrpcCallControl.KEY, transportReset == null ? null : new GrpcCallControl(this::abortTransport));
            if (httpHeaders.contains(GRPC_TIMEOUT)) {
                long timeoutNanos;
                try {
                    timeoutNanos = GrpcHeadersUtil.decodeTimeout(httpHeaders.get(GRPC_TIMEOUT).asString().get());
                } catch (IllegalArgumentException e) {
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
            callContext.addListener(cancelled -> {
                CancellableOutbound write = pendingWrite.get();
                if (write != null) {
                    write.cancel();
                }
                if (!callClosed()) {
                    Thread.startVirtualThread(() -> serverCall.close(Contexts.statusFromCancelled(cancelled), new Metadata()));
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

            listenerLock.lock();
            try {
                if (!callClosed()) {
                    // Preserve the call context for startCall and every subsequent listener callback.
                    listener = Contexts.interceptCall(callContext, serverCall, GrpcHeadersUtil.toMetadata(headers),
                                                      route.callHandler());
                }
                if (!callClosed()) {
                    listener.onReady();
                    bytesReceived = 0L;
                }
            } finally {
                listenerLock.unlock();
                notifyListener();
            }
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

    /**
     * An RST stream framed was received, and it is called in the HTTP/2 connection
     * thread, so proper synchronization is required.
     *
     * @param rstStream RST stream frame
     */
    @Override
    public void rstStream(Http2RstStream rstStream) {
        close();
    }

    @Override
    public void close() {
        currentStreamState.updateAndGet(current -> nextStreamState(current, CLOSED));
        if (callState.compareAndSet(CallState.OPEN, CallState.CANCELLED)) {
            callCancelled = true;
            Thread.startVirtualThread(() -> {
                cancelContext(Status.CANCELLED.asRuntimeException());
                listenerNotificationReady = true;
                notifyListener();
            });
        }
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
                    currentStreamState.updateAndGet(
                            current -> nextStreamState(current, Http2StreamState.HALF_CLOSED_REMOTE));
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
                        entityCompressed = (newData.read() == 1);
                        entityBytesLeft = newData.readUnsignedInt32();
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
                        throw new IllegalStateException("Unable to codec for compressed data");
                    }

                    // read and possibly decompress data
                    bytesReceived += entityBytes.available();
                    InputStream is = new BufferDataInputStream(entityBytes);
                    REQ request = route.method().parseRequest(entityCompressed ? decompressor.decompress(is) : is);
                    entityCompressed = false;
                    listenerQueue.add(request);
                    // Backpressure incoming DATA while another thread owns the callback.
                    listenerLock.lock();
                    try {
                        drainQueue();
                    } finally {
                        listenerLock.unlock();
                        notifyListener();
                    }
                    flushQueue();

                    // reset entityBytes
                    entityBytes = null;
                }
            }

            // if EOS then half close remote
            if (header.flags(Http2FrameTypes.DATA).endOfStream()) {
                listenerLock.lock();
                try {
                    // A competing queue drain may have deferred delivery. Keep requested messages
                    // ahead of half-close while holding the same callback lock.
                    drainQueue();
                    if (!callClosed()) {
                        listener.onHalfClose();
                    }
                } finally {
                    listenerLock.unlock();
                    notifyListener();
                }
                flushQueue();
                currentStreamState.updateAndGet(
                        current -> nextStreamState(current, Http2StreamState.HALF_CLOSED_REMOTE));
                // update metrics
                if (grpcConfig.enableMetrics()) {
                    methodMetrics.recvMessageSize.record(bytesReceived);
                }
            }
        } catch (CloseConnectionException e) {
            cancelContext(e);
            throw e;
        } catch (Exception e) {
            if (isPeerCancellation(e)) {
                cancelContext(e);
                throw new ServerConnectionException("gRPC call cancelled by remote peer", e);
            }
            callCancelled = true;
            cancelContext(e);
            LOGGER.log(ERROR, "Failed to process grpc request, data bytes: " + data.available(), e);
        }
    }

    BufferData allocateReadBuffer(int length) {
        readBufferData.reset();
        int capacity = readBufferData.capacity();
        if (length > capacity) {
            if (length > grpcConfig.maxReadBufferSize()) {
                throw new IllegalStateException("gRPC message size exceeds max read buffer size");
            }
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
                    currentStreamState.updateAndGet(
                            current -> nextStreamState(current, Http2StreamState.CLOSED));  // stops processing
                    return;
                }
            } else if (httpHeaders.contains(GRPC_ACCEPT_ENCODING)) {
                Header acceptEncoding = httpHeaders.get(GRPC_ACCEPT_ENCODING);

                // check for matching encoding
                for (String encoding : acceptEncoding.allValues()) {
                    compressor = COMPRESSOR_REGISTRY.lookupCompressor(encoding);
                    if (compressor != null) {
                        decompressor = DECOMPRESSOR_REGISTRY.lookupDecompressor(encoding);
                        if (decompressor != null) {
                            break;      // found match
                        }
                        compressor = null;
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

    ServerCall<REQ, RES> createServerCall() {
        return new GrpcServerCall();
    }

    private boolean isPeerCancellation(Throwable throwable) {
        return callCancelled && Status.fromThrowable(throwable).getCode() == Status.Code.CANCELLED;
    }

    private boolean callClosed() {
        return callState.get() != CallState.OPEN;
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
        // Only flow-control waits may be interrupted: interrupting socket I/O closes the shared connection.
        var finished = new CountDownLatch(1);
        var outbound = new CancellableOutbound(outboundFlowControl());
        Context grpcContext = Context.current();
        var helidonContext = io.helidon.common.context.Contexts.context();
        var write = new FutureTask<Void>(() -> {
            Runnable action = () -> grpcContext.run(() -> streamWriter.writeData(frameData, outbound));
            if (helidonContext.isPresent()) {
                io.helidon.common.context.Contexts.runInContext(helidonContext.get(), action);
            } else {
                action.run();
            }
            return null;
        });
        pendingWrite.set(outbound);
        if (callContext.isCancelled() || callClosed()) {
            outbound.cancel();
        }
        Thread.startVirtualThread(() -> {
            try {
                write.run();
            } finally {
                finished.countDown();
            }
        });
        boolean interrupted = false;
        try {
            write.get();
        } catch (InterruptedException e) {
            interrupted = true;
            outbound.cancel();
            throw new ServerConnectionException("Interrupted while writing grpc response data", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof CancellationException) {
                // The deadline handler sends the final status after the writer exits.
                return;
            }
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            if (e.getCause() instanceof Error cause) {
                throw cause;
            }
            throw new ServerConnectionException("Failed to write grpc response data", e.getCause());
        } finally {
            // Complete an in-progress DATA frame before trailers, even if the caller was interrupted.
            while (true) {
                try {
                    finished.await();
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                    outbound.cancel();
                }
            }
            pendingWrite.compareAndSet(outbound, null);
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private FlowControl.Outbound outboundFlowControl() {
        return flowControl == null ? FlowControl.Outbound.NOOP : flowControl.outbound();
    }

    private void addNumMessages(int n) {
        numMessages.getAndAdd(n);
    }

    private void flushQueue() {
        if (listenerLock.isHeldByCurrentThread()) {
            return;
        }
        do {
            // A callback may wait for another thread to replenish demand. Let the active
            // callback drain that demand on return instead of making request() wait for it.
            if (!listenerLock.tryLock()) {
                return;
            }
            try {
                drainQueue();
            } finally {
                listenerLock.unlock();
                notifyListener();
            }
            // Demand or data can arrive after the last check while this thread still owns
            // the lock. Recheck after releasing it so those requests cannot be stranded.
        } while (!callClosed() && listener != null && numMessages.get() > 0 && !listenerQueue.isEmpty());
    }

    private void drainQueue() {
        if (listener != null) {
            while (!callClosed() && numMessages.get() > 0) {
                REQ request = listenerQueue.poll();
                if (request == null) {
                    break;
                }
                numMessages.decrementAndGet();
                listener.onMessage(request);
            }
        }
    }

    private void cancelContext(Throwable cause) {
        Context.CancellableContext context = callContext;
        if (context != null) {
            context.cancel(cause);
        }
        listenerQueue.clear();
    }

    private void notifyListener() {
        // An active callback can wait for the thread closing the call. Let that callback deliver
        // the terminal notification after it returns instead of making close() wait for the lock.
        if (!listenerNotificationReady || listenerLock.isHeldByCurrentThread() || !listenerLock.tryLock()) {
            return;
        }
        try {
            if (listener == null || listenerNotified) {
                return;
            }
            listenerNotified = true;
            if (callState.get() == CallState.CANCELLED) {
                listener.onCancel();
            } else {
                listener.onComplete();
            }
        } finally {
            listenerLock.unlock();
        }
    }

    /**
     * Initializes gRPC server metrics for the method being invoked. Note that
     * duration and size metrics are currently recorded only for successful calls,
     * using the {@link #OK_TAG}. If a call fails, it will only increment the number
     * of started calls, but not record any of the other metrics.
     */
    private void initMetrics() {
        String methodName = route.method().getFullMethodName();
        methodMetrics = METHOD_METRICS.get().computeIfAbsent(methodName, name -> {
            MeterRegistry meterRegistry = Metrics.globalRegistry();
            Tag grpcMethod = Tag.create("grpc.method", name);

            Counter.Builder callStartedBuilder = Counter.builder("grpc.server.call.started")
                    .scope(VENDOR)
                    .tags(List.of(grpcMethod));
            Counter callStarted = meterRegistry.getOrCreate(callStartedBuilder);

            Timer.Builder callDurationOkBuilder = Timer.builder("grpc.server.call.duration")
                    .scope(VENDOR)
                    .baseUnit(Timer.BaseUnits.MILLISECONDS)
                    .tags(List.of(grpcMethod, OK_TAG));
            Timer callDuration = meterRegistry.getOrCreate(callDurationOkBuilder);

            DistributionSummary.Builder sendMessageSizeBuilder = DistributionSummary.builder(
                            "grpc.server.call.sent_total_compressed_message_size")
                    .scope(VENDOR)
                    .tags(List.of(grpcMethod, OK_TAG));
            DistributionSummary sentMessageSize = meterRegistry.getOrCreate(sendMessageSizeBuilder);

            DistributionSummary.Builder recvMessageSizeBuilder = DistributionSummary.builder(
                            "grpc.server.call.rcvd_total_compressed_message_size")
                    .scope(VENDOR)
                    .tags(List.of(grpcMethod, OK_TAG));
            DistributionSummary recvMessageSize = meterRegistry.getOrCreate(recvMessageSizeBuilder);

            return new MethodMetrics(callStarted, callDuration, sentMessageSize, recvMessageSize);
        });
    }

    private enum CallState {
        OPEN,
        CLOSING,
        COMPLETED,
        CANCELLED
    }

    private record MethodMetrics(Counter callStarted,
                                 Timer callDuration,
                                 DistributionSummary sentMessageSize,
                                 DistributionSummary recvMessageSize) { }

    private static final class CancellableOutbound implements FlowControl.Outbound {
        private final FlowControl.Outbound delegate;
        private final ReentrantLock waitLock = new ReentrantLock();

        private volatile boolean cancelled;
        private Thread waitingThread;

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
            waitLock.lock();
            try {
                if (cancelled) {
                    throw new CancellationException();
                }
                waitingThread = Thread.currentThread();
            } finally {
                waitLock.unlock();
            }
            try {
                delegate.blockTillUpdate();
            } catch (RuntimeException e) {
                if (!cancelled) {
                    throw e;
                }
            } finally {
                waitLock.lock();
                try {
                    waitingThread = null;
                    if (cancelled) {
                        // Retire the waiter and consume its cancellation interrupt before any socket write.
                        Thread.interrupted();
                    }
                } finally {
                    waitLock.unlock();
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
            waitLock.lock();
            try {
                cancelled = true;
                if (waitingThread != null) {
                    waitingThread.interrupt();
                }
            } finally {
                waitLock.unlock();
            }
        }
    }

    /**
     * An input stream that can return its length. gRPC parsers can use this extra
     * knowledge for optimizations. It can also copy a byte array directly on a
     * single read.
     */
    static class BufferDataInputStream extends InputStream implements KnownLength {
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
            // BufferData.read(byte[]) returns 0 when exhausted; InputStream requires -1 at EOF
            return bufferData.available() == 0 ? -1 : bufferData.read(b);
        }

        @Override
        public int read(byte[] b, int off, int len) {
            // BufferData.read(byte[],int,int) returns 0 when exhausted; InputStream requires -1 at EOF
            return bufferData.available() == 0 ? -1 : bufferData.read(b, off, len);
        }

        @Override
        public int available() {
            return bufferData.available();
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
                if (callClosed()) {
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
            }
        }

        @Override
        public void sendMessage(RES message) {
            if (callClosed()) {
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
                    if (!callClosed()) {
                        writeData(new Http2FrameData(header, bufferData));
                        bytesSent += writeLength;
                    }
                } finally {
                    responseLock.unlock();
                }
            } catch (UncheckedIOException e) {
                throw new ServerConnectionException("Failed to write grpc response data", e);
            } catch (IOException e) {
                callCancelled = true;
                cancelContext(e);
                LOGGER.log(ERROR, "Failed to respond to grpc request: " + route.method(), e);
            }
        }

        @Override
        public void close(Status status, Metadata trailers) {
            boolean closed = false;
            responseLock.lock();
            try {
                boolean cancelled = callContext != null && callContext.isCancelled();
                CallState success = transportReset == null ? CallState.COMPLETED : CallState.CLOSING;
                if (!callState.compareAndSet(CallState.OPEN, cancelled ? CallState.CANCELLED : success)) {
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
                    writable.set(HeaderValues.create(GrpcStatus.MESSAGE_NAME, description));
                }

                // write headers frame with trailers and EOS
                Http2Headers http2Headers = Http2Headers.create(writable);
                if (!headersSent) {
                    http2Headers.status(io.helidon.http.Status.OK_200);
                }
                try {
                    writeHeaders(http2Headers, HeaderFlags.create(END_OF_HEADERS | END_OF_STREAM));
                    callState.compareAndSet(CallState.CLOSING, CallState.COMPLETED);
                } catch (CloseConnectionException e) {
                    callCancelled = true;
                    callState.set(CallState.CANCELLED);
                } finally {
                    currentStreamState.updateAndGet(current -> nextStreamState(current, closeState));
                }
                if (!callCancelled && status.isOk() && methodMetrics != null) {
                    methodMetrics.sentMessageSize.record(bytesSent);
                    methodMetrics.callDuration.record(Duration.ofMillis(System.currentTimeMillis() - startMillis));
                }
            } finally {
                responseLock.unlock();
                if (closed) {
                    if (callState.compareAndSet(CallState.CLOSING, CallState.CANCELLED)) {
                        callCancelled = true;
                    }
                    cancelContext(null);
                    listenerNotificationReady = true;
                    notifyListener();
                }
            }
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
