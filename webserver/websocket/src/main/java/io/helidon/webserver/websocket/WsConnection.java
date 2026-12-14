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

package io.helidon.webserver.websocket;

import java.io.UncheckedIOException;
import java.lang.System.Logger.Level;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import io.helidon.common.Api;
import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.concurrency.limits.IgnoreTaskException;
import io.helidon.common.concurrency.limits.Limit;
import io.helidon.common.concurrency.limits.LimitAlgorithm;
import io.helidon.common.concurrency.limits.LimitCancellation;
import io.helidon.common.concurrency.limits.LimitException;
import io.helidon.common.socket.SocketContext;
import io.helidon.common.socket.SocketWriterException;
import io.helidon.http.DateTime;
import io.helidon.http.Headers;
import io.helidon.http.HttpPrologue;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ServerConnectionException;
import io.helidon.webserver.spi.ServerConnection;
import io.helidon.websocket.ClientWsFrame;
import io.helidon.websocket.ServerWsFrame;
import io.helidon.websocket.WsCloseCodes;
import io.helidon.websocket.WsCloseException;
import io.helidon.websocket.WsListener;
import io.helidon.websocket.WsOpCode;
import io.helidon.websocket.WsSession;

/**
 * WebSocket connection, server side session implementation.
 */
@Api.Internal
public class WsConnection implements ServerConnection, WsSession {
    private static final System.Logger LOGGER = System.getLogger(WsConnection.class.getName());

    static final int MAX_FRAME_LENGTH = 1048576;

    private final ConnectionContext ctx;
    private final HttpPrologue prologue;
    private final Headers upgradeHeaders;
    private final String wsKey;
    private final WsListener listener;
    private final WsConfig wsConfig;
    private final LimitCancellation permitCancellation;

    private final BufferData sendBuffer = BufferData.growing(1024);
    private final DataReader dataReader;
    private final Lock sendLock = new ReentrantLock();

    private ContinuationType recvContinuation = ContinuationType.NONE;
    private boolean sendContinuation;
    private final AtomicBoolean closeSent = new AtomicBoolean();
    private final AtomicBoolean closeNotified = new AtomicBoolean();
    private WsCloseException pendingClose;
    private boolean sendPendingClose;

    private volatile Thread myThread;
    private volatile boolean canRun = true;
    private volatile boolean readingNetwork;
    private volatile ZonedDateTime lastRequestTimestamp;

    private WsConnection(ConnectionContext ctx,
                         HttpPrologue prologue,
                         Headers upgradeHeaders,
                         String wsKey,
                         WsListener wsListener) {
        this(ctx,
             prologue,
             upgradeHeaders,
             wsKey,
             wsListener,
             (WsConfig) ctx.listenerContext()
                     .config()
                     .protocols()
                     .stream()
                     .filter(p -> p instanceof WsConfig && p.enabled())
                     .findFirst()
                     .orElseThrow(() -> new InternalError("Unable to find WebSocket config")));
    }

    private WsConnection(ConnectionContext ctx,
                         HttpPrologue prologue,
                         Headers upgradeHeaders,
                         String wsKey,
                         WsListener wsListener,
                         WsConfig wsConfig) {
        this.ctx = ctx;
        this.prologue = prologue;
        this.upgradeHeaders = upgradeHeaders;
        this.wsKey = wsKey;
        this.listener = wsListener;
        this.dataReader = ctx.dataReader();
        this.lastRequestTimestamp = DateTime.timestamp();
        this.wsConfig = wsConfig;
        this.permitCancellation = ctx.listenerContext().config().writeTimeout().isPresent() ? LimitCancellation.create() : null;
    }

    /**
     * Create a new connection using a listener.
     *
     * @param ctx            server connection context
     * @param prologue       prologue of this request
     * @param upgradeHeaders headers for
     * @param wsKey          ws key
     * @param wsListener     a ws listener
     * @return a new connection
     */
    public static WsConnection create(ConnectionContext ctx,
                                      HttpPrologue prologue,
                                      Headers upgradeHeaders,
                                      String wsKey,
                                      WsListener wsListener) {
        return new WsConnection(ctx, prologue, upgradeHeaders, wsKey, wsListener);
    }

    static WsConnection create(ConnectionContext ctx,
                               HttpPrologue prologue,
                               Headers upgradeHeaders,
                               String wsKey,
                               WsListener wsListener,
                               WsConfig wsConfig) {
        return new WsConnection(ctx, prologue, upgradeHeaders, wsKey, wsListener, wsConfig);
    }

    /**
     * Create a new connection using a route.
     *
     * @param ctx            server connection context
     * @param prologue       prologue of this request
     * @param upgradeHeaders headers for
     * @param wsKey          ws key
     * @param wsRoute        route to use
     * @return a new connection
     */
    public static WsConnection create(ConnectionContext ctx,
                                      HttpPrologue prologue,
                                      Headers upgradeHeaders,
                                      String wsKey,
                                      WsRoute wsRoute) {
        return new WsConnection(ctx, prologue, upgradeHeaders, wsKey, wsRoute.listener());
    }

    @Override
    public void handle(Limit limit) {
        myThread = Thread.currentThread();

        try {
            if (permitCancellation == null) {
                limit.run(() -> listener.onOpen(this));
            } else {
                checkWriteTimeout();
                callWithinLimit(limit, () -> {
                    checkWriteTimeoutBeforeDispatch();
                    listener.onOpen(this);
                    return null;
                });
            }
        } catch (LimitException e) {
            checkWriteTimeout();
            close(WsCloseCodes.TRY_AGAIN_LATER, "Too Many Concurrent Requests");
            return;
        } catch (CloseConnectionException e) {
            throw e;
        } catch (Exception e) {
            ctx.log(LOGGER, Level.WARNING, "WebSocket listener failed during onOpen", e);
            close(WsCloseCodes.UNEXPECTED_CONDITION, "Internal server error");
            return;
        }

        while (canRun) {
            checkWriteTimeout();
            readingNetwork = true;
            ClientWsFrame frame = readFrame();
            readingNetwork = false;
            lastRequestTimestamp = DateTime.timestamp();
            try {
                boolean result = callWithinLimit(limit, () -> {
                    checkWriteTimeoutBeforeDispatch();
                    try {
                        return processFrame(frame);
                    } catch (WsCloseException e) {
                        if (!closeNotified.compareAndSet(false, true)) {
                            throw e;
                        }
                        pendingClose = e;
                        sendPendingClose = closeSent.compareAndSet(false, true);
                        listener.onClose(this, e.closeCode(), e.getMessage());
                        return false;
                    }
                });
                if (!result) {
                    lastRequestTimestamp = DateTime.timestamp();
                    return;
                }
                lastRequestTimestamp = DateTime.timestamp();
            } catch (LimitException e) {
                if (pendingClose != null) {
                    throw e;
                }
                checkWriteTimeout();
                listener.onClose(this, WsCloseCodes.TRY_AGAIN_LATER, "Too Many Concurrent Requests");
                close(WsCloseCodes.TRY_AGAIN_LATER, "Too Many Concurrent Requests");
                return;
            } catch (CloseConnectionException e) {
                throw e;
            } catch (Exception e) {
                if (pendingClose != null) {
                    if (e instanceof RuntimeException runtimeException) {
                        throw runtimeException;
                    }
                    throw new IllegalStateException(e);
                }
                ctx.log(LOGGER, Level.WARNING, "WebSocket listener failed during frame processing", e);
                listener.onError(this, e);
                this.close(WsCloseCodes.UNEXPECTED_CONDITION, "Internal server error");
                return;
            } finally {
                WsCloseException close = pendingClose;
                boolean sendClose = sendPendingClose;
                pendingClose = null;
                sendPendingClose = false;
                if (sendClose) {
                    sendClose(close.closeCode(), close.getMessage());
                }
            }
        }
        this.close(WsCloseCodes.NORMAL_CLOSE, "Idle timeout");
    }

    @Override
    public WsSession send(String text, boolean last) {
        sendLock.lock();
        try {
            return sendLocked(ServerWsFrame.data(text, last));
        } finally {
            sendLock.unlock();
        }
    }

    @Override
    public WsSession send(BufferData bufferData, boolean last) {
        sendLock.lock();
        try {
            return sendLocked(ServerWsFrame.data(bufferData, last));
        } finally {
            sendLock.unlock();
        }
    }

    @Override
    public WsSession ping(BufferData bufferData) {
        sendLock.lock();
        try {
            return sendLocked(ServerWsFrame.control(WsOpCode.PING, bufferData));
        } finally {
            sendLock.unlock();
        }
    }

    @Override
    public WsSession pong(BufferData bufferData) {
        sendLock.lock();
        try {
            return sendLocked(ServerWsFrame.control(WsOpCode.PONG, bufferData));
        } finally {
            sendLock.unlock();
        }
    }

    @Override
    public WsSession close(int code, String reason) {
        if (!closeSent.compareAndSet(false, true)) {
            return this;
        }

        return sendClose(code, reason);
    }

    private WsSession sendClose(int code, String reason) {
        return sendClose(code, reason, false);
    }

    private WsSession sendClose(int code, String reason, boolean skipIfTimedOut) {
        sendLock.lock();
        try {
            if (skipIfTimedOut && ctx.writeTimedOut()) {
                return this;
            }
            byte[] reasonBytes = reason.getBytes(StandardCharsets.UTF_8);
            BufferData bufferData = BufferData.create(2 + reasonBytes.length);
            bufferData.writeInt16(code);
            bufferData.write(reasonBytes);

            return sendLocked(ServerWsFrame.control(WsOpCode.CLOSE, bufferData));
        } finally {
            sendLock.unlock();
        }
    }

    @Override
    public WsSession terminate() {
        close(WsCloseCodes.NORMAL_CLOSE, "Terminate");
        throw new CloseConnectionException("Terminate from WebSocket");
    }

    @Override
    public Optional<String> subProtocol() {
        return upgradeHeaders.first(WsUpgrader.PROTOCOL);
    }

    @Override
    public WsConfig protocolConfig() {
        return wsConfig;
    }

    @Override
    public SocketContext socketContext() {
        return ctx;
    }

    @Override
    public Duration idleTime() {
        return Duration.between(lastRequestTimestamp, DateTime.timestamp());
    }

    @Override
    public void onWriteTimeout() {
        if (permitCancellation != null) {
            permitCancellation.cancel();
        }
    }

    @Override
    public void close(boolean interrupt) {
        // either way, finish
        this.canRun = false;

        if (interrupt) {
            // interrupt regardless of current state
            if (myThread != null) {
                myThread.interrupt();
            }
        } else if (readingNetwork) {
            // only interrupt when not processing a request (there is a chance of a race condition, this edge case
            // is ignored
            myThread.interrupt();
        }
    }

    @Override
    public HttpPrologue prologue() {
        return prologue;
    }

    private void checkWriteTimeout() {
        if (ctx.writeTimedOut()) {
            throw writeTimeoutException();
        }
    }

    private void checkWriteTimeoutBeforeDispatch() {
        if (ctx.writeTimedOut()) {
            throw new IgnoreTaskException(writeTimeoutException());
        }
    }

    private static CloseConnectionException writeTimeoutException() {
        return new CloseConnectionException("WebSocket connection closed", new SocketTimeoutException("Socket write timed out"));
    }

    private <T> T callWithinLimit(Limit limit, Callable<T> task) throws Exception {
        if (permitCancellation == null) {
            return limit.call(task).result();
        }
        LimitAlgorithm.Outcome outcome = limit.tryAcquireOutcome(permitCancellation);
        if (!(outcome instanceof LimitAlgorithm.Outcome.Accepted accepted)) {
            throw new LimitException("Too many concurrent WebSocket requests", outcome);
        }
        LimitAlgorithm.Token token = accepted.token();
        try {
            T result = task.call();
            token.success();
            return result;
        } catch (IgnoreTaskException e) {
            token.ignore();
            return e.handle();
        } catch (Throwable e) {
            token.dropped();
            throw e;
        }
    }

    private boolean processFrame(ClientWsFrame frame) {
        BufferData payload = frame.payloadData();
        switch (frame.opCode()) {
        case CONTINUATION -> {
            boolean finalFrame = frame.fin();
            ContinuationType ct = recvContinuation;
            if (finalFrame) {
                recvContinuation = ContinuationType.NONE;
            }
            switch (ct) {
            case TEXT -> {
                listener.onMessage(this, payload.readString(payload.available(), StandardCharsets.UTF_8), finalFrame);
            }
            case BINARY -> {
                listener.onMessage(this, payload, finalFrame);
            }
            default -> {
                close(WsCloseCodes.PROTOCOL_ERROR, "Unexpected continuation received");
                throw new CloseConnectionException("Websocket unexpected continuation");
            }
            }
        }
        case TEXT -> {
            recvContinuation = ContinuationType.TEXT;
            listener.onMessage(this, payload.readString(payload.available(), StandardCharsets.UTF_8), frame.fin());
        }
        case BINARY -> {
            recvContinuation = ContinuationType.BINARY;
            listener.onMessage(this, payload, frame.fin());
        }
        case CLOSE -> {
            int status = WsCloseCodes.NORMAL_CLOSE;
            String reason = "normal";
            if (payload.available() > 0) {
                status = payload.readInt16();
                if (payload.available() > 0) {
                    reason = payload.readString(payload.available(), StandardCharsets.UTF_8);
                }
            }
            if (closeNotified.compareAndSet(false, true)) {
                listener.onClose(this, status, reason);
            }
            if (!closeSent.get()) {
                close(WsCloseCodes.NORMAL_CLOSE, "normal");
            }
            return false;
        }
        case PING -> listener.onPing(this, payload);
        case PONG -> listener.onPong(this, payload);
        default -> throw new IllegalStateException("Invalid frame opCode: " + frame.opCode());
        }
        return true;
    }

    private ClientWsFrame readFrame() {
        try {
            return ClientWsFrame.read(ctx, dataReader, wsConfig.maxFrameLength());
        } catch (DataReader.InsufficientDataAvailableException e) {
            throw new CloseConnectionException("Socket closed by the other side", e);
        } catch (WsCloseException e) {
            readingNetwork = false;
            // Reserve the parser's close before notifying, so a callback cannot replace its code or reason.
            boolean sendClose = closeSent.compareAndSet(false, true);
            try {
                // Rejected frames cannot be processed further. Cleanup must also run when request admission is exhausted.
                if (closeNotified.compareAndSet(false, true)) {
                    listener.onClose(this, e.closeCode(), e.getMessage());
                }
            } finally {
                if (sendClose) {
                    sendClose(e.closeCode(), e.getMessage(), true);
                }
            }
            throw new CloseConnectionException("WebSocket failed to read client frame", e);
        }
    }

    private WsSession sendLocked(ServerWsFrame frame) {
        WsOpCode usedCode = frame.opCode();
        if (frame.isPayload()) {
            // check if continuation or set continuation
            if (sendContinuation) {
                usedCode = WsOpCode.CONTINUATION;
            }

            // do not change type for the first frame
            sendContinuation = !frame.fin();
        }

        frame.opCode(usedCode);

        if (LOGGER.isLoggable(Level.TRACE)) {
            ctx.log(LOGGER, Level.TRACE, "ws server frame send %s", frame);
        }

        sendBuffer.clear();
        int opCodeFull = frame.fin() ? 0b10000000 : 0;
        opCodeFull |= usedCode.code();
        sendBuffer.write(opCodeFull);

        long length = frame.payloadLength();
        if (length < 126) {
            sendBuffer.write((int) length);
        } else if (length < 1 << 16) {
            sendBuffer.write(126);
            sendBuffer.write((int) (length >>> 8));
            sendBuffer.write((int) (length & 0xFF));
        } else {
            sendBuffer.write(127);
            for (int i = 56; i >= 0; i -= 8){
                sendBuffer.write((int) (length >>> i) & 0xFF);
            }
        }
        sendBuffer.write(frame.payloadData());
        writeFrame(sendBuffer);
        return this;
    }

    private void writeFrame(BufferData frameData) {
        try {
            ctx.dataWriter().writeNow(frameData);
        } catch (SocketWriterException | UncheckedIOException e) {
            throw new ServerConnectionException("Failed to write websocket frame", e);
        }
    }

    private enum ContinuationType {
        NONE,
        TEXT,
        BINARY
    }
}
