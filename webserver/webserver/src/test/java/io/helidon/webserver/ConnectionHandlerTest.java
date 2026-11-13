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
package io.helidon.webserver;

import java.net.InetSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.concurrency.limits.Limit;
import io.helidon.common.concurrency.limits.LimitAlgorithm;
import io.helidon.common.configurable.AllowList;
import io.helidon.common.socket.NioSocket;
import io.helidon.common.socket.PlainSocket;
import io.helidon.common.socket.SocketWriterException;
import io.helidon.common.tls.Tls;
import io.helidon.webserver.spi.ServerConnection;
import io.helidon.webserver.spi.ServerConnectionSelector;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.sameInstance;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConnectionHandlerTest {

    @Test
    void testHttp10Prologue() {
        DataReader reader = DataReader.create(() -> "GET / HTTP/1.0\r\n".getBytes(StandardCharsets.US_ASCII));
        assertThat(ConnectionHandler.isHttp10Connection(reader), is(true));
    }

    @Test
    void logsUnexpectedThrowableFromConnectionHandling() throws Exception {
        AssertionError failure = new AssertionError("unexpected failure");
        ListenerConfig listenerConfig = mock(ListenerConfig.class);
        ListenerContext listenerContext = mock(ListenerContext.class);
        when(listenerContext.config()).thenReturn(listenerConfig);
        ListenerConfig virtualHostConfig = mock(ListenerConfig.class);
        when(virtualHostConfig.sni()).thenReturn(SniConfig.create());
        when(virtualHostConfig.virtualHosts()).thenReturn(List.of());
        VirtualHostRegistry virtualHosts = VirtualHostRegistry.create("server", virtualHostConfig, mock(Tls.class));
        LimitAlgorithm.Token token = mock(LimitAlgorithm.Token.class);
        SocketChannel socket = mock(SocketChannel.class);
        when(socket.getRemoteAddress()).thenThrow(failure);
        ConnectionHandler handler = new ConnectionHandler(listenerContext,
                                                          Optional.of(new TrustedProxyMatcher(AllowList.builder()
                                                                                                       .allowAll(true)
                                                                                                       .build())),
                                                          token,
                                                          mock(Limit.class),
                                                          ConnectionProviders.create(List.of()),
                                                          socket,
                                                          "server",
                                                          Router.empty(),
                                                          mock(Tls.class),
                                                          virtualHosts,
                                                          it -> { });

        try (TestLogHandler logHandler = TestLogHandler.install()) {
            handler.run();

            LogRecord record = logHandler.await();
            assertThat(record.getMessage(), containsString("Unexpected throwable while handling connection"));
            assertThat(record.getThrown(), sameInstance(failure));
            verify(token).ignore();
        }
    }

    @Test
    void socketWriterFailureIsTrace() throws Exception {
        assertConnectionFailureLevel(new SocketWriterException(), Level.FINER);
    }

    @Test
    void connectionInterruptionIsTrace() throws Exception {
        assertConnectionFailureLevel(new InterruptedException("test interruption"), Level.FINER);
    }

    @Test
    void unexpectedConnectionFailureRemainsWarning() throws Exception {
        assertConnectionFailureLevel(new IllegalStateException("unexpected"), Level.WARNING);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void abortSocketClosesChannelAndUnblocksRead(boolean useNio) throws Exception {
        ListenerConfig listenerConfig = ListenerConfig.builder()
                .useNio(useNio)
                .writeQueueLength(1)
                .build();
        ListenerContext listenerContext = mock(ListenerContext.class);
        when(listenerContext.config()).thenReturn(listenerConfig);
        Tls tls = Tls.builder().enabled(false).build();
        VirtualHostRegistry virtualHosts = VirtualHostRegistry.create("server", listenerConfig, tls);
        CountDownLatch readFinished = new CountDownLatch(1);
        AtomicReference<ConnectionHandler> removed = new AtomicReference<>();

        try (ServerSocketChannel listener = ServerSocketChannel.open()) {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            try (SocketChannel client = SocketChannel.open(listener.getLocalAddress());
                 SocketChannel accepted = listener.accept()) {
                ConnectionHandler handler = new ConnectionHandler(listenerContext,
                                                                  Optional.empty(),
                                                                  mock(LimitAlgorithm.Token.class),
                                                                  mock(Limit.class),
                                                                  ConnectionProviders.create(List.of(
                                                                          new ReadingConnectionSelector(readFinished))),
                                                                  accepted,
                                                                  "server",
                                                                  Router.empty(),
                                                                  tls,
                                                                  virtualHosts,
                                                                  removed::set);
                // A platform thread also exercises the legacy socket path without relying on interruption.
                Thread thread = Thread.ofPlatform().start(handler::run);
                try {
                    awaitSocketRead(thread, useNio);
                    assertThat("in-progress socket read has not completed", readFinished.getCount(), is(1L));
                    assertThat(accepted.isOpen(), is(true));

                    handler.abortSocket();

                    assertThat("abort closes the physical channel", accepted.isOpen(), is(false));
                    thread.join(TimeUnit.SECONDS.toMillis(10));
                    assertThat("socket read and handler cleanup finish after abort", thread.isAlive(), is(false));
                    assertThat(removed.get(), sameInstance(handler));
                } finally {
                    handler.abortSocket();
                    client.close();
                    thread.join(TimeUnit.SECONDS.toMillis(10));
                    assertThat("handler thread must be stopped", thread.isAlive(), is(false));
                }
            }
        }
    }

    private static void awaitSocketRead(Thread thread, boolean useNio) throws InterruptedException {
        String socketClass = (useNio ? NioSocket.class : PlainSocket.class).getName();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        StackTraceElement[] stack;
        do {
            stack = thread.getStackTrace();
            boolean socketRead = Arrays.stream(stack)
                    .anyMatch(frame -> frame.getClassName().equals(socketClass) && frame.getMethodName().equals("get"));
            boolean nativeRead = Arrays.stream(stack)
                    .anyMatch(frame -> frame.isNativeMethod()
                            && (frame.getMethodName().startsWith("read") || frame.getMethodName().startsWith("poll")));
            // No peer bytes, EOF, or interruption can end this read before abortSocket closes the channel.
            // Observe entry into the actual socket read, rather than a latch before its invocation.
            if (socketRead && nativeRead) {
                return;
            }
            TimeUnit.MILLISECONDS.sleep(1);
        } while (thread.isAlive() && System.nanoTime() < deadline);
        throw new AssertionError("Handler did not enter the socket read: " + Arrays.toString(stack));
    }

    private static void assertConnectionFailureLevel(Exception failure, Level expectedLevel) throws Exception {
        ListenerConfig listenerConfig = mock(ListenerConfig.class);
        when(listenerConfig.useNio()).thenReturn(true);
        ListenerContext listenerContext = mock(ListenerContext.class);
        when(listenerContext.config()).thenReturn(listenerConfig);
        SocketChannel socket = mock(SocketChannel.class);
        when(socket.getRemoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 12345));
        when(socket.getLocalAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 80));
        ListenerConfig virtualHostConfig = mock(ListenerConfig.class);
        when(virtualHostConfig.sni()).thenReturn(SniConfig.create());
        when(virtualHostConfig.virtualHosts()).thenReturn(List.of());
        Tls tls = mock(Tls.class);
        VirtualHostRegistry virtualHosts = VirtualHostRegistry.create("server", virtualHostConfig, tls);
        ConnectionProviders connectionProviders =
                ConnectionProviders.create(List.of(new TestConnectionSelector(failure)));
        ConnectionHandler handler = new ConnectionHandler(listenerContext,
                                                          Optional.empty(),
                                                          mock(LimitAlgorithm.Token.class),
                                                          mock(Limit.class),
                                                          connectionProviders,
                                                          socket,
                                                          "server",
                                                          Router.empty(),
                                                          tls,
                                                          virtualHosts,
                                                          _ -> { });

        try (TestLogHandler logHandler = TestLogHandler.install(failure)) {
            Thread thread = Thread.ofVirtual().start(handler::run);
            LogRecord record = logHandler.await();
            thread.join(TimeUnit.SECONDS.toMillis(5));

            assertThat(thread.isAlive(), is(false));
            assertThat(record.getThrown(), sameInstance(failure));
            assertThat(record.getLevel(), is(expectedLevel));
        }
    }

    private record ReadingConnectionSelector(CountDownLatch readFinished) implements ServerConnectionSelector {
        @Override
        public int bytesToIdentifyConnection() {
            return 0;
        }

        @Override
        public Support supports(BufferData data) {
            return Support.SUPPORTED;
        }

        @Override
        public Set<String> supportedApplicationProtocols() {
            return Set.of();
        }

        @Override
        public ServerConnection connection(ConnectionContext ctx) {
            return new ServerConnection() {
                @Override
                public void handle(Limit limit) {
                    try {
                        ctx.dataReader().ensureAvailable();
                    } finally {
                        readFinished.countDown();
                    }
                }

                @Override
                public Duration idleTime() {
                    return Duration.ZERO;
                }

                @Override
                public void close(boolean interrupt) {
                }
            };
        }
    }

    private record TestConnectionSelector(Exception failure) implements ServerConnectionSelector {
        @Override
        public int bytesToIdentifyConnection() {
            return 0;
        }

        @Override
        public Support supports(BufferData data) {
            return Support.SUPPORTED;
        }

        @Override
        public Set<String> supportedApplicationProtocols() {
            return Set.of();
        }

        @Override
        public ServerConnection connection(ConnectionContext ctx) {
            return new ServerConnection() {
                @Override
                public void handle(Limit limit) throws InterruptedException {
                    if (failure instanceof RuntimeException runtimeException) {
                        throw runtimeException;
                    }
                    throw (InterruptedException) failure;
                }

                @Override
                public Duration idleTime() {
                    return Duration.ZERO;
                }

                @Override
                public void close(boolean interrupt) {
                }
            };
        }
    }

    private static final class TestLogHandler extends Handler implements AutoCloseable {
        private final Logger logger;
        private final Level previousLevel;
        private final boolean previousUseParentHandlers;
        private final Throwable failure;
        private final CountDownLatch latch = new CountDownLatch(1);
        private final AtomicReference<LogRecord> record = new AtomicReference<>();

        private TestLogHandler(Logger logger, Throwable failure) {
            this.logger = logger;
            this.previousLevel = logger.getLevel();
            this.previousUseParentHandlers = logger.getUseParentHandlers();
            this.failure = failure;
            setLevel(Level.ALL);
        }

        static TestLogHandler install() {
            return install(null);
        }

        static TestLogHandler install(Throwable failure) {
            Logger logger = Logger.getLogger(ConnectionHandler.class.getName());
            TestLogHandler handler = new TestLogHandler(logger, failure);
            logger.setLevel(Level.ALL);
            logger.setUseParentHandlers(false);
            logger.addHandler(handler);
            return handler;
        }

        @Override
        public void publish(LogRecord record) {
            if ((failure == null || record.getThrown() == failure)
                    && this.record.compareAndSet(null, record)) {
                latch.countDown();
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
            logger.removeHandler(this);
            logger.setLevel(previousLevel);
            logger.setUseParentHandlers(previousUseParentHandlers);
        }

        private LogRecord await() throws InterruptedException {
            assertThat(latch.await(5, TimeUnit.SECONDS), is(true));
            return record.get();
        }
    }
}
