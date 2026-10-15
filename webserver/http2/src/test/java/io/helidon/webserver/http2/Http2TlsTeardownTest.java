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

package io.helidon.webserver.http2;

import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLEngine;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.configurable.Resource;
import io.helidon.common.pki.Keys;
import io.helidon.common.socket.TlsNioSocket;
import io.helidon.common.tls.Tls;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ListenerConfig;
import io.helidon.webserver.ListenerContext;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Timeout(30)
class Http2TlsTeardownTest {
    // GOAWAY with last stream 1 and PROTOCOL_ERROR.
    private static final byte[] ERROR_GO_AWAY = {0, 0, 8, 7, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 1};

    @ParameterizedTest
    @ValueSource(strings = {"TLSv1.2", "TLSv1.3"})
    void successfulGoAwayPreservesTlsCloseNotify(String protocol) throws Exception {
        try (TlsPair pair = TlsPair.create(protocol)) {
            ConnectionContext ctx = connectionContext(Duration.ofDays(1));
            doAnswer(_ -> {
                pair.abort();
                return null;
            }).when(ctx).abortSocket();
            Http2GoAwayTimeout timeout = new Http2GoAwayTimeout(ctx);
            try {
                pair.server.write(BufferData.create(ERROR_GO_AWAY));
            } finally {
                timeout.complete();
            }

            assertThat(pair.client.get(), is(ERROR_GO_AWAY));
            assertThat(pair.clientEngine.isInboundDone(), is(false));
            pair.server.close();
            pair.client.get();
            assertThat(pair.clientEngine.isInboundDone(), is(true));
            verify(ctx, never()).abortSocket();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"TLSv1.2", "TLSv1.3"})
    void zeroGraceAbortsBlockedTlsGoAway(String protocol) throws Exception {
        CountDownLatch writeEntered = new CountDownLatch(1);
        CountDownLatch aborted = new CountDownLatch(1);
        AtomicInteger aborts = new AtomicInteger();
        AtomicReference<Throwable> writeFailure = new AtomicReference<>();

        try (TlsPair pair = TlsPair.create(protocol, true)) {
            // Handshake has completed. Block only after TLS has wrapped the GOAWAY and reached
            // its channel write while holding the normal TLS write lock.
            doAnswer(invocation -> {
                writeEntered.countDown();
                awaitUninterruptibly(aborted);
                return pair.serverChannel.write(invocation.<ByteBuffer>getArgument(0));
            }).when(pair.serverTransport).write(any(ByteBuffer.class));
            ConnectionContext ctx = connectionContext(Duration.ZERO);
            doAnswer(_ -> {
                pair.abort();
                aborts.incrementAndGet();
                aborted.countDown();
                return null;
            }).when(ctx).abortSocket();
            Thread writer = Thread.ofPlatform().start(() -> {
                try {
                    pair.server.write(BufferData.create(ERROR_GO_AWAY));
                } catch (Throwable t) {
                    writeFailure.set(t);
                }
            });
            try {
                await(writeEntered);
                Http2GoAwayTimeout timeout = new Http2GoAwayTimeout(ctx);
                try {
                    join(writer);
                } finally {
                    timeout.complete();
                }

                assertThat(aborts.get(), is(1));
                assertThat(pair.serverChannel.isOpen(), is(false));
                assertThat(writeFailure.get(), instanceOf(UncheckedIOException.class));
                assertThat(writeFailure.get().getCause(), instanceOf(ClosedChannelException.class));
                verify(ctx).abortSocket();
                pair.client.get();
                assertThat(pair.clientEngine.isInboundDone(), is(false));
            } finally {
                pair.abort();
                aborted.countDown();
                join(writer);
            }
        }
    }

    private static ConnectionContext connectionContext(Duration gracePeriod) {
        ConnectionContext ctx = mock(ConnectionContext.class);
        ListenerConfig listenerConfig = ListenerConfig.builder().shutdownGracePeriod(gracePeriod).build();
        ListenerContext listenerContext = Http2TestFixtures.listenerContext(listenerConfig);
        when(ctx.listenerContext()).thenReturn(listenerContext);
        return ctx;
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertThat(latch.await(10, TimeUnit.SECONDS), is(true));
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try {
            while (true) {
                try {
                    assertThat(latch.await(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS), is(true));
                    return;
                } catch (InterruptedException _) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void join(Thread thread) throws InterruptedException {
        thread.join(TimeUnit.SECONDS.toMillis(10));
        assertThat(thread.isAlive(), is(false));
    }

    private static final class TlsPair implements AutoCloseable {
        private final SocketChannel serverChannel;
        private final SocketChannel clientChannel;
        private final SocketChannel serverTransport;
        private final TlsNioSocket server;
        private final TlsNioSocket client;
        private final SSLEngine clientEngine;

        private TlsPair(SocketChannel serverChannel,
                        SocketChannel clientChannel,
                        SocketChannel serverTransport,
                        TlsNioSocket server,
                        TlsNioSocket client,
                        SSLEngine clientEngine) {
            this.serverChannel = serverChannel;
            this.clientChannel = clientChannel;
            this.serverTransport = serverTransport;
            this.server = server;
            this.client = client;
            this.clientEngine = clientEngine;
        }

        static TlsPair create(String protocol) throws Exception {
            return create(protocol, false);
        }

        static TlsPair create(String protocol, boolean interceptWrites) throws Exception {
            Keys keys = Keys.builder()
                    .keystore(store -> store.passphrase("password").keystore(Resource.create("server.p12")))
                    .build();
            Tls serverTls = Tls.builder().privateKey(keys).privateKeyCertChain(keys).build();
            SSLEngine serverEngine = serverTls.sslContext().createSSLEngine();
            serverEngine.setEnabledProtocols(new String[] {protocol});
            SSLEngine clientEngine = Tls.builder().trustAll(true).build().sslContext().createSSLEngine();
            clientEngine.setEnabledProtocols(new String[] {protocol});

            try (ServerSocketChannel listener = ServerSocketChannel.open()) {
                listener.bind(new InetSocketAddress("127.0.0.1", 0));
                SocketChannel clientChannel = SocketChannel.open(listener.getLocalAddress());
                SocketChannel serverChannel = listener.accept();
                SocketChannel serverTransport = interceptWrites
                        ? mock(SocketChannel.class, delegatesTo(serverChannel))
                        : serverChannel;
                TlsPair pair = new TlsPair(serverChannel,
                                           clientChannel,
                                           serverTransport,
                                           TlsNioSocket.server(serverTransport, serverEngine, "server", "listener"),
                                           TlsNioSocket.client(clientChannel, clientEngine, "client"),
                                           clientEngine);
                AtomicReference<Throwable> failure = new AtomicReference<>();
                Thread handshake = Thread.ofPlatform().start(() -> {
                    try {
                        pair.server.handshake();
                    } catch (Throwable t) {
                        failure.set(t);
                        pair.abort();
                    }
                });
                try {
                    pair.client.handshake();
                    join(handshake);
                    assertThat(failure.get(), nullValue());
                    return pair;
                } catch (Throwable t) {
                    pair.close();
                    join(handshake);
                    throw t;
                }
            }
        }

        void abort() {
            try {
                serverChannel.close();
            } catch (Exception e) {
                throw new IllegalStateException("Failed to abort server channel", e);
            }
        }

        @Override
        public void close() throws Exception {
            try {
                serverChannel.close();
            } finally {
                clientChannel.close();
            }
        }
    }
}
