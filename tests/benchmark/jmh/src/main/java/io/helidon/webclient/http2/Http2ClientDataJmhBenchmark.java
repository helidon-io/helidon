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

package io.helidon.webclient.http2;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.security.Principal;
import java.security.cert.Certificate;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.HelidonSocket;
import io.helidon.common.socket.PeerInfo;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.http.http2.WindowSize;
import io.helidon.webclient.api.ClientConnection;
import io.helidon.webclient.api.WebClient;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.infra.Blackhole;

/**
 * Measures the client stream, real connection writer, and real flow-control path with a bounded memory transport.
 * The transport samples bytes and advances the whole buffer; it deliberately excludes socket I/O and payload copying.
 * Set JMH's thread count to measure several independent streams sharing one connection and its writer lock.
 */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
public class Http2ClientDataJmhBenchmark {
    private static final Duration STREAM_READ_TIMEOUT = Duration.ofSeconds(30);
    private static final Http2StreamConfig STREAM_CONFIG = new Http2StreamConfig() {
        @Override
        public boolean priorKnowledge() {
            return true;
        }

        @Override
        public int priority() {
            return 0;
        }

        @Override
        public Duration readTimeout() {
            return STREAM_READ_TIMEOUT;
        }
    };
    private static final PeerInfo PEER = new MemoryPeer();

    /**
     * Writes nonfinal DATA on an existing client stream and returns its flow-control credit.
     *
     * @param connection shared connection
     * @param request reusable open stream
     * @param payload DATA payload
     * @return remaining payload bytes after the write
     */
    @Benchmark
    public int openStreamData(ConnectionState connection, OpenStreamState request, PayloadState payload) {
        payload.data.rewind();
        request.stream.writeData(payload.data, false);
        // Model peer consumption without timing an asynchronous peer or parsing its WINDOW_UPDATE frame.
        request.stream.flowControl().outbound().incrementStreamWindowSize(payload.payloadSize);
        connection.connection.flowControl().incrementOutboundConnectionWindowSize(payload.payloadSize);
        return payload.data.available();
    }

    /**
     * Creates and completes a stream with a final DATA frame.
     *
     * @param connection shared connection
     * @param headers request and response headers
     * @param payload DATA payload
     * @return completed stream ID
     */
    @Benchmark
    public int newStreamData(ConnectionState connection, HeadersState headers, PayloadState payload) {
        Http2ClientStream stream = connection.open(headers.request, false);
        payload.data.rewind();
        stream.writeData(payload.data, true);
        connection.connection.flowControl().incrementOutboundConnectionWindowSize(payload.payloadSize);
        return complete(stream, headers.response);
    }

    /**
     * Creates and completes a stream with an empty final DATA frame.
     *
     * @param connection shared connection
     * @param headers request and response headers
     * @return completed stream ID
     */
    @Benchmark
    public int newStreamEmptyData(ConnectionState connection, HeadersState headers) {
        Http2ClientStream stream = connection.open(headers.request, false);
        stream.writeData(headers.emptyData, true);
        return complete(stream, headers.response);
    }

    /**
     * Creates and completes a stream using END_STREAM on request HEADERS.
     *
     * @param connection shared connection
     * @param headers request and response headers
     * @return completed stream ID
     */
    @Benchmark
    public int newStreamHeaders(ConnectionState connection, HeadersState headers) {
        return complete(connection.open(headers.request, true), headers.response);
    }

    private static int complete(Http2ClientStream stream, Http2Headers response) {
        // Supply already-decoded peer headers to complete the real stream lifecycle without network/HPACK decode cost.
        stream.headers(response, true);
        stream.close();
        return stream.streamId();
    }

    /**
     * Shared real HTTP/2 connection and its in-memory transport.
     */
    @State(Scope.Benchmark)
    public static class ConnectionState {
        private ExecutorService executor;
        private WebClient webClient;
        private Http2ClientImpl client;
        private MemoryTransport transport;
        private Http2ClientConnection connection;

        /**
         * Starts a client connection and funds its outbound connection window.
         */
        @Setup
        public void setup() {
            executor = Executors.newSingleThreadExecutor();
            webClient = WebClient.builder().executor(executor).build();
            client = new Http2ClientImpl(webClient, Http2ClientConfig.builder().buildPrototype());
            transport = new MemoryTransport();
            connection = Http2ClientConnection.create(client, transport, false);
            // Every invocation restores only the credit it used. Even concurrent fragmented writes stay fully funded.
            connection.flowControl().incrementOutboundConnectionWindowSize(WindowSize.MAX_WIN_SIZE
                                                                                   - WindowSize.DEFAULT_WIN_SIZE);
        }

        /**
         * Checks flow-control cleanup and stops the connection reader.
         *
         * @param blackhole receives the transport checksum and transmitted byte count
         * @throws InterruptedException if shutting down the reader is interrupted
         */
        @TearDown
        public void tearDown(Blackhole blackhole) throws InterruptedException {
            try {
                if (connection.flowControl().outbound().getRemainingWindowSize() != WindowSize.MAX_WIN_SIZE) {
                    throw new IllegalStateException("Benchmark did not return all connection credit");
                }
                if (transport.bytesWritten == 0) {
                    throw new IllegalStateException("Benchmark did not publish any bytes");
                }
                blackhole.consume(transport.checksum);
                blackhole.consume(transport.bytesWritten);
            } finally {
                connection.closeNow();
                client.closeResource();
                webClient.closeResource();
                executor.shutdownNow();
                if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Benchmark connection reader did not stop");
                }
            }
        }

        private Http2ClientStream open(Http2Headers headers, boolean endOfStream) {
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(headers, endOfStream);
            return stream;
        }
    }

    /**
     * Thread-owned request and response headers for stream lifecycle benchmarks.
     */
    @State(Scope.Thread)
    public static class HeadersState {
        private Http2Headers request;
        private Http2Headers response;
        private BufferData emptyData;

        /**
         * Creates reusable headers and an empty DATA payload.
         */
        @Setup
        public void setup() {
            request = Http2Headers.create(WritableHeaders.create())
                    .method(Method.POST)
                    .scheme("http")
                    .path("/")
                    .authority("localhost");
            response = Http2Headers.create(WritableHeaders.create()).status(Status.OK_200);
            emptyData = BufferData.empty();
        }
    }

    /**
     * Thread-owned DATA payload of the requested size.
     */
    @State(Scope.Thread)
    public static class PayloadState {
        @Param({"1", "16384", "32768"})
        private int payloadSize;

        private BufferData data;

        /**
         * Creates a reusable payload for the selected benchmark parameter.
         */
        @Setup
        public void setup() {
            if (payloadSize < 1 || payloadSize > WindowSize.DEFAULT_WIN_SIZE) {
                throw new IllegalArgumentException("Payload must fit in the initial stream window");
            }
            byte[] bytes = new byte[payloadSize];
            for (int i = 0; i < bytes.length; i++) {
                bytes[i] = (byte) (i * 31 + 1);
            }
            data = BufferData.create(bytes);
        }

        /**
         * Verifies that a benchmark consumed the payload.
         */
        @TearDown
        public void tearDown() {
            if (!data.consumed()) {
                throw new IllegalStateException("Benchmark did not consume the complete DATA payload");
            }
        }
    }

    /**
     * Thread-owned open stream used for repeated nonfinal DATA writes.
     */
    @State(Scope.Thread)
    public static class OpenStreamState {
        private Http2ClientStream stream;

        /**
         * Opens a reusable stream on the shared connection.
         *
         * @param connection shared connection
         * @param headers request headers
         */
        @Setup
        public void setup(ConnectionState connection, HeadersState headers) {
            stream = connection.open(headers.request, false);
        }

        /**
         * Verifies stream credit and removes the open stream.
         *
         * @param connection shared connection
         */
        @TearDown
        public void tearDown(ConnectionState connection) {
            try {
                if (stream.streamState() != Http2StreamState.OPEN
                        || stream.flowControl().outbound().getRemainingWindowSize() != WindowSize.DEFAULT_WIN_SIZE) {
                    throw new IllegalStateException("Benchmark did not preserve the funded open stream");
                }
            } finally {
                stream.close();
            }
            if (connection.connection.stream(stream.streamId()) != null) {
                throw new IllegalStateException("Benchmark retained the closed stream");
            }
        }
    }

    private static final class MemoryTransport implements ClientConnection, HelidonSocket, DataWriter {
        private final ArrayBlockingQueue<byte[]> input = new ArrayBlockingQueue<>(1);
        private final DataReader reader = DataReader.create(this);

        // All writes run under the real connection writer's serialization (preface is written during setup).
        private long checksum;
        private long bytesWritten;
        private volatile boolean closed;

        private MemoryTransport() {
            Http2FrameData settings = Http2Settings.create().toFrameData(Http2Settings.create(),
                                                                         0,
                                                                         Http2Flag.SettingsFlags.create(0));
            BufferData bytes = BufferData.create(settings.header().write(), settings.data());
            byte[] initialSettings = new byte[bytes.available()];
            bytes.read(initialSettings);
            input.add(initialSettings);
        }

        @Override
        public DataReader reader() {
            return reader;
        }

        @Override
        public DataWriter writer() {
            return this;
        }

        @Override
        public String channelId() {
            return socketId();
        }

        @Override
        public HelidonSocket helidonSocket() {
            return this;
        }

        @Override
        public void readTimeout(Duration readTimeout) {
        }

        @Override
        public void closeResource() {
            close();
        }

        @Override
        public void close() {
            closed = true;
        }

        @Override
        public void idle() {
        }

        @Override
        public boolean isConnected() {
            return !closed;
        }

        @Override
        public byte[] get() {
            try {
                return input.take();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                throw new DataReader.InsufficientDataAvailableException();
            }
        }

        @Override
        public void write(BufferData buffer) {
            int length = buffer.available();
            bytesWritten += length;
            if (length > 0) {
                // Observe data without a bulk copy or a per-byte loop that could hide the client-side overhead.
                int first = buffer.read();
                int last = first;
                if (length > 1) {
                    buffer.skip(length - 2);
                    last = buffer.read();
                }
                checksum = checksum * 31 + length + first + last;
            }
        }

        @Override
        public void write(BufferData... buffers) {
            for (BufferData buffer : buffers) {
                write(buffer);
            }
        }

        @Override
        public void writeNow(BufferData buffer) {
            write(buffer);
        }

        @Override
        public void writeNow(BufferData... buffers) {
            write(buffers);
        }

        @Override
        public PeerInfo remotePeer() {
            return PEER;
        }

        @Override
        public PeerInfo localPeer() {
            return PEER;
        }

        @Override
        public boolean isSecure() {
            return false;
        }

        @Override
        public String socketId() {
            return "client-data-benchmark";
        }

        @Override
        public String childSocketId() {
            return "0";
        }
    }

    private static final class MemoryPeer implements PeerInfo {
        private final SocketAddress address = new InetSocketAddress(0);

        @Override
        public SocketAddress address() {
            return address;
        }

        @Override
        public String host() {
            return "localhost";
        }

        @Override
        public int port() {
            return 0;
        }

        @Override
        public Optional<Principal> tlsPrincipal() {
            return Optional.empty();
        }

        @Override
        public Optional<Certificate[]> tlsCertificates() {
            return Optional.empty();
        }
    }
}
