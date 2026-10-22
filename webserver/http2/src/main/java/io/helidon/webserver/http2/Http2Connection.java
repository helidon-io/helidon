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

import java.io.UncheckedIOException;
import java.net.SocketException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongConsumer;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.concurrency.limits.FixedLimit;
import io.helidon.common.concurrency.limits.Limit;
import io.helidon.common.socket.SocketWriterException;
import io.helidon.common.task.InterruptableTask;
import io.helidon.common.tls.TlsUtils;
import io.helidon.common.uri.UriFragment;
import io.helidon.common.uri.UriPath;
import io.helidon.common.uri.UriQuery;
import io.helidon.common.uri.UriValidator;
import io.helidon.http.DateTime;
import io.helidon.http.HeaderName;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Method;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.ConnectionFlowControl;
import io.helidon.http.http2.FlowControl;
import io.helidon.http.http2.Http2ConnectionWriter;
import io.helidon.http.http2.Http2ConnectionWriter.DataWriteObserver;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameListener;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2GoAway;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2HuffmanDecoder;
import io.helidon.http.http2.Http2LoggingFrameListener;
import io.helidon.http.http2.Http2Ping;
import io.helidon.http.http2.Http2Priority;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.http.http2.Http2Setting;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2Stream;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.http.http2.Http2Util;
import io.helidon.http.http2.Http2WindowUpdate;
import io.helidon.http.http2.StreamFlowControl;
import io.helidon.http.http2.WindowSize;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ProxyProtocolData;
import io.helidon.webserver.ServerConnectionException;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http2.spi.Http2SubProtocolSelector;
import io.helidon.webserver.spi.ServerConnection;

import static io.helidon.http.HeaderNames.X_FORWARDED_FOR;
import static io.helidon.http.HeaderNames.X_FORWARDED_PORT;
import static io.helidon.http.HeaderNames.X_HELIDON_CN;
import static io.helidon.http.http2.Http2Util.PREFACE_LENGTH;
import static io.helidon.webserver.ProxyProtocolData.Family.IPv4;
import static io.helidon.webserver.ProxyProtocolData.Family.IPv6;
import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.TRACE;

/**
 * HTTP/2 server connection.
 * A single connection is created between a client and a server.
 * A single connection serves multiple streams.
 */
public class Http2Connection implements ServerConnection, InterruptableTask<Void> {
    static final String FULL_PROTOCOL = "HTTP/2.0";
    static final String PROTOCOL = "HTTP";
    static final String PROTOCOL_VERSION = "2.0";

    private static final System.Logger LOGGER = System.getLogger(Http2Connection.class.getName());
    private static final SecureRandom RESET_PING_RANDOM = new SecureRandom();
    private static final int FRAME_HEADER_LENGTH = 9;
    private static final long MIN_HEADER_BLOCK_SIZE = 64 * 1024;
    // Independent fragmentation guards; retained bytes are bounded separately from the number of frame objects.
    private static final int MAX_QUEUED_HEADER_FRAMES = 8192;
    private static final Set<Http2StreamState> REMOVABLE_STREAMS =
            Set.of(Http2StreamState.CLOSED, Http2StreamState.HALF_CLOSED_LOCAL);
    private static final Set<HeaderName> SERVER_CONTROLLED_REQUEST_HEADERS = Set.of(X_HELIDON_CN);
    private static final Http2Stream DISCARDING_STREAM = new Http2Stream() {
        @Override
        public boolean rstStream(Http2RstStream rstStream) {
            return false;
        }

        @Override
        public void windowUpdate(Http2WindowUpdate windowUpdate) {
        }

        @Override
        public void headers(Http2Headers headers, boolean endOfStream) {
        }

        @Override
        public void data(Http2FrameHeader header, BufferData data, boolean endOfStream) {
        }

        @Override
        public void priority(Http2Priority http2Priority) {
        }

        @Override
        public int streamId() {
            return 0;
        }

        @Override
        public Http2StreamState streamState() {
            return Http2StreamState.CLOSED;
        }

        @Override
        public StreamFlowControl flowControl() {
            return null;
        }
    };
    private final Http2ConnectionStreams streams = new Http2ConnectionStreams();
    private final LocallyResetStreams locallyResetStreams;
    private final List<Http2FrameData> locallyResetContinuationData = new ArrayList<>();
    private final ConnectionContext ctx;
    private final Http2Config http2Config;
    private final HttpRouting routing;
    private final Http2Headers.DynamicTable requestDynamicTable;
    private final Http2HuffmanDecoder requestHuffman;
    private final Http2FrameListener receiveFrameListener;
    private final ConnectionWriter connectionWriter;
    private final List<Http2SubProtocolSelector> subProviders;
    private final DataReader reader;
    private final Http2Settings serverSettings;
    private final boolean sendErrorDetails;
    private final boolean caseSensitiveMethods;
    private final ConnectionFlowControl flowControl;
    private final WritableHeaders<?> connectionHeaders;
    private final int maxEmptyFrames;
    private final long maxClientConcurrentStreams;
    private final long maxDroppedHeaderBlockSize;
    private final Http2ConnectionChecks connectionChecks;
    private final ConcurrentHashMap<Integer, FlowControlStreamState> flowControlStreamStates = new ConcurrentHashMap<>();
    private final AtomicBoolean flowControlTimedOut = new AtomicBoolean();
    private final ReentrantLock flowControlLifecycleLock = new ReentrantLock();
    private int emptyFrames = 0;
    // initial client settings, until we receive real ones
    private Http2Settings clientSettings = Http2Settings.builder()
            .build();
    private Http2FrameHeader frameHeader;
    private BufferData frameInProgress;
    private Http2Ping ping;
    private boolean expectPreface;
    private HttpPrologue upgradePrologue;
    private Http2Headers upgradeHeaders;
    private State state = State.WRITE_SERVER_SETTINGS;
    private int continuationExpectedStreamId;
    private int locallyResetContinuationExpectedStreamId;
    private boolean locallyResetContinuationEndOfStream;
    private long locallyResetContinuationHeaderBlockSize;
    private int lastStreamId;
    private int lastProcessedStreamId;
    private boolean initConnectionHeaders;
    private boolean flowControlConnectionClosed;
    private volatile ZonedDateTime lastRequestTimestamp;
    private volatile Thread myThread;
    private volatile boolean canRun = true;

    Http2Connection(ConnectionContext ctx, Http2Config http2Config, List<Http2SubProtocolSelector> subProviders) {
        this.ctx = ctx;
        this.http2Config = http2Config;
        this.maxEmptyFrames = http2Config.maxEmptyFrames();
        this.serverSettings = Http2Settings.builder()
                .update(builder -> settingsUpdate(http2Config, builder))
                .add(Http2Setting.ENABLE_PUSH, false)
                .build();
        var log = http2Config.log();
        this.receiveFrameListener = log.receiveLog()
                ? Http2FrameListener.create(List.of(Http2LoggingFrameListener.create(log, "recv")))
                : Http2FrameListener.create(List.of());
        this.connectionWriter = new ConnectionWriter(log.sendLog()
                                                            ? List.of(Http2LoggingFrameListener.create(log, "send"))
                                                            : List.of());
        this.connectionChecks = new Http2ConnectionChecks(http2Config, this);
        this.subProviders = subProviders;
        this.requestDynamicTable = Http2Headers.DynamicTable.create(
                serverSettings.value(Http2Setting.HEADER_TABLE_SIZE));
        this.requestHuffman = Http2HuffmanDecoder.create();
        this.routing = ctx.router().routing(HttpRouting.class, HttpRouting.empty());
        this.reader = ctx.dataReader();
        this.sendErrorDetails = http2Config.sendErrorDetails();
        this.caseSensitiveMethods = ctx.listenerContext().config().caseSensitiveMethods();
        this.maxClientConcurrentStreams = http2Config.maxConcurrentStreams();
        this.locallyResetStreams = new LocallyResetStreams((int) Math.max(1,
                Math.min(maxClientConcurrentStreams, Integer.MAX_VALUE / 2)));
        this.maxDroppedHeaderBlockSize = Math.max(http2Config.maxFrameSize(), MIN_HEADER_BLOCK_SIZE);

        // Flow control is initialized by RFC 9113 default values
        ConnectionFlowControl.WindowUpdateWriter windowUpdateWriter = connectionWriter::writeWindowUpdates;
        this.flowControl = ConnectionFlowControl.serverBuilder(windowUpdateWriter)
                .initialWindowSize(http2Config.initialWindowSize())
                .blockTimeout(http2Config.flowControlTimeout())
                .maxFrameSize(http2Config.maxFrameSize())
                .build();
        this.lastRequestTimestamp = DateTime.timestamp();
        this.connectionHeaders = WritableHeaders.create();
        this.initConnectionHeaders = true;
    }

    private static void settingsUpdate(Http2Config config, Http2Settings.Builder builder) {
        applySetting(builder, config.maxFrameSize(), Http2Setting.MAX_FRAME_SIZE);
        applySetting(builder, config.maxHeaderListSize(), Http2Setting.MAX_HEADER_LIST_SIZE);
        applySetting(builder, config.maxConcurrentStreams(), Http2Setting.MAX_CONCURRENT_STREAMS);
        applySetting(builder, config.initialWindowSize(), Http2Setting.INITIAL_WINDOW_SIZE);
    }

    // Add value to the builder only when differs from default
    private static void applySetting(Http2Settings.Builder builder, long value, Http2Setting<Long> settings) {
        if (value != settings.defaultValue()) {
            builder.add(settings, value);
        }
    }

    @Override
    public void handle(Limit limit) throws InterruptedException {
        try {
            doHandle(limit);
        } catch (DataReader.InsufficientDataAvailableException e) {
            throw new CloseConnectionException("Connection closed by client", e);
        } catch (Http2Exception e) {
            if (flowControlTimedOut.get()) {
                finish();
                return;
            }
            if (state == State.FINISHED) {
                // already handled
                return;
            }
            ctx.log(LOGGER, DEBUG, "Intentional HTTP/2 exception, code: %s, message: %s",
                    e.code(),
                    e.getMessage());

            ctx.log(LOGGER, TRACE, "Stacktrace of HTTP/2 exception", e);

            Http2GoAway frame = new Http2GoAway(lastProcessedStreamId,
                                                e.code(),
                                                sendErrorDetails ? e.getMessage() : "");
            finish();
            writeConnectionFrame(frame.toFrameData(clientSettings, 0, Http2Flag.NoFlags.create()));
        } catch (CloseConnectionException
                 | InterruptedException
                 | SocketWriterException
                 | UncheckedIOException e) {
            finish();
            throw e;
        } catch (Throwable e) {
            if (flowControlTimedOut.get()) {
                finish();
                throw e;
            }
            if (state == State.FINISHED) {
                // we have already finished this
                return;
            }
            Http2GoAway frame = new Http2GoAway(lastProcessedStreamId,
                                                Http2ErrorCode.INTERNAL,
                                                sendErrorDetails ? e.getClass().getName() + ": " + e.getMessage() : "");
            finish();
            writeConnectionFrame(frame.toFrameData(clientSettings, 0, Http2Flag.NoFlags.create()));
            throw e;
        }
    }

    @SuppressWarnings("removal")
    @Override
    public void handle(Semaphore requestSemaphore) throws InterruptedException {
        handle(FixedLimit.create(requestSemaphore));
    }

    /**
     * Client settings, obtained from SETTINGS frame or HTTP/2 upgrade request.
     *
     * @param http2Settings client settings to use
     */
    public void clientSettings(Http2Settings http2Settings) {
        validateMaxFrameSize(http2Settings);
        if (http2Settings.hasValue(Http2Setting.INITIAL_WINDOW_SIZE)) {
            Long initialWindowSize = http2Settings.value(Http2Setting.INITIAL_WINDOW_SIZE);
            //6.9.2/3 - legal range for the increment to the flow-control window is 1 to 2^31-1 octets.
            if (initialWindowSize > WindowSize.MAX_WIN_SIZE) {
                throw new Http2Exception(Http2ErrorCode.FLOW_CONTROL,
                                         "Window " + initialWindowSize + " size too large");
            }
        }
        this.clientSettings = http2Settings;
        this.receiveFrameListener.frame(ctx, 0, clientSettings);
        if (this.clientSettings.hasValue(Http2Setting.HEADER_TABLE_SIZE)) {
            updateHeaderTableSize(clientSettings.value(Http2Setting.HEADER_TABLE_SIZE));
        }

        if (this.clientSettings.hasValue(Http2Setting.INITIAL_WINDOW_SIZE)) {
            Long initialWindowSize = clientSettings.value(Http2Setting.INITIAL_WINDOW_SIZE);

            //6.9.1/1 - changing the flow-control window for streams that are not yet active
            flowControl.resetInitialWindowSize(initialWindowSize.intValue());

            //6.9.2/1 - SETTINGS frame can alter the initial flow-control
            //   window size for streams with active flow-control windows (that is,
            //   streams in the "open" or "half-closed (remote)" state)
            for (StreamContext sctx : streams.contexts()) {
                Http2StreamState streamState = sctx.stream.streamState();
                if (streamState == Http2StreamState.OPEN || streamState == Http2StreamState.HALF_CLOSED_REMOTE) {
                    sctx.stream.flowControl().outbound().resetStreamWindowSize(initialWindowSize.intValue());
                }
            }

            // Unblock frames waiting for update
            this.flowControl.outbound().triggerUpdate();
        }

        if (this.clientSettings.hasValue(Http2Setting.MAX_FRAME_SIZE)) {
            Long maxFrameSize = this.clientSettings.value(Http2Setting.MAX_FRAME_SIZE);
            flowControl.resetMaxFrameSize(maxFrameSize.intValue());
        }
    }

    private static void validateMaxFrameSize(Http2Settings http2Settings) {
        if (!http2Settings.hasValue(Http2Setting.MAX_FRAME_SIZE)) {
            return;
        }

        Long maxFrameSize = http2Settings.value(Http2Setting.MAX_FRAME_SIZE);
        // specification defines, that the frame size must be between the initial size (16384) and 2^24-1
        if (maxFrameSize < WindowSize.DEFAULT_MAX_FRAME_SIZE || maxFrameSize > WindowSize.MAX_MAX_FRAME_SIZE) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                     "Frame size must be between 2^14 and 2^24-1, but is: " + maxFrameSize);
        }
    }

    /**
     * Connection headers from an upgrade request from HTTP/1.1.
     *
     * @param prologue prologue of the HTTP/2 request
     * @param headers  headers to use for first stream (obtained from original HTTP/1.1 request)
     */
    public void upgradeConnectionData(HttpPrologue prologue, Http2Headers headers) {
        this.upgradePrologue = prologue;
        this.upgradeHeaders = headers;
    }

    // Test seam for HTTP/1.1 upgrade request reconstruction.
    HttpPrologue upgradePrologue() {
        return upgradePrologue;
    }

    // Test seam for timestamp-sensitive connection-idle behavior.
    void lastRequestTimestamp(ZonedDateTime timestamp) {
        this.lastRequestTimestamp = timestamp;
    }

    /**
     * Expect connection preface (prior knowledge).
     */
    public void expectPreface() {
        this.expectPreface = true;
    }

    @Override
    public boolean canInterrupt() {
        return streams.isEmpty();
    }

    @Override
    public String toString() {
        return "[" + ctx.socketId() + " " + ctx.childSocketId() + "]";
    }

    @Override
    public Duration idleTime() {
        return Duration.between(lastRequestTimestamp, DateTime.timestamp());
    }

    void finish() {
        closeFlowControlStates();
        for (StreamContext sctx : streams.contexts()) {
            sctx.stream.closeFromConnection();
        }
        streams.doMaintenance();
        this.state = State.FINISHED;
    }

    @Override
    public void close(boolean interrupt) {
        // either way, finish
        this.canRun = false;

        if (interrupt) {
            closeFlowControlStates();
            // interrupt regardless of current state
            if (myThread != null) {
                myThread.interrupt();
            }
        } else if (canInterrupt()) {
            // only interrupt when not processing a request (there is a chance of a race condition, this edge case
            // is ignored
            myThread.interrupt();
        }
    }

    // jUnit Http2Config pkg only visible test accessor.
    Http2Config config() {
        return http2Config;
    }

    // jUnit Http2Settings pkg only visible test accessor.
    Http2Settings serverSettings() {
        return serverSettings;
    }

    // jUnit Http2Settings pkg only visible test accessor.
    Http2Settings clientSettings() {
        return clientSettings;
    }

    private void flowControlTimeout() {
        if (flowControlTimedOut.compareAndSet(false, true)) {
            closeSocket();
        }
    }

    private void closeSocket() {
        close(true);
        try {
            ctx.serverSocket().close();
        } catch (RuntimeException e) {
            ctx.log(LOGGER, TRACE, "Failed to close HTTP/2 connection.", e);
        }
    }

    private void doHandle(Limit limit) throws InterruptedException {
        myThread = Thread.currentThread();
        while (canRun && state != State.FINISHED) {
            locallyResetStreams.checkOverflow();
            if (expectPreface && state != State.WRITE_SERVER_SETTINGS) {
                readPreface();
                expectPreface = false;
            }
            // usually we read frame and then process it
            if (state == State.READ_FRAME) {
                try {
                    readFrame();
                } catch (DataReader.InsufficientDataAvailableException e) {
                    // no data to read -> connection is closed
                    throw new CloseConnectionException("Connection closed by client", e);
                }
            }
            locallyResetStreams.checkOverflow();

            dispatchHandler(limit);
        }
        if (state != State.FINISHED) {
            if (flowControlTimedOut.get()) {
                Thread.interrupted();
                finish();
                return;
            }
            Http2GoAway frame = new Http2GoAway(0, Http2ErrorCode.NO_ERROR, "Idle timeout");
            finish();
            writeConnectionFrame(frame.toFrameData(clientSettings, 0, Http2Flag.NoFlags.create()));
        }
    }

    private void dispatchHandler(Limit limit) {
        switch (state) {
        case CONTINUATION -> doContinuation();
        case WRITE_SERVER_SETTINGS -> writeServerSettings();
        case WINDOW_UPDATE -> readWindowUpdateFrame();
        case SETTINGS -> doSettings();
        case ACK_SETTINGS -> ackSettings();
        case DATA -> dataFrame();
        case HEADERS -> doHeaders(limit);
        case PRIORITY -> doPriority();
        case READ_PUSH_PROMISE -> throw new Http2Exception(Http2ErrorCode.REFUSED_STREAM, "Push promise not supported");
        case PING -> pingFrame();
        case SEND_PING_ACK -> writePingAck();
        case GO_AWAY -> goAwayFrame();
        case RST_STREAM -> rstStream();
        default -> unknownFrame();
        }
    }

    private void readPreface() {
        BufferData preface = reader.readBuffer(PREFACE_LENGTH);
        byte[] bytes = new byte[PREFACE_LENGTH];
        preface.read(bytes);
        if (!Http2Util.isPreface(bytes)) {
            throw new IllegalStateException("Invalid HTTP/2 connection preface");
        }
        ctx.log(LOGGER, TRACE, "Processed preface data");
        state = State.READ_FRAME;
    }

    private void readFrame() {

        BufferData frameHeaderBuffer = reader.readBuffer(FRAME_HEADER_LENGTH);


        int streamId;
        try {
            frameHeader = Http2FrameHeader.create(frameHeaderBuffer);
            streamId = frameHeader.streamId();
            receiveFrameListener.frameHeader(ctx, streamId, frameHeaderBuffer);
        } catch (Throwable e) {
            // cannot determine correct stream id
            receiveFrameListener.frameHeader(ctx, 0, frameHeaderBuffer);
            throw e;
        }
        receiveFrameListener.frameHeader(ctx, frameHeader.streamId(), this.frameHeader);

        // https://datatracker.ietf.org/doc/html/rfc7540#section-4.1
        if (serverSettings.value(Http2Setting.MAX_FRAME_SIZE) < frameHeader.length()) {
            throw new Http2Exception(Http2ErrorCode.FRAME_SIZE, "Frame size " + frameHeader.length() + " is too big");
        }

        frameHeader.type().checkLength(frameHeader.length());

        // read the frame
        if (frameHeader.length() == 0) {
            frameInProgress = BufferData.empty();
        } else {
            frameInProgress = reader.readBuffer(frameHeader.length());
        }

        receiveFrameListener.frame(ctx, streamId, frameInProgress);
        this.state = switch (frameHeader.type()) {
            case DATA -> State.DATA;
            case HEADERS -> State.HEADERS;
            case PRIORITY -> State.PRIORITY;
            case RST_STREAM -> State.RST_STREAM;
            case SETTINGS -> State.SETTINGS;
            case PUSH_PROMISE -> State.READ_PUSH_PROMISE;
            case PING -> State.PING;
            case GO_AWAY -> State.GO_AWAY;
            case WINDOW_UPDATE -> State.WINDOW_UPDATE;
            case CONTINUATION -> State.CONTINUATION;
            case UNKNOWN -> State.UNKNOWN;
        };

        if (continuationExpectedStreamId != 0) {
            // somebody expects header data, we cannot receive anything else
            if (state == State.CONTINUATION) {
                if (continuationExpectedStreamId != streamId) {
                    // received headers for wrong stream
                    throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Received CONTINUATION for stream " + streamId
                            + ", expected for " + continuationExpectedStreamId);
                }
            } else {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Expecting CONTINUATION for stream "
                        + continuationExpectedStreamId + ", received " + state + " for " + streamId);
            }
        }
    }

    private void doContinuation() {
        Http2Flag.ContinuationFlags flags = frameHeader.flags(Http2FrameTypes.CONTINUATION);

        if (locallyResetContinuationExpectedStreamId == frameHeader.streamId()) {
            discardContinuationForLocallyResetStream(flags);
            return;
        }

        stream(frameHeader.streamId())
                .addContinuation(new Http2FrameData(frameHeader, inProgressFrame()));

        if (flags.endOfHeaders()) {
            state = State.HEADERS;
        } else {
            state = State.READ_FRAME;
        }
    }

    private void discardContinuationForLocallyResetStream(Http2Flag.ContinuationFlags flags) {
        BufferData continuationData = inProgressFrame();
        if (frameHeader.length() > 0) {
            if (locallyResetContinuationData.size() >= MAX_QUEUED_HEADER_FRAMES) {
                throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM, "Too many header block fragments.");
            }
            locallyResetContinuationHeaderBlockSize += frameHeader.length();
            if (locallyResetContinuationHeaderBlockSize > maxDroppedHeaderBlockSize) {
                throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM,
                                         "Too many headers after stream reset.");
            }
            locallyResetContinuationData.add(new Http2FrameData(frameHeader, continuationData));
        }
        if (flags.endOfHeaders()) {
            decodeLocallyResetHeaders(locallyResetContinuationData.toArray(new Http2FrameData[0]));
            locallyResetContinuationData.clear();
            locallyResetContinuationHeaderBlockSize = 0;
            if (locallyResetContinuationEndOfStream) {
                locallyResetStreams.remove(frameHeader.streamId());
            }
            locallyResetContinuationExpectedStreamId = 0;
            locallyResetContinuationEndOfStream = false;
            continuationExpectedStreamId = 0;
        }
        state = State.READ_FRAME;
    }

    private void writeServerSettings() {
        writeConnectionFrame(serverSettings.toFrameData(serverSettings, 0, Http2Flag.SettingsFlags.create(0)));

        // Initial window size for connection is not configurable, subsequent update win update is needed
        int connectionWinSizeUpd = http2Config.initialWindowSize() - WindowSize.DEFAULT_WIN_SIZE;
        if (connectionWinSizeUpd > 0) {
            Http2WindowUpdate windowUpdate = new Http2WindowUpdate(http2Config.initialWindowSize() - WindowSize.DEFAULT_WIN_SIZE);
            writeConnectionFrame(windowUpdate.toFrameData(clientSettings, 0, Http2Flag.NoFlags.create()));
        }

        state = State.READ_FRAME;
    }

    private void readWindowUpdateFrame() {
        Http2WindowUpdate windowUpdate = Http2WindowUpdate.create(inProgressFrame());
        int streamId = frameHeader.streamId();

        receiveFrameListener.frame(ctx, streamId, windowUpdate);

        state = State.READ_FRAME;

        int increment = windowUpdate.windowSizeIncrement();


        if (streamId == 0) {
            // overall connection
            if (increment == 0) {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Window size 0");
            }

            long size = flowControl.incrementOutboundConnectionWindowSize(increment);
            if (size > WindowSize.MAX_WIN_SIZE || size < 0) {
                throw new Http2Exception(Http2ErrorCode.FLOW_CONTROL, "Window size too big.");
            }
        } else {
            StreamContext stream = streams.get(streamId);
            if (stream == null) {
                if (streamId > lastStreamId) {
                    String msg = "Received WINDOW_UPDATE for stream " + streamId + " in state IDLE";
                    throw new Http2Exception(Http2ErrorCode.PROTOCOL, msg);
                }
                return;
            }
            try {
                if (streams.isActive(streamId)) {
                    this.lastRequestTimestamp = DateTime.timestamp();
                }
                stream.stream().windowUpdate(windowUpdate);
            } catch (Http2Exception ignored) {
                // stream closed
            }
        }
    }

    private void doSettings() {
        if (frameHeader.streamId() != 0) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Settings must use stream ID 0, but use " + frameHeader.streamId());
        }
        Http2Flag.SettingsFlags flags = frameHeader.flags(Http2FrameTypes.SETTINGS);

        if (flags.ack()) {
            state = State.READ_FRAME;
            if (frameHeader.length() > 0) {
                throw new Http2Exception(Http2ErrorCode.FRAME_SIZE, "Settings with ACK should not have payload.");
            }
        } else {
            clientSettings(Http2Settings.create(inProgressFrame()));

            state = State.ACK_SETTINGS;
        }
    }

    private void ackSettings() {
        Http2Flag.SettingsFlags flags = Http2Flag.SettingsFlags.create(Http2Flag.ACK);
        Http2FrameHeader header = Http2FrameHeader.create(0, Http2FrameTypes.SETTINGS, flags, 0);
        writeConnectionFrame(new Http2FrameData(header, BufferData.empty()));
        state = State.READ_FRAME;

        if (upgradeHeaders != null) {
            // initial request from outside
            boolean hasEntity = upgradeHasEntity(upgradeHeaders);
            // we now have all information needed to execute
            Http2ServerStream stream = stream(1).stream();
            activateStream(1);
            stream.prologue(upgradePrologue);
            stream.headers(upgradeHeaders, !hasEntity);
            upgradeHeaders = null;
            ctx.executor()
                    .submit(new StreamRunnable(streams, stream, Thread.currentThread()));
            lastProcessedStreamId = Math.max(1, lastProcessedStreamId);
        }
    }

    private static boolean upgradeHasEntity(Http2Headers headers) {
        io.helidon.http.Headers httpHeaders = headers.httpHeaders();
        if (!httpHeaders.contains(HeaderNames.CONTENT_LENGTH)) {
            return httpHeaders.containsToken(HeaderValues.TRANSFER_ENCODING_CHUNKED);
        }
        OptionalLong contentLength;
        try {
            contentLength = httpHeaders.contentLength();
        } catch (NumberFormatException e) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Content-Length header must be a number.", e);
        } catch (IllegalArgumentException e) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, e.getMessage(), e);
        }
        return contentLength.orElse(0) > 0 || httpHeaders.containsToken(HeaderValues.TRANSFER_ENCODING_CHUNKED);
    }

    private void dataFrame() {
        BufferData buffer;

        int streamId = frameHeader.streamId();
        boolean endOfStream = frameHeader.flags(Http2FrameTypes.DATA).endOfStream();
        if (streamId != 0 && locallyResetStreams.contains(streamId)) {
            discardDataForLocallyResetStream(streamId, endOfStream);
            state = State.READ_FRAME;
            return;
        }

        StreamContext stream = stream(streamId);
        stream.stream().checkDataReceivable();

        // Flow-control: reading frameHeader.length() bytes from HTTP2 socket for known stream ID.
        int length = frameHeader.length();
        if (length > 0) {
            emptyFrames = 0;
            if (streamId > 0 && frameHeader.type() != Http2FrameType.HEADERS) {
                // Stream ID > 0: update connection and stream
                stream.stream()
                        .flowControl()
                        .inbound()
                        .decrementWindowSize(length);
            }
        } else {
            if (emptyFrames++ > maxEmptyFrames && !endOfStream) {
                throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM, "Too much subsequent empty frames received.");
            }
        }

        if (frameHeader.flags(Http2FrameTypes.DATA).padded()) {
            BufferData frameData = inProgressFrame();
            int padLength = frameData.read();
            int dataLength = frameHeader.length() - padLength - 1;

            if (dataLength == 0) {
                buffer = BufferData.empty();
            } else if (dataLength > 0) {
                buffer = BufferData.create(dataLength);
                buffer.write(frameData, dataLength);
            } else {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Invalid pad length");
            }
            frameData.skip(padLength);
        } else {
            buffer = inProgressFrame();
        }

        stream.stream().data(frameHeader, buffer, endOfStream);
        if (endOfStream) {
            locallyResetStreams.remove(streamId);
        }

        // 5.1 - In HALF-CLOSED state we need to wait for either RST-STREAM or DATA with endStream flag
        // even when handler has already finished
        if ((REMOVABLE_STREAMS.contains(stream.stream.streamState())) && endOfStream) {
            streams.remove(streamId);
        }

        state = State.READ_FRAME;
    }

    private void discardDataForLocallyResetStream(int streamId, boolean endOfStream) {
        int length = frameHeader.length();
        if (length > 0) {
            emptyFrames = 0;
            flowControl.decrementInboundConnectionWindowSize(length);
            flowControl.incrementInboundConnectionWindowSize(length);
        } else if (emptyFrames++ > maxEmptyFrames && !endOfStream) {
            throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM, "Too much subsequent empty frames received.");
        }
        BufferData frameData = inProgressFrame();
        frameData.skip(frameData.available());
        if (endOfStream) {
            locallyResetStreams.remove(streamId);
        }
    }

    @SuppressWarnings("checkstyle:MethodLength")
    private void doHeaders(Limit limit) {
        int streamId = frameHeader.streamId();
        if (streamId != 0 && frameHeader.type() == Http2FrameType.HEADERS && locallyResetStreams.contains(streamId)) {
            discardHeadersForLocallyResetStream(streamId);
            return;
        }

        StreamContext streamContext = stream(streamId);

        boolean trailers = streamContext.stream().checkHeadersReceivable();
        boolean newStream = !trailers;

        // first frame, expecting continuation
        if (frameHeader.type() == Http2FrameType.HEADERS && !frameHeader.flags(Http2FrameTypes.HEADERS).endOfHeaders()) {
            // this needs to retain the data until we receive last continuation, cannot use the same data
            streamContext.addHeadersToBeContinued(frameHeader, inProgressFrame().copy());
            this.continuationExpectedStreamId = streamId;
            this.state = State.READ_FRAME;
            return;
        }

        // we are sure this is the last frame of headers
        boolean endOfStream;
        Http2Headers headers;
        LongConsumer decodedHeaderSizeConsumer = decodedHeaderSizeConsumer();
        Http2ServerStream stream = streamContext.stream();
        if (initConnectionHeaders) {
            ctx.remotePeer().tlsCertificates()
                    .flatMap(TlsUtils::parseCn)
                    .ifPresent(cn -> connectionHeaders.add(X_HELIDON_CN, cn));
            initConnectionHeaders = false;
        }

        if (frameHeader.type() == Http2FrameType.CONTINUATION) {
            // end of continuations with header frames
            headers = Http2Headers.createRequest(stream,
                                                 requestDynamicTable,
                                                 requestHuffman,
                                                 Http2Headers.create(connectionHeaders),
                                                 SERVER_CONTROLLED_REQUEST_HEADERS,
                                                 decodedHeaderSizeConsumer,
                                                 caseSensitiveMethods,
                                                 streamContext.contData());
            endOfStream = streamContext.contHeader().flags(Http2FrameTypes.HEADERS).endOfStream();
            streamContext.clearContinuations();
            continuationExpectedStreamId = 0;
        } else {
            endOfStream = frameHeader.flags(Http2FrameTypes.HEADERS).endOfStream();
            try {
                headers = Http2Headers.createRequest(stream,
                                                     requestDynamicTable,
                                                     requestHuffman,
                                                     Http2Headers.create(connectionHeaders),
                                                     SERVER_CONTROLLED_REQUEST_HEADERS,
                                                     decodedHeaderSizeConsumer,
                                                     caseSensitiveMethods,
                                                     new Http2FrameData(frameHeader, inProgressFrame()));
            } finally {
                streamContext.clearContinuations();
            }
        }

        // Method rejection is deferred until the whole HPACK block has been decoded.
        try {
            headers.method();
        } catch (Http2Exception e) {
            if (newStream) {
                activateStream(streamId);
            }
            stream.resetProtocolError(0, endOfStream);
            state = State.READ_FRAME;
            return;
        }
        receiveFrameListener.headers(ctx, streamId, headers);

        if (trailers) {
            if (!endOfStream) {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Received trailers without endOfStream flag " + streamId);
            }
            stream.closeFromRemote();
            locallyResetStreams.remove(streamId);
            state = State.READ_FRAME;
            // Client's trailers are ignored, we don't provide any API to consume them yet
            return;
        }

        try {
            headers.validateRequest();
            if (http2Config.validateRequestHeaders()) {
                for (var header : headers.httpHeaders()) {
                    if (!SERVER_CONTROLLED_REQUEST_HEADERS.contains(header.headerName())) {
                        try {
                            header.validate();
                        } catch (IllegalArgumentException e) {
                            throw new Http2Exception(Http2ErrorCode.PROTOCOL, e.getMessage(), e);
                        }
                    }
                }
            }
        } catch (Http2Exception e) {
            if (e.code() != Http2ErrorCode.PROTOCOL) {
                throw e;
            }
            stream.resetProtocolError(0, endOfStream);
            state = State.READ_FRAME;
            return;
        }

        ProxyProtocolData proxyProtocolData = ctx.proxyProtocolData().orElse(null);
        if (proxyProtocolData != null) {
            Http2Headers originalHeaders = headers;
            WritableHeaders<?> requestHeaders = WritableHeaders.create();
            headers = Http2Headers.create(requestHeaders)
                    .method(originalHeaders.method())
                    .path(originalHeaders.path())
                    .scheme(originalHeaders.scheme());
            String authority = originalHeaders.authority();
            if (authority != null) {
                headers.authority(authority);
            }
            for (var header : originalHeaders.httpHeaders()) {
                requestHeaders.add(header);
            }
            requestHeaders.remove(X_FORWARDED_FOR);
            requestHeaders.remove(X_FORWARDED_PORT);

            ProxyProtocolData.Family family = proxyProtocolData.family();
            String sourceAddress = proxyProtocolData.sourceAddress();
            if ((family == IPv4 || family == IPv6) && !sourceAddress.isEmpty()) {
                requestHeaders.set(X_FORWARDED_FOR, sourceAddress);
            }
            int destPort = proxyProtocolData.destPort();
            if (destPort != -1) {
                requestHeaders.set(X_FORWARDED_PORT, destPort);
            }
        }

        String path = headers.path();
        Method method = headers.method();
        if (newStream) {
            activateStream(streamId);
        }
        HttpPrologue httpPrologue;
        try {
            if (validateRequestTarget(method, path)) {
                httpPrologue = HttpPrologue.create(FULL_PROTOCOL,
                                                   PROTOCOL,
                                                   PROTOCOL_VERSION,
                                                   method,
                                                   UriPath.createRelative(UriPath.root(), path),
                                                   UriQuery.empty(),
                                                   UriFragment.empty());
            } else {
                httpPrologue = HttpPrologue.create(FULL_PROTOCOL,
                                                   PROTOCOL,
                                                   PROTOCOL_VERSION,
                                                   method,
                                                   path,
                                                   http2Config.validatePath());
            }
            if (http2Config.validatePath() && httpPrologue.hasQuery()) {
                UriValidator.validateQuery(httpPrologue.query().rawValue());
            }
        } catch (IllegalArgumentException ignored) {
            stream.resetProtocolError(0, endOfStream);
            state = State.READ_FRAME;
            return;
        }
        stream.prologue(httpPrologue);
        stream.requestLimit(limit);
        stream.headers(headers, endOfStream);
        if (stream.streamState() == Http2StreamState.CLOSED) {
            state = State.READ_FRAME;
            return;
        }
        state = State.READ_FRAME;

        this.lastRequestTimestamp = DateTime.timestamp();
        // we now have all information needed to execute
        ctx.executor()
                .submit(new StreamRunnable(streams, stream, Thread.currentThread()));
        lastProcessedStreamId = Math.max(streamId, lastProcessedStreamId);
    }

    private boolean validateRequestTarget(Method method, String requestTarget) {
        boolean specialRequestTarget = Method.OPTIONS.equals(method) && "*".equals(requestTarget);
        if (!http2Config.validatePath()) {
            return specialRequestTarget;
        }
        if (specialRequestTarget) {
            return true;
        }
        if (!requestTarget.isEmpty()
                && requestTarget.charAt(0) == '/'
                && requestTarget.indexOf('#') == -1) {
            return false;
        }
        throw new IllegalArgumentException("Invalid HTTP/2 request-target form");
    }

    private void activateStream(int streamId) {
        streams.doMaintenance();
        if (streams.size() + 1 > maxClientConcurrentStreams) {
            streams.remove(streamId);
            streams.doMaintenance();
            throw new Http2Exception(Http2ErrorCode.REFUSED_STREAM,
                                     "Maximum concurrent streams limit " + maxClientConcurrentStreams + " exceeded");
        }
        streams.activate(streamId);
    }

    private void discardHeadersForLocallyResetStream(int streamId) {
        Http2Flag.HeaderFlags flags = frameHeader.flags(Http2FrameTypes.HEADERS);
        Http2FrameData headersFrame = new Http2FrameData(frameHeader, inProgressFrame());
        if (flags.endOfHeaders()) {
            decodeLocallyResetHeaders(headersFrame);
            if (flags.endOfStream()) {
                locallyResetStreams.remove(streamId);
            }
        } else {
            locallyResetContinuationData.clear();
            locallyResetContinuationData.add(headersFrame);
            locallyResetContinuationHeaderBlockSize = frameHeader.length();
            if (locallyResetContinuationHeaderBlockSize > maxDroppedHeaderBlockSize) {
                throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM,
                                         "Too many headers after stream reset.");
            }
            continuationExpectedStreamId = streamId;
            locallyResetContinuationExpectedStreamId = streamId;
            locallyResetContinuationEndOfStream = flags.endOfStream();
        }
        state = State.READ_FRAME;
    }

    private void decodeLocallyResetHeaders(Http2FrameData... frames) {
        Http2Headers.createRequest(DISCARDING_STREAM,
                                   requestDynamicTable,
                                   requestHuffman,
                                   Http2Headers.create(connectionHeaders),
                                   SERVER_CONTROLLED_REQUEST_HEADERS,
                                   decodedHeaderSizeConsumer(),
                                   caseSensitiveMethods,
                                   frames);
    }

    private LongConsumer decodedHeaderSizeConsumer() {
        long[] decodedHeadersSize = new long[1];
        int[] decodedHeaderCount = new int[1];
        int maxHeadersSize = http2Config.maxHeadersSize();
        int maxHeaderFieldCount = http2Config.maxHeaderFieldCount();
        return decodedSize -> {
            if (++decodedHeaderCount[0] > maxHeaderFieldCount) {
                throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM,
                                         "Request Header Fields Too Large");
            }
            decodedHeadersSize[0] += decodedSize;
            if (maxHeadersSize > 0 && decodedHeadersSize[0] > maxHeadersSize) {
                throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM,
                                         "Request Header Fields Too Large");
            }
        };
    }

    private void pingFrame() {
        if (frameHeader.streamId() != 0) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                     "Received ping for a stream " + frameHeader.streamId());
        }
        if (frameHeader.length() != 8) {
            throw new Http2Exception(Http2ErrorCode.FRAME_SIZE,
                                     "Received ping with wrong size. Should be 8 bytes, is " + frameHeader.length());
        }
        if (frameHeader.flags(Http2FrameTypes.PING).ack()) {
            locallyResetStreams.acknowledge(inProgressFrame().readLong());
            state = State.READ_FRAME;
        } else {
            ping = Http2Ping.create(inProgressFrame());
            receiveFrameListener.frame(ctx, 0, ping);
            state = State.SEND_PING_ACK;
        }
    }

    private void doPriority() {
        Http2Priority http2Priority = Http2Priority.create(inProgressFrame());
        receiveFrameListener.frame(ctx, http2Priority.streamId(), http2Priority);

        if (frameHeader.streamId() == 0) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Priority with stream id 0");
        }

        if (http2Priority.streamId() == frameHeader.streamId()) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Stream depends on itself");
        }

        StreamContext stream = streams.get(frameHeader.streamId());
        if (stream == null) {
            // Priority for idle or closed streams is only a scheduling hint.
            state = State.READ_FRAME;
            return;
        }
        if (stream.continuationData.isEmpty()) {
            stream.stream().priority(http2Priority);
            state = State.READ_FRAME;
        } else {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Received priority while processing headers");
        }
    }

    void pendingPing(Http2Ping ping) {
        this.ping = ping;
    }

    void writePingAck() {
        BufferData frame = ping.data();
        Http2FrameHeader header = Http2FrameHeader.create(frame.available(),
                                                          Http2FrameTypes.PING,
                                                          Http2Flag.PingFlags.create(Http2Flag.ACK),
                                                          0);
        ping = null;
        writeConnectionFrame(new Http2FrameData(header, frame));
        state = State.READ_FRAME;
    }

    void writeConnectionFrame(Http2FrameData frame) {
        try {
            connectionWriter.write(frame);
        } catch (SocketWriterException | UncheckedIOException e) {
            throw new ServerConnectionException("Failed to write HTTP/2 connection frame", e);
        }
    }

    private void goAwayFrame() {
        Http2GoAway go = Http2GoAway.create(inProgressFrame());
        receiveFrameListener.frame(ctx, 0, go);
        if (go.errorCode() != Http2ErrorCode.NO_ERROR) {
            ctx.log(LOGGER, DEBUG, "Received go away. Error code: %s", go.errorCode());
        }
        finish();
    }

    private void rstStream() {
        Http2RstStream rstStream = Http2RstStream.create(inProgressFrame());
        int streamId = frameHeader.streamId();
        receiveFrameListener.frame(ctx, streamId, rstStream);

        if (streamId % 2 != 0 && streamId <= lastStreamId && streams.get(streamId) == null) {
            // A reset can arrive after a closed stream has been removed and a newer stream has opened.
            // Do not recreate the closed stream or fail unrelated requests on the connection.
            state = State.READ_FRAME;
            return;
        }

        try {
            StreamContext streamContext = stream(streamId);
            boolean rapidReset = streamContext.stream().rstStream(rstStream);
            connectionChecks.rapidResetCheck(rapidReset);
            state = State.READ_FRAME;
        } catch (Http2Exception e) {
            if (e.getMessage().startsWith("Stream closed")) {
                // expected state, probably closed by remote peer
                state = State.READ_FRAME;
                return;
            }
            throw e;
        } finally {
            locallyResetStreams.remove(streamId);
            streams.remove(streamId);
        }
    }

    private void unknownFrame() {
        // intentionally ignored
        state = State.READ_FRAME;
    }

    private StreamContext stream(int streamId) {
        if (streamId % 2 == 0) {
            // client side must send odd identifiers
            throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                     "Stream " + streamId + " is even, only odd numbers allowed");
        }
        boolean closed = streamId <= lastStreamId;
        lastStreamId = Math.max(streamId, lastStreamId);

        // this method is only called from a single thread (the connection thread)
        StreamContext streamContext = streams.get(streamId);
        if (streamContext == null) {
            if (closed) {
                throw new Http2Exception(Http2ErrorCode.STREAM_CLOSED, "Stream closed");
            }
            // Bound retained field-block fragments independently of the decoded header-size policy.
            long maxHeaderBlockSize = Math.max(http2Config.maxFrameSize(),
                                               Math.max(MIN_HEADER_BLOCK_SIZE,
                                                        4L * Math.max(0, http2Config.maxHeadersSize())));
            Http2ServerStream serverStream = new Http2ServerStream(ctx,
                                                                   streams,
                                                                   locallyResetStreams,
                                                                   this::streamFinished,
                                                                   routing,
                                                                   http2Config,
                                                                   subProviders,
                                                                   streamId,
                                                                   serverSettings,
                                                                   clientSettings,
                                                                   connectionWriter,
                                                                   flowControl,
                                                                   connectionChecks);
            registerFlowControlStreamState(new FlowControlStreamState(streamId, serverStream.flowControl()));
            streamContext = new StreamContext(streamId,
                                              maxHeaderBlockSize,
                                              serverStream);
            streams.put(streamContext);
            streams.doMaintenance();
        }
        // any request for a specific stream is now considered a valid update of connection (ignoring management messages
        // on stream 0)
        this.lastRequestTimestamp = DateTime.timestamp();
        return streamContext;
    }

    private void streamFinished(int streamId) {
        FlowControlStreamState streamState = flowControlStreamStates.get(streamId);
        if (streamState != null) {
            streamState.streamFinished();
        }
    }

    private void registerFlowControlStreamState(FlowControlStreamState streamState) {
        flowControlLifecycleLock.lock();
        try {
            if (flowControlConnectionClosed) {
                throw new Http2Exception(Http2ErrorCode.STREAM_CLOSED,
                                         "Connection closed while creating stream " + streamState.streamId);
            }
            FlowControlStreamState previous = flowControlStreamStates.putIfAbsent(streamState.streamId, streamState);
            if (previous != null) {
                throw new Http2Exception(Http2ErrorCode.INTERNAL,
                                         "Duplicate flow-control state for stream " + streamState.streamId);
            }
        } finally {
            flowControlLifecycleLock.unlock();
        }
    }

    private void closeFlowControlStates() {
        List<FlowControlStreamState> streamStates;
        flowControlLifecycleLock.lock();
        try {
            if (flowControlConnectionClosed) {
                return;
            }
            flowControlConnectionClosed = true;
            streamStates = List.copyOf(flowControlStreamStates.values());
        } finally {
            flowControlLifecycleLock.unlock();
        }
        for (FlowControlStreamState streamState : streamStates) {
            streamState.connectionClosed();
        }
        flowControlStreamStates.clear();
    }

    private BufferData inProgressFrame() {
        BufferData inProgress = this.frameInProgress;
        this.frameInProgress = null;
        if (inProgress == null) {
            throw new Http2Exception(Http2ErrorCode.INTERNAL, "In progress frame is null for state: " + state);
        }
        return inProgress;
    }

    private void updateHeaderTableSize(long value) {
        try {
            connectionWriter.updateHeaderTableSize(value);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CloseConnectionException("Failed to update header table size, interrupted", e);
        }
    }

    private enum DeadlineState {
        NEW,
        RUNNING,
        CANCELED,
        EXPIRED
    }

    private enum FlowControlState {
        OPEN,
        STREAM_CLOSED,
        CONNECTION_CLOSED
    }

    private enum State {
        READ_FRAME,
        DATA,
        HEADERS,
        PRIORITY,
        RST_STREAM,
        SETTINGS,
        READ_PUSH_PROMISE,
        PING,
        GO_AWAY,
        WINDOW_UPDATE,
        ACK_SETTINGS,
        WRITE_SERVER_SETTINGS,
        FINISHED,
        SEND_PING_ACK,
        CONTINUATION,
        // unknown frames must be discarded
        UNKNOWN
    }

    // Package-private for deterministic tests of writer-thread failure handling.
    record StreamRunnable(Http2ConnectionStreams streams,
                          Http2ServerStream stream,
                          Thread handlerThread) implements Runnable {

        @Override
        public void run() {
            try {
                stream.run();
            } catch (SocketWriterException e) {
                handlerThread.interrupt();
                LOGGER.log(DEBUG, "Socket writer error on writer thread", e);
            } catch (UncheckedIOException e) {
                // Broken connection
                if (e.getCause() instanceof SocketException) {
                    // Interrupt handler thread
                    handlerThread.interrupt();
                    LOGGER.log(DEBUG, "Socket error on writer thread", e);
                } else {
                    throw e;
                }
            } finally {
                // 5.1 - In HALF-CLOSED state we need to wait for either RST-STREAM or DATA with endStream flag
                if (stream.streamState() == Http2StreamState.CLOSED) {
                    streams.remove(stream.streamId());
                }
            }
        }
    }

    static class StreamContext {
        private final List<Http2FrameData> continuationData = new ArrayList<>();
        private final long maxHeaderBlockSize;
        private final int streamId;
        private final Http2ServerStream stream;
        private long headerBlockSize = 0;

        private Http2FrameHeader continuationHeader;

        StreamContext(int streamId, long maxHeaderBlockSize, Http2ServerStream stream) {
            this.streamId = streamId;
            this.maxHeaderBlockSize = maxHeaderBlockSize;
            this.stream = stream;
        }

        public Http2ServerStream stream() {
            return stream;
        }

        Http2FrameData[] contData() {
            return continuationData.toArray(new Http2FrameData[0]);
        }

        Http2FrameHeader contHeader() {
            return continuationHeader;
        }

        void addContinuation(Http2FrameData frameData) {
            if (continuationData.isEmpty()) {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Received continuation without headers.");
            }
            if (frameData.header().length() == 0) {
                return;
            }
            if (continuationData.size() >= MAX_QUEUED_HEADER_FRAMES) {
                throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM, "Too many header block fragments.");
            }
            addAndValidateHeaderBlockSize(frameData.header().length());
            this.continuationData.add(frameData);
        }

        void addHeadersToBeContinued(Http2FrameHeader frameHeader, BufferData bufferData) {
            clearContinuations();
            addAndValidateHeaderBlockSize(frameHeader.length());
            continuationHeader = frameHeader;
            this.continuationData.add(new Http2FrameData(frameHeader, bufferData));
        }

        private void addAndValidateHeaderBlockSize(int headerSizeIncrement) {
            headerBlockSize += headerSizeIncrement;
            if (maxHeaderBlockSize > 0 && headerBlockSize > maxHeaderBlockSize) {
                throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM,
                        "Request Header Fields Too Large");
            }
        }

        private void clearContinuations() {
            continuationData.clear();
            headerBlockSize = 0;
        }
    }

    private final class LocallyResetStreams implements Http2ServerStream.LocallyResetStreamTracker {
        private final Map<Integer, Long> streamIds = new ConcurrentHashMap<>();
        private final Map<Long, Integer> pingStreamIds = new HashMap<>();
        private final ReentrantLock lock = new ReentrantLock();
        private final int maxStreamIds;
        private volatile boolean overflow;

        private LocallyResetStreams(int maxConcurrentStreams) {
            // A peer can start its next requests before receiving the PINGs following the previous resets.
            maxStreamIds = 2 * maxConcurrentStreams;
        }

        @Override
        public void add(int streamId) {
            lock.lock();
            try {
                if (streamIds.containsKey(streamId)) {
                    return;
                }
                if (streamIds.size() >= maxStreamIds) {
                    overflow = true;
                    return;
                }
                streamIds.put(streamId, 0L);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void remoteComplete(int streamId) {
            remove(streamId);
        }

        private void resetSent(int streamId) {
            long pingId;
            lock.lock();
            try {
                Long previousPing = streamIds.get(streamId);
                if (previousPing == null || previousPing != 0) {
                    return;
                }
                do {
                    pingId = RESET_PING_RANDOM.nextLong();
                } while (pingId == 0 || pingStreamIds.containsKey(pingId));
                streamIds.put(streamId, pingId);
                pingStreamIds.put(pingId, streamId);
            } finally {
                lock.unlock();
            }
            // The RST_STREAM writer still holds its serialization lock, so this PING follows that reset.
            // RFC 9113 section 5.1 permits its acknowledgment to retire the closed-stream history.
            Http2Ping ping = Http2Ping.create(BufferData.create(8).writeInt64(pingId));
            try {
                writeConnectionFrame(ping.toFrameData());
            } catch (ServerConnectionException e) {
                closeSocket();
                throw e;
            }
        }

        private void acknowledge(long pingId) {
            Integer streamId;
            lock.lock();
            try {
                streamId = pingStreamIds.remove(pingId);
            } finally {
                lock.unlock();
            }
            if (streamId != null) {
                streams.doMaintenance();
                remove(streamId);
            }
        }

        private boolean contains(int streamId) {
            return streamIds.containsKey(streamId);
        }

        private boolean remove(int streamId) {
            lock.lock();
            try {
                Long pingId = streamIds.remove(streamId);
                if (pingId == null) {
                    return false;
                }
                pingStreamIds.remove(pingId);
                return true;
            } finally {
                lock.unlock();
            }
        }

        private void checkOverflow() {
            if (overflow) {
                throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM, "Too many locally reset streams.");
            }
        }
    }

    private final class ConnectionDataWriter implements DataWriter {
        private final DataWriter delegate;

        private ConnectionDataWriter(DataWriter delegate) {
            this.delegate = delegate;
        }

        @Override
        public void write(BufferData... buffers) {
            delegate.write(buffers);
        }

        @Override
        public void write(BufferData buffer) {
            delegate.write(buffer);
        }

        @Override
        public void writeNow(BufferData... buffers) {
            delegate.writeNow(buffers);
        }

        @Override
        public void writeNow(BufferData buffer) {
            delegate.writeNow(buffer);
        }

        @Override
        public void flush() {
            delegate.flush();
        }

        @Override
        public void close() {
            Http2Connection.this.close(true);
        }
    }

    private class ConnectionWriter extends Http2ConnectionWriter {
        private ConnectionWriter(List<Http2FrameListener> listeners) {
            super(ctx, new ConnectionDataWriter(ctx.dataWriter()), listeners);
        }

        @Override
        public void write(Http2FrameData frame) {
            if (frame.header().type() == Http2FrameType.RST_STREAM) {
                super.write(frame, () -> locallyResetStreams.resetSent(frame.header().streamId()));
            } else {
                super.write(frame);
            }
        }

        @Override
        public void writeData(Http2FrameData frame, FlowControl.Outbound flowControl) {
            int streamId = frame.header().streamId();
            FlowControlStreamState streamState = flowControlStreamStates.get(streamId);
            if (streamState == null) {
                throw new Http2Exception(Http2ErrorCode.STREAM_CLOSED,
                                         "Flow-control state is closed for stream " + streamId);
            }
            Thread thread = Thread.currentThread();
            FlowControlWriteState writeState = streamState.writerStarted(thread);
            try {
                for (Http2FrameData dataFrame : frame.split(WindowSize.DEFAULT_MAX_FRAME_SIZE)) {
                    super.writeData(dataFrame, flowControl, writeState);
                }
            } catch (Http2Exception e) {
                if (e.code() == Http2ErrorCode.FLOW_CONTROL
                        && e.getCause() instanceof TimeoutException) {
                    Http2Connection.this.flowControlTimeout();
                }
                throw e;
            } finally {
                streamState.writerFinished(writeState);
            }
        }

        private void writeWindowUpdates(int streamId, int connectionIncrement, int streamIncrement) {
            try {
                if (connectionIncrement > 0 && streamIncrement > 0) {
                    writeBatch(new Http2WindowUpdate(connectionIncrement)
                                       .toFrameData(clientSettings, 0, Http2Flag.NoFlags.create()),
                               new Http2WindowUpdate(streamIncrement)
                                       .toFrameData(clientSettings, streamId, Http2Flag.NoFlags.create()));
                } else if (connectionIncrement > 0) {
                    write(new Http2WindowUpdate(connectionIncrement)
                                  .toFrameData(clientSettings, 0, Http2Flag.NoFlags.create()));
                } else if (streamIncrement > 0) {
                    write(new Http2WindowUpdate(streamIncrement)
                                  .toFrameData(clientSettings, streamId, Http2Flag.NoFlags.create()));
                }
            } catch (SocketWriterException | UncheckedIOException e) {
                throw new ServerConnectionException("Failed to write HTTP/2 connection frame", e);
            }
        }
    }

    private class FlowControlDeadline {
        private final AtomicReference<DeadlineState> state = new AtomicReference<>(DeadlineState.NEW);
        private final Thread thread;

        private FlowControlDeadline(int streamId) {
            this.thread = Thread.ofVirtual()
                    .name("helidon-http2-flow-control-timeout-" + streamId)
                    .inheritInheritableThreadLocals(false)
                    .unstarted(this::expire);
        }

        private void start() {
            if (state.compareAndSet(DeadlineState.NEW, DeadlineState.RUNNING)) {
                thread.start();
            }
        }

        private void cancel() {
            while (true) {
                DeadlineState currentState = state.get();
                switch (currentState) {
                case NEW -> {
                    if (state.compareAndSet(DeadlineState.NEW, DeadlineState.CANCELED)) {
                        return;
                    }
                }
                case RUNNING -> {
                    if (state.compareAndSet(DeadlineState.RUNNING, DeadlineState.CANCELED)) {
                        thread.interrupt();
                        return;
                    }
                }
                case CANCELED, EXPIRED -> {
                    return;
                }
                default -> throw new IllegalStateException("Unknown deadline state: " + currentState);
                }
            }
        }

        private void expire() {
            try {
                long timeoutNanos = http2Config.flowControlTimeout().toNanos();
                if (timeoutNanos > 0) {
                    TimeUnit.NANOSECONDS.sleep(timeoutNanos);
                }
                if (state.compareAndSet(DeadlineState.RUNNING, DeadlineState.EXPIRED)) {
                    flowControlTimeout();
                }
            } catch (InterruptedException e) {
                // Deadline was canceled before it expired.
            }
        }
    }

    private class FlowControlStreamState {
        private final int streamId;
        private final StreamFlowControl streamFlowControl;
        private final ReentrantLock lock = new ReentrantLock();
        private final Set<FlowControlWriteState> writers = new HashSet<>();
        private FlowControlState flowControlState = FlowControlState.OPEN;

        private FlowControlStreamState(int streamId, StreamFlowControl streamFlowControl) {
            this.streamId = streamId;
            this.streamFlowControl = streamFlowControl;
        }

        private FlowControlWriteState writerStarted(Thread thread) {
            lock.lock();
            try {
                if (flowControlState != FlowControlState.OPEN) {
                    throw new Http2Exception(Http2ErrorCode.STREAM_CLOSED,
                                             "Flow-control state is closed for stream " + streamId);
                }
                FlowControlWriteState writeState = new FlowControlWriteState(this, thread);
                writers.add(writeState);
                return writeState;
            } finally {
                lock.unlock();
            }
        }

        private void writerFinished(FlowControlWriteState writeState) {
            boolean removeState = false;
            lock.lock();
            try {
                if (!writers.remove(writeState)) {
                    return;
                }
                cancelDeadline(writeState);
                if (flowControlState == FlowControlState.STREAM_CLOSED && writers.isEmpty()) {
                    removeState = true;
                } else if (flowControlState == FlowControlState.CONNECTION_CLOSED && writers.isEmpty()) {
                    removeState = true;
                }
            } finally {
                lock.unlock();
            }
            if (removeState) {
                flowControlStreamStates.remove(streamId, this);
            }
        }

        private void stalled(FlowControlWriteState writeState) {
            lock.lock();
            try {
                if (flowControlState != FlowControlState.OPEN) {
                    throw new Http2Exception(Http2ErrorCode.STREAM_CLOSED,
                                             "Flow-control state is closed for stream " + streamId);
                }
                if (!writers.contains(writeState) || writeState.thread != Thread.currentThread()) {
                    throw new Http2Exception(Http2ErrorCode.INTERNAL,
                                             "Unregistered flow-control writer for stream " + streamId);
                }
                if (writeState.deadline == null) {
                    writeState.deadline = new FlowControlDeadline(streamId);
                    writeState.deadline.start();
                }
            } finally {
                lock.unlock();
            }
        }

        private void stallEnded(FlowControlWriteState writeState, boolean completed) {
            if (!completed) {
                return;
            }
            lock.lock();
            try {
                if (writers.contains(writeState)) {
                    cancelDeadline(writeState);
                }
            } finally {
                lock.unlock();
            }
        }

        private void streamFinished() {
            boolean removeState = false;
            lock.lock();
            try {
                if (flowControlState != FlowControlState.OPEN) {
                    return;
                }
                flowControlState = FlowControlState.STREAM_CLOSED;
                for (FlowControlWriteState writeState : writers) {
                    cancelDeadline(writeState);
                }
                if (writers.isEmpty()) {
                    removeState = true;
                }
            } finally {
                lock.unlock();
            }
            if (removeState) {
                flowControlStreamStates.remove(streamId, this);
            } else {
                streamFlowControl.cancelOutbound(new Http2Exception(Http2ErrorCode.STREAM_CLOSED, "Stream is closed."));
            }
        }

        private void connectionClosed() {
            lock.lock();
            try {
                flowControlState = FlowControlState.CONNECTION_CLOSED;
                for (FlowControlWriteState writeState : writers) {
                    cancelDeadline(writeState);
                }
            } finally {
                lock.unlock();
            }
            streamFlowControl.cancelOutbound(new Http2Exception(Http2ErrorCode.STREAM_CLOSED, "Connection is closed."));
            flowControlStreamStates.remove(streamId, this);
        }

        private void cancelDeadline(FlowControlWriteState writeState) {
            if (writeState.deadline != null) {
                writeState.deadline.cancel();
                writeState.deadline = null;
            }
        }
    }

    private class FlowControlWriteState implements DataWriteObserver {
        private final FlowControlStreamState streamState;
        private final Thread thread;
        private FlowControlDeadline deadline;

        private FlowControlWriteState(FlowControlStreamState streamState, Thread thread) {
            this.streamState = streamState;
            this.thread = thread;
        }

        @Override
        public void stalled() {
            streamState.stalled(this);
        }

        @Override
        public void stallEnded(boolean completed) {
            streamState.stallEnded(this, completed);
        }
    }
}
