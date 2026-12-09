/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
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
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketOption;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.channels.spi.SelectorProvider;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLSession;

import io.helidon.common.buffers.BufferData;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TlsNioSocketTest {

    @Test
    void clientReturnsEndOfInputAfterTlsClosure() throws IOException {
        TlsNioSocket socket = closingClient(new byte[0]);

        assertNull(socket.get());
        assertNull(socket.get());
    }

    @Test
    void clientReturnsFinalApplicationBytesBeforeTlsClosure() throws IOException {
        TlsNioSocket socket = closingClient(new byte[] {1, 2, 3});

        assertArrayEquals(new byte[] {1, 2, 3}, socket.get());
        assertNull(socket.get());
    }

    private static TlsNioSocket closingClient(byte[] applicationBytes) throws IOException {
        SocketChannel channel = mock(SocketChannel.class);
        SSLEngine engine = mock(SSLEngine.class);
        SSLSession session = mock(SSLSession.class);
        when(engine.getUseClientMode()).thenReturn(true);
        when(engine.getSession()).thenReturn(session);
        when(session.getPacketBufferSize()).thenReturn(32);
        when(session.getApplicationBufferSize()).thenReturn(32);
        when(channel.read(any(ByteBuffer.class))).thenAnswer(invocation -> {
            ByteBuffer buffer = invocation.getArgument(0);
            buffer.put((byte) 1);
            return 1;
        });
        when(engine.unwrap(any(ByteBuffer.class), any(ByteBuffer.class))).thenAnswer(invocation -> {
            ByteBuffer input = invocation.getArgument(0);
            ByteBuffer output = invocation.getArgument(1);
            input.get();
            output.put(applicationBytes);
            return new SSLEngineResult(SSLEngineResult.Status.CLOSED,
                                       SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                                       1,
                                       applicationBytes.length);
        });
        when(engine.wrap(any(ByteBuffer.class), any(ByteBuffer.class)))
                .thenReturn(new SSLEngineResult(SSLEngineResult.Status.CLOSED,
                                                SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                                                0,
                                                0));
        return TlsNioSocket.client(channel, engine, "client");
    }

    @Test
    void reportsInitialHandshakeCompletionWithoutApplicationData() throws Exception {
        BlockingSocketChannel channel = new BlockingSocketChannel(new byte[] {0x16});
        SSLEngine engine = mock(SSLEngine.class);
        SSLSession session = mock(SSLSession.class);
        AtomicReference<SSLEngineResult.HandshakeStatus> handshakeStatus =
                new AtomicReference<>(SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING);
        AtomicInteger completions = new AtomicInteger();
        AtomicBoolean callbackOutsideHandshakeLock = new AtomicBoolean();
        AtomicReference<TlsNioSocket> socketReference = new AtomicReference<>();
        AtomicReference<Thread> callbackWriter = new AtomicReference<>();
        CountDownLatch callbackWriteCompleted = new CountDownLatch(1);

        when(engine.getSession()).thenReturn(session);
        when(engine.getHandshakeStatus()).thenAnswer(invocation -> handshakeStatus.get());
        when(session.getPacketBufferSize()).thenReturn(8);
        when(session.getApplicationBufferSize()).thenReturn(8);
        doAnswer(invocation -> {
            handshakeStatus.set(SSLEngineResult.HandshakeStatus.NEED_UNWRAP);
            return null;
        }).when(engine).beginHandshake();
        when(engine.unwrap(any(ByteBuffer.class), any(ByteBuffer.class))).thenAnswer(invocation -> {
            ByteBuffer src = invocation.getArgument(0);
            src.get();
            handshakeStatus.set(SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING);
            return new SSLEngineResult(SSLEngineResult.Status.OK,
                                       SSLEngineResult.HandshakeStatus.FINISHED,
                                       1,
                                       0);
        });
        when(engine.wrap(any(ByteBuffer.class), any(ByteBuffer.class))).thenAnswer(invocation -> {
            ByteBuffer src = invocation.getArgument(0);
            src.get();
            return new SSLEngineResult(SSLEngineResult.Status.OK,
                                       SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                                       1,
                                       0);
        });

        TlsNioSocket socket = TlsNioSocket.server(channel,
                                                  engine,
                                                  "listener",
                                                  "server",
                                                  () -> {
                                                      completions.incrementAndGet();
                                                      callbackWriter.set(Thread.ofPlatform().start(() -> {
                                                          socketReference.get().write(BufferData.create(new byte[] {0x02}));
                                                          callbackWriteCompleted.countDown();
                                                      }));
                                                      try {
                                                          callbackOutsideHandshakeLock.set(
                                                                  callbackWriteCompleted.await(5, TimeUnit.SECONDS));
                                                      } catch (InterruptedException e) {
                                                          Thread.currentThread().interrupt();
                                                      }
                                                  });
        socketReference.set(socket);

        CompletableFuture<Void> firstHandshake = CompletableFuture.runAsync(socket::handshake);
        CompletableFuture<Void> secondHandshake = CompletableFuture.runAsync(socket::handshake);
        CompletableFuture.allOf(firstHandshake, secondHandshake).get(5, TimeUnit.SECONDS);
        callbackWriter.get().join(TimeUnit.SECONDS.toMillis(5));

        assertThat("initial handshake completion callback count", completions.get(), is(1));
        assertThat("initial handshake callback invoked outside the handshake lock",
                   callbackOutsideHandshakeLock.get(),
                   is(true));
    }

    @Test
    void doesNotReportInitialHandshakeCompletionWhenEngineCloses() throws Exception {
        BlockingSocketChannel channel = new BlockingSocketChannel(new byte[] {0x15});
        SSLEngine engine = mock(SSLEngine.class);
        SSLSession session = mock(SSLSession.class);
        AtomicReference<SSLEngineResult.HandshakeStatus> handshakeStatus =
                new AtomicReference<>(SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING);
        AtomicInteger completions = new AtomicInteger();

        when(engine.getSession()).thenReturn(session);
        when(engine.getHandshakeStatus()).thenAnswer(invocation -> handshakeStatus.get());
        when(session.getPacketBufferSize()).thenReturn(8);
        when(session.getApplicationBufferSize()).thenReturn(8);
        doAnswer(invocation -> {
            handshakeStatus.set(SSLEngineResult.HandshakeStatus.NEED_UNWRAP);
            return null;
        }).when(engine).beginHandshake();
        when(engine.unwrap(any(ByteBuffer.class), any(ByteBuffer.class))).thenAnswer(invocation -> {
            ByteBuffer src = invocation.getArgument(0);
            src.get();
            handshakeStatus.set(SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING);
            return new SSLEngineResult(SSLEngineResult.Status.CLOSED,
                                       SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                                       1,
                                       0);
        });

        TlsNioSocket socket = TlsNioSocket.server(channel,
                                                  engine,
                                                  "listener",
                                                  "server",
                                                  completions::incrementAndGet);

        socket.handshake();

        assertThat("initial handshake completion callback count", completions.get(), is(0));
        assertThat("socket connected after the TLS engine closed", socket.isConnected(), is(false));
    }

    @Test
    void reportsWriteHandshakeCompletionBeforeApplicationData() throws Exception {
        BlockingSocketChannel channel = new BlockingSocketChannel(new byte[] {0x16});
        SSLEngine engine = mock(SSLEngine.class);
        SSLSession session = mock(SSLSession.class);
        AtomicReference<SSLEngineResult.HandshakeStatus> handshakeStatus =
                new AtomicReference<>(SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING);
        AtomicInteger completions = new AtomicInteger();
        AtomicBoolean callbackOutsideHandshakeLock = new AtomicBoolean();
        AtomicReference<TlsNioSocket> socketReference = new AtomicReference<>();
        AtomicReference<Thread> callbackWriter = new AtomicReference<>();
        CountDownLatch callbackWriteCompleted = new CountDownLatch(1);

        when(engine.getSession()).thenReturn(session);
        when(engine.getHandshakeStatus()).thenAnswer(invocation -> handshakeStatus.get());
        when(session.getPacketBufferSize()).thenReturn(8);
        when(session.getApplicationBufferSize()).thenReturn(8);
        doAnswer(invocation -> {
            handshakeStatus.set(SSLEngineResult.HandshakeStatus.NEED_UNWRAP);
            return null;
        }).when(engine).beginHandshake();
        when(engine.unwrap(any(ByteBuffer.class), any(ByteBuffer.class))).thenAnswer(invocation -> {
            ByteBuffer src = invocation.getArgument(0);
            src.get();
            handshakeStatus.set(SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING);
            return new SSLEngineResult(SSLEngineResult.Status.OK,
                                       SSLEngineResult.HandshakeStatus.FINISHED,
                                       1,
                                       0);
        });
        when(engine.wrap(any(ByteBuffer.class), any(ByteBuffer.class))).thenAnswer(invocation -> {
            assertThat("callback count before application data write", completions.get(), is(1));
            ByteBuffer src = invocation.getArgument(0);
            src.get();
            return new SSLEngineResult(SSLEngineResult.Status.OK,
                                       SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                                       1,
                                       0);
        });

        TlsNioSocket socket = TlsNioSocket.server(channel,
                                                  engine,
                                                  "listener",
                                                  "server",
                                                  () -> {
                                                      completions.incrementAndGet();
                                                      callbackWriter.set(Thread.ofPlatform().start(() -> {
                                                          socketReference.get().write(BufferData.create(new byte[] {0x02}));
                                                          callbackWriteCompleted.countDown();
                                                      }));
                                                      try {
                                                          callbackOutsideHandshakeLock.set(
                                                                  callbackWriteCompleted.await(5, TimeUnit.SECONDS));
                                                      } catch (InterruptedException e) {
                                                          Thread.currentThread().interrupt();
                                                      }
                                                  });
        socketReference.set(socket);

        socket.write(BufferData.create(new byte[] {0x01}));
        callbackWriter.get().join(TimeUnit.SECONDS.toMillis(5));

        assertThat("initial handshake completion callback count", completions.get(), is(1));
        assertThat("initial handshake callback invoked outside the handshake lock",
                   callbackOutsideHandshakeLock.get(),
                   is(true));
    }

    @Test
    void reportsReadHandshakeCompletionBeforeApplicationDataAndIsolatesCallbackFailure() throws Exception {
        BlockingSocketChannel channel = new BlockingSocketChannel(new byte[] {0x16, 0x16, 0x41});
        SSLEngine engine = mock(SSLEngine.class);
        SSLSession session = mock(SSLSession.class);
        AtomicInteger unwraps = new AtomicInteger();
        AtomicInteger completions = new AtomicInteger();

        when(engine.getSession()).thenReturn(session);
        when(session.getPacketBufferSize()).thenReturn(8);
        when(session.getApplicationBufferSize()).thenReturn(8);
        when(engine.unwrap(any(ByteBuffer.class), any(ByteBuffer.class))).thenAnswer(invocation -> {
            ByteBuffer src = invocation.getArgument(0);
            ByteBuffer dst = invocation.getArgument(1);
            int unwrap = unwraps.getAndIncrement();
            src.get();
            if (unwrap == 0) {
                return new SSLEngineResult(SSLEngineResult.Status.OK,
                                           SSLEngineResult.HandshakeStatus.NEED_UNWRAP,
                                           1,
                                           0);
            }
            if (unwrap == 1) {
                return new SSLEngineResult(SSLEngineResult.Status.OK,
                                           SSLEngineResult.HandshakeStatus.FINISHED,
                                           1,
                                           0);
            }
            assertThat("callback count before application data read", completions.get(), is(1));
            dst.put((byte) 0x41);
            return new SSLEngineResult(SSLEngineResult.Status.OK,
                                       SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                                       1,
                                       1);
        });

        TlsNioSocket socket = TlsNioSocket.server(channel,
                                                  engine,
                                                  "listener",
                                                  "server",
                                                  () -> {
                                                      completions.incrementAndGet();
                                                      throw new IllegalStateException("test callback failure");
                                                  });

        assertThat("application data", socket.get(), is(new byte[] {0x41}));
        assertThat("initial handshake completion callback count", completions.get(), is(1));
    }

    @Test
    void emptyWriteDoesNotStartHandshake() throws Exception {
        BlockingSocketChannel channel = new BlockingSocketChannel();
        SSLEngine engine = mock(SSLEngine.class);
        SSLSession session = mock(SSLSession.class);

        when(engine.getSession()).thenReturn(session);
        when(session.getPacketBufferSize()).thenReturn(8);
        when(session.getApplicationBufferSize()).thenReturn(8);

        TlsNioSocket socket = TlsNioSocket.server(channel,
                                                  engine,
                                                  "listener",
                                                  "server");

        socket.write(BufferData.empty());

        verify(engine, never()).beginHandshake();
        verify(engine, never()).getHandshakeStatus();
    }

    @Test
    void closeDoesNotRaceWithInFlightTlsWrite() throws Exception {
        BlockingSocketChannel channel = new BlockingSocketChannel();
        SSLEngine engine = mock(SSLEngine.class);
        SSLSession session = mock(SSLSession.class);
        AtomicBoolean closing = new AtomicBoolean(false);
        AtomicBoolean closeOverflowTriggered = new AtomicBoolean(false);
        CountDownLatch closeWrapStarted = new CountDownLatch(1);

        when(engine.getSession()).thenReturn(session);
        when(engine.getHandshakeStatus()).thenReturn(SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING);
        when(session.getPacketBufferSize()).thenReturn(1);
        when(session.getApplicationBufferSize()).thenReturn(1);
        when(engine.wrap(any(ByteBuffer.class), any(ByteBuffer.class))).thenAnswer(invocation -> {
            ByteBuffer src = invocation.getArgument(0);
            ByteBuffer dst = invocation.getArgument(1);

            if (!closing.get()) {
                int consumed = Math.min(1, src.remaining());
                for (int i = 0; i < consumed; i++) {
                    src.get();
                    dst.put((byte) 0x5A);
                }
                return new SSLEngineResult(SSLEngineResult.Status.OK,
                                           SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                                           consumed,
                                           consumed);
            }

            closeWrapStarted.countDown();
            if (closeOverflowTriggered.compareAndSet(false, true)) {
                return new SSLEngineResult(SSLEngineResult.Status.BUFFER_OVERFLOW,
                                           SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                                           0,
                                           0);
            }

            return new SSLEngineResult(SSLEngineResult.Status.CLOSED,
                                       SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                                       0,
                                       0);
        });
        doAnswer(invocation -> {
            closing.set(true);
            return null;
        }).when(engine).closeOutbound();

        TlsNioSocket socket = TlsNioSocket.server(channel, engine, "listener", "server");
        AtomicReference<Throwable> writeFailure = new AtomicReference<>();
        AtomicReference<Throwable> closeFailure = new AtomicReference<>();

        Thread writeThread = new Thread(() -> {
            try {
                socket.write(BufferData.create(new byte[] {1}));
            } catch (Throwable t) {
                writeFailure.set(t);
            }
        }, "tls-write-thread");

        Thread closeThread = new Thread(() -> {
            try {
                socket.close();
            } catch (Throwable t) {
                closeFailure.set(t);
            }
        }, "tls-close-thread");

        writeThread.start();
        assertTrue(channel.awaitWriteStarted(), "Timed out waiting for the TLS write to reach SocketChannel.write");

        closeThread.start();
        assertFalse(closeWrapStarted.await(200, TimeUnit.MILLISECONDS),
                    "TLS close should not reach wrapAndSend while a write is still in flight");

        channel.allowWriteToFinish();

        writeThread.join(5_000);
        closeThread.join(5_000);

        assertTrue(closeWrapStarted.await(5, TimeUnit.SECONDS), "Close should proceed once the write finishes");
        assertNull(writeFailure.get(), "TLS write must not fail when close races with it");
        assertNull(closeFailure.get(), "TLS close must not fail when a write is in flight");
    }

    @Test
    void handshakePreservesApplicationBytes() throws Exception {
        BlockingSocketChannel channel = new BlockingSocketChannel(new byte[] {0x16});
        SSLEngine engine = mock(SSLEngine.class);
        SSLSession session = mock(SSLSession.class);
        AtomicReference<SSLEngineResult.HandshakeStatus> handshakeStatus =
                new AtomicReference<>(SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING);

        when(engine.getSession()).thenReturn(session);
        when(engine.getHandshakeStatus()).thenAnswer(invocation -> handshakeStatus.get());
        when(session.getPacketBufferSize()).thenReturn(8);
        when(session.getApplicationBufferSize()).thenReturn(8);
        doAnswer(invocation -> {
            handshakeStatus.set(SSLEngineResult.HandshakeStatus.NEED_UNWRAP);
            return null;
        }).when(engine).beginHandshake();
        when(engine.unwrap(any(ByteBuffer.class), any(ByteBuffer.class))).thenAnswer(invocation -> {
            ByteBuffer src = invocation.getArgument(0);
            ByteBuffer dst = invocation.getArgument(1);
            int consumed = src.hasRemaining() ? 1 : 0;
            if (consumed > 0) {
                src.get();
            }
            dst.put((byte) 'S');
            handshakeStatus.set(SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING);
            return new SSLEngineResult(SSLEngineResult.Status.OK,
                                       SSLEngineResult.HandshakeStatus.FINISHED,
                                       consumed,
                                       1);
        });

        TlsNioSocket socket = TlsNioSocket.client(channel, engine, "client");

        socket.handshake();

        assertArrayEquals(new byte[] {'S'}, socket.get());
    }

    @Test
    void replayedNetworkDataUsesPacketSizedChunks() throws Exception {
        BlockingSocketChannel channel = new BlockingSocketChannel();
        SSLEngine engine = mock(SSLEngine.class);
        SSLSession session = mock(SSLSession.class);
        ByteBuffer replay = ByteBuffer.wrap(new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10});
        AtomicInteger consumed = new AtomicInteger();

        when(engine.getSession()).thenReturn(session);
        when(engine.getHandshakeStatus()).thenReturn(SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING);
        when(session.getPacketBufferSize()).thenReturn(4);
        when(session.getApplicationBufferSize()).thenReturn(8);
        when(engine.unwrap(any(ByteBuffer.class), any(ByteBuffer.class))).thenAnswer(invocation -> {
            ByteBuffer src = invocation.getArgument(0);
            ByteBuffer dst = invocation.getArgument(1);
            int available = src.remaining();
            assertTrue(available <= 4, "Replay should not expand the retained peer network buffer");

            src.position(src.limit());
            int totalConsumed = consumed.addAndGet(available);
            if (totalConsumed < 10) {
                return new SSLEngineResult(SSLEngineResult.Status.BUFFER_UNDERFLOW,
                                           SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                                           available,
                                           0);
            }

            dst.put((byte) 'R');
            return new SSLEngineResult(SSLEngineResult.Status.OK,
                                       SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                                       available,
                                       1);
        });

        TlsNioSocket socket = TlsNioSocket.server(channel, engine, "listener", "server", replay);

        assertArrayEquals(new byte[] {'R'}, socket.get());
        assertEquals(10, consumed.get());
    }

    @Test
    void idleDetectsBufferedTlsClose() throws Exception {
        BlockingSocketChannel channel = new BlockingSocketChannel(new byte[] {0x17, 0x15});
        SSLEngine engine = mock(SSLEngine.class);
        SSLSession session = mock(SSLSession.class);
        AtomicBoolean responseReturned = new AtomicBoolean();

        when(engine.getSession()).thenReturn(session);
        when(engine.getHandshakeStatus()).thenReturn(SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING);
        when(session.getPacketBufferSize()).thenReturn(8);
        when(session.getApplicationBufferSize()).thenReturn(8);
        when(engine.unwrap(any(ByteBuffer.class), any(ByteBuffer.class))).thenAnswer(invocation -> {
            ByteBuffer src = invocation.getArgument(0);
            ByteBuffer dst = invocation.getArgument(1);

            if (responseReturned.compareAndSet(false, true)) {
                src.get();
                dst.put((byte) 'R');
                return new SSLEngineResult(SSLEngineResult.Status.OK,
                                           SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                                           1,
                                           1);
            }

            src.get();
            return new SSLEngineResult(SSLEngineResult.Status.CLOSED,
                                       SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                                       1,
                                       0);
        });

        TlsNioSocket socket = TlsNioSocket.client(channel, engine, "client");

        assertArrayEquals(new byte[] {'R'}, socket.get());
        socket.idle();

        assertFalse(socket.isConnected());
        assertTrue(channel.blockingModeRestored());
    }

    @Test
    void idleDiscardsPartialTlsRecord() throws Exception {
        BlockingSocketChannel channel = new BlockingSocketChannel(new byte[] {0x15});
        SSLEngine engine = mock(SSLEngine.class);
        SSLSession session = mock(SSLSession.class);

        when(engine.getSession()).thenReturn(session);
        when(engine.getHandshakeStatus()).thenReturn(SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING);
        when(session.getPacketBufferSize()).thenReturn(8);
        when(session.getApplicationBufferSize()).thenReturn(8);
        when(engine.unwrap(any(ByteBuffer.class), any(ByteBuffer.class)))
                .thenReturn(new SSLEngineResult(SSLEngineResult.Status.BUFFER_UNDERFLOW,
                                                SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                                                0,
                                                0));

        TlsNioSocket socket = TlsNioSocket.client(channel, engine, "client");
        socket.idle();

        assertFalse(socket.isConnected());
        assertTrue(channel.blockingModeRestored());
    }

    private static final class BlockingSocketChannel extends SocketChannel {
        private final CountDownLatch writeStarted = new CountDownLatch(1);
        private final CountDownLatch allowWriteToFinish = new CountDownLatch(1);
        private final byte[] readableBytes;
        private int readPosition;
        private boolean blockingModeRestored = true;

        private BlockingSocketChannel() {
            this(null);
        }

        private BlockingSocketChannel(byte[] readableBytes) {
            super(SelectorProvider.provider());
            this.readableBytes = readableBytes;
        }

        boolean awaitWriteStarted() throws InterruptedException {
            return writeStarted.await(5, TimeUnit.SECONDS);
        }

        void allowWriteToFinish() {
            allowWriteToFinish.countDown();
        }

        boolean blockingModeRestored() {
            return blockingModeRestored;
        }

        @Override
        public int write(ByteBuffer src) {
            int position = src.position();
            int bytesToWrite = src.remaining();
            writeStarted.countDown();
            try {
                if (!allowWriteToFinish.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release blocked write");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting to finish write", e);
            }
            src.position(position + bytesToWrite);
            return bytesToWrite;
        }

        @Override
        public long write(ByteBuffer[] srcs, int offset, int length) {
            long totalWritten = 0;
            for (int i = offset; i < offset + length; i++) {
                if (!srcs[i].hasRemaining()) {
                    continue;
                }
                totalWritten += write(srcs[i]);
                break;
            }
            return totalWritten;
        }

        @Override
        public int read(ByteBuffer dst) {
            if (readableBytes == null) {
                throw new UnsupportedOperationException();
            }
            if (readPosition == readableBytes.length) {
                return -1;
            }
            int length = Math.min(dst.remaining(), readableBytes.length - readPosition);
            dst.put(readableBytes, readPosition, length);
            readPosition += length;
            return length;
        }

        @Override
        public long read(ByteBuffer[] dsts, int offset, int length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public SocketChannel bind(SocketAddress local) {
            return this;
        }

        @Override
        public <T> SocketChannel setOption(SocketOption<T> name, T value) {
            return this;
        }

        @Override
        public <T> T getOption(SocketOption<T> name) {
            return null;
        }

        @Override
        public Set<SocketOption<?>> supportedOptions() {
            return Collections.emptySet();
        }

        @Override
        public SocketChannel shutdownInput() {
            return this;
        }

        @Override
        public SocketChannel shutdownOutput() {
            return this;
        }

        @Override
        public Socket socket() {
            return null;
        }

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public boolean isConnectionPending() {
            return false;
        }

        @Override
        public boolean connect(SocketAddress remote) {
            return true;
        }

        @Override
        public boolean finishConnect() {
            return true;
        }

        @Override
        public SocketAddress getRemoteAddress() {
            return null;
        }

        @Override
        public SocketAddress getLocalAddress() {
            return null;
        }

        @Override
        protected void implCloseSelectableChannel() throws IOException {
        }

        @Override
        protected void implConfigureBlocking(boolean block) throws IOException {
            blockingModeRestored = block;
        }
    }
}
