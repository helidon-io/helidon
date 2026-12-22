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
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.channels.spi.SelectorProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLSession;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class NioSocketReadTimeoutTest {
    @Test
    @Timeout(5)
    void readAfterTimeoutReportsClosedChannel() throws Exception {
        try (var listener = ServerSocketChannel.open().bind(new InetSocketAddress("127.0.0.1", 0));
             var _ = SocketChannel.open(listener.getLocalAddress());
             var accepted = listener.accept();
             var channel = NioSocket.readableChannel(accepted, Duration.ofMillis(100))) {
            var buffer = ByteBuffer.allocate(1);
            assertThrows(SocketTimeoutException.class, () -> channel.read(buffer));
            assertThat(channel.isOpen(), is(false));
            assertThrows(ClosedChannelException.class, () -> channel.read(buffer));
        }
    }

    @Test
    void closingViewWakesPendingRead() throws Exception {
        var reading = new CountDownLatch(1);
        var channel = blockingChannel(reading);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var view = NioSocket.readableChannel(channel, Duration.ofMinutes(1))) {
            var read = executor.submit(() -> view.read(ByteBuffer.allocate(1)));
            try {
                assertThat("channel read started", reading.await(5, TimeUnit.SECONDS), is(true));
                view.close();
                var failure = assertThrows(ExecutionException.class, () -> read.get(5, TimeUnit.SECONDS));
                assertThat(failure.getCause(), instanceOf(AsynchronousCloseException.class));
                assertThat(view.isOpen(), is(false));
                assertThrows(ClosedChannelException.class, () -> view.read(ByteBuffer.allocate(1)));
            } finally {
                channel.close();
            }
        }
    }

    @Test
    void socketOwnerShutsDownOutputBeforeReleasingPendingRead() throws Exception {
        var reading = new CountDownLatch(1);
        var channel = blockingChannel(reading);
        var socket = NioSocket.server(channel, "accepted", "listener");
        socket.readTimeout(Duration.ofMinutes(1));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var read = executor.submit(socket::get);
            try {
                assertThat("channel read started", reading.await(5, TimeUnit.SECONDS), is(true));
                socket.close();
                var order = inOrder(channel);
                order.verify(channel).shutdownOutput();
                order.verify(channel).shutdownInput();
                assertThat(read.get(5, TimeUnit.SECONDS), nullValue());
            } finally {
                channel.close();
            }
        }
    }

    @Test
    void streamDemandArmsPendingChannelRead() throws Exception {
        var reading = new CountDownLatch(1);
        var channel = blockingChannel(reading);
        var socket = NioSocket.server(channel, "accepted", "listener");
        socket.readTimeout(Duration.ofMillis(100));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var read = executor.submit(() -> socket.readBytes(true));
            try {
                assertThat("channel read started", reading.await(5, TimeUnit.SECONDS), is(true));
                assertThrows(TimeoutException.class, () -> read.get(300, TimeUnit.MILLISECONDS));
                socket.readDemand(true);
                socket.readDemand(true);
                socket.readDemand(false);
                var failure = assertThrows(ExecutionException.class, () -> read.get(5, TimeUnit.SECONDS));
                assertThat(failure.getCause().getCause(), instanceOf(SocketTimeoutException.class));
                socket.readDemand(false);
            } finally {
                channel.close();
            }
        }
    }

    @Test
    @Timeout(5)
    void remainingStreamDemandArmsNextChannelRead() throws Exception {
        try (var listener = ServerSocketChannel.open().bind(new InetSocketAddress("127.0.0.1", 0));
             var _ = SocketChannel.open(listener.getLocalAddress());
             var accepted = listener.accept()) {
            var socket = NioSocket.server(accepted, "accepted", "listener");
            socket.readTimeout(Duration.ofMillis(100));
            socket.readDemand(true);
            socket.readDemand(true);
            socket.readDemand(false);

            var failure = assertThrows(UncheckedIOException.class, () -> socket.readBytes(true));
            assertThat(failure.getCause(), instanceOf(SocketTimeoutException.class));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unixDomainReadHonorsTimeout(boolean tls) throws Exception {
        // A relative path keeps the encoded address within UNIX domain socket length limits.
        Path directory = Files.createTempDirectory(Path.of("target"), "nio-timeout-");
        Path path = directory.resolve("s");
        try (var listener = unixListener()) {
            listener.bind(UnixDomainSocketAddress.of(path));
            try (var _ = SocketChannel.open(UnixDomainSocketAddress.of(path));
                 var accepted = listener.accept()) {
                NioSocket socket = socket(accepted, tls);
                socket.readTimeout(Duration.ofMillis(100));
                var read = CompletableFuture.supplyAsync(socket::get);

                var failure = assertThrows(ExecutionException.class, () -> read.get(5, TimeUnit.SECONDS));
                assertThat(failure.getCause(), instanceOf(UncheckedIOException.class));
                assertThat(failure.getCause().getCause(), instanceOf(SocketTimeoutException.class));
                assertThat("A timed out UNIX domain read must close the channel", accepted.isOpen(), is(false));
            }
        } finally {
            Files.deleteIfExists(path);
            Files.deleteIfExists(directory);
        }
    }

    @Test
    void unixDomainReadDeliversAvailableBytes() throws Exception {
        Path directory = Files.createTempDirectory(Path.of("target"), "nio-timeout-");
        Path path = directory.resolve("s");
        try (var listener = unixListener()) {
            listener.bind(UnixDomainSocketAddress.of(path));
            try (var client = SocketChannel.open(UnixDomainSocketAddress.of(path));
                 var accepted = listener.accept()) {
                NioSocket socket = NioSocket.server(accepted, "accepted", "listener");
                socket.readTimeout(Duration.ofSeconds(5));
                client.write(ByteBuffer.wrap(new byte[] {42}));
                var read = CompletableFuture.supplyAsync(socket::get);
                assertThat(read.get(5, TimeUnit.SECONDS), is(new byte[] {42}));
            }
        } finally {
            Files.deleteIfExists(path);
            Files.deleteIfExists(directory);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void acceptedReadHonorsTimeout(boolean tls) throws Exception {
        try (var listener = ServerSocketChannel.open().bind(new InetSocketAddress("127.0.0.1", 0));
             var _ = SocketChannel.open(listener.getLocalAddress());
             var accepted = listener.accept()) {
            NioSocket socket = socket(accepted, tls);
            socket.readTimeout(Duration.ofMillis(100));
            var read = CompletableFuture.supplyAsync(socket::get);

            var failure = assertThrows(ExecutionException.class, () -> read.get(5, TimeUnit.SECONDS));
            assertThat(failure.getCause(), instanceOf(UncheckedIOException.class));
            assertThat(failure.getCause().getCause(), instanceOf(SocketTimeoutException.class));
            assertThat("A timed out TCP read must close the channel", accepted.isOpen(), is(false));
        }
    }

    @Test
    void acceptedReadDeliversAvailableBytes() throws Exception {
        try (var listener = ServerSocketChannel.open().bind(new InetSocketAddress("127.0.0.1", 0));
             var client = SocketChannel.open(listener.getLocalAddress());
             var accepted = listener.accept()) {
            NioSocket socket = NioSocket.server(accepted, "accepted", "listener");
            socket.readTimeout(Duration.ofSeconds(5));
            byte[] expected = {42};
            client.write(ByteBuffer.wrap(expected));

            var read = CompletableFuture.supplyAsync(socket::get);
            assertThat(read.get(5, TimeUnit.SECONDS), is(expected));
        }
    }

    @Test
    void completedReadDoesNotExpireAnIdleChannel() throws Exception {
        try (var listener = ServerSocketChannel.open().bind(new InetSocketAddress("127.0.0.1", 0));
             var client = SocketChannel.open(listener.getLocalAddress());
             var accepted = listener.accept()) {
            var socket = NioSocket.server(accepted, "accepted", "listener");
            var timeout = Duration.ofMillis(100);
            socket.readTimeout(timeout);
            client.write(ByteBuffer.wrap(new byte[] {1}));
            assertThat(socket.get(), is(new byte[] {1}));

            Thread.sleep(timeout.multipliedBy(3));
            client.write(ByteBuffer.wrap(new byte[] {2}));
            assertThat(socket.get(), is(new byte[] {2}));
            var pending = CompletableFuture.supplyAsync(socket::get);
            var failure = assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS));
            assertThat(failure.getCause().getCause(), instanceOf(SocketTimeoutException.class));
        }
    }

    @Test
    void zeroTimeoutAllowsReading() throws Exception {
        try (var listener = ServerSocketChannel.open().bind(new InetSocketAddress("127.0.0.1", 0));
             var client = SocketChannel.open(listener.getLocalAddress());
             var accepted = listener.accept()) {
            NioSocket socket = NioSocket.server(accepted, "accepted", "listener");
            socket.readTimeout(Duration.ZERO);
            var read = CompletableFuture.supplyAsync(socket::get);
            client.write(ByteBuffer.wrap(new byte[] {42}));

            assertThat(read.get(5, TimeUnit.SECONDS), is(new byte[] {42}));
        }
    }

    private static SocketChannel blockingChannel(CountDownLatch reading) throws IOException {
        // Keep the JDK channel's open/close state while controlling the blocking read.
        var channel = mock(SocketChannel.class, withSettings().useConstructor(SelectorProvider.provider())
                .defaultAnswer(CALLS_REAL_METHODS));
        when(channel.read(any(ByteBuffer.class))).thenAnswer(_ -> {
            reading.countDown();
            while (channel.isOpen()) {
                Thread.sleep(10);
            }
            return -1;
        });
        return channel;
    }

    private static ServerSocketChannel unixListener() throws Exception {
        try {
            return ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        } catch (UnsupportedOperationException unsupported) {
            assumeTrue(false, "UNIX domain sockets are unavailable: " + unsupported);
            throw unsupported;
        }
    }

    private static NioSocket socket(SocketChannel accepted, boolean tls) {
        if (!tls) {
            return NioSocket.server(accepted, "accepted", "listener");
        }
        SSLEngine engine = mock(SSLEngine.class);
        SSLSession session = mock(SSLSession.class);
        when(engine.getSession()).thenReturn(session);
        when(engine.getHandshakeStatus()).thenReturn(SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING);
        when(session.getPacketBufferSize()).thenReturn(1024);
        when(session.getApplicationBufferSize()).thenReturn(1024);
        return TlsNioSocket.server(accepted, engine, "accepted", "listener");
    }
}
