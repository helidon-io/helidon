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
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongConsumer;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.concurrency.limits.Limit;
import io.helidon.common.parameters.Parameters;
import io.helidon.common.socket.SocketWriterException;
import io.helidon.common.task.InterruptableTask;
import io.helidon.common.tls.TlsUtils;
import io.helidon.common.uri.UriFragment;
import io.helidon.common.uri.UriPath;
import io.helidon.common.uri.UriPathSegment;
import io.helidon.common.uri.UriQuery;
import io.helidon.common.uri.UriValidator;
import io.helidon.http.DateTime;
import io.helidon.http.Header;
import io.helidon.http.HeaderName;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Method;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.ConnectionFlowControl;
import io.helidon.http.http2.FlowControl;
import io.helidon.http.http2.Http2ConnectionWriter;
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
import static java.lang.System.Logger.Level.ERROR;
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
    private static final int FRAME_HEADER_LENGTH = 9;
    private static final int SETTINGS_ENTRY_LENGTH = Short.BYTES + Integer.BYTES;
    private static final long MIN_HEADER_BLOCK_SIZE = 64 * 1024;
    // Independent fragmentation guards; retained bytes are bounded separately from the number of frame objects.
    private static final int MAX_QUEUED_HEADER_FRAMES = 8192;
    private static final int MAX_QUEUED_DATA_FRAMES = 1024;
    private static final Set<Http2StreamState> REMOVABLE_STREAMS =
            Set.of(Http2StreamState.CLOSED, Http2StreamState.HALF_CLOSED_LOCAL);
    private static final Set<HeaderName> SERVER_CONTROLLED_REQUEST_HEADERS = Set.of(X_HELIDON_CN);
    private static final Http2Headers EMPTY_INBOUND_HEADERS = Http2Headers.create(WritableHeaders.create());
    private static final Http2Stream DROPPED_INBOUND_HEADERS_STREAM = new DroppedInboundHeadersStream();
    private final Http2ConnectionStreams streams = new Http2ConnectionStreams();
    private final Http2LocallyResetStreams locallyResetStreams;
    private final PendingDroppedHeaders locallyResetHeaders;
    private final ReentrantLock streamAdmissionLock = new ReentrantLock();
    private final Http2StreamAdmissionGate streamAdmissionGate = new Http2StreamAdmissionGate();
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
    private final ConnectionFlowControl flowControl;
    private final Http2InboundFlowControl inboundFlowControl;
    private final InboundDataBudget inboundDataBudget;
    private final WritableHeaders<?> connectionHeaders;
    private final int maxEmptyFrames;
    private final long maxClientConcurrentStreams;
    private final Http2ConnectionChecks connectionChecks;
    private final Header altSvcHeader;
    private final AtomicBoolean flowControlTimedOut = new AtomicBoolean();
    private final Http2OutboundFlowControl outboundFlowControl;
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
    private StreamContext pendingInboundHeaders;
    private int continuationExpectedStreamId;
    private volatile int lastStreamId;
    private boolean initConnectionHeaders;
    private volatile ZonedDateTime lastRequestTimestamp;
    private volatile Thread myThread;
    private volatile boolean canRun = true;
    private volatile boolean closing;

    Http2Connection(ConnectionContext ctx, Http2Config http2Config, List<Http2SubProtocolSelector> subProviders) {
        this(ctx, http2Config, subProviders, null);
    }

    Http2Connection(ConnectionContext ctx,
                    Http2Config http2Config,
                    List<Http2SubProtocolSelector> subProviders,
                    Header altSvcHeader) {
        this.ctx = ctx;
        this.http2Config = http2Config;
        this.outboundFlowControl = new Http2OutboundFlowControl();
        this.altSvcHeader = altSvcHeader;
        this.maxEmptyFrames = http2Config.maxEmptyFrames();
        this.serverSettings = Http2Settings.builder()
                .update(builder -> settingsUpdate(http2Config, builder))
                .add(Http2Setting.ENABLE_PUSH, false)
                .build();
        var log = http2Config.log();
        this.receiveFrameListener = log.receiveLog()
                ? Http2FrameListener.create(List.of(Http2LoggingFrameListener.create(log, "recv")))
                : Http2FrameListener.create(List.of());
        this.connectionChecks = new Http2ConnectionChecks(http2Config, this);
        this.subProviders = subProviders;
        this.requestDynamicTable = Http2Headers.DynamicTable.create(
                serverSettings.value(Http2Setting.HEADER_TABLE_SIZE));
        this.requestHuffman = Http2HuffmanDecoder.create();
        this.routing = ctx.router().routing(HttpRouting.class, HttpRouting.empty());
        this.reader = ctx.dataReader();
        this.sendErrorDetails = http2Config.sendErrorDetails();
        this.maxClientConcurrentStreams = http2Config.maxConcurrentStreams();
        this.locallyResetStreams = new Http2LocallyResetStreams(maxLocallyResetStreams(http2Config),
                                                               this::writeConnectionFrame, streams::doMaintenance,
                                                               this::closeSocket);

        // Flow control is initialized by RFC 9113 default values
        this.inboundFlowControl = new Http2InboundFlowControl(this::writeWindowUpdates, this::inboundCaptureFailed);
        this.flowControl = ConnectionFlowControl.serverBuilder(inboundFlowControl::record)
                .initialWindowSize(http2Config.initialWindowSize())
                .blockTimeout(http2Config.flowControlTimeout())
                .maxFrameSize(http2Config.maxFrameSize())
                .build();
        this.connectionWriter = new ConnectionWriter(log.sendLog()
                ? List.of(streamAdmissionGate, Http2LoggingFrameListener.create(log, "send"))
                : List.of(streamAdmissionGate));
        long maxQueuedDataBytes = 2L * Math.max(WindowSize.DEFAULT_WIN_SIZE, http2Config.initialWindowSize());
        this.inboundDataBudget = new InboundDataBudget(MAX_QUEUED_DATA_FRAMES, maxQueuedDataBytes);
        this.lastRequestTimestamp = DateTime.timestamp();
        this.connectionHeaders = WritableHeaders.create();
        this.initConnectionHeaders = true;
        this.locallyResetHeaders = new PendingDroppedHeaders(Math.max(http2Config.maxFrameSize(),
                                                                      MIN_HEADER_BLOCK_SIZE));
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
            if (closing || state == State.FINISHED) {
                // already handled
                return;
            }
            ctx.log(LOGGER, DEBUG, "Intentional HTTP/2 exception, code: %s, message: %s",
                    e.code(),
                    e.getMessage());

            ctx.log(LOGGER, TRACE, "Stacktrace of HTTP/2 exception", e);

            writeGoAwayAndFinish(e.code(), sendErrorDetails ? e.getMessage() : "");
        } catch (CloseConnectionException
                 | InterruptedException
                 | SocketWriterException
                 | UncheckedIOException e) {
            throw e;
        } catch (Throwable e) {
            if (closing || state == State.FINISHED) {
                // we have already finished this
                return;
            }
            writeGoAwayAndFinish(Http2ErrorCode.INTERNAL,
                                 sendErrorDetails ? e.getClass().getName() + ": " + e.getMessage() : "");
            throw e;
        } finally {
            try {
                outboundFlowControl.close();
                connectionWriter.closeFlowControl();
            } finally {
                pendingInboundHeaders = null;
                locallyResetHeaders.clear();
                streams.abortAll();
            }
        }
    }

    /**
     * Client settings, obtained from SETTINGS frame or HTTP/2 upgrade request.
     *
     * @param http2Settings client settings to use
     */
    public void clientSettings(Http2Settings http2Settings) {
        long minimumHeaderTableSize = http2Settings.hasValue(Http2Setting.HEADER_TABLE_SIZE)
                ? http2Settings.value(Http2Setting.HEADER_TABLE_SIZE)
                : Long.MAX_VALUE;
        clientSettings(http2Settings, minimumHeaderTableSize);
    }

    void clientSettings(BufferData settingsData) {
        ParsedSettings parsedSettings = readSettings(settingsData);
        clientSettings(parsedSettings.settings(), parsedSettings.minimumHeaderTableSize());
    }

    private void clientSettings(Http2Settings http2Settings, long minimumHeaderTableSize) {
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
            long finalHeaderTableSize = clientSettings.value(Http2Setting.HEADER_TABLE_SIZE);
            updateHeaderTableSize(minimumHeaderTableSize);
            if (minimumHeaderTableSize != finalHeaderTableSize) {
                updateHeaderTableSize(finalHeaderTableSize);
            }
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
        }

        if (this.clientSettings.hasValue(Http2Setting.MAX_FRAME_SIZE)) {
            Long maxFrameSize = this.clientSettings.value(Http2Setting.MAX_FRAME_SIZE);
            flowControl.resetMaxFrameSize(maxFrameSize.intValue());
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
        outboundFlowControl.close();
        for (StreamContext sctx : streams.contexts()) {
            sctx.stream.abortConnection();
        }
        streams.doMaintenance();
        this.state = State.FINISHED;
    }

    @Override
    public void close(boolean interrupt) {
        // either way, finish
        this.canRun = false;
        streamAdmissionGate.fail();

        if (interrupt) {
            outboundFlowControl.close();
            // interrupt regardless of current state
            if (myThread != null) {
                myThread.interrupt();
            }
        } else if (canInterrupt()) {
            // only interrupt when not processing a request (there is a chance of a race condition, this edge case
            // is ignored
            Thread localThread = myThread;
            if (localThread != null) {
                localThread.interrupt();
            }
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

    void writeGoAway(Http2ErrorCode errorCode, String details) {
        writeGoAway(lastStreamId, errorCode, details);
    }

    private void writeGoAway(int lastStreamId, Http2ErrorCode errorCode, String details) {
        Http2GoAway frame = new Http2GoAway(lastStreamId, errorCode, details);
        writeConnectionFrame(frame.toFrameData(clientSettings, 0, Http2Flag.NoFlags.create()));
    }

    void writeGoAwayAndFinish(Http2ErrorCode errorCode, String details) {
        Thread connectionThread;
        int goAwayLastStreamId;
        streamAdmissionLock.lock();
        try {
            if (closing || state == State.FINISHED) {
                return;
            }
            closing = true;
            canRun = false;
            connectionThread = myThread;
            goAwayLastStreamId = lastStreamId;
        } finally {
            streamAdmissionLock.unlock();
        }
        try {
            // Stream cancellation can interrupt socket I/O; publish the bounded GOAWAY first.
            writeFinalGoAway(goAwayLastStreamId, errorCode, details);
        } finally {
            try {
                finish();
            } finally {
                streamAdmissionGate.fail();
                if (connectionThread != null && connectionThread != Thread.currentThread()) {
                    connectionThread.interrupt();
                }
            }
        }
    }

    private static void validateConnectAuthority(String authority) {
        int portSeparator;
        if (authority.charAt(0) == '[') {
            int closingBracket = authority.indexOf(']');
            if (closingBracket == -1) {
                throw new IllegalArgumentException("CONNECT authority is missing a closing bracket");
            }
            UriValidator.validateIpLiteral(authority.substring(0, closingBracket + 1));
            portSeparator = closingBracket + 1;
            if (portSeparator == authority.length() || authority.charAt(portSeparator) != ':') {
                throw new IllegalArgumentException("CONNECT authority must include a port");
            }
        } else {
            portSeparator = authority.lastIndexOf(':');
            if (portSeparator <= 0 || authority.indexOf(':') != portSeparator) {
                throw new IllegalArgumentException("CONNECT authority must contain a host and port");
            }
            UriValidator.validateNonIpLiteral(authority.substring(0, portSeparator));
        }

        if (portSeparator == authority.length() - 1) {
            throw new IllegalArgumentException("CONNECT authority port cannot be blank");
        }
        int port = 0;
        for (int i = portSeparator + 1; i < authority.length(); i++) {
            char c = authority.charAt(i);
            if (c < '0' || c > '9') {
                throw new IllegalArgumentException("CONNECT authority port must contain only digits");
            }
            port = port * 10 + c - '0';
            if (port > 65535) {
                throw new IllegalArgumentException("CONNECT authority port must be between 1 and 65535");
            }
        }
        if (port == 0) {
            throw new IllegalArgumentException("CONNECT authority port must be between 1 and 65535");
        }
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

    private static ParsedSettings readSettings(BufferData data) {
        int available = data.available();
        if (available % SETTINGS_ENTRY_LENGTH != 0) {
            throw new Http2Exception(Http2ErrorCode.FRAME_SIZE,
                                     "Each setting must be 6 bytes, but frame size is " + available);
        }

        Http2Settings.Builder builder = Http2Settings.builder();
        long minimumHeaderTableSize = Long.MAX_VALUE;
        int settingCount = available / SETTINGS_ENTRY_LENGTH;
        for (int i = 0; i < settingCount; i++) {
            int identifier = data.readInt16();
            Http2Setting<?> setting = Http2Setting.BY_ID.get(identifier);
            if (setting == null) {
                data.skip(Integer.BYTES);
                continue;
            }

            Object value = readSetting(builder, setting, data);
            if (setting == Http2Setting.HEADER_TABLE_SIZE) {
                minimumHeaderTableSize = Math.min(minimumHeaderTableSize, (long) value);
            }
        }
        return new ParsedSettings(builder.build(), minimumHeaderTableSize);
    }

    private static <T> T readSetting(Http2Settings.Builder builder,
                                     Http2Setting<T> setting,
                                     BufferData data) {
        T value = setting.read(data);
        builder.add(setting, value);
        return value;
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

    private void writeFinalGoAway(int lastStreamId, Http2ErrorCode errorCode, String details) {
        if (errorCode == Http2ErrorCode.NO_ERROR) {
            writeGoAway(lastStreamId, errorCode, details);
            return;
        }

        Http2GoAwayTimeout timeout = new Http2GoAwayTimeout(ctx);
        try {
            // The deadline includes waiting for an earlier writer to release frame serialization.
            writeGoAway(lastStreamId, errorCode, details);
        } finally {
            timeout.complete();
        }
    }

    private void writeWindowUpdates(int streamId, Http2WindowUpdate connectionUpdate, Http2WindowUpdate streamUpdate) {
        connectionWriter.writeWindowUpdates(streamId, connectionUpdate, streamUpdate);
    }

    private void flowControlTimeout() {
        if (flowControlTimedOut.compareAndSet(false, true)) {
            // Abort before taking tracker/window locks: a writer can be blocked in socket publication.
            try {
                ctx.abortSocket();
            } finally {
                close(true);
            }
        }
    }

    private void closeSocket() {
        close(true);
        try {
            ctx.abortSocket();
        } catch (RuntimeException e) {
            ctx.log(LOGGER, TRACE, "Failed to close HTTP/2 connection.", e);
        }
    }

    private void inboundCaptureFailed(Throwable failure) {
        // Capture has already unlocked. Do not abort streams here: the caller may still own a stream's reset lock.
        // As in closeSocket(), fail admission and interrupt the reader, then abort the transport to release blocked I/O.
        try {
            close(true);
        } catch (RuntimeException | Error cleanupFailure) {
            if (cleanupFailure != failure) {
                failure.addSuppressed(cleanupFailure);
            }
        }
        try {
            ctx.abortSocket();
        } catch (RuntimeException | Error cleanupFailure) {
            if (cleanupFailure != failure) {
                failure.addSuppressed(cleanupFailure);
            }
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
        if (!closing && state != State.FINISHED) {
            writeGoAway(Http2ErrorCode.NO_ERROR, "Idle timeout");
        }
    }

    private void dispatchHandler(Limit limit) {
        switch (state) {
        case CONTINUATION -> doContinuation();
        case WRITE_SERVER_SETTINGS -> writeServerSettings();
        case WINDOW_UPDATE -> readWindowUpdateFrame();
        case SETTINGS -> doSettings();
        case ACK_SETTINGS -> ackSettings(limit);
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
        int streamId = frameHeader.streamId();
        boolean locallyReset = locallyResetStreams.contains(streamId);
        Http2ServerStream resettingStream = locallyReset ? null : discardingStream(streamId);

        if (locallyReset || resettingStream != null) {
            boolean endOfHeaders = flags.endOfHeaders();
            trackDroppedContinuation(endOfHeaders);
            retainResetHeaderBlock();
            locallyResetHeaders.add(frameHeader, inProgressFrame());
            if (flags.endOfHeaders()) {
                if (locallyReset) {
                    completeDroppedInboundHeaders(streamId,
                                                  locallyResetHeaders.endOfStream(),
                                                  locallyResetHeaders.headerBlockLength(),
                                                  locallyResetHeaders.frames());
                } else {
                    completeDroppedInboundHeaders(resettingStream,
                                                  locallyResetHeaders.endOfStream(),
                                                  locallyResetHeaders.headerBlockLength(),
                                                  locallyResetHeaders.frames());
                }
                locallyResetHeaders.clear();
                continuationExpectedStreamId = 0;
            }
            state = State.READ_FRAME;
            return;
        }

        StreamContext streamContext = pendingInboundHeaders == null ? stream(streamId) : pendingInboundHeaders;
        streamContext.addContinuation(new Http2FrameData(frameHeader, inProgressFrame()));

        if (flags.endOfHeaders()) {
            state = State.HEADERS;
        } else {
            state = State.READ_FRAME;
        }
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
                throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Window size increment must not be zero");
            }

            long size = flowControl.incrementOutboundConnectionWindowSize(increment);
            if (size > WindowSize.MAX_WIN_SIZE || size < 0) {
                throw new Http2Exception(Http2ErrorCode.FLOW_CONTROL, "Window size exceeds " + WindowSize.MAX_WIN_SIZE);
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
            if (!streams.isActive(streamId)) {
                return;
            }
            try {
                this.lastRequestTimestamp = DateTime.timestamp();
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
            clientSettings(inProgressFrame());

            state = State.ACK_SETTINGS;
        }
    }

    private void ackSettings(Limit limit) {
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
            stream.requestLimit(limit);
            stream.headers(upgradeHeaders, !hasEntity);
            upgradeHeaders = null;
            ctx.executor()
                    .submit(new StreamRunnable(streams, stream, Thread.currentThread()));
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

    private static int maxLocallyResetStreams(Http2Config config) {
        return 2 * (int) Math.max(1, Math.min(config.maxConcurrentStreams(), Integer.MAX_VALUE / 2));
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
            locallyResetStreams.remoteComplete(streamId);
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
        } else if (emptyFrames++ > maxEmptyFrames && !endOfStream) {
            throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM, "Too much subsequent empty frames received.");
        }
        BufferData frameData = inProgressFrame();
        frameData.skip(frameData.available());
        if (length > 0) {
            if (!locallyResetStreams.discardData(streamId, length)) {
                throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM,
                                         "Too much data after stream reset.");
            }
            flowControl.incrementInboundConnectionWindowSize(length);
        }
        if (endOfStream) {
            locallyResetStreams.remoteComplete(streamId);
        }
    }

    @SuppressWarnings("checkstyle:MethodLength")
    private void doHeaders(Limit limit) {
        int streamId = frameHeader.streamId();
        if (frameHeader.type() == Http2FrameType.CONTINUATION
                && (locallyResetStreams.contains(streamId) || discardingStream(streamId) != null)) {
            retainResetHeaderBlock();
            if (locallyResetStreams.contains(streamId)) {
                completeDroppedInboundHeaders(streamId, locallyResetHeaders.endOfStream(),
                                              locallyResetHeaders.headerBlockLength(), locallyResetHeaders.frames());
            } else {
                completeDroppedInboundHeaders(discardingStream(streamId), locallyResetHeaders.endOfStream(),
                                              locallyResetHeaders.headerBlockLength(), locallyResetHeaders.frames());
            }
            locallyResetHeaders.clear();
            continuationExpectedStreamId = 0;
            state = State.READ_FRAME;
            return;
        }
        if (locallyResetStreams.contains(streamId)) {
            boolean endOfHeaders = frameHeader.flags(Http2FrameTypes.HEADERS).endOfHeaders();
            if (!endOfHeaders) {
                locallyResetHeaders.begin(frameHeader, inProgressFrame().copy());
                this.continuationExpectedStreamId = streamId;
                this.state = State.READ_FRAME;
                return;
            }

            boolean endOfStream = frameHeader.flags(Http2FrameTypes.HEADERS).endOfStream();
            completeDroppedInboundHeaders(streamId,
                                          endOfStream,
                                          frameHeader.length(),
                                          new Http2FrameData(frameHeader, inProgressFrame()));
            state = State.READ_FRAME;
            return;
        }

        StreamContext streamContext = stream(streamId);
        Http2ServerStream resettingStream = streamContext.stream();
        if (resettingStream.discardsInboundAfterReset()) {
            boolean endOfHeaders = frameHeader.flags(Http2FrameTypes.HEADERS).endOfHeaders();
            if (!endOfHeaders) {
                locallyResetHeaders.begin(frameHeader, inProgressFrame().copy());
                this.continuationExpectedStreamId = streamId;
                this.state = State.READ_FRAME;
                return;
            }

            boolean endOfStream = frameHeader.flags(Http2FrameTypes.HEADERS).endOfStream();
            completeDroppedInboundHeaders(resettingStream,
                                          endOfStream,
                                          frameHeader.length(),
                                          new Http2FrameData(frameHeader, inProgressFrame()));
            state = State.READ_FRAME;
            return;
        }

        boolean trailers = streamContext.stream().checkHeadersReceivable();
        boolean newStream = !trailers;

        // first frame, expecting continuation
        if (frameHeader.type() == Http2FrameType.HEADERS && !frameHeader.flags(Http2FrameTypes.HEADERS).endOfHeaders()) {
            // this needs to retain the data until we receive last continuation, cannot use the same data
            streamContext.addHeadersToBeContinued(frameHeader, inProgressFrame().copy());
            pendingInboundHeaders = streamContext;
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
            headers = Http2Headers.create(stream,
                                          requestDynamicTable,
                                          requestHuffman,
                                          Http2Headers.create(connectionHeaders),
                                          SERVER_CONTROLLED_REQUEST_HEADERS,
                                          decodedHeaderSizeConsumer,
                                          streamContext.contData());
            endOfStream = streamContext.contHeader().flags(Http2FrameTypes.HEADERS).endOfStream();
            streamContext.clearContinuations();
            pendingInboundHeaders = null;
            continuationExpectedStreamId = 0;
        } else {
            endOfStream = frameHeader.flags(Http2FrameTypes.HEADERS).endOfStream();
            try {
                headers = Http2Headers.create(stream,
                                              requestDynamicTable,
                                              requestHuffman,
                                              Http2Headers.create(connectionHeaders),
                                              SERVER_CONTROLLED_REQUEST_HEADERS,
                                              decodedHeaderSizeConsumer,
                                              new Http2FrameData(frameHeader, inProgressFrame()));
            } finally {
                streamContext.clearContinuations();
            }
        }
        // Method rejection is deferred until the whole HPACK block has been decoded.
        try {
            headers.method();
        } catch (Http2Exception _) {
            if (newStream) {
                activateStream(streamId);
            }
            stream.resetProtocolError(0, endOfStream);
            state = State.READ_FRAME;
            return;
        }
        receiveFrameListener.headers(ctx, streamId, headers);

        if (trailers) {
            if (!validateRequestTrailers(headers, stream, streamId, endOfStream)) {
                return;
            }
            stream.closeFromRemote();
            locallyResetStreams.remoteComplete(streamId);
            state = State.READ_FRAME;
            // Client's trailers are ignored, we don't provide any API to consume them yet
            return;
        }

        if (!validateRequestHeaders(headers, stream, streamId, newStream, endOfStream)) {
            return;
        }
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
        if (newStream) {
            activateStream(streamId);
        }
        HttpPrologue httpPrologue;
        try {
            httpPrologue = createPrologue(headers);
        } catch (IllegalArgumentException _) {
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
    }

    private boolean validateRequestTrailers(Http2Headers headers,
                                            Http2ServerStream stream,
                                            int streamId,
                                            boolean endOfStream) {
        if (!endOfStream) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Received trailers without endOfStream flag " + streamId);
        }
        try {
            headers.validateTrailers();
        } catch (Http2Exception e) {
            if (e.code() != Http2ErrorCode.PROTOCOL) {
                throw e;
            }
            stream.resetProtocolError(0, true);
            state = State.READ_FRAME;
            return false;
        }
        return true;
    }

    private boolean validateRequestHeaders(Http2Headers headers,
                                           Http2ServerStream stream,
                                           int streamId,
                                           boolean newStream,
                                           boolean endOfStream) {
        try {
            headers.validateRequest();
            return true;
        } catch (Http2Exception e) {
            boolean connect = Method.CONNECT.equals(headers.method());
            if (e.code() != Http2ErrorCode.PROTOCOL || (!connect && !e.requestTarget())) {
                throw e;
            }
            if (newStream) {
                activateStream(streamId);
            }
            stream.resetProtocolError(0, endOfStream);
            state = State.READ_FRAME;
            return false;
        }
    }

    private void decodeDroppedInboundHeaders(Http2FrameData... headerFrames) {
        Http2Headers.create(DROPPED_INBOUND_HEADERS_STREAM,
                            requestDynamicTable,
                            requestHuffman,
                            EMPTY_INBOUND_HEADERS,
                            SERVER_CONTROLLED_REQUEST_HEADERS,
                            decodedHeaderSizeConsumer(),
                            headerFrames);
    }

    private LongConsumer decodedHeaderSizeConsumer() {
        long[] decodedHeadersSize = new long[1];
        int maxHeadersSize = http2Config.maxHeadersSize();
        int maxHeaderFieldCount = http2Config.maxHeaderFieldCount();
        int[] decodedHeaderCount = new int[1];
        return decodedSize -> {
            if (++decodedHeaderCount[0] > maxHeaderFieldCount) {
                throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM, "Request Header Fields Too Large");
            }
            decodedHeadersSize[0] += decodedSize;
            if (maxHeadersSize > 0 && decodedHeadersSize[0] > maxHeadersSize) {
                throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM,
                                         "Request Header Fields Too Large");
            }
        };
    }

    private void completeDroppedInboundHeaders(int streamId,
                                               boolean endOfStream,
                                               long headerBlockLength,
                                               Http2FrameData... headerFrames) {
        if (!locallyResetStreams.discardHeaders(streamId, headerBlockLength)) {
            throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM,
                                     "Too many headers after stream reset.");
        }
        decodeDroppedInboundHeaders(headerFrames);
        if (endOfStream) {
            locallyResetStreams.remoteComplete(streamId);
        }
    }

    private void completeDroppedInboundHeaders(Http2ServerStream stream,
                                               boolean endOfStream,
                                               long headerBlockLength,
                                               Http2FrameData... headerFrames) {
        stream.headersAfterReset(endOfStream, headerBlockLength);
        decodeDroppedInboundHeaders(headerFrames);
    }

    private Http2ServerStream discardingStream(int streamId) {
        StreamContext streamContext = streams.get(streamId);
        if (streamContext != null && streamContext.stream().discardsInboundAfterReset()) {
            return streamContext.stream();
        }
        return null;
    }

    private void retainResetHeaderBlock() {
        StreamContext pending = pendingInboundHeaders;
        if (pending == null) {
            return;
        }
        Http2FrameData[] frames = pending.contData();
        locallyResetHeaders.begin(frames[0].header(), frames[0].data());
        for (int i = 1; i < frames.length; i++) {
            locallyResetHeaders.add(frames[i].header(), frames[i].data());
        }
        pending.clearContinuations();
        pendingInboundHeaders = null;
    }

    private void trackDroppedContinuation(boolean endOfHeaders) {
        if (frameHeader.length() == 0) {
            if (emptyFrames++ > maxEmptyFrames && !endOfHeaders) {
                throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM, "Too much subsequent empty frames received.");
            }
        } else {
            emptyFrames = 0;
        }
    }

    private HttpPrologue createPrologue(Http2Headers headers) {
        Method method = headers.method();
        if (Method.CONNECT.equals(method)) {
            String authority = headers.authority();
            if (http2Config.validatePath()) {
                validateConnectAuthority(authority);
            }
            return HttpPrologue.create(FULL_PROTOCOL,
                                       PROTOCOL,
                                       PROTOCOL_VERSION,
                                       method,
                                       new AuthorityFormPath(authority),
                                       UriQuery.empty(),
                                       UriFragment.empty());
        }

        String path = headers.path();
        HttpPrologue prologue;
        if (validateRequestTarget(method, path)) {
            prologue = HttpPrologue.create(FULL_PROTOCOL,
                                           PROTOCOL,
                                           PROTOCOL_VERSION,
                                           method,
                                           UriPath.createRelative(UriPath.root(), path),
                                           UriQuery.empty(),
                                           UriFragment.empty());
        } else {
            prologue = HttpPrologue.create(FULL_PROTOCOL,
                                           PROTOCOL,
                                           PROTOCOL_VERSION,
                                           method,
                                           path,
                                           http2Config.validatePath());
        }
        if (http2Config.validatePath() && prologue.hasQuery()) {
            UriValidator.validateQuery(prologue.query().rawValue());
        }
        return prologue;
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
        while (streams.size() + 1 > maxClientConcurrentStreams) {
            Http2StreamAdmissionGate.AwaitResult result = streamAdmissionGate.awaitPublication();
            streams.doMaintenance();
            if (result == Http2StreamAdmissionGate.AwaitResult.FAILED) {
                streams.remove(streamId);
                streams.doMaintenance();
                throw new CloseConnectionException("HTTP/2 connection failed during stream admission.");
            }
            if (result == Http2StreamAdmissionGate.AwaitResult.NO_PENDING) {
                break;
            }
        }
        if (streams.size() + 1 > maxClientConcurrentStreams) {
            streams.remove(streamId);
            streams.doMaintenance();
            throw new Http2Exception(Http2ErrorCode.REFUSED_STREAM,
                                     "Maximum concurrent streams limit " + maxClientConcurrentStreams + " exceeded");
        }
        if (streamAdmissionGate.failed()) {
            streams.remove(streamId);
            streams.doMaintenance();
            throw new CloseConnectionException("HTTP/2 connection failed during stream admission.");
        }
        streams.activate(streamId);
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

        if (locallyResetStreams.remoteReset(streamId)) {
            locallyResetStreams.localComplete(streamId);
            streams.remove(streamId);
            state = State.READ_FRAME;
            return;
        }

        if (closing) {
            throw new CloseConnectionException("HTTP/2 connection is closing.");
        }
        if (streamId % 2 == 0) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                     "Stream " + streamId + " is even, only odd numbers allowed");
        }
        StreamContext streamContext = streams.get(streamId);
        if (streamContext == null) {
            if (streamId > lastStreamId) {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                         "Received RST_STREAM for stream " + streamId + " in IDLE state");
            }
            // A completed stream may have been removed before its peer's reset arrives.
            // Do not enqueue another removal for an absent stream.
            state = State.READ_FRAME;
            return;
        }

        try {
            lastRequestTimestamp = DateTime.timestamp();
            boolean rapidReset = streamContext.stream().rstStream(rstStream);
            connectionChecks.rapidResetCheck(rapidReset);
            state = State.READ_FRAME;
        } finally {
            locallyResetStreams.localComplete(streamId);
            locallyResetStreams.remoteComplete(streamId);
            streams.remove(streamId);
        }
    }

    private void unknownFrame() {
        // intentionally ignored
        state = State.READ_FRAME;
    }

    private StreamContext stream(int streamId) {
        if (closing) {
            throw new CloseConnectionException("HTTP/2 connection is closing.");
        }
        if (streamId % 2 == 0) {
            // client side must send odd identifiers
            throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                     "Stream " + streamId + " is even, only odd numbers allowed");
        }
        StreamContext streamContext = streams.get(streamId);
        if (streamContext != null) {
            this.lastRequestTimestamp = DateTime.timestamp();
            return streamContext;
        }

        streamAdmissionLock.lock();
        try {
            if (closing) {
                throw new CloseConnectionException("HTTP/2 connection is closing.");
            }
            boolean closed = streamId <= lastStreamId;
            lastStreamId = Math.max(streamId, lastStreamId);

            if (closed) {
                // HEADERS cannot establish a new stream using an identifier at or below the high-water mark.
                Http2ErrorCode errorCode = frameHeader != null && frameHeader.type() == Http2FrameType.HEADERS
                        ? Http2ErrorCode.PROTOCOL : Http2ErrorCode.STREAM_CLOSED;
                throw new Http2Exception(errorCode, "Stream closed");
            }
            // Bound retained field-block fragments independently of the decoded header-size policy.
            long maxHeaderBlockSize = Math.max(http2Config.maxFrameSize(),
                                               Math.max(MIN_HEADER_BLOCK_SIZE,
                                                        4L * Math.max(0, http2Config.maxHeadersSize())));
            Http2ServerStream serverStream = new Http2ServerStream(ctx,
                                                                   streams,
                                                                   streamAdmissionGate,
                                                                   locallyResetStreams,
                                                                   outboundFlowControl::streamFinished,
                                                                   routing,
                                                                   http2Config,
                                                                   subProviders,
                                                                   streamId,
                                                                   serverSettings,
                                                                   clientSettings,
                                                                   connectionWriter,
                                                                   flowControl,
                                                                   inboundFlowControl,
                                                                   inboundDataBudget,
                                                                   connectionChecks,
                                                                   altSvcHeader);
            outboundFlowControl.registerStream(streamId, serverStream.flowControl());
            streamContext = new StreamContext(streamId,
                                              maxHeaderBlockSize,
                                              serverStream);
            streams.put(streamContext);
            streams.doMaintenance();
            // any request for a specific stream is now considered a valid update of connection (ignoring management messages
            // on stream 0)
            this.lastRequestTimestamp = DateTime.timestamp();
            return streamContext;
        } finally {
            streamAdmissionLock.unlock();
        }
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

    private record AuthorityFormPath(String rawPath) implements UriPath {
        private static final Parameters EMPTY_PARAMETERS = Parameters.empty("uri/authority");

        @Override
        public String rawPathNoParams() {
            return rawPath;
        }

        @Override
        public String path() {
            return "";
        }

        @Override
        public Parameters matrixParameters() {
            return EMPTY_PARAMETERS;
        }

        @Override
        public UriPath absolute() {
            return this;
        }

        @Override
        public List<UriPathSegment> segments() {
            return List.of();
        }

        @Override
        public void validate() {
        }

        @Override
        public String toString() {
            return rawPath;
        }
    }

    private record ParsedSettings(Http2Settings settings, long minimumHeaderTableSize) {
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
            } catch (ServerConnectionException e) {
                handlerThread.interrupt();
                LOGGER.log(TRACE, "server I/O issue on HTTP/2 stream thread", e);
            } catch (UncheckedIOException e) {
                // Broken connection
                if (e.getCause() instanceof SocketException) {
                    // Interrupt handler thread
                    handlerThread.interrupt();
                    LOGGER.log(DEBUG, "Socket error on writer thread", e);
                } else {
                    LOGGER.log(ERROR, "Unhandled exception on HTTP/2 stream thread", e);
                }
            } catch (Throwable e) {
                LOGGER.log(ERROR, "Unhandled exception on HTTP/2 stream thread", e);
            } finally {
                // 5.1 - In HALF-CLOSED state we need to wait for either RST-STREAM or DATA with endStream flag
                if (stream.streamState() == Http2StreamState.CLOSED) {
                    streams.remove(stream.streamId());
                }
            }
        }
    }

    private static final class PendingDroppedHeaders {
        private final List<Http2FrameData> headerFrames = new ArrayList<>();
        private final long maxHeaderBlockLength;
        private Http2FrameHeader firstHeader;
        private long headerBlockLength;

        private PendingDroppedHeaders(long maxHeaderBlockLength) {
            this.maxHeaderBlockLength = maxHeaderBlockLength;
        }

        private void begin(Http2FrameHeader frameHeader, BufferData data) {
            clear();
            addAndValidateHeaderBlockLength(frameHeader.length());
            Http2FrameData headerFrame = firstHeader(frameHeader, data);
            firstHeader = headerFrame.header();
            headerFrames.add(headerFrame);
        }

        private void add(Http2FrameHeader frameHeader, BufferData data) {
            if (headerFrames.isEmpty()) {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Received continuation without headers.");
            }
            if (frameHeader.length() > 0 && headerFrames.size() >= MAX_QUEUED_HEADER_FRAMES) {
                throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM, "Too many header block fragments.");
            }
            addAndValidateHeaderBlockLength(frameHeader.length());
            if (frameHeader.length() > 0) {
                headerFrames.add(new Http2FrameData(frameHeader, data));
            }
        }

        private Http2FrameData[] frames() {
            return headerFrames.toArray(new Http2FrameData[0]);
        }

        private long headerBlockLength() {
            return headerBlockLength;
        }

        private boolean endOfStream() {
            if (firstHeader == null) {
                throw new IllegalStateException("No inbound headers are pending.");
            }
            return firstHeader.flags(Http2FrameTypes.HEADERS).endOfStream();
        }

        private void clear() {
            headerFrames.clear();
            firstHeader = null;
            headerBlockLength = 0;
        }

        private void addAndValidateHeaderBlockLength(int headerSizeIncrement) {
            headerBlockLength += headerSizeIncrement;
            if (headerBlockLength > maxHeaderBlockLength) {
                throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM,
                                         "Too many headers after stream reset.");
            }
        }

        private static Http2FrameData firstHeader(Http2FrameHeader frameHeader, BufferData data) {
            Http2Flag.HeaderFlags flags = frameHeader.flags(Http2FrameTypes.HEADERS);
            if (!flags.padded()) {
                return new Http2FrameData(frameHeader, data);
            }

            int padLength = data.read();
            int dataLength = frameHeader.length() - padLength - 1;
            if (dataLength < 0) {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Invalid pad length");
            }
            BufferData headerData = dataLength == 0 ? BufferData.empty() : BufferData.create(dataLength);
            if (dataLength > 0) {
                headerData.write(data, dataLength);
            }
            data.skip(padLength);
            Http2Flag.HeaderFlags headerFlags = Http2Flag.HeaderFlags.create(flags.value() & ~Http2Flag.PADDED);
            return new Http2FrameData(Http2FrameHeader.create(dataLength,
                                                              Http2FrameTypes.HEADERS,
                                                              headerFlags,
                                                              frameHeader.streamId()),
                                      headerData);
        }
    }

    private static final class DroppedInboundHeadersStream implements Http2Stream {
        private static final StreamFlowControl FLOW_CONTROL = ConnectionFlowControl.serverBuilder((_, _) -> { })
                .build()
                .createStreamFlowControl(0, WindowSize.DEFAULT_WIN_SIZE, WindowSize.DEFAULT_MAX_FRAME_SIZE);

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
            return FLOW_CONTROL;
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
    private class ConnectionWriter extends Http2ConnectionWriter {
        private ConnectionWriter(List<Http2FrameListener> listeners) {
            super(ctx, new ConnectionDataWriter(ctx.dataWriter()), listeners, Http2Connection.this.flowControl);
        }

        @Override
        public void write(Http2FrameData frame) {
            if (frame.header().type() == Http2FrameType.RST_STREAM) {
                super.writeReset(frame, () -> locallyResetStreams.resetSent(frame.header().streamId()));
            } else {
                super.write(frame);
            }
        }

        @Override
        public void writeData(Http2FrameData frame, FlowControl.Outbound flowControl) {
            writeData(frame, flowControl, () -> { });
        }

        @Override
        public int writeData(Http2FrameData frame, FlowControl.Outbound flowControl, Runnable onEndStreamFrameWritten) {
            int streamId = frame.header().streamId();
            Http2OutboundFlowControl.WriteState writeState = outboundFlowControl.startWrite(streamId);
            try {
                int written = 0;
                for (Http2FrameData dataFrame : frame.split(WindowSize.DEFAULT_MAX_FRAME_SIZE)) {
                    written += super.writeData(dataFrame, flowControl, onEndStreamFrameWritten);
                }
                return written;
            } catch (Http2Exception e) {
                if (e.code() == Http2ErrorCode.FLOW_CONTROL && e.getCause() instanceof TimeoutException) {
                    Http2Connection.this.flowControlTimeout();
                }
                if (e.code() == Http2ErrorCode.CANCEL) {
                    throw writeState.translateFailure(e);
                }
                throw e;
            } finally {
                outboundFlowControl.writeFinished(writeState);
            }
        }

        @Override
        public int writeHeaders(Http2Headers headers,
                                int streamId,
                                Http2Flag.HeaderFlags flags,
                                Http2FrameData dataFrame,
                                FlowControl.Outbound flowControl,
                                Runnable onEndStreamFrameWritten) {
            if (dataFrame.header().length() > WindowSize.DEFAULT_MAX_FRAME_SIZE) {
                return super.writeHeaders(headers, streamId, flags, flowControl)
                        + writeData(dataFrame, flowControl, onEndStreamFrameWritten);
            }
            Http2OutboundFlowControl.WriteState writeState = outboundFlowControl.startWrite(streamId);
            try {
                return super.writeHeaders(headers, streamId, flags, dataFrame, flowControl,
                                          onEndStreamFrameWritten);
            } catch (Http2Exception e) {
                if (e.code() == Http2ErrorCode.FLOW_CONTROL && e.getCause() instanceof TimeoutException) {
                    Http2Connection.this.flowControlTimeout();
                }
                if (e.code() == Http2ErrorCode.CANCEL) {
                    throw writeState.translateFailure(e);
                }
                throw e;
            } finally {
                outboundFlowControl.writeFinished(writeState);
            }
        }

        @Override
        protected void flowControlTimedOut(Http2Exception failure) {
            Http2Connection.this.flowControlTimeout();
        }

        private void closeFlowControl() {
            super.connectionClosed();
        }

        private void writeWindowUpdates(int streamId, Http2WindowUpdate connectionUpdate, Http2WindowUpdate streamUpdate) {
            try {
                if (connectionUpdate != null && streamUpdate != null) {
                    writeWindowUpdates(connectionUpdate.toFrameData(clientSettings, 0, Http2Flag.NoFlags.create()),
                                       streamUpdate.toFrameData(clientSettings, streamId, Http2Flag.NoFlags.create()));
                } else if (connectionUpdate != null) {
                    write(connectionUpdate.toFrameData(clientSettings, 0, Http2Flag.NoFlags.create()));
                } else if (streamUpdate != null) {
                    write(streamUpdate.toFrameData(clientSettings, streamId, Http2Flag.NoFlags.create()));
                }
            } catch (SocketWriterException | UncheckedIOException e) {
                throw new ServerConnectionException("Failed to write HTTP/2 connection frame", e);
            }
        }
    }
}
