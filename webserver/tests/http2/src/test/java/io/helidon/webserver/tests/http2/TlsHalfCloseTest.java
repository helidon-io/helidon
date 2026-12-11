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

import java.io.ByteArrayOutputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.Arrays;
import java.util.concurrent.FutureTask;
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
import static org.junit.jupiter.api.Assertions.assertArrayEquals;


@Timeout(20)
class TlsHalfCloseTest {
    private static final byte[] TERMINAL_DATA = {0, 0, 3, 0, 1, 0, 0, 0, 1, 'e', 'n', 'd'};

    @Test
    void peerTls13HalfClosePreservesPendingResponse() throws Exception {
        try (TlsPair pair = TlsPair.create("TLSv1.3")) {
            pair.halfCloseClient();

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

    @Test
    void peerTls13HalfCloseWaitsForActiveResponseWrite() throws Exception {
        TlsPair pair = TlsPair.create("TLSv1.3");
        byte[] response = new byte[8 * 1024 * 1024];
        Arrays.fill(response, (byte) 'r');
        System.arraycopy(TERMINAL_DATA, 0, response, response.length - TERMINAL_DATA.length, TERMINAL_DATA.length);
        FutureTask<Void> write = new FutureTask<>(() -> {
            pair.server.write(BufferData.create(response));
            return null;
        });
        FutureTask<byte[]> read = new FutureTask<>(pair.server::get);
        Thread writer = new Thread(write, "tls-response-writer");
        Thread reader = new Thread(read, "tls-half-close-reader");
        try (pair) {
            pair.serverChannel.setOption(StandardSocketOptions.SO_SNDBUF, 8 * 1024);
            writer.start();
            ByteArrayOutputStream received = new ByteArrayOutputStream(response.length);
            byte[] firstChunk = pair.client.get();
            assertThat("response write reached the client", firstChunk != null && firstChunk.length > 0, is(true));
            received.write(firstChunk);
            assertThat("response write remains in progress under backpressure", writer.isAlive(), is(true));

            pair.halfCloseClient();
            reader.start();
            awaitReaderWaitingForWriter(reader, writer);

            while (received.size() < response.length) {
                byte[] chunk = pair.client.get();
                assertThat("response continues after the client's TLS half-close", chunk != null, is(true));
                received.write(chunk);
            }
            write.get(5, TimeUnit.SECONDS);
            assertThat("EOF follows the active response write", read.get(5, TimeUnit.SECONDS), nullValue());
            assertArrayEquals(response, received.toByteArray(), "complete response survives the client's TLS half-close");
            assertThat("subsequent read stays at EOF", pair.server.get(), nullValue());
        } finally {
            join(writer);
            join(reader);
        }
    }

    private static void awaitReaderWaitingForWriter(Thread reader, Thread writer) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            ThreadInfo readerInfo = ManagementFactory.getThreadMXBean().getThreadInfo(reader.threadId());
            if (readerInfo != null && readerInfo.getLockOwnerId() == writer.threadId()) {
                return;
            }
            assertThat("EOF must wait while the response write is active", reader.isAlive(), is(true));
            Thread.sleep(10);
        }
        throw new AssertionError("TLS reader did not wait for the lock held by the active response writer");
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

        void halfCloseClient() throws Exception {
            clientEngine.closeOutbound();
            ByteBuffer closeNotify = ByteBuffer.allocate(clientEngine.getSession().getPacketBufferSize());
            SSLEngineResult result = clientEngine.wrap(ByteBuffer.allocate(0), closeNotify);
            assertThat("client closes its TLS write side", result.getStatus(), is(SSLEngineResult.Status.CLOSED));
            assertThat("client produced close_notify", result.bytesProduced() > 0, is(true));
            closeNotify.flip();
            while (closeNotify.hasRemaining()) {
                clientChannel.write(closeNotify);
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
