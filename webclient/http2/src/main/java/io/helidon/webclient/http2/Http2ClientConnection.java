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
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.SocketContext;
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
import io.helidon.webclient.api.ClientConnection;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.TRACE;
import static java.lang.System.Logger.Level.WARNING;

/**
 * Represents an HTTP2 connection on the client.
 */
public class Http2ClientConnection {
    private static final System.Logger LOGGER = System.getLogger(Http2ClientConnection.class.getName());
    private static final int FRAME_HEADER_LENGTH = 9;
    private static final int SETTINGS_ENTRY_LENGTH = Short.BYTES + Integer.BYTES;
    private static final int MAX_QUEUED_HEADER_FRAMES = 8192;
    private static final long MIN_HEADER_BLOCK_SIZE = 64 * 1024;
    private static final long GO_AWAY_WRITE_TIMEOUT_MILLIS = 100;
    private static final Duration ERROR_GO_AWAY_WRITE_TIMEOUT = Duration.ofMillis(500);
    private static final long NO_PING_ACK = Long.MIN_VALUE;
    private static final Http2Headers EMPTY_INBOUND_HEADERS = Http2Headers.create(WritableHeaders.create());
    private static final Http2Stream DROPPED_INBOUND_HEADERS_STREAM = new DroppedInboundHeadersStream();

    private final Http2FrameListener sendListener;
    private final Http2FrameListener recvListener;
    private final LockingStreamIdSequence streamIdSeq = LockingStreamIdSequence.create();
    private final ReadWriteLock streamsLock = new ReentrantReadWriteLock();
    // streams may be accessed from connection thread, or stream thread, must be guarded by the above lock
    private final Map<Integer, Http2ClientStream> streams = new HashMap<>();
    private final ConnectionFlowControl connectionFlowControl;
    private final Http2Headers.DynamicTable inboundDynamicTable =
            Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
    // Inbound header decode is serialized on the connection thread, so one decoder instance is enough.
    private final Http2HuffmanDecoder inboundHuffman = Http2HuffmanDecoder.create();
    private final PendingInboundHeaders pendingInboundHeaders;
    private final Http2ClientProtocolConfig protocolConfig;
    private final ClientConnection connection;
    private final SocketContext ctx;
    private final ConnectionWriter writer;
    private final DataReader reader;
    private final DataWriter dataWriter;
    private final Semaphore pingPongSemaphore = new Semaphore(0);
    private final AtomicLong pingIdSequence = new AtomicLong();
    private final Http2ClientConfig clientConfig;
    private final ReentrantLock reservedStreamsLock = new ReentrantLock();
    private final CountDownLatch initialSettingsLatch = new CountDownLatch(1);
    private final AtomicReference<RuntimeException> closeFailure = new AtomicReference<>();
    private volatile int lastStreamId;
    private volatile long expectedPingAck = NO_PING_ACK;
    private volatile long peerMaxConcurrentStreams = Http2Setting.MAX_CONCURRENT_STREAMS.defaultValue();
    private volatile boolean initialSettingsReceived;
    private int reservedStreams;

    // SETTINGS arrive on the connection thread and are read from stream threads when encoding outbound frames.
    private volatile Http2Settings serverSettings = Http2Settings.builder()
            .build();
    private Future<?> handleTask;
    private final AtomicReference<State> state = new AtomicReference<>(State.OPEN);
    Http2ClientConnection(Http2ClientImpl http2Client, ClientConnection connection) {
        this.protocolConfig = http2Client.protocolConfig();
        this.clientConfig = http2Client.clientConfig();
        long maxHeaderBlockSize = Math.max(protocolConfig.maxFrameSize(),
                                           Math.max(MIN_HEADER_BLOCK_SIZE,
                                                    4L * Math.max(0, protocolConfig.maxHeadersSize())));
        this.pendingInboundHeaders = new PendingInboundHeaders(maxHeaderBlockSize);
        Http2FrameListener sendListener = http2Client.sendListener();
        Http2FrameListener recvListener = http2Client.recvListener();
        this.sendListener = sendListener == null ? Http2FrameListener.create(List.of()) : sendListener;
        this.recvListener = recvListener == null ? Http2FrameListener.create(List.of()) : recvListener;
        this.connectionFlowControl = ConnectionFlowControl.clientBuilder(this::writeWindowsUpdate)
                .maxFrameSize(protocolConfig.maxFrameSize())
                .initialWindowSize(protocolConfig.initialWindowSize())
                .blockTimeout(protocolConfig.flowControlBlockTimeout())
                .build();
        this.connection = connection;
        this.ctx = connection.helidonSocket();
        this.dataWriter = connection.writer();
        this.reader = connection.reader();
        this.writer = new ConnectionWriter(connection.helidonSocket(), new ConnectionDataWriter());
    }

    /**
     * Creates an HTTP2 client connection.
     *
     * @param http2Client the HTTP2 client
     * @param connection the client connection
     * @param sendSettings whether to send the settings or not
     * @return an HTTP2 client connection
     */
    public static Http2ClientConnection create(Http2ClientImpl http2Client,
                                        ClientConnection connection,
                                        boolean sendSettings) {

        Http2ClientConnection h2conn = new Http2ClientConnection(http2Client, connection);
        return create(h2conn, http2Client, sendSettings);
    }

    /**
     * Starts a pre-created client connection instance and waits for the peer's
     * initial {@code SETTINGS}. This is primarily used by package-local tests
     * that need a specialized connection subtype while keeping the production
     * startup path identical.
     *
     * @param connection started connection instance
     * @param http2Client owning client
     * @param sendSettings whether to send the client preface settings
     * @param <T> concrete connection type
     * @return started connection instance
     */
    static <T extends Http2ClientConnection> T create(T connection,
                                                      Http2ClientImpl http2Client,
                                                      boolean sendSettings) {
        Http2ClientConnection rawConnection = connection;
        boolean success = false;
        try {
            rawConnection.start(http2Client.protocolConfig(), http2Client.webClient().executor(), sendSettings);
            rawConnection.awaitInitialSettings();
            success = true;
        } finally {
            if (!success) {
                rawConnection.close();
            }
        }
        return connection;
    }

    Http2ConnectionWriter writer() {
        return writer;
    }

    ConnectionFlowControl flowControl() {
        return this.connectionFlowControl;
    }

    Http2ClientStream stream(int streamId) {
        Lock lock = streamsLock.readLock();
        lock.lock();
        try {
            return streams.get(streamId);
        } finally {
            lock.unlock();
        }

    }

    /**
     * Stream ID sequence.
     *
     * @return the ID sequence
     */
    public LockingStreamIdSequence streamIdSequence() {
        return streamIdSeq;
    }

    /**
     * Creates a new client stream after the peer's initial {@code SETTINGS} are known.
     * Waiting here ensures we honor peer-provided limits such as
     * {@code SETTINGS_MAX_CONCURRENT_STREAMS} before reserving capacity.
     *
     * @param config stream configuration
     * @return a new client stream with one reserved peer-concurrency slot
     */
    Http2ClientStream createStream(Http2StreamConfig config,
                                   Http2ClientConfig clientConfig,
                                   Http2FrameListener sendListener,
                                   Http2FrameListener recvListener) {
        // The peer can tighten MAX_CONCURRENT_STREAMS in its first SETTINGS frame.
        awaitInitialSettings();
        if (!reserveStream()) {
            if (peerMaxConcurrentStreams == 0) {
                close();
            }
            throw new IllegalStateException("Peer max concurrent streams reached: " + peerMaxConcurrentStreams);
        }
        Http2ClientStream stream = new Http2ClientStream(this,
                serverSettings,
                ctx,
                config,
                clientConfig,
                streamIdSeq,
                sendListener,
                recvListener);
        return stream;
    }

    Http2ClientStream createStream(Http2StreamConfig config) {
        return createStream(config, clientConfig, sendListener, recvListener);
    }

    /**
     * Releases one previously reserved peer-concurrency slot.
     * This is invoked from stream close paths so capacity is returned both after
     * successful exchanges and after failures during stream startup.
     */
    void releaseReservedStream() {
        reservedStreamsLock.lock();
        try {
            if (reservedStreams > 0) {
                reservedStreams--;
            }
        } finally {
            reservedStreamsLock.unlock();
        }
    }

    /**
     * Adds a stream to the connection.
     *
     * @param streamId the stream ID
     * @param stream the stream
     * @throws IllegalStateException if the connection is closing or closed
     */
    public void addStream(int streamId, Http2ClientStream stream) {
        Lock lock = streamsLock.writeLock();
        lock.lock();
        try {
            if (state.get().closed()) {
                throw new IllegalStateException("Connection is closed");
            }
            this.streams.put(streamId, stream);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Removes a stream from the connection.
     *
     * @param streamId the stream ID
     */
    public void removeStream(int streamId) {
        Lock lock = streamsLock.writeLock();
        lock.lock();
        try {
            this.streams.remove(streamId);
        } finally {
            lock.unlock();
        }

    }

    Http2ClientStream tryStream(Http2StreamConfig config,
                                Http2ClientConfig clientConfig,
                                Http2FrameListener sendListener,
                                Http2FrameListener recvListener) {
        try {
            return createStream(config, clientConfig, sendListener, recvListener);
        } catch (IllegalStateException | UncheckedIOException e) {
            return null;
        }
    }

    Http2ClientStream tryStream(Http2StreamConfig config) {
        return tryStream(config, clientConfig, sendListener, recvListener);
    }

    boolean closed() {
        return state.get().closed() || (protocolConfig.ping() && !ping());
    }

    /**
     * Sends a connection health-check PING and waits for the matching ACK.
     * This method tracks a single in-flight health-check ping per connection.
     */
    boolean ping() {
        long pingId = pingIdSequence.incrementAndGet();
        Http2Ping ping = Http2Ping.create(pingData(pingId));
        Http2FrameData frameData = ping.toFrameData();
        sendListener.frameHeader(ctx, 0, frameData.header());
        sendListener.frame(ctx, 0, ping);
        pingPongSemaphore.drainPermits();
        expectedPingAck = pingId;
        try {
            this.writer().writeData(frameData, FlowControl.Outbound.NOOP);
            boolean pongReceived = pingPongSemaphore.tryAcquire(protocolConfig.pingTimeout().toMillis(), TimeUnit.MILLISECONDS);
            if (!pongReceived) {
                pingPongSemaphore.drainPermits();
            }
            return pongReceived;
        } catch (UncheckedIOException | InterruptedException e) {
            ctx.log(LOGGER, DEBUG, "Ping failed!", e);
            return false;
        } finally {
            if (expectedPingAck == pingId) {
                expectedPingAck = NO_PING_ACK;
            }
        }
    }

    /**
     * Completes a connection health-check ping when the ACK echoes the same opaque 8-byte PING payload we sent.
     * RFC 9113, Section 6.7: "Responses to PING frames MUST contain the identical payload..."
     *
     * @param pingId decoded value of the echoed PING payload
     */
    void pong(long pingId) {
        if (expectedPingAck == pingId) {
            pingPongSemaphore.release();
        }
    }

    void updateLastStreamId(int lastStreamId) {
        this.lastStreamId = lastStreamId;
    }

    /**
     * Closes this connection.
     */
    public void close() {
        initialSettingsLatch.countDown();
        this.goAway(0, Http2ErrorCode.NO_ERROR, "Closing connection");
        if (state.getAndSet(State.CLOSED) != State.CLOSED) {
            try {
                if (handleTask != null) {
                    handleTask.cancel(true);
                }
                ctx.log(LOGGER, TRACE, "Closing connection");
                connection.closeResource();
            } catch (Throwable e) {
                ctx.log(LOGGER, TRACE, "Failed to close HTTP/2 connection.", e);
            } finally {
                writer.closePublication();
            }
        }
    }

    /**
     * Handles a peer-frame failure from the reader or a deferred stream operation.
     *
     * @param cause the original failure
     */
    void failFrameProcessing(Throwable cause) {
        RuntimeException failure = cause instanceof RuntimeException runtimeException
                ? runtimeException
                : new IllegalStateException("HTTP/2 connection failed", cause);
        if (!(failure instanceof Http2Exception)
                && !(failure instanceof DataReader.InsufficientDataAvailableException)
                && !(failure instanceof UncheckedIOException)) {
            failure = new Http2Exception(Http2ErrorCode.INTERNAL,
                                         "HTTP/2 connection failed while processing a peer frame",
                                         failure);
        }
        failActiveStreams(failure, null, ERROR_GO_AWAY_WRITE_TIMEOUT);
        ctx.log(LOGGER, DEBUG, "Failed to handle HTTP/2 client connection", cause);
    }

    static Http2Settings settings(Http2ClientProtocolConfig config) {
        Http2Settings.Builder b = Http2Settings.builder();
        if (config.maxHeaderListSize() > 0) {
            b.add(Http2Setting.MAX_HEADER_LIST_SIZE, config.maxHeaderListSize());
        }
        return b.add(Http2Setting.INITIAL_WINDOW_SIZE, (long) config.initialWindowSize())
                .add(Http2Setting.MAX_FRAME_SIZE, (long) config.maxFrameSize())
                .add(Http2Setting.ENABLE_PUSH, false)
                .build();
    }

    private static ParsedSettings readSettings(int length, IntSupplier nextByte) {
        if (length % SETTINGS_ENTRY_LENGTH != 0) {
            throw new Http2Exception(Http2ErrorCode.FRAME_SIZE,
                                     "Each setting must be 6 bytes, but frame size is " + length);
        }

        Http2Settings.Builder builder = Http2Settings.builder();
        BufferData settingData = BufferData.create(SETTINGS_ENTRY_LENGTH);
        long minimumHeaderTableSize = Long.MAX_VALUE;
        int settingCount = length / SETTINGS_ENTRY_LENGTH;
        for (int i = 0; i < settingCount; i++) {
            settingData.clear();
            for (int j = 0; j < SETTINGS_ENTRY_LENGTH; j++) {
                settingData.write(nextByte.getAsInt());
            }

            int identifier = settingData.readInt16();
            Http2Setting<?> setting = Http2Setting.BY_ID.get(identifier);
            if (setting == null) {
                continue;
            }

            Object value = readSetting(builder, setting, settingData);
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

    private void closeNow() {
        initialSettingsLatch.countDown();
        if (state.getAndSet(State.CLOSED) == State.CLOSED) {
            return;
        }
        Http2Exception failure = new Http2Exception(Http2ErrorCode.INTERNAL, "HTTP/2 connection writer failed");
        closeFailure.compareAndSet(null, failure);
        try {
            if (handleTask != null) {
                handleTask.cancel(true);
            }
            ctx.log(LOGGER, TRACE, "Closing connection");
            connection.closeResource();
        } catch (Throwable e) {
            ctx.log(LOGGER, TRACE, "Failed to close HTTP/2 connection.", e);
        } finally {
            // Transport closure must not wait for a stream's inbound-state lock.
            Thread.ofVirtual()
                    .name("helidon-http2-writer-failure-" + ctx.socketId())
                    .inheritInheritableThreadLocals(false)
                    .start(() -> failActiveStreams(failure, null));
        }
    }

    private void sendPreface(Http2ClientProtocolConfig config, boolean sendSettings) {
        BufferData prefaceData = Http2Util.prefaceData();
        sendListener.frame(ctx, 0, prefaceData);
        dataWriter.writeNow(prefaceData);
        if (sendSettings) {
            // §3.5 Preface bytes must be followed by setting frame
            Http2Settings http2Settings = settings(config);
            Http2Flag.SettingsFlags flags = Http2Flag.SettingsFlags.create(0);
            Http2FrameData frameData = http2Settings.toFrameData(null, 0, flags);
            sendListener.frameHeader(ctx, 0, frameData.header());
            sendListener.frame(ctx, 0, http2Settings);
            writer.write(frameData);
        }
        // Initial window size for connection is not configurable, subsequent update win update is needed
        int connectionWinSizeUpd = config.initialWindowSize() - WindowSize.DEFAULT_WIN_SIZE;
        if (connectionWinSizeUpd > 0) {
            Http2WindowUpdate windowUpdate = new Http2WindowUpdate(connectionWinSizeUpd);
            Http2FrameData frameData = windowUpdate.toFrameData(null, 0, Http2Flag.NoFlags.create());
            sendListener.frameHeader(ctx, 0, frameData.header());
            sendListener.frame(ctx, 0, windowUpdate);
            writer.write(frameData);
        }
    }

    private void start(Http2ClientProtocolConfig protocolConfig,
                       ExecutorService executor,
                       boolean sendSettings) {
        CountDownLatch cdl = new CountDownLatch(1);

        handleTask = executor.submit(() -> {
            ctx.log(LOGGER, TRACE, "Starting HTTP/2 connection, thread: %s", Thread.currentThread().getName());
            try {
                sendPreface(protocolConfig, sendSettings);
            } catch (Throwable e) {
                ctx.log(LOGGER, WARNING, "Failed to send preface.", e);
            } finally {
                // we must wait until the preface is sent, before continuing with client operations
                cdl.countDown();
            }

            // now switch to HTTP/2
            try {
                while (!Thread.interrupted()) {
                    if (!handle()) {
                        this.close();
                        ctx.log(LOGGER, TRACE, "Connection closed");
                        return;
                    }
                }
                ctx.log(LOGGER, TRACE, "Client listener interrupted");
            } catch (Throwable t) {
                failFrameProcessing(t);
            }
        });

        try {
            if (!cdl.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Filed to send HTTP/2 preface within 20 seconds, this connection is broken");
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException("Interrupted while waiting for preface to be sent", e);
        }
    }

    /**
     * Waits for the peer's initial {@code SETTINGS} frame to be processed.
     * Stream creation depends on these values, especially the peer's concurrent
     * stream limit, so callers must not proceed until they are known.
     */
    private void awaitInitialSettings() {
        if (initialSettingsReceived) {
            return;
        }
        try {
            if (!initialSettingsLatch.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Failed to receive initial HTTP/2 settings within 20 seconds");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for initial HTTP/2 settings", e);
        }
        if (!initialSettingsReceived) {
            throw new IllegalStateException("Connection closed before initial HTTP/2 settings were received");
        }
    }

    /**
     * Reserves one peer-concurrency slot before a stream is opened on the wire.
     * Reserving early prevents concurrent callers from overshooting the peer's
     * advertised {@code SETTINGS_MAX_CONCURRENT_STREAMS} while stream startup is in progress.
     *
     * @return {@code true} if a slot was reserved, {@code false} if the peer limit was already reached
     */
    private boolean reserveStream() {
        reservedStreamsLock.lock();
        try {
            if (reservedStreams >= peerMaxConcurrentStreams) {
                return false;
            }
            reservedStreams++;
            return true;
        } finally {
            reservedStreamsLock.unlock();
        }
    }

    private void writeWindowsUpdate(int streamId, Http2WindowUpdate windowUpdateFrame) {
        if (state.get() == State.CLOSED) {
            return;
        }
        if (streamId == 0) {
            writer.write(windowUpdateFrame.toFrameData(serverSettings, streamId, Http2Flag.NoFlags.create()));
            return;
        }
        if (streamId < lastStreamId) {
            Lock lock = streamsLock.readLock();
            lock.lock();
            try {
                for (var s : streams.values()) {
                    if (s.streamId() > streamId && s.streamState() != Http2StreamState.IDLE) {
                        // RC against parallel newer streams, data already buffered at client being read
                        // There is no need to do request for more data as stream is no more usable
                        return;
                    }
                }
            } finally {
                lock.unlock();
            }
        }
        Http2ClientStream stream = stream(streamId);
        if (stream != null && !stream.streamState().equals(Http2StreamState.CLOSED)) {
            writer.write(windowUpdateFrame.toFrameData(serverSettings, streamId, Http2Flag.NoFlags.create()));
        }
    }

    private boolean handle() {
        this.reader.ensureAvailable();
        BufferData frameHeaderBuffer = this.reader.readBuffer(FRAME_HEADER_LENGTH);
        Http2FrameHeader frameHeader = Http2FrameHeader.create(frameHeaderBuffer);
        if (frameHeader.length() > protocolConfig.maxFrameSize()) {
            throw new Http2Exception(Http2ErrorCode.FRAME_SIZE,
                                     "Frame size " + frameHeader.length() + " is too big");
        }
        frameHeader.type().checkLength(frameHeader.length());
        if (frameHeader.type() == Http2FrameType.SETTINGS) {
            int streamId = frameHeader.streamId();
            validateFrameStreamId(frameHeader, streamId);
            validateHeaderContinuation(frameHeader, streamId);
            return handleSettingsFrame(streamId,
                                       frameHeader,
                                       () -> readSettings(frameHeader.length(), () -> reader.read() & 0xFF));
        }
        BufferData data = readFrameData(frameHeader);
        return handle(frameHeader, data);
    }

    boolean handle(Http2FrameHeader frameHeader, BufferData data) {
        int streamId = frameHeader.streamId();
        validateFrameStreamId(frameHeader, streamId);
        validateHeaderContinuation(frameHeader, streamId);

        return switch (frameHeader.type()) {
        case GO_AWAY -> handleGoAwayFrame(streamId, frameHeader, data);
        case SETTINGS -> handleSettingsFrame(streamId,
                                             frameHeader,
                                             () -> readSettings(data.available(), () -> data.read() & 0xFF));
        case WINDOW_UPDATE -> handleWindowUpdateFrame(streamId, frameHeader, data);
        case PING -> handlePingFrame(streamId, frameHeader, data);
        case RST_STREAM -> {
            handleRstStreamFrame(streamId, data);
            yield true;
        }
        case DATA -> {
            handleDataFrame(streamId, frameHeader, data);
            yield true;
        }
        case HEADERS, CONTINUATION -> handleHeadersFrame(streamId, frameHeader, data);
        default -> {
            LOGGER.log(WARNING, "Unsupported frame type!! " + frameHeader.type());
            yield true;
        }
        };
    }

    private BufferData readFrameData(Http2FrameHeader frameHeader) {
        if (frameHeader.length() == 0) {
            return BufferData.empty();
        }
        return reader.readBuffer(frameHeader.length());
    }

    private void validateHeaderContinuation(Http2FrameHeader frameHeader, int streamId) {
        int expectedStreamId = pendingInboundHeaders.streamId();
        if (expectedStreamId == 0) {
            return;
        }
        if (frameHeader.type() != Http2FrameType.CONTINUATION) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                     "Expecting CONTINUATION for stream " + expectedStreamId
                                             + ", received " + frameHeader.type() + " for " + streamId);
        }
        if (expectedStreamId != streamId) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                     "Received CONTINUATION for stream " + streamId
                                             + ", expected for " + expectedStreamId);
        }
    }

    private void validateFrameStreamId(Http2FrameHeader frameHeader, int streamId) {
        switch (frameHeader.type()) {
        case DATA, HEADERS, CONTINUATION, RST_STREAM -> {
            if (streamId == 0) {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                         "Received " + frameHeader.type() + " frame with stream id 0");
            }
        }
        case SETTINGS, PING, GO_AWAY -> {
            if (streamId != 0) {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                         "Received " + frameHeader.type() + " frame for stream " + streamId);
            }
        }
        default -> {
        }
        }
    }

    /**
     * Decodes one complete inbound header block on the connection thread.
     * The HPACK dynamic table is shared by all streams on this connection, so
     * decoding must happen in wire order here instead of in whichever caller
     * thread reaches {@code Http2ClientStream.readHeaders()} first.
     *
     * @param stream stream receiving the decoded headers
     * @param headerFrames full {@code HEADERS}/{@code CONTINUATION} block in wire order
     * @return decoded headers
     */
    private Http2Headers decodeInboundHeaders(Http2Stream stream,
                                              Http2Headers headerDecodeBasis,
                                              Http2FrameData... headerFrames) {
        // Keep HPACK decode on the connection thread so the shared dynamic table advances in wire order.
        int maxHeadersSize = protocolConfig.maxHeadersSize();
        if (maxHeadersSize <= 0) {
            return Http2Headers.create(stream,
                                       inboundDynamicTable,
                                       inboundHuffman,
                                       headerDecodeBasis,
                                       headerFrames);
        }

        long[] decodedHeadersSize = new long[1];
        return Http2Headers.createRequest(stream,
                                          inboundDynamicTable,
                                          inboundHuffman,
                                          headerDecodeBasis,
                                          Set.of(),
                                          decodedSize -> {
                                              decodedHeadersSize[0] += decodedSize;
                                              if (decodedHeadersSize[0] > maxHeadersSize) {
                                                  throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                                                           "Response Header Fields Too Large");
                                              }
                                          },
                                          headerFrames);
    }

    private Http2Headers decodeInboundHeaders(Http2ClientStream stream, Http2FrameData... headerFrames) {
        return decodeInboundHeaders(stream, stream.inboundHeaderDecodeBasis(), headerFrames);
    }

    /**
     * Hook invoked on the connection thread once an inbound header block has
     * been decoded and survived the post-decode stream-membership check, but
     * before it is logged and delivered to the stream. Production code leaves
     * this empty; tests can override it to force close timing in the narrow
     * post-decode/pre-delivery window.
     *
     * @param stream live stream about to receive the decoded headers
     * @param headers decoded headers
     * @param endOfStream whether the block also closes the remote side
     */
    void beforeDeliverInboundHeaders(Http2ClientStream stream, Http2Headers headers, boolean endOfStream) {
    }

    /**
     * Decodes and discards an inbound header block that no longer has a live stream consumer.
     * Even abandoned streams can carry HPACK dynamic-table mutations, so the connection must
     * still consume the block to keep later stream decodes aligned with the wire state.
     * An empty semantic basis is intentional here because the decoded headers are discarded;
     * only the connection-scoped HPACK side effects must be preserved.
     *
     * @param headerFrames full inbound header block in wire order
     */
    private void decodeDroppedInboundHeaders(Http2FrameData... headerFrames) {
        decodeInboundHeaders(DROPPED_INBOUND_HEADERS_STREAM, EMPTY_INBOUND_HEADERS, headerFrames);
    }

    private boolean handleGoAwayFrame(int streamId, Http2FrameHeader frameHeader, BufferData data) {
        Http2GoAway http2GoAway = Http2GoAway.create(data);
        recvListener.frameHeader(ctx, streamId, frameHeader);
        recvListener.frame(ctx, streamId, http2GoAway);
        this.close();
        ctx.log(LOGGER, TRACE, "Connection closed by remote peer, error code: %s, last stream: %d",
                http2GoAway.errorCode(),
                http2GoAway.lastStreamId());
        return false;
    }

    private boolean handleSettingsFrame(int streamId,
                                        Http2FrameHeader frameHeader,
                                        Supplier<ParsedSettings> settingsSupplier) {
        Http2Flag.SettingsFlags flags = frameHeader.flags(Http2FrameTypes.SETTINGS);
        if (flags.ack()) {
            if (frameHeader.length() > 0) {
                throw new Http2Exception(Http2ErrorCode.FRAME_SIZE,
                                         "Settings with ACK should not have payload.");
            }
            return true;
        }

        ParsedSettings parsedSettings = settingsSupplier.get();
        Http2Settings receivedSettings = parsedSettings.settings();
        recvListener.frameHeader(ctx, streamId, frameHeader);
        recvListener.frame(ctx, streamId, receivedSettings);
        serverSettings = mergeSettings(serverSettings, receivedSettings);
        updatePeerSettings(receivedSettings, parsedSettings.minimumHeaderTableSize());
        ackSettings();
        initialSettingsReceived = true;
        initialSettingsLatch.countDown();
        return true;
    }

    private void updatePeerSettings(Http2Settings receivedSettings, long minimumHeaderTableSize) {
        if (receivedSettings.hasValue(Http2Setting.MAX_CONCURRENT_STREAMS) || !initialSettingsReceived) {
            reservedStreamsLock.lock();
            try {
                peerMaxConcurrentStreams = serverSettings.value(Http2Setting.MAX_CONCURRENT_STREAMS);
            } finally {
                reservedStreamsLock.unlock();
            }
        }
        if (receivedSettings.hasValue(Http2Setting.HEADER_TABLE_SIZE)) {
            long finalHeaderTableSize = receivedSettings.value(Http2Setting.HEADER_TABLE_SIZE);
            try {
                writer.updateHeaderTableSize(minimumHeaderTableSize);
                if (minimumHeaderTableSize != finalHeaderTableSize) {
                    writer.updateHeaderTableSize(finalHeaderTableSize);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Http2Exception(Http2ErrorCode.INTERNAL, "Interrupted while updating header table size", e);
            }
        }
        if (receivedSettings.hasValue(Http2Setting.MAX_FRAME_SIZE)) {
            connectionFlowControl.resetMaxFrameSize(serverSettings.value(Http2Setting.MAX_FRAME_SIZE).intValue());
        }
        if (receivedSettings.hasValue(Http2Setting.INITIAL_WINDOW_SIZE)) {
            updateInitialWindowSize(receivedSettings.value(Http2Setting.INITIAL_WINDOW_SIZE));
        }
    }

    private void updateInitialWindowSize(long initWinSizeLong) {
        if (initWinSizeLong > WindowSize.MAX_WIN_SIZE) {
            throw new Http2Exception(Http2ErrorCode.FLOW_CONTROL,
                                     "Received too big INITIAL_WINDOW_SIZE " + initWinSizeLong);
        }
        int initWinSize = (int) initWinSizeLong;
        connectionFlowControl.resetInitialWindowSize(initWinSize);
        Lock lock = streamsLock.readLock();
        lock.lock();
        try {
            streams.values().forEach(stream -> stream.flowControl().outbound().resetStreamWindowSize(initWinSize));
        } finally {
            lock.unlock();
        }
    }

    private static Http2Settings mergeSettings(Http2Settings currentSettings, Http2Settings receivedSettings) {
        Http2Settings.Builder builder = Http2Settings.builder();
        mergeSetting(builder, currentSettings, receivedSettings, Http2Setting.HEADER_TABLE_SIZE);
        mergeSetting(builder, currentSettings, receivedSettings, Http2Setting.ENABLE_PUSH);
        mergeSetting(builder, currentSettings, receivedSettings, Http2Setting.MAX_CONCURRENT_STREAMS);
        mergeSetting(builder, currentSettings, receivedSettings, Http2Setting.INITIAL_WINDOW_SIZE);
        mergeSetting(builder, currentSettings, receivedSettings, Http2Setting.MAX_FRAME_SIZE);
        mergeSetting(builder, currentSettings, receivedSettings, Http2Setting.MAX_HEADER_LIST_SIZE);
        return builder.build();
    }

    private static <T> void mergeSetting(Http2Settings.Builder builder,
                                         Http2Settings currentSettings,
                                         Http2Settings receivedSettings,
                                         Http2Setting<T> setting) {
        if (receivedSettings.hasValue(setting)) {
            builder.add(setting, receivedSettings.value(setting));
        } else if (currentSettings.hasValue(setting)) {
            builder.add(setting, currentSettings.value(setting));
        }
    }

    private boolean handleWindowUpdateFrame(int streamId, Http2FrameHeader frameHeader, BufferData data) {
        Http2WindowUpdate windowUpdate = Http2WindowUpdate.create(data);
        recvListener.frameHeader(ctx, streamId, frameHeader);
        recvListener.frame(ctx, streamId, windowUpdate);
        if (streamId == 0) {
            updateConnectionWindow(windowUpdate);
        } else {
            Http2ClientStream stream = stream(streamId);
            if (stream == null) {
                validateKnownAbandonedClientStream(streamId, frameHeader.type());
                logDroppedFrame(frameHeader.type(), streamId);
            } else {
                stream.windowUpdateFromReader(windowUpdate);
            }
        }
        return true;
    }

    private void updateConnectionWindow(Http2WindowUpdate windowUpdate) {
        int increment = windowUpdate.windowSizeIncrement();
        if (increment == 0) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Window size increment must not be zero");
        }
        if (connectionFlowControl.incrementOutboundConnectionWindowSize(increment) > WindowSize.MAX_WIN_SIZE) {
            throw new Http2Exception(Http2ErrorCode.FLOW_CONTROL, "Window size exceeds " + WindowSize.MAX_WIN_SIZE);
        }
    }

    private boolean handlePingFrame(int streamId, Http2FrameHeader frameHeader, BufferData data) {
        if (streamId != 0) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                     "Received ping for a stream " + streamId);
        }
        if (frameHeader.length() != 8) {
            throw new Http2Exception(Http2ErrorCode.FRAME_SIZE,
                                     "Received ping with wrong size. Should be 8 bytes, is " + frameHeader.length());
        }
        if (!frameHeader.flags(Http2FrameTypes.PING).ack()) {
            Http2Ping ping = Http2Ping.create(data);
            recvListener.frame(ctx, streamId, ping);
            BufferData frame = ping.data();
            Http2FrameHeader header = Http2FrameHeader.create(frame.available(),
                                                              Http2FrameTypes.PING,
                                                              Http2Flag.PingFlags.create(Http2Flag.ACK),
                                                              0);
            writer.write(new Http2FrameData(header, frame));
        } else {
            pong(data.readLong());
        }
        return true;
    }

    private void handleRstStreamFrame(int streamId, BufferData data) {
        Http2RstStream rstStream = Http2RstStream.create(data);
        recvListener.frame(ctx, streamId, rstStream);
        Http2ClientStream stream = stream(streamId);
        if (stream == null) {
            validateKnownAbandonedClientStream(streamId, Http2FrameType.RST_STREAM);
            logDroppedFrame(Http2FrameType.RST_STREAM, streamId);
        } else {
            stream.rstStream(rstStream);
        }
    }

    private void handleDataFrame(int streamId, Http2FrameHeader frameHeader, BufferData data) {
        Http2ClientStream stream = stream(streamId);
        if (stream == null) {
            validateKnownAbandonedClientStream(streamId, Http2FrameType.DATA);
            restoreDiscardedConnectionCredit(frameHeader);
            logDroppedFrame(Http2FrameType.DATA, streamId);
            return;
        }
        Http2FrameData frameData = new Http2FrameData(frameHeader, data);
        if (!stream.prepareInboundData(frameData)) {
            restoreDiscardedConnectionCredit(frameHeader);
            logDroppedFrame(Http2FrameType.DATA, streamId);
            return;
        }
        stream.flowControl().inbound().decrementWindowSize(frameHeader.length());
        if (LOGGER.isLoggable(DEBUG)) {
            ctx.log(LOGGER, DEBUG, "%d: received data for stream %d", 0, streamId);
        }
        stream.push(frameData);
    }

    private void restoreDiscardedConnectionCredit(Http2FrameHeader frameHeader) {
        connectionFlowControl.decrementInboundConnectionWindowSize(frameHeader.length());
        connectionFlowControl.incrementInboundConnectionWindowSize(frameHeader.length());
    }

    private boolean handleHeadersFrame(int streamId, Http2FrameHeader frameHeader, BufferData data) {
        recvListener.frameHeader(ctx, streamId, frameHeader);
        // Http2LoggingFrameListener inspects BufferData without advancing it; copying here would drain the live payload.
        recvListener.frame(ctx, streamId, data);

        Http2ClientStream headerStream = null;
        Http2FrameData[] headerFrames;
        boolean endOfStream;
        try {
            if (frameHeader.type() == Http2FrameType.HEADERS) {
                if (!endOfHeaders(frameHeader)) {
                    pendingInboundHeaders.begin(frameHeader, data);
                    return true;
                }
                endOfStream = frameHeader.flags(Http2FrameTypes.HEADERS).endOfStream();
                headerFrames = new Http2FrameData[] {new Http2FrameData(frameHeader, data)};
            } else {
                pendingInboundHeaders.add(frameHeader, data);
                if (!endOfHeaders(frameHeader)) {
                    return true;
                }
                endOfStream = pendingInboundHeaders.endOfStream();
                headerFrames = pendingInboundHeaders.frames();
                pendingInboundHeaders.clear();
            }

            headerStream = stream(streamId);
            if (headerStream == null) {
                validateKnownAbandonedClientStream(streamId, frameHeader.type());
                // Keep the shared inbound HPACK table in sync even if the application already closed the stream.
                decodeDroppedInboundHeaders(headerFrames);
                logDroppedFrame(frameHeader.type(), streamId);
                return true;
            }

            Http2Headers headers = decodeInboundHeaders(headerStream, headerFrames);
            beforeDeliverInboundHeaders(headerStream, headers, endOfStream);
            headerStream.inboundHeaders(headers, endOfStream);
            return true;
        } catch (Http2Exception e) {
            Http2ClientStream failedStream = headerStream == null ? stream(streamId) : headerStream;
            failActiveStreams(e, failedStream);
            throw e;
        }
    }

    private void failActiveStreams(RuntimeException failure, Http2ClientStream failedStream) {
        failActiveStreams(failure, failedStream, Duration.ofMillis(GO_AWAY_WRITE_TIMEOUT_MILLIS));
    }

    private void failActiveStreams(RuntimeException failure, Http2ClientStream failedStream, Duration timeout) {
        closeFailure.compareAndSet(null, failure);
        RuntimeException connectionFailure = closeFailure.get();
        boolean sendGoAway = state.compareAndSet(State.OPEN, State.GO_AWAY);
        AtomicBoolean teardownStarted = new AtomicBoolean();
        Runnable teardown = () -> {
            if (!teardownStarted.compareAndSet(false, true)) {
                return;
            }
            List<Http2ClientStream> activeStreams;
            Lock lock = streamsLock.readLock();
            lock.lock();
            try {
                activeStreams = List.copyOf(streams.values());
            } finally {
                lock.unlock();
            }
            try {
                initialSettingsLatch.countDown();
                if (state.getAndSet(State.CLOSED) != State.CLOSED) {
                    try {
                        if (handleTask != null) {
                            handleTask.cancel(true);
                        }
                        ctx.log(LOGGER, TRACE, "Closing connection");
                        connection.closeResource();
                    } catch (Throwable e) {
                        ctx.log(LOGGER, TRACE, "Failed to close HTTP/2 connection.", e);
                    }
                }
            } finally {
                try {
                    if (failedStream != null) {
                        failedStream.failInbound(connectionFailure);
                        failedStream.connectionClosed(connectionFailure);
                    }
                    for (Http2ClientStream stream : activeStreams) {
                        if (stream != failedStream) {
                            stream.connectionClosed(connectionFailure);
                        }
                    }
                } finally {
                    writer.closePublication();
                }
            }
        };

        try {
            if (sendGoAway && connectionFailure instanceof Http2Exception protocolFailure) {
                // Give a concurrent frame write time to finish, but bound both lock acquisition and the GOAWAY write.
                try (DeadlineGuard guard = DeadlineGuard.create(timeout, teardown)) {
                    Http2GoAway frame = new Http2GoAway(0, protocolFailure.code(), "");
                    writer.write(frame.toFrameData(Http2Settings.create(), 0, Http2Flag.NoFlags.create()));
                }
            }
        } catch (Throwable e) {
            ctx.log(LOGGER, TRACE, "Failed to send HTTP/2 GOAWAY before closing connection.", e);
        } finally {
            teardown.run();
        }
    }

    private boolean knownAbandonedClientStream(int streamId) {
        // Client stream IDs are monotonic odd numbers, so an opened ID at or below lastStreamId is locally abandoned
        // when it no longer has an active stream entry.
        return clientStreamId(streamId) && streamId <= lastStreamId;
    }

    private void validateKnownAbandonedClientStream(int streamId, Http2FrameType frameType) {
        if (!knownAbandonedClientStream(streamId)) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                     "Received " + frameType
                                             + " frame for invalid stream " + streamId);
        }
    }

    private void logDroppedFrame(Http2FrameType frameType, int streamId) {
        if (LOGGER.isLoggable(DEBUG)) {
            ctx.log(LOGGER, DEBUG, "%d: received %s for stream %d, which does not exist",
                    0, frameType, streamId);
        }
    }

    private static boolean clientStreamId(int streamId) {
        return streamId > 0 && streamId % 2 == 1;
    }

    private static boolean endOfHeaders(Http2FrameHeader frameHeader) {
        return switch (frameHeader.type()) {
        case HEADERS -> frameHeader.flags(Http2FrameTypes.HEADERS).endOfHeaders();
        case CONTINUATION -> frameHeader.flags(Http2FrameTypes.CONTINUATION).endOfHeaders();
        default -> false;
        };
    }

    private void ackSettings() {
        Http2Flag.SettingsFlags flags = Http2Flag.SettingsFlags.create(Http2Flag.ACK);
        Http2Settings http2Settings = Http2Settings.create();
        Http2FrameData frameData = http2Settings.toFrameData(null, 0, flags);
        sendListener.frameHeader(ctx, 0, frameData.header());
        sendListener.frame(ctx, 0, http2Settings);
        writer.write(frameData);
    }

    private void goAway(int streamId, Http2ErrorCode errorCode, String msg) {
        if (state.compareAndSet(State.OPEN, State.GO_AWAY)) {
            Http2Settings http2Settings = Http2Settings.create();
            Http2GoAway frame = new Http2GoAway(streamId, errorCode, msg);
            writer.write(frame.toFrameData(http2Settings, 0, Http2Flag.NoFlags.create()));
        }
    }

    private static BufferData pingData(long pingId) {
        return BufferData.create(Long.BYTES)
                .writeInt64(pingId);
    }

    private enum State {
        CLOSED(true),
        GO_AWAY(true),
        OPEN(false);

        private final boolean closed;

        State(boolean closed){
            this.closed = closed;
        }

        boolean closed() {
            return closed;
        }
    }

    private record ParsedSettings(Http2Settings settings, long minimumHeaderTableSize) {
    }

    /**
     * Collects one split inbound {@code HEADERS}/{@code CONTINUATION} block until
     * the terminating {@code END_HEADERS} frame arrives.
     * The client keeps a single HPACK dynamic table per connection, so the raw
     * frames must stay on the connection thread and be decoded only once the
     * full block is available in wire order.
     */
    static final class PendingInboundHeaders {
        private final List<Http2FrameData> headerFrames = new ArrayList<>();
        private final long maxHeaderBlockSize;
        private Http2FrameHeader firstHeader;
        private long headerBlockSize;

        PendingInboundHeaders(long maxHeaderBlockSize) {
            this.maxHeaderBlockSize = maxHeaderBlockSize;
        }

        /**
         * Starts tracking a split inbound header block.
         *
         * @param frameHeader initial {@code HEADERS} frame header
         * @param data initial payload bytes
         */
        void begin(Http2FrameHeader frameHeader, BufferData data) {
            clear();
            addAndValidateHeaderBlockSize(frameHeader);
            firstHeader = frameHeader;
            headerFrames.add(new Http2FrameData(frameHeader, data));
        }

        /**
         * Appends one inbound {@code CONTINUATION} frame to the current block.
         *
         * @param frameHeader continuation frame header
         * @param data continuation payload bytes
         */
        void add(Http2FrameHeader frameHeader, BufferData data) {
            if (headerFrames.isEmpty()) {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Received continuation without headers.");
            }
            if (frameHeader.length() > 0 && headerFrames.size() >= MAX_QUEUED_HEADER_FRAMES) {
                throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM, "Too many header block fragments.");
            }
            addAndValidateHeaderBlockSize(frameHeader);
            if (frameHeader.length() > 0) {
                headerFrames.add(new Http2FrameData(frameHeader, data));
            }
        }

        /**
         * Returns the stream id of the block currently being assembled, or {@code 0}
         * when no split header block is in progress.
         *
         * @return stream id that still expects {@code CONTINUATION}
         */
        int streamId() {
            if (firstHeader == null) {
                return 0;
            }
            return firstHeader.streamId();
        }

        /**
         * Returns the collected header frames in wire order.
         *
         * @return current pending frames
         */
        Http2FrameData[] frames() {
            return headerFrames.toArray(new Http2FrameData[0]);
        }

        /**
         * Returns whether the initial {@code HEADERS} frame carried the
         * {@code END_STREAM} flag.
         *
         * @return {@code true} if the completed block also ends the stream
         */
        boolean endOfStream() {
            if (firstHeader == null) {
                throw new IllegalStateException("No inbound headers are pending.");
            }
            return firstHeader.flags(Http2FrameTypes.HEADERS).endOfStream();
        }

        /**
         * Clears the currently tracked split header block after decode or error.
         */
        void clear() {
            headerFrames.clear();
            firstHeader = null;
            headerBlockSize = 0;
        }

        private void addAndValidateHeaderBlockSize(Http2FrameHeader frameHeader) {
            headerBlockSize += frameHeader.length();
            if (maxHeaderBlockSize > 0 && headerBlockSize > maxHeaderBlockSize) {
                throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM, "Header block too large.");
            }
        }
    }

    private static final class DroppedInboundHeadersStream implements Http2Stream {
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
    }

    private static final class ConnectionWriter extends Http2ConnectionWriter {
        private ConnectionWriter(SocketContext context, DataWriter writer) {
            super(context, writer, List.of());
        }

        private void closePublication() {
            super.connectionClosed();
        }
    }

    private final class ConnectionDataWriter implements DataWriter {
        @Override
        public void write(BufferData... buffers) {
            dataWriter.write(buffers);
        }

        @Override
        public void write(BufferData buffer) {
            dataWriter.write(buffer);
        }

        @Override
        public void writeNow(BufferData... buffers) {
            dataWriter.writeNow(buffers);
        }

        @Override
        public void writeNow(BufferData buffer) {
            dataWriter.writeNow(buffer);
        }

        @Override
        public void flush() {
            dataWriter.flush();
        }

        @Override
        public void close() {
            closeNow();
        }
    }
}
