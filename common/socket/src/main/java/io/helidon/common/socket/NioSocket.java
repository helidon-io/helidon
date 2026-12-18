/*
 * Copyright (c) 2025, 2026 Oracle and/or its affiliates.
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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.Objects;

import io.helidon.common.Api;
import io.helidon.common.buffers.BufferData;

/**
 * Plain socket based on NIO {@link java.nio.channels.SocketChannel}.
 * This socket uses ByteBuffer for reading and writing.
 */
@Api.Internal
public sealed class NioSocket implements HelidonSocket permits TlsNioSocket {
    private static final int BUFFER_LENGTH = 8 * 1024;

    private final ByteBuffer readBuffer = ByteBuffer.allocate(BUFFER_LENGTH);
    private final ByteBuffer writeBuffer = ByteBuffer.allocate(BUFFER_LENGTH);

    private final SocketChannel delegate;
    private final String childSocketId;
    private final String socketId;
    private SocketReadTimeout readTimeout;

    /**
     * Plain socket.
     *
     * @param delegate      delegate socket
     * @param childSocketId channel id
     * @param socketId      server channel id
     */
    protected NioSocket(SocketChannel delegate, String childSocketId, String socketId) {
        this.delegate = delegate;
        this.childSocketId = childSocketId;
        this.socketId = socketId;
    }

    /**
     * Create a new server socket.
     *
     * @param delegate        underlying socket
     * @param channelId       channel id
     * @param serverChannelId server channel id
     * @return a new plain socket
     */
    public static NioSocket server(SocketChannel delegate, String channelId, String serverChannelId) {
        return new NioSocket(delegate, channelId, serverChannelId);
    }

    /**
     * Create a new client socket.
     *
     * @param delegate  underlying socket
     * @param channelId channel id
     * @return a new plain socket
     */
    public static NioSocket client(SocketChannel delegate, String channelId) {
        return new NioSocket(delegate, channelId, "client");
    }

    /**
     * Create a readable view of a blocking socket channel with a timeout for each read.
     * Closing the view between reads releases its timer and leaves the underlying channel open.
     * Closing it during a read closes the underlying channel and the read throws
     * {@link java.nio.channels.AsynchronousCloseException}. A read timeout also closes the underlying channel.
     *
     * @param channel accepted channel
     * @param timeout timeout for each blocking read, or zero to wait indefinitely
     * @return readable view of the channel
     */
    public static ReadableByteChannel readableChannel(SocketChannel channel, Duration timeout) {
        return new SocketReadTimeout(channel, timeout);
    }

    /**
     * Configure the timeout for blocking reads. Configure this before using the socket.
     * A zero duration disables the timeout.
     * If a blocking read times out, the channel is closed.
     *
     * @param timeout read timeout
     */
    public void readTimeout(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout");
        var replacement = timeout.isZero() ? null : new SocketReadTimeout(delegate, timeout);
        if (readTimeout != null) {
            readTimeout.release();
        }
        readTimeout = replacement;
    }

    @Override
    public void readDemand(boolean waiting) {
        if (readTimeout != null) {
            readTimeout.readDemand(waiting);
        }
    }

    @Override
    public PeerInfo remotePeer() {
        return PeerInfoImpl.createRemote(this);
    }

    @Override
    public PeerInfo localPeer() {
        return PeerInfoImpl.createLocal(this);
    }

    @Override
    public boolean isSecure() {
        return false;
    }

    @Override
    public String socketId() {
        return socketId;
    }

    @Override
    public String childSocketId() {
        return childSocketId;
    }

    @Override
    public void close() {
        if (readTimeout != null) {
            readTimeout.release();
        }
        if (!delegate.isOpen()) {
            return;
        }
        try {
            // if close() is called without shutdownOutput(), the remote sometimes does not receive last bytes sent
            delegate.shutdownOutput();
            delegate.shutdownInput();
            delegate.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void idle() {
    }

    @Override
    public boolean isConnected() {
        return delegate.isOpen();
    }

    @Override
    public void write(BufferData buffer) {
        try {
            while (!buffer.consumed()) {
                writeBuffer.clear();
                buffer.writeTo(writeBuffer, buffer.available());
                writeBuffer.flip();
                // SocketChannel.write may complete partially, so we must drain the staged bytes before
                // advancing the source buffer again.
                while (writeBuffer.hasRemaining()) {
                    delegate.write(writeBuffer);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public byte[] get() {
        return readBytes(false);
    }

    @Override
    public byte[] readBytes(boolean idleWait) {
        try {
            int r = read(readBuffer, idleWait);
            readBuffer.flip();
            if (r == -1) {
                return null; // end of data
            }
            if (r == 0) {
                throw new IllegalStateException("Read 0 bytes, this should never happen with blocking socket");
            }
            byte[] result = new byte[r];
            readBuffer.get(result);
            return result;
        } finally {
            readBuffer.clear();
        }
    }

    /**
     * Write to the underlying socket/channel from the provided buffer.
     * The buffer is not flipped.
     *
     * @param buffer buffer to write
     * @return number of bytes written
     */
    protected int write(ByteBuffer buffer) {
        try {
            return delegate.write(buffer);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Read from the underlying socket/channel into the provided buffer.
     * The buffer is not flipped.
     *
     * @param buffer buffer to read to
     * @return number of bytes read
     */
    protected int read(ByteBuffer buffer) {
        return read(buffer, false);
    }

    int read(ByteBuffer buffer, boolean idleWait) {
        try {
            return readTimeout == null ? delegate.read(buffer) : readTimeout.read(buffer, idleWait);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Read from the underlying socket/channel in non-blocking mode.
     * The original blocking mode is restored before this method returns.
     *
     * @param buffer buffer to read to
     * @return number of bytes read
     * @throws IOException in case of an I/O error
     */
    protected int readNonBlocking(ByteBuffer buffer) throws IOException {
        boolean blocking = delegate.isBlocking();
        try {
            delegate.configureBlocking(false);
            return delegate.read(buffer);
        } finally {
            if (delegate.isOpen()) {
                delegate.configureBlocking(blocking);
            }
        }
    }

    SocketAddress localSocketAddress() {
        try {
            return delegate.getLocalAddress();
        } catch (IOException e) {
            return null;
        }
    }

    SocketAddress remoteSocketAddress() {
        try {
            return delegate.getRemoteAddress();
        } catch (IOException e) {
            return null;
        }
    }

    String localHost() {
        SocketAddress localSocketAddress = localSocketAddress();
        if (localSocketAddress instanceof InetSocketAddress inet) {
            return inet.getHostString();
        }
        if (localSocketAddress instanceof UnixDomainSocketAddress unix) {
            return unix.getPath().toString();
        }
        throw new IllegalStateException("Local host is not a supported socket address. Address: "
                                                + localSocketAddress.getClass().getName());
    }

    String remoteHost() {
        SocketAddress remoteSocketAddress = remoteSocketAddress();
        if (remoteSocketAddress instanceof InetSocketAddress inet) {
            return inet.getHostString();
        }
        if (remoteSocketAddress instanceof UnixDomainSocketAddress unix) {
            return unix.getPath().toString();
        }
        throw new IllegalStateException("Remote host is not a supported socket address. Address: "
                                                + remoteSocketAddress.getClass().getName());
    }

    int localPort() {
        SocketAddress localSocketAddress = localSocketAddress();
        if (localSocketAddress instanceof InetSocketAddress inet) {
            return inet.getPort();
        }
        if (localSocketAddress instanceof UnixDomainSocketAddress) {
            return -1;
        }
        throw new IllegalStateException("Local host is not an a supported socket address. Address: "
                                                + localSocketAddress.getClass().getName());
    }

    int remotePort() {
        SocketAddress remoteSocketAddress = remoteSocketAddress();
        if (remoteSocketAddress instanceof InetSocketAddress inet) {
            return inet.getPort();
        }
        if (remoteSocketAddress instanceof UnixDomainSocketAddress) {
            return -1;
        }
        throw new IllegalStateException("Remote host is not an a supported socket address. Address: "
                                                + remoteSocketAddress.getClass().getName());
    }
}
