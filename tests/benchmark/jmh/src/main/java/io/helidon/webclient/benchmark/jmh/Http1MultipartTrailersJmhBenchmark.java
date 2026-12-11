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

package io.helidon.webclient.benchmark.jmh;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import io.helidon.common.buffers.DataReader;
import io.helidon.config.Config;
import io.helidon.http.HeaderName;
import io.helidon.http.HeaderNames;
import io.helidon.http.media.MediaContext;
import io.helidon.http.media.multipart.MultiPart;
import io.helidon.http.media.multipart.MultiPartSupport;
import io.helidon.webclient.api.ClientConnection;
import io.helidon.webclient.api.Proxy;
import io.helidon.webclient.http1.Http1Client;
import io.helidon.webclient.http1.Http1ClientResponse;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.infra.BenchmarkParams;

/**
 * Measures HTTP/1 multipart completion against a raw loopback responder. The
 * coalesced arm emits a small response in a single write. In the separate arm,
 * the peer publishes the zero chunk and trailer only after the client has
 * consumed the MIME part, then acknowledges the write before final iteration.
 *
 * <p>An untimed setup exchange checks whether the terminal framing was
 * buffered before final iteration. The trial checks trailer delivery and
 * physical reuse on a following ordinary request outside the measured
 * operation. Trial counts include
 * warmup operations. The responder and untimed work share the JMH fork, so GC
 * profiling includes their allocations.
 */
@Threads(1)
@BenchmarkMode(Mode.SingleShotTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class Http1MultipartTrailersJmhBenchmark {
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final int SINGLE_WRITE_SETUP_ATTEMPTS = 3;
    private static final String BOUNDARY = "benchmark-boundary";
    private static final String VALUE = "A".repeat(256);
    private static final String MULTIPART = "--" + BOUNDARY + "\r\n"
            + "Content-Disposition: form-data; name=payload\r\n\r\n"
            + VALUE + "\r\n--" + BOUNDARY + "--\r\n";
    private static final HeaderName CONNECTION_ID = HeaderNames.create("X-Benchmark-Connection");
    private static final HeaderName RESULT_TRAILER = HeaderNames.create("X-Benchmark-Result");
    private static final String RESULT_TRAILER_VALUE = "complete";
    private static final byte[] FINAL_CHUNK = ("0\r\nX-Benchmark-Result: " + RESULT_TRAILER_VALUE + "\r\n\r\n")
            .getBytes(StandardCharsets.US_ASCII);

    @Benchmark
    public boolean finishIteration(FinishState state) {
        return state.finish();
    }

    @Benchmark
    public boolean exchange(ExchangeState state) {
        state.prepare();
        try (Http1ClientResponse _ = state.response; MultiPart _ = state.parts) {
            return state.finish();
        }
    }

    @State(Scope.Thread)
    public static class ExchangeState {
        @Param({"coalesced", "separate"})
        public String framing;
        private Http1Client client;
        private Responder responder;
        private Http1ClientResponse response;
        private MultiPart parts;
        private String benchmark;
        private long exchanges;
        private long trailersDelivered;
        private long successorReuses;
        private boolean finished;
        private boolean setupBufferedTrailer;

        @Setup
        public void setup(BenchmarkParams params) throws IOException {
            benchmark = params.getBenchmark();
            boolean separate = switch (framing) {
                case "separate" -> true;
                case "coalesced" -> false;
                default -> throw new IllegalArgumentException("Unknown trailer framing " + framing);
            };
            MediaContext mediaContext = MediaContext.builder()
                    .mediaSupportsDiscoverServices(false)
                    .addMediaSupport(MultiPartSupport.create(Config.empty()))
                    .build();
            responder = new Responder(separate);
            try {
                var builder = Http1Client.builder()
                        .baseUri("http://127.0.0.1:" + responder.port())
                        .proxy(Proxy.noProxy())
                        .mediaContext(mediaContext)
                        .servicesDiscoverServices(false)
                        .shareConnectionCache(false)
                        .socketOptions(options -> options.tcpNoDelay(true))
                        .connectTimeout(TIMEOUT)
                        .readTimeout(TIMEOUT);
                client = builder.build();
                // Only the setup client observes parser buffering.
                var wireReader = new AtomicReference<DataReader>();
                var qualificationClient = builder.addService((chain, request) -> {
                    var serviceResponse = chain.proceed(request);
                    wireReader.set(((ClientConnection) serviceResponse.connection()).reader());
                    return serviceResponse;
                }).build();
                try {
                    setupBufferedTrailer = qualifyTrailerBuffering(separate, () -> {
                        try (Http1ClientResponse setupResponse = request(qualificationClient, "/multipart");
                             MultiPart setupParts = setupResponse.as(MultiPart.class)) {
                            consumePart(setupParts);
                            responder.finishWireResponse();
                            return wireReader.get().available() >= FINAL_CHUNK.length;
                        }
                    });
                } finally {
                    qualificationClient.closeResource();
                }
            } catch (RuntimeException | Error failure) {
                try {
                    closeResources();
                } catch (IOException | RuntimeException | Error closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
                throw failure;
            }
        }

        static boolean qualifyTrailerBuffering(boolean separate, BooleanSupplier bufferedOnExchange) {
            if (separate) {
                if (bufferedOnExchange.getAsBoolean()) {
                    throw new IllegalStateException("Unexpected buffered trailer in separate-write setup");
                }
                return false;
            }
            // TCP can split a single server write across multiple client reads.
            for (int attempt = 0; attempt < SINGLE_WRITE_SETUP_ATTEMPTS; attempt++) {
                if (bufferedOnExchange.getAsBoolean()) {
                    return true;
                }
            }
            throw new IllegalStateException("Trailer was not fully buffered in any of "
                                                    + SINGLE_WRITE_SETUP_ATTEMPTS + " single-write setup exchanges");
        }

        void prepare() {
            response = request(client, "/multipart");
            parts = response.as(MultiPart.class);
            consumePart(parts);
            responder.finishWireResponse();
        }

        boolean finish() {
            if (parts.hasNext()) {
                throw new IllegalStateException("Unexpected extra multipart part");
            }
            finished = true;
            return finished;
        }

        @TearDown(Level.Invocation)
        public void recordInvocation() {
            if (response == null) {
                return;
            }
            try {
                try (Http1ClientResponse _ = response; MultiPart _ = parts) {
                    if (!finished) {
                        return;
                    }
                }
                boolean delivered = response.trailers().value(RESULT_TRAILER).filter(RESULT_TRAILER_VALUE::equals).isPresent();
                String connection = response.headers().get(CONNECTION_ID).get();
                try (Http1ClientResponse successor = request(client, "/probe")) {
                    if (!"OK".equals(successor.as(String.class))) {
                        throw new IllegalStateException("Unexpected successor response");
                    }
                    if (connection.equals(successor.headers().get(CONNECTION_ID).get())) {
                        successorReuses++;
                    }
                }
                if (delivered) {
                    trailersDelivered++;
                }
                exchanges++;
                responder.checkHealthy();
            } finally {
                finished = false;
                parts = null;
                response = null;
            }
        }

        @TearDown
        public void tearDown() throws IOException {
            try {
                responder.checkHealthy();
                System.out.printf("MultipartTrailers benchmark=%s framing=%s setupBufferedTrailer=%s exchanges=%d"
                                          + " trailersDelivered=%d successorReuses=%d%n",
                                  benchmark, framing, setupBufferedTrailer, exchanges, trailersDelivered, successorReuses);
            } finally {
                closeResources();
            }
        }

        private static void consumePart(MultiPart parts) {
            if (!VALUE.equals(parts.next().as(String.class))) {
                throw new IllegalStateException("Unexpected multipart part content");
            }
        }

        private static Http1ClientResponse request(Http1Client client, String path) {
            Http1ClientResponse result = client.get(path).request();
            if (result.status().code() != 200 || !Http1Client.PROTOCOL_ID.equals(result.protocolId())) {
                result.close();
                throw new IllegalStateException("Expected a successful HTTP/1 response for " + path);
            }
            return result;
        }

        private void closeResources() throws IOException {
            try (Responder _ = responder) {
                if (client != null) {
                    client.closeResource();
                }
            }
        }
    }

    @State(Scope.Thread)
    public static class FinishState extends ExchangeState {
        @Setup(Level.Invocation)
        public void prepareIteration() {
            prepare();
        }
    }

    private static final class Responder implements AutoCloseable {
        private final boolean separate;
        private final Http1BenchmarkResponder server;
        private final Semaphore allowTrailerWrite = new Semaphore(0);
        private final Semaphore trailerWritten = new Semaphore(0);

        private Responder(boolean separate) throws IOException {
            this.separate = separate;
            var listener = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"));
            server = new Http1BenchmarkResponder(listener, "multipart-trailers-benchmark", TIMEOUT, this::respond);
        }

        @Override
        public void close() throws IOException {
            server.close();
        }

        private static void await(Semaphore semaphore, String deadline) {
            try {
                if (!semaphore.tryAcquire(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                    throw new IllegalStateException("Timed out waiting for " + deadline);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for " + deadline, e);
            }
        }

        private static void skipHeaders(BufferedReader input) throws IOException {
            for (int i = 0; i < 64; i++) {
                String header = input.readLine();
                if (header == null) {
                    throw new IOException("Truncated benchmark request");
                }
                if (header.isEmpty()) {
                    return;
                }
            }
            throw new IOException("Too many benchmark request headers");
        }

        private int port() {
            return server.port();
        }

        private void finishWireResponse() {
            if (separate) {
                allowTrailerWrite.release();
                await(trailerWritten, "trailer write");
            }
            checkHealthy();
        }

        private void checkHealthy() {
            server.checkHealthy();
        }

        private void respond(Socket socket, long connectionId) throws IOException {
            String headers = "HTTP/1.1 200 OK\r\nX-Benchmark-Connection: " + connectionId + "\r\n";
            byte[] probe = (headers + "Content-Length: 2\r\n\r\nOK").getBytes(StandardCharsets.US_ASCII);
            byte[] prefix = (headers + "Content-Type: multipart/form-data; boundary=" + BOUNDARY + "\r\n"
                    + "Transfer-Encoding: chunked\r\nTrailer: X-Benchmark-Result\r\n\r\n"
                    + Integer.toHexString(MULTIPART.length()) + "\r\n" + MULTIPART + "\r\n")
                    .getBytes(StandardCharsets.US_ASCII);
            byte[] multipart = prefix;
            if (!separate) {
                multipart = Arrays.copyOf(prefix, prefix.length + FINAL_CHUNK.length);
                System.arraycopy(FINAL_CHUNK, 0, multipart, prefix.length, FINAL_CHUNK.length);
            }
            try (var input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))) {
                OutputStream output = socket.getOutputStream();
                while (true) {
                    String request;
                    try {
                        request = input.readLine();
                    } catch (SocketException e) {
                        // A client that discards trailers can retire the socket with unread receive data.
                        return;
                    }
                    if (request == null) {
                        return;
                    }
                    skipHeaders(input);
                    if (request.startsWith("GET /probe ")) {
                        output.write(probe);
                    } else if (request.startsWith("GET /multipart ")) {
                        output.write(multipart);
                        if (separate) {
                            await(allowTrailerWrite, "multipart part consumption");
                            output.write(FINAL_CHUNK);
                            trailerWritten.release();
                        }
                    } else {
                        throw new IOException("Unexpected benchmark request " + request);
                    }
                }
            }
        }
    }
}
