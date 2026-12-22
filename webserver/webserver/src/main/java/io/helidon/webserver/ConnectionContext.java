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

package io.helidon.webserver;

import java.util.Optional;
import java.util.concurrent.ExecutorService;

import io.helidon.common.Api;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.HelidonSocket;
import io.helidon.common.socket.SocketContext;

/**
 * Server connection context.
 */
@Api.Stable
public interface ConnectionContext extends SocketContext {
    /**
     * Context of the listener. Configuration specific to a single listener.
     *
     * @return listener specific context
     */
    ListenerContext listenerContext();

    /**
     * Executor service to submit asynchronous tasks.
     *
     * @return executor service
     */
    ExecutorService executor();

    /**
     * Data writer to write response bytes.
     *
     * @return data writer
     */
    DataWriter dataWriter();

    /**
     * Data reader to read request bytes.
     *
     * @return data reader
     */
    DataReader dataReader();

    /**
     * Wait for input at a message boundary on an established connection. Already buffered bytes
     * remain available to the protocol reader. On accepted socket connections the listener idle timeout
     * governs this wait while the protocol has no pending read demand.
     * <p>
     * The default implementation waits directly on the data reader. A decorator that uses the
     * underlying connection's reader must also delegate this method and {@link #readDemand(boolean)}
     * so the connection can distinguish an idle wait from a timed read.
     */
    @Api.Internal
    default void awaitNextMessage() {
        dataReader().ensureAvailable();
    }

    /**
     * Register a wait for peer input when a protocol needs data to make progress, for example when
     * an HTTP/2 stream needs more request body data or a WebSocket is waiting for a Close reply.
     * On accepted sockets, this makes the configured read timeout apply even if the connection reader
     * is already waiting in {@link #awaitNextMessage()}.
     * <p>
     * Call {@code readDemand(true)} once per wait and {@code readDemand(false)} once when that wait ends,
     * including on cancellation. Other streams can still be waiting on the same connection.
     * The default implementation does nothing.
     * A decorator that uses the underlying connection's reader must forward both registration
     * and release to the same connection as {@link #awaitNextMessage()}.
     *
     * @param waiting {@code true} to register one wait, {@code false} to release one wait
     * @see HelidonSocket#readDemand(boolean)
     */
    @Api.Internal
    default void readDemand(boolean waiting) {
    }

    /**
     * Router that may contain routings of different types (HTTP, WebSocket, grpc).
     *
     * @return the router
     */
    Router router();

    /**
     * Proxy protocol header data.
     *
     * @return protocol header data if proxy protocol is enabled on socket
     * @see ListenerConfig#proxyProtocol()
     */
    default Optional<ProxyProtocolData> proxyProtocolData() {
        return Optional.empty();
    }

    /**
     * Listener SNI context for this connection.
     *
     * @return SNI context, if listener virtual hosts are configured
     */
    @Api.Internal
    default Optional<SniContext> sniContext() {
        return Optional.empty();
    }

    /**
     * The underlying network socket for the connection.
     *
     * @return the socket
     */
    default HelidonSocket serverSocket() {
        throw new UnsupportedOperationException("Not supported");
    }

    /**
     * Request termination of the connection transport during connection teardown.
     * <p>
     * The default implementation delegates to {@code serverSocket().close()}, using the socket wrapper's close
     * semantics. It does not guarantee a raw transport abort or a non-blocking TLS close.
     * <p>
     * Implementations used for timeout recovery must override this method if closing their socket wrapper can
     * wait for the blocked I/O that triggered the timeout. Such overrides should close the underlying transport
     * without waiting for graceful protocol shutdown.
     * <p>
     * Helidon's network implementation attempts to close the underlying socket channel directly, bypassing
     * graceful TLS shutdown to unblock pending reads and writes. It logs and suppresses {@link java.io.IOException}
     * from channel closure. This operation does not guarantee a bounded completion time or completion of connection cleanup.
     */
    @Api.Internal
    default void abortSocket() {
        serverSocket().close();
    }
}
