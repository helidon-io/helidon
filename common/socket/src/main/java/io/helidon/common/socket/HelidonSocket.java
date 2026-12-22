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

package io.helidon.common.socket;

import java.util.NoSuchElementException;
import java.util.function.Supplier;

import io.helidon.common.Api;
import io.helidon.common.buffers.BufferData;

/**
 * Socket abstraction to allow usage of TLS or even non-socket transport.
 */
@Api.Preview
public interface HelidonSocket extends SocketContext, Supplier<byte[]> {
    /**
     * Close the underlying socket.
     */
    void close();

    /**
     * Sets the socket to idle mode. Idle mode expects no bytes coming over the
     * socket but keeps reading exactly one byte in case connection is severed.
     * Idle mode should be used in case of client side connection caching.
     */
    void idle();

    /**
     * Check if socket is connected.
     * @return true if connected
     */
    boolean isConnected();

    /**
     * Read application bytes from the socket.
     * On an accepted connection, the socket read timeout applies to the first read and to reads needed to
     * complete a message. Between messages, the reader can wait for the next message without a read timeout
     * unless a protocol has registered a wait for input using {@link #readDemand(boolean)}.
     * Once a TLS record starts, the read timeout applies to reads needed to complete the record.
     * <p>
     * The default implementation ignores {@code idleWait} and delegates to {@link #get()}.
     *
     * @param idleWait {@code true} when waiting for the next message on an established connection,
     *                 {@code false} for an ordinary read
     * @return the bytes read, or {@code null} at end of stream
     */
    @Api.Internal
    default byte[] readBytes(boolean idleWait) {
        return get();
    }

    /**
     * Tell the socket when a protocol starts or stops waiting for bytes from the peer.
     * For example, an HTTP/2 stream may need more request body data while the connection reader
     * is already waiting for the next frame in {@code readBytes(true)}.
     * Registering the first wait starts the configured read timeout on that pending read.
     * <p>
     * Each call to {@code readDemand(true)} registers one wait. Pair it with one call to
     * {@code readDemand(false)} when the data arrives or the wait is cancelled.
     * While any wait remains, the read timeout also applies to subsequent reads between messages.
     * Releasing the last wait lets the reader wait for the next message without a read timeout.
     * <p>
     * This method does not read any bytes. The default implementation does nothing.
     *
     * @param waiting {@code true} to register one wait, {@code false} to release one wait
     */
    @Api.Internal
    default void readDemand(boolean waiting) {
    }

    /**
     * Write teh buffer to the underlying socket. This method blocks until all bytes are written.
     *
     * @param buffer buffer to write
     */
    void write(BufferData buffer);

    /**
     * Whether a protocol was negotiated by the socket (such as ALPN when using TLS).
     * @return whether a protocol was negotiated
     */
    default boolean protocolNegotiated() {
        return false;
    }

    /**
     * Protocol that was negotiated.
     *
     * @return protocol name
     * @throws java.util.NoSuchElementException in case there is no negotiated protocol
     */
    default String protocol() {
        throw new NoSuchElementException("No protocol negotiated");
    }
}
