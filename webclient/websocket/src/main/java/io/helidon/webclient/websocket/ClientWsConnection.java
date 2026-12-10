/*
 * Copyright (c) 2023, 2026 Oracle and/or its affiliates.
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

package io.helidon.webclient.websocket;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import io.helidon.common.Api;
import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.socket.HelidonSocket;
import io.helidon.common.socket.SocketContext;
import io.helidon.http.HttpTransportObserver.ConnectionOutcome;
import io.helidon.webclient.api.ClientConnection;
import io.helidon.webclient.api.HttpTransportObserverSupport;
import io.helidon.websocket.ClientWsFrame;
import io.helidon.websocket.ServerWsFrame;
import io.helidon.websocket.WsCloseCodes;
import io.helidon.websocket.WsCloseException;
import io.helidon.websocket.WsListener;
import io.helidon.websocket.WsOpCode;
import io.helidon.websocket.WsSession;

/**
 * Client WebSocket connection. This connection handles a single WebSocket interaction, using
 * {@link io.helidon.websocket.WsListener} to handle connection events.
 */
@Api.Internal
public class ClientWsConnection implements WsSession, Runnable {
    private static final System.Logger LOGGER = System.getLogger(ClientWsConnection.class.getName());

    private final WsListener listener;
    private final String subProtocol;
    private final WsClientProtocolConfig protocolConfig;
    private final BufferData sendBuffer = BufferData.growing(1024);
    private final ClientConnection connection;
    private final HelidonSocket helidonSocket;
    private final Lock sendLock = new ReentrantLock();
    private final AtomicReference<ConnectionOutcome> closeInitiator = new AtomicReference<>();
    private final AtomicBoolean closeSent = new AtomicBoolean();
    private final AtomicBoolean closeNotified = new AtomicBoolean();

    private ContinuationType recvContinuation = ContinuationType.NONE;
    private boolean sendContinuation;
    private boolean terminated;

    ClientWsConnection(ClientConnection connection,
                       WsListener listener,
                       String subProtocol) {
        this(connection, listener, subProtocol, WsClientProtocolConfig.create());
    }

    ClientWsConnection(ClientConnection connection,
                       WsListener listener,
                       String subProtocol,
                       WsClientProtocolConfig protocolConfig) {
        this.connection = connection;
        this.listener = listener;
        this.subProtocol = subProtocol;
        this.protocolConfig = protocolConfig;
        this.helidonSocket = connection.helidonSocket();
    }

    ClientWsConnection(ClientConnection connection,
                       WsListener listener) {
        this(connection, listener, null);
    }

    /**
     * Create a new connection. The connection needs to run on ana executor service (it implements {@link java.lang.Runnable})
     * so it does not block the current thread.
     *
     * @param clientConnection connection to use for this WS connection
     * @param listener         WebSocket listener to handle events on this connection
     * @param subProtocol      chosen sub-protocol of this connection (negotiated during upgrade from HTTP/1)
     * @return a new WebSocket connection
     */
    public static ClientWsConnection create(ClientConnection clientConnection,
                                            WsListener listener,
                                            String subProtocol) {
        return new ClientWsConnection(clientConnection, listener, subProtocol);
    }

    /**
     * Create a new connection without a sub-protocol.
     *
     * @param clientConnection connection to work on
     * @param listener         WebSocket listener to handle events on this connection
     * @return a new WebSocket connection
     */
    public static ClientWsConnection create(ClientConnection clientConnection,
                                            WsListener listener) {
        return new ClientWsConnection(clientConnection, listener);
    }

    @Override
    public void run() {
        Thread.currentThread().setName(connection.channelId() + " ws client");
        try {
            doRun();
        } catch (Exception e) {
            HttpTransportObserverSupport.connectionFailed(connection, e);
            try {
                listener.onError(this, e);
                this.close(WsCloseCodes.UNEXPECTED_CONDITION, e.getMessage());
            } catch (Exception ex) {
                if (LOGGER.isLoggable(System.Logger.Level.TRACE)) {
                    ex.addSuppressed(e);
                    LOGGER.log(System.Logger.Level.TRACE, "Exception while handling exception.", ex);
                }
            }
        } finally {
            ConnectionOutcome outcome = closeInitiator.get();
            if (outcome != null) {
                HttpTransportObserverSupport.connectionOutcome(connection, outcome);
            }
            connection.closeResource();
        }
    }

    @Override
    public WsSession send(String text, boolean last) {
        sendLock.lock();
        try {
            return sendLocked(ClientWsFrame.data(text, last));
        } finally {
            sendLock.unlock();
        }
    }

    @Override
    public WsSession send(BufferData bufferData, boolean last) {
        sendLock.lock();
        try {
            return sendLocked(ClientWsFrame.data(bufferData, last));
        } finally {
            sendLock.unlock();
        }
    }

    @Override
    public WsSession ping(BufferData bufferData) {
        sendLock.lock();
        try {
            return sendLocked(ClientWsFrame.control(WsOpCode.PING, bufferData));
        } finally {
            sendLock.unlock();
        }
    }

    @Override
    public WsSession pong(BufferData bufferData) {
        sendLock.lock();
        try {
            return sendLocked(ClientWsFrame.control(WsOpCode.PONG, bufferData));
        } finally {
            sendLock.unlock();
        }
    }

    /**
     * Closes WebSocket session. If {@code code} is negative or {@link WsCloseCodes#NO_STATUS_CODE},
     * then a CLOSE frame with no code or reason is sent.
     *
     * @param code   close code, may be one of {@link WsCloseCodes}
     * @param reason reason description
     * @return the session
     */
    @Override
    public WsSession close(int code, String reason) {
        closeInitiated(ConnectionOutcome.LOCAL_CLOSE);
        if (!closeSent.compareAndSet(false, true)) {
            return this;
        }

        sendClose(code, reason);
        return this;
    }

    private void sendClose(int code, String reason) {
        sendLock.lock();
        try {
            if (code < 0 || code == WsCloseCodes.NO_STATUS_CODE) {
                sendLocked(ClientWsFrame.control(WsOpCode.CLOSE, BufferData.empty()));
            } else {
                byte[] reasonBytes = reason.getBytes(StandardCharsets.UTF_8);
                BufferData bufferData = BufferData.create(2 + reasonBytes.length);
                bufferData.writeInt16(code);
                bufferData.write(reasonBytes);
                sendLocked(ClientWsFrame.control(WsOpCode.CLOSE, bufferData));
            }
        } finally {
            sendLock.unlock();
        }
    }

    @Override
    public WsSession terminate() {
        terminated = true;
        close(WsCloseCodes.NORMAL_CLOSE, "Terminate");

        return this;
    }

    @Override
    public Optional<String> subProtocol() {
        return Optional.ofNullable(subProtocol);
    }

    @Override
    public WsClientProtocolConfig protocolConfig() {
        return protocolConfig;
    }

    @Override
    public SocketContext socketContext() {
        return helidonSocket;
    }

    private ClientWsConnection sendLocked(ClientWsFrame frame) {
        WsOpCode opCode = frame.opCode();
        if (opCode == WsOpCode.TEXT || opCode == WsOpCode.BINARY) {
            if (sendContinuation) {
                opCode = WsOpCode.CONTINUATION;
            }
            sendContinuation = !frame.fin();
        }
        frame.opCode(opCode);

        if (LOGGER.isLoggable(System.Logger.Level.TRACE)) {
            helidonSocket.log(LOGGER, System.Logger.Level.TRACE, "ws client frame send %s", frame);
        }

        sendBuffer.clear();
        int opCodeFull = frame.fin() ? 0b10000000 : 0;
        opCodeFull |= opCode.code();
        sendBuffer.write(opCodeFull);

        long length = frame.payloadLength();
        if (length < 126) {
            sendBuffer.write((int) length | 0b10000000);
        } else if (length < 1 << 16) {
            sendBuffer.write(126 | 0b10000000);
            sendBuffer.write((int) (length >>> 8));
            sendBuffer.write((int) (length & 0xFF));
        } else {
            sendBuffer.write(127 | 0b10000000);
            for (int i = 56; i >= 0; i -= 8){
                sendBuffer.write((int) (length >>> i) & 0xFF);
            }
        }

        // write masking key
        int[] maskingKey = frame.maskingKey();
        sendBuffer.write(maskingKey[0]);
        sendBuffer.write(maskingKey[1]);
        sendBuffer.write(maskingKey[2]);
        sendBuffer.write(maskingKey[3]);
        sendBuffer.write(frame.maskedData());
        try {
            connection.writer().writeNow(sendBuffer);
        } catch (RuntimeException e) {
            HttpTransportObserverSupport.connectionFailed(connection, e);
            throw e;
        }
        return this;
    }

    private void doRun() {
        listener.onOpen(this);
        while (!terminated) {
            boolean frameStarted = false;
            try {
                connection.reader().ensureAvailable();
                frameStarted = true;
                ServerWsFrame frame = readFrame();
                if (!processFrame(frame)) {
                    return;
                }
            } catch (DataReader.InsufficientDataAvailableException e) {
                if (frameStarted) {
                    HttpTransportObserverSupport.connectionFailed(connection, e);
                } else {
                    closeInitiated(ConnectionOutcome.REMOTE_CLOSE);
                }
                return;
            } catch (WsCloseException e) {
                if (e.closeCode() != WsCloseCodes.NORMAL_CLOSE) {
                    HttpTransportObserverSupport.connectionFailed(connection, e);
                }
                boolean notifyClose = closeNotified.compareAndSet(false, true);
                boolean closeReserved = closeSent.compareAndSet(false, true);
                try {
                    if (notifyClose) {
                        listener.onClose(this, e.closeCode(), e.getMessage());
                    }
                } finally {
                    if (closeReserved) {
                        closeInitiated(ConnectionOutcome.LOCAL_CLOSE);
                        try {
                            sendClose(e.closeCode(), e.getMessage());
                        } catch (Exception ex) {
                            // we may receive an exception if the remote site closed the connection already
                            if (LOGGER.isLoggable(System.Logger.Level.DEBUG)) {
                                helidonSocket.log(LOGGER,
                                                  System.Logger.Level.DEBUG,
                                                  "Failed to send close, remote probably closed connection",
                                                  ex);
                            }
                        }
                    }
                }
                return;
            } catch (Exception e) {
                if (LOGGER.isLoggable(System.Logger.Level.TRACE)) {
                    LOGGER.log(System.Logger.Level.TRACE, "Failed while reading or processing frames", e);
                }
                throw e;        // re-throw for run() to call onError()
            }
        }
    }

    private boolean processFrame(ServerWsFrame frame) {
        BufferData payload = frame.payloadData();
        switch (frame.opCode()) {
        case CONTINUATION -> {
            boolean finalFrame = frame.fin();
            ContinuationType ct = recvContinuation;
            if (finalFrame) {
                recvContinuation = ContinuationType.NONE;
            }
            switch (ct) {
            case TEXT -> listener.onMessage(this, payload.readString(payload.available(), StandardCharsets.UTF_8), finalFrame);
            case BINARY -> listener.onMessage(this, payload, finalFrame);
            default -> {
                close(WsCloseCodes.PROTOCOL_ERROR, "Unexpected continuation received");
                throw new WsClientException("Unexpected continuation received");
            }
            }
        }
        case TEXT -> {
            recvContinuation = frame.fin() ? ContinuationType.NONE : ContinuationType.TEXT;
            listener.onMessage(this, payload.readString(payload.available(), StandardCharsets.UTF_8), frame.fin());
        }
        case BINARY -> {
            recvContinuation = frame.fin() ? ContinuationType.NONE : ContinuationType.BINARY;
            listener.onMessage(this, payload, frame.fin());
        }
        case CLOSE -> {
            if (!frame.fin()) {
                throw new WsCloseException("Close frame must be final", WsCloseCodes.PROTOCOL_ERROR);
            }
            int status = WsCloseCodes.NO_STATUS_CODE;
            if (payload.available() > 0) {
                status = payload.readInt16();
                if (status == WsCloseCodes.NO_STATUS_CODE) {
                    throw new WsCloseException("Peer sent reserved close code 1005", WsCloseCodes.PROTOCOL_ERROR);
                }
            }
            closeInitiated(ConnectionOutcome.REMOTE_CLOSE);
            String reason;
            if (payload.available() > 0) {
                reason = payload.readString(payload.available(), StandardCharsets.UTF_8);
            } else {
                reason = "";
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
        default -> throw new WsCloseException("invalid-op-code", WsCloseCodes.PROTOCOL_ERROR);
        }
        return true;
    }

    private ServerWsFrame readFrame() {
        return ServerWsFrame.read(helidonSocket,
                                  connection.reader(),
                                  Math.toIntExact(protocolConfig.maxFrameSize().toBytes()));
    }

    private void closeInitiated(ConnectionOutcome outcome) {
        closeInitiator.compareAndSet(null, outcome);
    }

    private enum ContinuationType {
        NONE,
        TEXT,
        BINARY
    }
}
