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

import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SocketChannel;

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
        int expected = buffer.available();
        if (expected == 0) {
            return;
        }
        if (expected > writeBuffer.capacity()) {
            ByteBuffer[] readOnlyBuffers = buffer.readOnlyBuffers();
            if (readOnlyBuffers != null && totalRemaining(readOnlyBuffers) == expected) {
                writeGathering(buffer, readOnlyBuffers, expected);
                return;
            }
        }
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

    private void writeGathering(BufferData buffer, ByteBuffer[] buffers, int expected) {
        int written = 0;
        try {
            while (written < expected) {
                long now = delegate.write(buffers, 0, buffers.length);
                if (now < 0) {
                    throw new IOException("Negative write count: " + now);
                }
                if (now == 0) {
                    if (buffers.length == 0 || allConsumed(buffers)) {
                        break;
                    }
                    continue;
                }
                written += (int) now;
            }
            if (written < expected) {
                throw new IOException("Unable to write response data");
            }
        } catch (IOException e) {
            if (written > 0) {
                buffer.skip(written);
            }
            throw new UncheckedIOException(e);
        }
        buffer.skip(written);
    }

    private static long totalRemaining(ByteBuffer[] buffers) {
        long remaining = 0;
        for (ByteBuffer buffer : buffers) {
            remaining += buffer.remaining();
        }
        return remaining;
    }

    private static boolean allConsumed(ByteBuffer[] buffers) {
        for (ByteBuffer buffer : buffers) {
            if (buffer.hasRemaining()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether this socket can transfer file content directly to the underlying channel.
     *
     * @return whether direct file transfer is supported
     */
    @Api.Internal
    public boolean supportsFileTransfer() {
        return true;
    }

    /**
     * Transfer bytes from a file channel to the underlying socket channel.
     * Implementations may use zero-copy or a bounded fallback buffer.
     *
     * @param source   source file channel
     * @param position file position to start at
     * @param length   number of bytes to transfer
     * @throws IOException in case of I/O failure or premature end of file
     */
    @Api.Internal
    public void write(FileChannel source, long position, long length) throws IOException {
        long offset = position;
        long remaining = length;
        while (remaining > 0) {
            long transferred = source.transferTo(offset, remaining, delegate);
            if (transferred > 0) {
                offset += transferred;
                remaining -= transferred;
                continue;
            }
            transferFallback(source, offset, remaining);
            return;
        }
    }

    private void transferFallback(FileChannel source, long position, long length) throws IOException {
        long offset = position;
        long remaining = length;
        while (remaining > 0) {
            writeBuffer.clear();
            if (remaining < writeBuffer.capacity()) {
                writeBuffer.limit((int) remaining);
            }
            int read = source.read(writeBuffer, offset);
            if (read < 0) {
                throw new EOFException("Source ended before the requested transfer length");
            }
            if (read == 0) {
                continue;
            }
            writeBuffer.flip();
            while (writeBuffer.hasRemaining()) {
                delegate.write(writeBuffer);
            }
            offset += read;
            remaining -= read;
        }
    }

    @Override
    public byte[] get() {
        try {
            int r = delegate.read(readBuffer);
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
        } catch (IOException e) {
            throw new UncheckedIOException(e);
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
        try {
            return delegate.read(buffer);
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
