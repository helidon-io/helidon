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
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.concurrency.limits.FixedLimit;
import io.helidon.common.configurable.Resource;
import io.helidon.common.pki.Keys;
import io.helidon.common.socket.PeerInfo;
import io.helidon.common.socket.TlsNioSocket;
import io.helidon.common.tls.Tls;
import io.helidon.http.Method;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2HuffmanEncoder;
import io.helidon.http.http2.Http2Setting;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2Util;
import io.helidon.http.media.MediaContext;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ListenerConfig;
import io.helidon.webserver.ListenerContext;
import io.helidon.webserver.Router;
import io.helidon.webserver.http.HttpRouting;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.anyOf;
import static org.hamcrest.CoreMatchers.equalTo;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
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
            doAnswer(ignored1 -> {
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
            doAnswer(ignored2 -> {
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
                UncheckedIOException exception = assertThrows(UncheckedIOException.class, pair.client::get);
                assertThat(exception.getCause(), instanceOf(SSLException.class));
                assertThat(pair.clientEngine.isInboundDone(), is(false));
            } finally {
                pair.abort();
                aborted.countDown();
                join(writer);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"TLSv1.2", "TLSv1.3"})
    void outboundFlowControlDeadlineAbortsBlockedTlsDataWrite(String protocol) throws Exception {
        CountDownLatch readerBlocked = new CountDownLatch(1);
        CountDownLatch releaseReader = new CountDownLatch(1);
        CountDownLatch readerInterrupted = new CountDownLatch(1);
        CountDownLatch dataWriteEntered = new CountDownLatch(1);
        CountDownLatch dataWriteFinished = new CountDownLatch(1);
        CountDownLatch deadlineReached = new CountDownLatch(1);
        CountDownLatch aborted = new CountDownLatch(1);
        CountDownLatch handlerFinished = new CountDownLatch(1);
        AtomicReference<Thread> dataWriterThread = new AtomicReference<>();
        AtomicReference<Thread> deadlineThread = new AtomicReference<>();
        AtomicReference<Throwable> dataWriteFailure = new AtomicReference<>();
        AtomicReference<Throwable> handlerFailure = new AtomicReference<>();
        AtomicReference<Throwable> connectionFailure = new AtomicReference<>();
        AtomicBoolean dataWriteHeldAtAbort = new AtomicBoolean();
        Queue<byte[]> input = requestInput();

        try (TlsPair pair = TlsPair.create(protocol, true)) {
            // Only a DATA write is held, after the real TLS engine has encrypted it and acquired its write lock.
            doAnswer(invocation -> {
                ByteBuffer encrypted = invocation.getArgument(0);
                if (Thread.currentThread() == dataWriterThread.get()) {
                    assertThat("TLS application-data record", encrypted.get(encrypted.position()), is((byte) 23));
                    dataWriteEntered.countDown();
                    awaitUninterruptibly(aborted);
                }
                return pair.serverChannel.write(encrypted);
            }).when(pair.serverTransport).write(any(ByteBuffer.class));
            DataWriter writer = mock(DataWriter.class);
            doAnswer(invocation -> {
                BufferData bytes = invocation.getArgument(0);
                byte[] serialized = bytes.readBytes();
                BufferData frames = BufferData.create(serialized);
                boolean containsData = false;
                // HEADERS and partial DATA may share one buffer. Inspect and transmit independent readers.
                while (frames.available() > 0) {
                    Http2FrameHeader header = Http2FrameHeader.create(frames);
                    assertThat("complete HTTP/2 frame payload", frames.available() >= header.length(), is(true));
                    if (header.type() == Http2FrameType.DATA) {
                        assertThat(header.streamId(), is(1));
                        assertThat("only the available stream credit may be written", header.length(), is(1));
                        assertThat(header.flags(Http2FrameTypes.DATA).endOfStream(), is(false));
                        containsData = true;
                    }
                    frames.skip(header.length());
                }
                if (containsData) {
                    dataWriterThread.set(Thread.currentThread());
                    try {
                        pair.server.write(BufferData.create(serialized));
                    } catch (Throwable t) {
                        dataWriteFailure.set(t);
                        throw t;
                    } finally {
                        dataWriterThread.set(null);
                        dataWriteFinished.countDown();
                    }
                } else {
                    pair.server.write(BufferData.create(serialized));
                }
                return null;
            }).when(writer).writeNow(any(BufferData.class));
            DataReader reader = DataReader.create(() -> {
                byte[] frame = input.poll();
                if (frame != null) {
                    return frame;
                }
                readerBlocked.countDown();
                try {
                    releaseReader.await();
                } catch (InterruptedException ignored) {
                    readerInterrupted.countDown();
                    Thread.currentThread().interrupt();
                }
                return null;
            });
            ConnectionContext ctx = connectionContext(Duration.ofDays(1));
            when(ctx.serverSocket()).thenAnswer(ignored -> {
                // Capture the old implementation's deadline too, so failure cleanup can join it.
                deadlineThread.set(Thread.currentThread());
                deadlineReached.countDown();
                return pair.server;
            });
            when(ctx.dataWriter()).thenReturn(writer);
            when(ctx.dataReader()).thenReturn(reader);
            when(ctx.isSecure()).thenReturn(true);
            PeerInfo peerInfo = mock(PeerInfo.class);
            when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
            when(ctx.remotePeer()).thenReturn(peerInfo);
            when(ctx.proxyProtocolData()).thenReturn(Optional.empty());
            ContentEncodingContext encodingContext = ContentEncodingContext.create();
            when(ctx.listenerContext().contentEncodingContext()).thenReturn(encodingContext);
            when(ctx.listenerContext().mediaContext()).thenReturn(MediaContext.create());
            Router router = mock(Router.class);
            HttpRouting routing = mock(HttpRouting.class);
            when(ctx.router()).thenReturn(router);
            when(router.routing(eq(HttpRouting.class), any(HttpRouting.class))).thenReturn(routing);
            doAnswer(ignored -> {
                deadlineThread.set(Thread.currentThread());
                deadlineReached.countDown();
                dataWriteHeldAtAbort.set(dataWriteEntered.getCount() == 0
                                                && dataWriteFinished.getCount() == 1
                                                && pair.serverChannel.isOpen());
                pair.abort();
                aborted.countDown();
                return null;
            }).when(ctx).abortSocket();
            doAnswer(invocation -> {
                Http2ServerRequest request = invocation.getArgument(1);
                Http2ServerResponse response = invocation.getArgument(2);
                try {
                    assertThat(request.prologue().uriPath().path(), is("/data"));
                    await(readerBlocked);
                    // One byte of peer credit for two response bytes starts the real outbound stall deadline.
                    response.send(new byte[] {1, 2});
                } catch (Throwable t) {
                    handlerFailure.set(t);
                } finally {
                    handlerFinished.countDown();
                }
                return null;
            }).when(routing).route(any(), any(), any());
            ExecutorService executor = Executors.newSingleThreadExecutor();
            when(ctx.executor()).thenReturn(executor);
            Http2Connection connection = new Http2Connection(ctx,
                                                             Http2Config.builder()
                                                                     .flowControlTimeout(Duration.ofSeconds(3))
                                                                     .build(),
                                                             List.of());
            connection.expectPreface();
            Thread connectionThread = Thread.ofPlatform().unstarted(() -> {
                try {
                    connection.handle(FixedLimit.create());
                } catch (Throwable t) {
                    connectionFailure.set(t);
                }
            });
            try {
                connectionThread.start();
                boolean dataEntered = dataWriteEntered.await(5, TimeUnit.SECONDS);
                assertThat("DATA must enter the encrypted channel write; connection=" + connectionFailure.get()
                                   + ", handler=" + handlerFailure.get() + ", write=" + dataWriteFailure.get()
                                   + ", queued input=" + input.size() + ", readerBlocked=" + readerBlocked.getCount(),
                           dataEntered, is(true));
                assertThat("the flow-control deadline must reach transport teardown",
                           deadlineReached.await(5, TimeUnit.SECONDS), is(true));
                assertThat("the flow-control deadline must abort TLS without waiting for its write lock",
                           aborted.await(5, TimeUnit.SECONDS), is(true));
                assertThat("DATA must still own the TLS write lock when the deadline aborts",
                           dataWriteHeldAtAbort.get(), is(true));
                assertThat("the physical channel must be closed before releasing DATA",
                           pair.serverChannel.isOpen(), is(false));
                join(deadlineThread.get());
                assertThat(dataWriteFinished.await(2, TimeUnit.SECONDS), is(true));
                assertThat(handlerFinished.await(2, TimeUnit.SECONDS), is(true));
                join(connectionThread);
                executor.shutdown();
                assertThat("the stream worker must exit", executor.awaitTermination(2, TimeUnit.SECONDS), is(true));
                assertThat("deadline cleanup must interrupt the blocked reader", readerInterrupted.getCount(), is(0L));
                assertThat(dataWriteFailure.get(), instanceOf(UncheckedIOException.class));
                assertThat(dataWriteFailure.get().getCause(), instanceOf(ClosedChannelException.class));
                // A won watchdog timeout remains the cause; the socket failure is a consequence of its abort.
                assertThat(handlerFailure.get(), notNullValue());
                assertThat(handlerFailure.get().getClass(), equalTo(CloseConnectionException.class));
                assertThat(handlerFailure.get().getCause(), instanceOf(Http2Exception.class));
                Http2Exception timeout = (Http2Exception) handlerFailure.get().getCause();
                assertThat(timeout.code(), is(Http2ErrorCode.FLOW_CONTROL));
                assertThat(timeout.getCause(), instanceOf(TimeoutException.class));
                assertThat(connectionFailure.get(), anyOf(instanceOf(CloseConnectionException.class),
                                                           instanceOf(InterruptedException.class)));
                verify(ctx).abortSocket();
            } finally {
                // Also release the old implementation's blocked graceful close after the regression assertion fails.
                pair.abort();
                aborted.countDown();
                releaseReader.countDown();
                connectionThread.interrupt();
                executor.shutdownNow();
                join(connectionThread);
                assertThat(executor.awaitTermination(2, TimeUnit.SECONDS), is(true));
                Thread deadline = deadlineThread.get();
                if (deadline != null) {
                    join(deadline);
                }
            }
        }
    }

    private static Queue<byte[]> requestInput() {
        Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        input.add(Http2Util.prefaceData().readBytes());
        input.add(frameBytes(Http2Settings.builder()
                                    .add(Http2Setting.INITIAL_WINDOW_SIZE, 1L)
                                    .build()
                                    .toFrameData(null, 0, Http2Flag.SettingsFlags.create(0))));
        input.add(frameBytes(Http2Settings.builder()
                                    .build()
                                    .toFrameData(null, 0, Http2Flag.SettingsFlags.create(Http2Flag.ACK))));
        Http2Headers headers = Http2Headers.create(WritableHeaders.create());
        headers.method(Method.GET);
        headers.path("/data");
        headers.scheme("https");
        headers.authority("localhost");
        BufferData encoded = BufferData.growing(512);
        headers.write(Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                      Http2HuffmanEncoder.create(),
                      encoded);
        Http2Flag.HeaderFlags flags = Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM);
        input.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(encoded.available(),
                                                                       Http2FrameTypes.HEADERS,
                                                                       flags,
                                                                       1),
                                               encoded)));
        return input;
    }

    private static byte[] frameBytes(Http2FrameData frame) {
        return BufferData.create(frame.header().write(), frame.data()).readBytes();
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
                } catch (InterruptedException ignored3) {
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
                        pair.server.write(BufferData.create(new byte[] {1}));
                    } catch (Throwable t) {
                        failure.set(t);
                        pair.abort();
                    }
                });
                try {
                    pair.client.write(BufferData.create(new byte[] {2}));
                    join(handshake);
                    assertThat(failure.get(), nullValue());
                    assertThat(pair.client.get(), is(new byte[] {1}));
                    assertThat(pair.server.get(), is(new byte[] {2}));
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
