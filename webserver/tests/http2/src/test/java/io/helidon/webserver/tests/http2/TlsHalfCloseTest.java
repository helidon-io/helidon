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

package io.helidon.webserver.tests.http2;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.configurable.Resource;
import io.helidon.common.pki.Keys;
import io.helidon.common.socket.TlsNioSocket;
import io.helidon.common.tls.Tls;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.nullValue;


@Timeout(20)
class TlsHalfCloseTest {
    private static final byte[] TERMINAL_DATA = {0, 0, 3, 0, 1, 0, 0, 0, 1, 'e', 'n', 'd'};

    @Test
    void peerTls13HalfClosePreservesPendingResponse() throws Exception {
        try (TlsPair pair = TlsPair.create("TLSv1.3")) {
            pair.clientEngine.closeOutbound();
            ByteBuffer closeNotify = ByteBuffer.allocate(pair.clientEngine.getSession().getPacketBufferSize());
            SSLEngineResult result = pair.clientEngine.wrap(ByteBuffer.allocate(0), closeNotify);
            assertThat("client closes its TLS write side", result.getStatus(), is(SSLEngineResult.Status.CLOSED));
            assertThat("client produced close_notify", result.bytesProduced() > 0, is(true));
            closeNotify.flip();
            while (closeNotify.hasRemaining()) {
                pair.clientChannel.write(closeNotify);
            }

            assertThat("client closed its write side", pair.server.get(), nullValue());
            assertThat("subsequent read stays at EOF", pair.server.get(), nullValue());
            assertThat("half-closed socket cannot be reused", pair.server.isConnected(), is(false));
            pair.server.write(BufferData.create(TERMINAL_DATA));

            assertThat("response survives the client's TLS half-close", pair.client.get(), is(TERMINAL_DATA));
            assertThat("server write side remains open until the response is sent",
                       pair.clientEngine.isInboundDone(), is(false));
            pair.server.close();
            pair.client.get();
            assertThat("server closes TLS after sending the response", pair.clientEngine.isInboundDone(), is(true));
        }
    }

    private static void join(Thread thread) throws InterruptedException {
        thread.join(TimeUnit.SECONDS.toMillis(5));
        assertThat("owned thread terminated", thread.isAlive(), is(false));
    }

    private static final class TlsPair implements AutoCloseable {
        private final SocketChannel serverChannel;
        private final SocketChannel clientChannel;
        private final TlsNioSocket server;
        private final TlsNioSocket client;
        private final SSLEngine clientEngine;

        private TlsPair(SocketChannel serverChannel,
                        SocketChannel clientChannel,
                        TlsNioSocket server,
                        TlsNioSocket client,
                        SSLEngine clientEngine) {
            this.serverChannel = serverChannel;
            this.clientChannel = clientChannel;
            this.server = server;
            this.client = client;
            this.clientEngine = clientEngine;
        }

        static TlsPair create(String protocol) throws Exception {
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
                TlsPair pair = new TlsPair(serverChannel,
                                           clientChannel,
                                           TlsNioSocket.server(serverChannel, serverEngine, "server", "listener"),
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
                    assertThat("server TLS handshake succeeded", failure.get(), nullValue());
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
