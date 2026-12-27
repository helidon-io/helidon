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
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntConsumer;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.concurrency.limits.FixedLimit;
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
import io.helidon.webserver.http.DirectTransportRequest;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http2.spi.Http2ResetTask;
import io.helidon.webserver.http2.spi.Http2SubProtocolSelector;
import io.helidon.webserver.http2.spi.SubProtocolResult;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.TRACE;

/**
 * Server HTTP/2 stream implementation.
 */
class Http2ServerStream implements Runnable, Http2Stream {
    private static final DataFrame TERMINATING_FRAME =
            new DataFrame(Http2FrameHeader.create(0,
                                                  Http2FrameTypes.DATA,
                                                  Http2Flag.DataFlags.create(Http2Flag.DataFlags.END_OF_STREAM),
                                                  0), BufferData.empty());
    private static final System.Logger LOGGER = System.getLogger(Http2Stream.class.getName());
    private static final Set<Http2StreamState> DATA_RECEIVABLE_STATES =
            Set.of(Http2StreamState.OPEN, Http2StreamState.HALF_CLOSED_LOCAL);

    private final ConnectionContext ctx;
    private final Http2Config http2Config;
    private final List<Http2SubProtocolSelector> subProviders;
    private final int streamId;
    private final Http2Settings serverSettings;
    private final Http2Settings clientSettings;
    private final Http2StreamWriter writer;
    private final Router router;
    private final Http2ConnectionChecks connectionAttackVectorMetrics;
    private final LocallyResetStreamTracker locallyResetStreams;
    private final IntConsumer streamFinished;
    private final ArrayBlockingQueue<DataFrame> inboundData = new ArrayBlockingQueue<>(32);
    private final ConnectionFlowControl connectionFlowControl;
    private final Http2InboundFlowControl inboundFlowControl;
    private final StreamFlowControl flowControl;
    private final Http2ConcurrentConnectionStreams streams;
    private final HttpRouting routing;
    private final AtomicReference<WriteState> writeState = new AtomicReference<>(WriteState.INIT);
    private final AtomicBoolean subProtocolClosed = new AtomicBoolean();
    private final Lock inboundDataLock = new ReentrantLock();
    private boolean wasLastDataFrame = false;
    private boolean hasEntity = true;
    private boolean terminated;
    private boolean streamRemoved;
    private boolean discardRequestData;
    private volatile Http2Headers headers;
    private volatile Http2Priority priority;
    private volatile Thread streamThread;
    private volatile SubProtocolWriter subProtocolWriter;
    private volatile boolean locallyReset;
    private volatile boolean peerReset;
    private volatile boolean connectionAborted;
    // used from this instance and from connection
    private volatile Http2StreamState state = Http2StreamState.IDLE;
    private volatile Http2SubProtocolSelector.SubProtocolHandler subProtocolHandler;
    private long expectedLength = -1;
    private HttpPrologue prologue;
    // create a limit if accessed before we get the one from connection
    // must be volatile, as it is accessed both from connection thread and from stream thread
    private volatile Limit requestLimit = FixedLimit.create(new Semaphore(1));

    /**
     * A new HTTP/2 server stream.
     *
     * @param ctx                   connection context
     * @param streams               connection streams
     * @param locallyResetStreams   locally reset stream tracker
     * @param streamFinished        stream finished listener
     * @param routing               HTTP routing
     * @param http2Config           HTTP/2 configuration
     * @param subProviders          HTTP/2 sub protocol selectors
     * @param streamId              stream id
     * @param serverSettings        server settings
     * @param clientSettings        client settings
     * @param writer                writer
     * @param connectionFlowControl connection flow control
     * @param inboundFlowControl    receive-credit capture and publication
     */
    Http2ServerStream(ConnectionContext ctx,
                      Http2ConcurrentConnectionStreams streams,
                      LocallyResetStreamTracker locallyResetStreams,
                      IntConsumer streamFinished,
                      HttpRouting routing,
                      Http2Config http2Config,
                      List<Http2SubProtocolSelector> subProviders,
                      int streamId,
                      Http2Settings serverSettings,
                      Http2Settings clientSettings,
                      Http2StreamWriter writer,
                      ConnectionFlowControl connectionFlowControl,
                      Http2InboundFlowControl inboundFlowControl,
                      Http2ConnectionChecks connectionAttackVectorMetrics) {
        this.ctx = ctx;
        this.streams = streams;
        this.routing = routing;
        this.http2Config = http2Config;
        this.subProviders = subProviders;
        this.streamId = streamId;
        this.serverSettings = serverSettings;
        this.clientSettings = clientSettings;
        this.writer = writer;
        this.router = ctx.router();
        this.connectionAttackVectorMetrics = connectionAttackVectorMetrics;
        this.locallyResetStreams = locallyResetStreams;
        this.streamFinished = streamFinished;
        this.connectionFlowControl = connectionFlowControl;
        this.inboundFlowControl = Objects.requireNonNull(inboundFlowControl);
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
        Http2StreamState currentState = state;
        if (!DATA_RECEIVABLE_STATES.contains(currentState)
                && !(currentState == Http2StreamState.CLOSED && locallyReset)) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Received data for stream "
                    + streamId + " in state " + currentState);
        }
    }

    /**
     * Check if headers can be received on this stream.
     * This method is called from connection thread.
     *
     * @return true if headers are receivable as trailers
     * @throws Http2Exception in case headers cannot be received.
     */
    public boolean checkHeadersReceivable() throws Http2Exception {
        Http2StreamState currentState = state;
        switch (currentState) {
        case IDLE:
            // headers
            return false;
        case OPEN:
        case HALF_CLOSED_LOCAL:
            // trailers
            return true;
        case CLOSED:
            if (locallyReset) {
                return true;
            }
            throw new Http2Exception(Http2ErrorCode.STREAM_CLOSED,
                                     "Stream " + streamId + " received headers when stream is " + currentState);
        case HALF_CLOSED_REMOTE:
            throw new Http2Exception(Http2ErrorCode.STREAM_CLOSED,
                                     "Stream " + streamId + " received headers when stream is " + currentState);
        default:
            throw new Http2Exception(Http2ErrorCode.INTERNAL,
                                     "Unknown stream state, streamId: " + streamId + ", state: " + currentState);
        }
    }

    @Override
    public boolean rstStream(Http2RstStream rstStream) {
        if (state == Http2StreamState.IDLE) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                     "Received RST_STREAM for stream "
                                             + streamId + " in IDLE state");
        }
        boolean rapidReset = writeState.get() == WriteState.INIT;
        Http2SubProtocolSelector.SubProtocolHandler handler = subProtocolHandler;
        int drainedLength = terminateStream(Termination.PEER_RESET);
        if (drainedLength < 0) {
            return rapidReset;
        }
        try {
            SubProtocolWriter transport = subProtocolWriter;
            if (transport != null) {
                transport.close(true);
            }
            if (handler != null) {
                handler.rstStream(rstStream);
            }
        } finally {
            if (drainedLength > 0) {
                inboundFlowControl.incrementWindowSize(flowControl.inbound(), drainedLength);
            }
        }
        return rapidReset;
    }

    @Override
    public void windowUpdate(Http2WindowUpdate windowUpdate) {
        try {
            //5.1/3
            if (state == Http2StreamState.IDLE) {
                String msg = "Received WINDOW_UPDATE for stream " + streamId + " in state IDLE";
                throw new Http2Exception(Http2ErrorCode.PROTOCOL, msg);
            }
            //6.9/2
            if (windowUpdate.windowSizeIncrement() == 0) {
                boolean remoteEndOfStream = state == Http2StreamState.HALF_CLOSED_REMOTE
                        || state == Http2StreamState.CLOSED;
                resetStreamFromServer(Http2ErrorCode.PROTOCOL, remoteEndOfStream, 0);
                return;
            }
            //6.9.1/3
            long size = flowControl.outbound().incrementStreamWindowSize(windowUpdate.windowSizeIncrement());
            if (size > WindowSize.MAX_WIN_SIZE) {
                boolean remoteEndOfStream = state == Http2StreamState.HALF_CLOSED_REMOTE
                        || state == Http2StreamState.CLOSED;
                resetStreamFromServer(Http2ErrorCode.FLOW_CONTROL, remoteEndOfStream, 0);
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
        if (state == Http2StreamState.CLOSED) {
            if (endOfStream) {
                locallyResetStreams.remoteComplete(streamId);
            }
            incrementInboundWindowSize(header.length());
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
                locallyResetStreams.remoteComplete(streamId);
            }
            return;
        }
        try {
            DataFrame frame = new DataFrame(header, data);
            inboundData.put(frame);
            inboundDataLock.lock();
            try {
                if (state == Http2StreamState.CLOSED) {
                    if (inboundData.remove(frame)) {
                        incrementInboundWindowSize(header.length());
                    }
                    if (endOfStream) {
                        locallyResetStreams.remoteComplete(streamId);
                    }
                    return;
                }
                if (discardRequestData && inboundData.remove(frame)) {
                    incrementInboundWindowSize(header.length());
                }
                if (endOfStream) {
                    if (state == Http2StreamState.HALF_CLOSED_LOCAL) {
                        state = Http2StreamState.CLOSED;
                    } else {
                        state = Http2StreamState.HALF_CLOSED_REMOTE;
                    }
                    locallyResetStreams.remoteComplete(streamId);
                }
            } finally {
                inboundDataLock.unlock();
            }
        } catch (InterruptedException e) {
            throw new Http2Exception(Http2ErrorCode.INTERNAL, "Interrupted", e);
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

    @Override
    public Http2StreamState streamState() {
        return state;
    }

    boolean isRunning() {
        return streamThread != null;
    }

    @Override
    public StreamFlowControl flowControl() {
        return this.flowControl;
    }

    @Override
    public void run() {
        Thread currentThread = Thread.currentThread();
        inboundDataLock.lock();
        try {
            streamThread = currentThread;
        } finally {
            inboundDataLock.unlock();
        }
        currentThread.setName("[" + ctx.socketId() + " "
                                      + ctx.childSocketId() + " ] - " + streamId);
        try {
            handle();
        } catch (SocketWriterException | UncheckedIOException e) {
            throw e;
        } catch (CloseConnectionException e) {
            if (streamClosedByCancellation()) {
                return;
            }
            Http2ErrorCode errorCode = e.getCause() instanceof Http2Exception h2Exception
                    ? h2Exception.code()
                    : Http2ErrorCode.STREAM_CLOSED;
            boolean remoteEndOfStream = state == Http2StreamState.HALF_CLOSED_REMOTE || state == Http2StreamState.CLOSED;
            Termination termination = remoteEndOfStream ? Termination.LOCAL : Termination.LOCAL_RESET;
            int drainedLength = terminateStream(termination);
            if (drainedLength >= 0) {
                if (drainedLength > 0) {
                    connectionFlowControl.incrementInboundConnectionWindowSize(drainedLength);
                }
                Http2RstStream rst = new Http2RstStream(errorCode);
                writeResetStream(rst, serverSettings);
            }
            // no sense in throwing an exception, as this is invoked from an executor service directly
        } catch (Http2Exception e) {
            if (streamClosedByCancellation()) {
                return;
            }
            throw e;
        } catch (IllegalStateException e) {
            if (streamClosedByCancellation()) {
                return;
            }
            throw e;
        } catch (HttpException e) {
            if (!handleHttpException(e)) {
                return;
            }
        } catch (RequestException e) {
            if (!handleRequestException(e)) {
                return;
            }
        } finally {
            try {
                closeSubProtocol();
                if (subProtocolHandler == null) {
                    releaseRequestAfterResponse();
                }
            } finally {
                SubProtocolWriter transport = subProtocolWriter;
                if (transport != null) {
                    transport.close(connectionAborted || peerReset);
                }
                streamFinished.accept(streamId);
                inboundDataLock.lock();
                try {
                    if (streamThread == currentThread) {
                        streamThread = null;
                    }
                } finally {
                    inboundDataLock.unlock();
                }
                headers = null;
                subProtocolHandler = null;
            }
        }
    }

    void closeFromRemote() {
        if (expectedLength != -1 && expectedLength != 0) {
            resetProtocolError(0, true);
            return;
        }
        inboundDataLock.lock();
        try {
            if (state == Http2StreamState.CLOSED) {
                return;
            }
            this.state = state == Http2StreamState.HALF_CLOSED_LOCAL
                    ? Http2StreamState.CLOSED
                    : Http2StreamState.HALF_CLOSED_REMOTE;
            if (state == Http2StreamState.CLOSED) {
                removeStream();
            }
            if (discardRequestData) {
                return;
            }
        } finally {
            inboundDataLock.unlock();
        }
        try {
            // we need to notify that there is no data coming
            inboundData.put(TERMINATING_FRAME);
        } catch (InterruptedException e) {
            throw new Http2Exception(Http2ErrorCode.INTERNAL, "Interrupted", e);
        }
    }

    void closeFromConnection() {
        connectionAborted = true;
        state = Http2StreamState.CLOSED;
        Thread requestThread = streamThread;
        if (requestThread != null && requestThread != Thread.currentThread()) {
            // A request writer can hold inboundDataLock, so interrupt before waiting for that lock.
            requestThread.interrupt();
        }
        closeSubProtocol();
        terminateStream(Termination.LOCAL);
    }

    int writeHeaders(Http2Headers http2Headers, final boolean endOfStream) {
        writeState.updateAndGet(s -> s.checkAndMove(WriteState.HEADERS_SENT));

        Http2Flag.HeaderFlags flags;

        if (endOfStream) {
            flags = Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM);
        } else {
            flags = Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS);
        }

        int written;
        try {
            written = writer.writeHeaders(http2Headers, streamId, flags, flowControl.outbound());
        } catch (UncheckedIOException e) {
            throw new ServerConnectionException("Failed to write headers", e);
        }
        if (endOfStream) {
            writeState.updateAndGet(s -> s.checkAndMove(WriteState.END));
            closeFromLocal();
        }
        return written;
    }

    int writeHeadersWithData(Http2Headers http2Headers, int contentLength, BufferData bufferData, boolean endOfStream) {
        writeState.updateAndGet(s -> s
                .checkAndMove(WriteState.HEADERS_SENT)
                .checkAndMove(WriteState.DATA_SENT));

        Http2FrameData frameData =
                new Http2FrameData(Http2FrameHeader.create(contentLength,
                                                           Http2FrameTypes.DATA,
                                                           Http2Flag.DataFlags.create(endOfStream ? Http2Flag.END_OF_STREAM : 0),
                                                           streamId),
                                   bufferData);
        int written;
        try {
            written = writer.writeHeaders(http2Headers, streamId,
                                          Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                          frameData,
                                          flowControl.outbound());
        } catch (UncheckedIOException e) {
            throw new ServerConnectionException("Failed to write headers", e);
        }
        if (endOfStream) {
            writeState.updateAndGet(s -> s.checkAndMove(WriteState.END));
            closeFromLocal();
        }
        return written;
    }

    int writeData(BufferData bufferData, final boolean endOfStream) {
        writeState.updateAndGet(s -> s.checkAndMove(WriteState.DATA_SENT));

        Http2FrameData frameData =
                new Http2FrameData(Http2FrameHeader.create(bufferData.available(),
                                                           Http2FrameTypes.DATA,
                                                           Http2Flag.DataFlags.create(endOfStream ? Http2Flag.END_OF_STREAM : 0),
                                                           streamId),
                                   bufferData);

        try {
            writer.writeData(frameData, flowControl.outbound());
        } catch (UncheckedIOException e) {
            throw new ServerConnectionException("Failed to write frame data", e);
        }
        if (endOfStream) {
            writeState.updateAndGet(s -> s.checkAndMove(WriteState.END));
            closeFromLocal();
        }
        return frameData.header().length() + Http2FrameHeader.LENGTH;
    }

    int writeTrailers(Http2Headers http2trailers) {
        writeState.updateAndGet(s -> s.checkAndMove(WriteState.TRAILERS_SENT));

        int written;
        try {
            written = writer.writeHeaders(http2trailers,
                                          streamId,
                                          Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                          flowControl.outbound());
        } catch (UncheckedIOException e) {
            throw new ServerConnectionException("Failed to write trailers", e);
        }
        writeState.updateAndGet(s -> s.checkAndMove(WriteState.END));
        closeFromLocal();
        return written;
    }

    void write100Continue() {
        if (WriteState.EXPECTED_100 == writeState.getAndUpdate(s -> {
            if (WriteState.EXPECTED_100 == s) {
                return s.checkAndMove(WriteState.CONTINUE_100_SENT);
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
                throw new ServerConnectionException("Failed to write 100-Continue", e);
            }
        }
    }

    void requestLimit(Limit limit) {
        this.requestLimit = limit;
    }

    void resetProtocolError(int currentFrameLength, boolean endOfStream) {
        resetStreamFromServer(Http2ErrorCode.PROTOCOL, endOfStream, currentFrameLength);
    }

    void prologue(HttpPrologue prologue) {
        this.prologue = prologue;
    }

    ConnectionContext connectionContext() {
        return this.ctx;
    }

    private boolean handleHttpException(HttpException exception) {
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
        if (state == Http2StreamState.CLOSED || writeState.get() == WriteState.END) {
            return false;
        }
        ErrorHandling errorHandling = ctx.listenerContext()
                .config()
                .errorHandling();

        if (LOGGER.isLoggable(DEBUG) && (exception.safeMessage() || errorHandling.logAllMessages())) {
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

        ServerResponseHeaders headers = response.headers();
        byte[] responseEntity = response.entity().orElse(BufferData.EMPTY_BYTES);
        byte[] entity = prologue.method() == Method.HEAD ? BufferData.EMPTY_BYTES : responseEntity;
        if (responseEntity.length != 0) {
            headers.set(HeaderValues.create(HeaderNames.CONTENT_LENGTH, String.valueOf(responseEntity.length)));
        }
        Http2Headers http2Headers = Http2Headers.create(headers)
                .status(response.status());
        if (entity.length == 0) {
            writer.writeHeaders(http2Headers,
                                streamId,
                                Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                flowControl.outbound());
        } else {
            Http2FrameHeader dataHeader = Http2FrameHeader.create(entity.length,
                                                                  Http2FrameTypes.DATA,
                                                                  Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                                                  streamId);
            writer.writeHeaders(http2Headers,
                                streamId,
                                Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                new Http2FrameData(dataHeader, BufferData.create(entity)),
                                flowControl.outbound());
        }
        closeRejectedStream();
        return true;
    }

    private void closeRejectedStream() {
        int drainedLength;
        boolean resetRequestBody;
        inboundDataLock.lock();
        try {
            if (terminated) {
                return;
            }
            // The consumer can observe the final DATA before the connection thread updates the stream state.
            resetRequestBody = !wasLastDataFrame
                    && state != Http2StreamState.HALF_CLOSED_REMOTE
                    && state != Http2StreamState.CLOSED;
            Termination termination = resetRequestBody ? Termination.LOCAL_RESET : Termination.LOCAL;
            drainedLength = terminateStreamLocked(termination);
        } finally {
            inboundDataLock.unlock();
        }
        streamFinished.accept(streamId);
        if (drainedLength > 0) {
            connectionFlowControl.incrementInboundConnectionWindowSize(drainedLength);
        }
        if (resetRequestBody) {
            Http2RstStream rst = new Http2RstStream(Http2ErrorCode.NO_ERROR);
            if (writeResetStream(rst, clientSettings)) {
                connectionAttackVectorMetrics.madeYouResetCheck();
            }
        }
    }

    private boolean writeResetStream(Http2RstStream reset, Http2Settings settings) {
        if (connectionAborted) {
            return false;
        }
        try {
            writer.write(reset.toFrameData(settings, streamId, Http2Flag.NoFlags.create()));
            return true;
        } catch (IllegalStateException e) {
            if (connectionAborted && e.getCause() instanceof InterruptedException) {
                // Connection teardown interrupts the runner, including a pending writer-lock acquisition.
                Thread.currentThread().interrupt();
                return false;
            }
            throw e;
        }
    }

    private boolean streamClosedByCancellation() {
        if (state != Http2StreamState.CLOSED) {
            return false;
        }
        boolean interrupted = Thread.currentThread().isInterrupted();
        return peerReset || interrupted;
    }

    private int terminateStream(Termination termination) {
        int drainedLength;
        inboundDataLock.lock();
        try {
            if (terminated) {
                return -1;
            }
            drainedLength = terminateStreamLocked(termination);
        } finally {
            inboundDataLock.unlock();
        }
        streamFinished.accept(streamId);
        return drainedLength;
    }

    private void resetStreamFromServer(Http2ErrorCode errorCode,
                                       boolean remoteEndOfStream,
                                       int currentFrameLength) {
        Termination termination = remoteEndOfStream ? Termination.LOCAL : Termination.LOCAL_RESET;
        int drainedLength = terminateStream(termination);
        if (remoteEndOfStream) {
            locallyResetStreams.remoteComplete(streamId);
        }
        if (drainedLength < 0) {
            if (currentFrameLength > 0) {
                connectionFlowControl.incrementInboundConnectionWindowSize(currentFrameLength);
            }
            return;
        }

        int returnedCredit = currentFrameLength + drainedLength;
        if (returnedCredit > 0) {
            connectionFlowControl.incrementInboundConnectionWindowSize(returnedCredit);
        }

        Http2RstStream rst = new Http2RstStream(errorCode);
        boolean resetWritten;
        try {
            resetWritten = writeResetStream(rst, clientSettings);
        } catch (SocketWriterException | UncheckedIOException e) {
            throw new ServerConnectionException("Failed to write reset stream", e);
        }
        if (resetWritten) {
            connectionAttackVectorMetrics.madeYouResetCheck();
        }
    }

    private void releaseRequestAfterResponse() {
        int drainedLength;
        boolean requestComplete;
        inboundDataLock.lock();
        try {
            if (terminated) {
                return;
            }
            if (state == Http2StreamState.HALF_CLOSED_LOCAL) {
                // Let queued client DATA finish without a reset whose PING ACK can overtake that DATA.
                // The connection thread drains the body; the active-stream limit bounds unfinished uploads.
                discardRequestData = true;
                requestComplete = false;
                drainedLength = drainInboundDataLength();
            } else if (state == Http2StreamState.CLOSED) {
                requestComplete = true;
                drainedLength = terminateStreamLocked(Termination.LOCAL);
            } else {
                return;
            }
        } finally {
            inboundDataLock.unlock();
        }
        streamFinished.accept(streamId);
        if (drainedLength > 0) {
            if (requestComplete) {
                connectionFlowControl.incrementInboundConnectionWindowSize(drainedLength);
            } else {
                inboundFlowControl.incrementWindowSize(flowControl.inbound(), drainedLength);
            }
        }
    }

    private void closeFromLocal() {
        // Outbound completion retires the persistent worker even while the request side remains open.
        flowControl.cancelOutbound(new Http2ClosureException("Response is complete."));
        inboundDataLock.lock();
        try {
            if (state == Http2StreamState.HALF_CLOSED_REMOTE || state == Http2StreamState.CLOSED) {
                state = Http2StreamState.CLOSED;
                removeStream();
            } else {
                state = Http2StreamState.HALF_CLOSED_LOCAL;
            }
        } finally {
            inboundDataLock.unlock();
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
            if (frame.header().flags(Http2FrameTypes.DATA).endOfStream()) {
                // The peer cannot use further stream credit after its upload ends; shared credit is still required.
                connectionFlowControl.incrementInboundConnectionWindowSize(frame.header().length());
            } else {
                incrementInboundWindowSize(frame.header().length());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CloseConnectionException("Stream closed before request entity was fully read.", e);
        }

        if (frame.header().flags(Http2FrameTypes.DATA).endOfStream()) {
            wasLastDataFrame = true;
            if (state == Http2StreamState.CLOSED && terminated) {
                throw RequestException.builder().message("Stream is closed.").build();
            }
        }
        return frame.data();
    }

    private void handle() {
        if (state == Http2StreamState.CLOSED) {
            return;
        }
        Headers httpHeaders = headers.httpHeaders();
        if (httpHeaders.containsToken(HeaderValues.EXPECT_100)) {
            writeState.updateAndGet(s -> s.checkAndMove(WriteState.EXPECTED_100));
        }

        subProtocolHandler = null;

        for (Http2SubProtocolSelector provider : subProviders) {
            SubProtocolResult subProtocolResult = provider.subProtocol(ctx,
                                                                       prologue,
                                                                       headers,
                                                                       writer,
                                                                       streamId,
                                                                       serverSettings,
                                                                       clientSettings,
                                                                       flowControl,
                                                                       state,
                                                                       router);
            if (subProtocolResult.supported()) {
                subProtocolHandler = subProtocolResult.subProtocol();
                break;
            }
        }

        if (subProtocolHandler == null) {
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
            Http2ServerResponse response = new Http2ServerResponse(this,
                                                                   request,
                                                                   http2Config.validateResponseHeaders());

            Throwable failure = null;
            try {
                try {
                    if (outcome.disposition() == LimitAlgorithm.Outcome.Disposition.ACCEPTED) {
                        LimitAlgorithm.Outcome.Accepted accepted = (LimitAlgorithm.Outcome.Accepted) outcome;
                        LimitAlgorithm.Token permit = accepted.token();
                        try {
                            routing.route(ctx, request, response);
                        } finally {
                            if (response.status() == Status.NOT_FOUND_404) {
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
                    } else {
                        ctx.log(LOGGER, TRACE, "Too many concurrent requests, rejecting request.");
                        response.status(Status.SERVICE_UNAVAILABLE_503)
                                .send("Too Many Concurrent Requests");
                        response.commit();
                    }
                } catch (HttpException e) {
                    handleHttpException(e);
                }
            } catch (RuntimeException | Error e) {
                // Include failures from error handling, not only from routing itself.
                failure = e;
                throw e;
            } finally {
                try {
                    finishHttpRequest(request);
                } catch (RuntimeException | Error e) {
                    if (failure == null) {
                        failure = e;
                        throw e;
                    }
                    if (failure != e) {
                        failure.addSuppressed(e);
                    }
                } finally {
                    if (request.content() instanceof Http2ServerRequestEntity entity) {
                        if (failure == null) {
                            try {
                                entity.releaseDecoder();
                            } catch (RuntimeException | Error cleanupFailure) {
                                if (state == Http2StreamState.HALF_CLOSED_LOCAL) {
                                    try {
                                        // Preserve the completed response if releasing a decoder or filter fails.
                                        closeRejectedStream();
                                    } catch (RuntimeException | Error resetFailure) {
                                        if (resetFailure != cleanupFailure) {
                                            cleanupFailure.addSuppressed(resetFailure);
                                        }
                                    }
                                }
                                throw cleanupFailure;
                            }
                        } else {
                            entity.releaseDecoderAfterFailure(failure);
                        }
                    }
                }
            }
        } else {
            handleSubProtocol();
        }
    }

    private void handleSubProtocol() {
        if (state == Http2StreamState.CLOSED) {
            return;
        }
        if (writer instanceof Http2ConnectionWriter connectionWriter && subProtocolHandler.wantsCancellableWrites()) {
            SubProtocolWriter transport;
            inboundDataLock.lock();
            try {
                if (state == Http2StreamState.CLOSED) {
                    return;
                }
                transport = new SubProtocolWriter(connectionWriter);
                subProtocolWriter = transport;
            } finally {
                inboundDataLock.unlock();
            }
            subProtocolHandler.configureCancellableWrites(transport.writer, transport::abort);
        }
        subProtocolHandler.init();
        if (updateSubProtocolState(subProtocolHandler)) {
            inboundDataLock.lock();
            try {
                drainInboundData();
            } finally {
                inboundDataLock.unlock();
            }
            return;
        }
        while (this.state != Http2StreamState.CLOSED) {
            DataFrame frame;
            try {
                frame = inboundData.take();
                incrementInboundWindowSize(frame.header().length());
            } catch (InterruptedException e) {
                // this stream was interrupted, does not make sense to do anything else
                String handlerName = subProtocolHandler.getClass().getSimpleName();
                ctx.log(LOGGER, System.Logger.Level.DEBUG, "%s interrupted stream %d", handlerName, streamId);
                return;
            }
            if (this.state == Http2StreamState.CLOSED) {
                return;
            }
            subProtocolHandler.data(frame.header, frame.data);
            updateSubProtocolState(subProtocolHandler);
        }
    }

    private void subProtocolEndWritten() {
        int drained = -1;
        inboundDataLock.lock();
        try {
            if (!terminated && state != Http2StreamState.CLOSED) {
                if (state == Http2StreamState.HALF_CLOSED_REMOTE) {
                    drained = terminateStreamLocked(Termination.LOCAL);
                } else {
                    state = Http2StreamState.HALF_CLOSED_LOCAL;
                }
            }
        } finally {
            inboundDataLock.unlock();
        }
        if (drained >= 0) {
            streamFinished.accept(streamId);
            if (drained > 0) {
                connectionFlowControl.incrementInboundConnectionWindowSize(drained);
            }
        }
    }

    private final class SubProtocolWriter {
        private final Http2ConnectionWriter connectionWriter;
        private final Http2StreamWriter writer;
        private final AtomicReference<CompletableFuture<Boolean>> reset = new AtomicReference<>();

        private SubProtocolWriter(Http2ConnectionWriter connectionWriter) {
            this.connectionWriter = connectionWriter;
            this.writer = connectionWriter.streamWriter(streamId,
                                                        flowControl,
                                                        Http2ServerStream.this::subProtocolEndWritten,
                                                        failure -> abort());
        }

        private CompletionStage<Boolean> abort() {
            CompletableFuture<Boolean> signal = new CompletableFuture<>();
            if (!reset.compareAndSet(null, signal)) {
                return reset.get().minimalCompletionStage();
            }

            int drained;
            CompletionStage<Boolean> resetWritten;
            try {
                drained = terminateStream(Termination.LOCAL_RESET);
                resetWritten = connectionWriter.resetStream(streamId, Http2ErrorCode.CANCEL, true);
            } catch (RuntimeException | Error failure) {
                connectionWriter.closeStream(streamId, true);
                signal.completeExceptionally(failure);
                return signal.minimalCompletionStage();
            }
            Http2ResetTask.run(resetWritten,
                               cleanup -> Thread.ofVirtual().inheritInheritableThreadLocals(false).start(cleanup),
                               () -> {
                                   if (drained > 0) {
                                       connectionFlowControl.incrementInboundConnectionWindowSize(drained);
                                   }
                               },
                               failure -> connectionWriter.closeStream(streamId, true))
                    .whenComplete((written, failure) -> {
                        try {
                            connectionWriter.closeStream(streamId, false);
                        } finally {
                            if (failure == null) {
                                if (!written) {
                                    locallyResetStreams.remoteComplete(streamId);
                                }
                                signal.complete(written);
                            } else {
                                signal.completeExceptionally(failure);
                            }
                        }
                    });
            return signal.minimalCompletionStage();
        }

        private void close(boolean abort) {
            if (abort || reset.get() == null) {
                connectionWriter.closeStream(streamId, abort);
            }
        }
    }

    private void closeSubProtocol() {
        Http2SubProtocolSelector.SubProtocolHandler handler = subProtocolHandler;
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
        inboundDataLock.lock();
        try {
            state = subProtocolWriter == null && state != Http2StreamState.CLOSED
                    ? handlerState
                    : mergeSubProtocolState(state, handlerState);
            return state == Http2StreamState.CLOSED;
        } finally {
            inboundDataLock.unlock();
        }
    }

    static Http2StreamState mergeSubProtocolState(Http2StreamState current, Http2StreamState observed) {
        if (current == Http2StreamState.CLOSED || observed == Http2StreamState.CLOSED) {
            return Http2StreamState.CLOSED;
        }
        if (current == Http2StreamState.HALF_CLOSED_LOCAL) {
            return observed == Http2StreamState.HALF_CLOSED_REMOTE ? Http2StreamState.CLOSED : current;
        }
        if (current == Http2StreamState.HALF_CLOSED_REMOTE) {
            return observed == Http2StreamState.HALF_CLOSED_LOCAL ? Http2StreamState.CLOSED : current;
        }
        return observed;
    }

    private void incrementInboundWindowSize(int increment) {
        inboundDataLock.lock();
        try {
            // Serialize stream-credit production with termination, before the writer publishes the reset.
            if (terminated || state == Http2StreamState.CLOSED || state == Http2StreamState.HALF_CLOSED_REMOTE) {
                connectionFlowControl.incrementInboundConnectionWindowSize(increment);
            } else {
                inboundFlowControl.incrementWindowSize(flowControl.inbound(), increment);
            }
        } finally {
            inboundDataLock.unlock();
        }
    }

    private void consumeRequestAfterResponse(Http2ServerRequest request) {
        try {
            if (request.content() instanceof Http2ServerRequestEntity entity && !entity.consumed()) {
                try (InputStream input = entity.inputStreamForConsumption()) {
                    try {
                        input.transferTo(OutputStream.nullOutputStream());
                    } catch (IOException | RuntimeException e) {
                        // Stop the upload before close can request another frame from the peer.
                        closeRejectedStream();
                        throw e;
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        } finally {
            // A decoder or filter can reach EOF before the HTTP/2 request ends. Do not discard unlimited extra DATA.
            closeRejectedStream();
        }
    }

    private void finishHttpRequest(Http2ServerRequest request) {
        if (state == Http2StreamState.CLOSED) {
            return;
        }
        try {
            if (this.state == Http2StreamState.HALF_CLOSED_LOCAL) {
                if (hasEntity && ctx.listenerContext().config().maxPayloadSize() >= 0) {
                    consumeRequestAfterResponse(request);
                }
            } else if (this.state != Http2StreamState.CLOSED) {
                request.content().consume();
            }
        } catch (RequestException e) {
            if (this.state != Http2StreamState.CLOSED) {
                throw e;
            }
        }
        inboundDataLock.lock();
        try {
            if (this.state == Http2StreamState.CLOSED) {
                // already closed
            } else if (this.state == Http2StreamState.HALF_CLOSED_REMOTE) {
                this.state = Http2StreamState.CLOSED;
            } else {
                this.state = Http2StreamState.HALF_CLOSED_LOCAL;
            }
        } finally {
            inboundDataLock.unlock();
        }
    }

    private void drainInboundData() {
        int drainedLength = drainInboundDataLength();
        if (drainedLength > 0) {
            incrementInboundWindowSize(drainedLength);
        }
    }

    private int drainInboundDataLength() {
        int drainedLength = 0;
        DataFrame frame = inboundData.poll();
        while (frame != null) {
            drainedLength += frame.header().length();
            frame = inboundData.poll();
        }
        return drainedLength;
    }

    private int terminateStreamLocked(Termination termination) {
        terminated = true;
        if (termination == Termination.LOCAL_RESET) {
            locallyReset = true;
        }
        state = Http2StreamState.CLOSED;
        if (termination == Termination.LOCAL_RESET) {
            locallyResetStreams.add(streamId);
        }
        peerReset |= termination == Termination.PEER_RESET;
        writeState.set(WriteState.END);
        removeStream();
        int drainedLength = drainInboundDataLength();
        boolean wakeupOffered = inboundData.offer(TERMINATING_FRAME);
        if (!wakeupOffered && LOGGER.isLoggable(DEBUG)) {
            ctx.log(LOGGER, DEBUG, "Reset stream %d already has pending data to wake up the stream handler.", streamId);
        }
        Thread currentThread = streamThread;
        if (currentThread != null && currentThread != Thread.currentThread()) {
            // Interrupting a response write can close the socket shared by every stream.
            flowControl.cancelOutbound(new Http2Exception(Http2ErrorCode.STREAM_CLOSED, "Stream is closed."));
        }
        return drainedLength;
    }

    private void removeStream() {
        if (!streamRemoved) {
            streamRemoved = true;
            streams.remove(streamId);
        }
    }

    private enum Termination {
        LOCAL,
        LOCAL_RESET,
        PEER_RESET
    }

    private enum WriteState {
        END,
        TRAILERS_SENT(END),
        DATA_SENT(TRAILERS_SENT, END),
        HEADERS_SENT(DATA_SENT, TRAILERS_SENT, END),
        CONTINUE_100_SENT(HEADERS_SENT, END),
        EXPECTED_100(CONTINUE_100_SENT, HEADERS_SENT, END),
        INIT(EXPECTED_100, HEADERS_SENT, END);

        private final Set<WriteState> allowedTransitions;

        WriteState(WriteState... allowedTransitions) {
            this.allowedTransitions = Set.of(allowedTransitions);
        }

        WriteState checkAndMove(WriteState newState) {
            if (this == newState || allowedTransitions.contains(newState)) {
                return newState;
            }

            IllegalStateException badTransitionException =
                    new IllegalStateException("Transition from " + this + " to " + newState + " is not allowed!");
            if (this == END) {
                throw new IllegalStateException("Stream is already closed.", badTransitionException);
            }
            throw badTransitionException;
        }
    }

    interface LocallyResetStreamTracker {
        void add(int streamId);

        void remoteComplete(int streamId);
    }

    private record DataFrame(Http2FrameHeader header, BufferData data) { }
}
