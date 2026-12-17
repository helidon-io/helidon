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

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

import io.helidon.config.Config;
import io.helidon.http.ClientResponseTrailers;
import io.helidon.http.HeaderName;
import io.helidon.http.HeaderNames;
import io.helidon.http.HttpTransportObserver;
import io.helidon.http.HttpTransportObserver.ConnectionObservation;
import io.helidon.http.HttpTransportObserver.ConnectionOutcome;
import io.helidon.http.HttpTransportObserver.Direction;
import io.helidon.http.HttpTransportObserver.HandshakeObservation;
import io.helidon.http.HttpTransportObserver.Initiator;
import io.helidon.http.HttpTransportObserver.StreamObservation;
import io.helidon.http.HttpTransportObserver.StreamOutcome;
import io.helidon.http.media.MediaContext;
import io.helidon.http.media.multipart.MultiPart;
import io.helidon.http.media.multipart.MultiPartSupport;
import io.helidon.webclient.api.HttpTransportObserverSupport.ObserverLifecycle;
import io.helidon.webclient.api.HttpTransportObserverSupport.ObserverProvider;
import io.helidon.webclient.api.Proxy;
import io.helidon.webclient.api.WebClientServiceRequest;
import io.helidon.webclient.api.WebClientServiceResponse;
import io.helidon.webclient.http2.Http2Client;
import io.helidon.webclient.http2.Http2ClientResponse;
import io.helidon.webclient.spi.WebClientService;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.ServerRequest;
import io.helidon.webserver.http.ServerResponse;
import io.helidon.webserver.http2.Http2Config;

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
import org.openjdk.jmh.infra.IterationParams;
import org.openjdk.jmh.runner.IterationType;

/**
 * Measures cohorts per second on one HTTP/2 connection. Multiply by concurrentStreams for exchanges per second.
 * The immediate peer closes its response output after flushing the multipart body. The delayed peer withholds
 * trailing HEADERS until the cohort starts final iteration and the release timer expires. The trial receipt
 * records final hasNext latency and transport and trailer outcomes from the measured iterations.
 */
@State(Scope.Thread)
@Threads(1)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
public class Http2MultipartTrailersJmhBenchmark {
    private static final int STREAM_LIMIT = 8;
    private static final int TRAILER_DELAY_MILLIS = 1;
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final HeaderName CONNECTION_ID = HeaderNames.create("X-Benchmark-Connection");
    private static final HeaderName RESULT_TRAILER = HeaderNames.create("X-Benchmark-Result");
    private static final String RESULT = "complete";
    private static final String BOUNDARY = "benchmark-boundary";
    private static final String VALUE = "A".repeat(256);
    private static final byte[] MULTIPART = ("--" + BOUNDARY + "\r\n"
            + "Content-Disposition: form-data; name=payload\r\n\r\n"
            + VALUE + "\r\n--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.US_ASCII);

    private final ClientObservation observation = new ClientObservation();
    private final TrailerObservation trailerObservation = new TrailerObservation();
    private final Set<Cohort> outstanding = ConcurrentHashMap.newKeySet();
    private final LongAdder trailerReleaseDelayNanos = new LongAdder();

    @Param({"1", "8"})
    private int concurrentStreams;
    @Param({"immediate", "delayed"})
    private String trailerTiming;
    private WebServer server;
    private Http2Client client;
    private ExecutorService workers;
    private ScheduledExecutorService timer;
    private String socketId;
    private boolean delayed;
    private volatile Cohort currentCohort;
    private long cohorts;
    private long exchanges;
    private long trailersDelivered;
    private long finalHasNextNanos;

    @Setup(Level.Iteration)
    public void setupIteration(IterationParams params) {
        observation.measuring = params.getType() == IterationType.MEASUREMENT;
    }

    @TearDown(Level.Iteration)
    public void drainPeerResponses() {
        for (Cohort cohort : outstanding) {
            await(cohort.responsesFinished, "server response completion");
        }
    }

    @Setup
    public void setup() throws Exception {
        delayed = switch (trailerTiming) {
            case "immediate" -> false;
            case "delayed" -> true;
            default -> throw new IllegalArgumentException("Unknown trailer timing " + trailerTiming);
        };
        if (concurrentStreams < 1 || concurrentStreams > STREAM_LIMIT) {
            throw new IllegalArgumentException("Unsupported stream count " + concurrentStreams);
        }
        try {
            workers = Executors.newVirtualThreadPerTaskExecutor();
            if (delayed) {
                timer = Executors.newSingleThreadScheduledExecutor();
            }
            server = WebServer.builder()
                    .host("127.0.0.1")
                    .port(0)
                    .connectionOptions(options -> options.tcpNoDelay(true))
                    .addProtocol(Http2Config.builder().maxConcurrentStreams(STREAM_LIMIT).build())
                    .routing(rules -> rules
                            .get("/warmup", (request, response) -> {
                                response.headers().set(CONNECTION_ID, request.socketId());
                                response.send(VALUE);
                            })
                            .get("/multipart", this::sendMultipart))
                    .build()
                    .start();
            client = Http2Client.builder()
                    .baseUri("http://127.0.0.1:" + server.port())
                    .proxy(Proxy.noProxy())
                    .mediaContext(MediaContext.builder()
                                          .mediaSupportsDiscoverServices(false)
                                          .addMediaSupport(MultiPartSupport.create(Config.empty()))
                                          .build())
                    .servicesDiscoverServices(false)
                    .shareConnectionCache(false)
                    .socketOptions(options -> options.tcpNoDelay(true))
                    .connectTimeout(TIMEOUT)
                    .readTimeout(TIMEOUT)
                    .protocolConfig(config -> config.priorKnowledge(true))
                    .addService(observation)
                    .addService(trailerObservation)
                    .build();
            try (var response = client.get("/warmup").request()) {
                verifyProtocol(response);
                socketId = response.headers().get(CONNECTION_ID).get();
                if (!VALUE.equals(response.as(String.class))) {
                    throw new IllegalStateException("Invalid HTTP/2 warmup body");
                }
                trailerObservation.capturedTrailers();
            } finally {
                trailerObservation.trailers.remove();
            }
            if (observation.connections.get() != 1) {
                throw new IllegalStateException("Transport observer did not see the single HTTP/2 warmup connection");
            }
        } catch (Exception | Error failure) {
            try {
                closeResources();
            } catch (Exception | Error cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    @Benchmark
    public int exchange() throws Exception {
        try {
            return measureCohort();
        } catch (Exception | Error failure) {
            // JMH can skip trial teardown if the first iteration aborts.
            try {
                closeResources();
            } catch (Exception | Error cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    @TearDown
    public void tearDown() throws Exception {
        closeResources();
        System.out.printf("Http2MultipartTrailers concurrentStreams=%d trailerTiming=%s connections=%d cohorts=%d"
                                  + " exchanges=%d trailersDelivered=%d streamResetOutcomes=%d meanFinalHasNextNanos=%.1f"
                                  + " meanTrailerReleaseDelayNanos=%.1f%n",
                          concurrentStreams,
                          trailerTiming,
                          observation.connections.get(),
                          cohorts,
                          exchanges,
                          trailersDelivered,
                          observation.streamResetOutcomes.get(),
                          (double) finalHasNextNanos / exchanges,
                          (double) trailerReleaseDelayNanos.sum() / cohorts);
    }

    private static void verifyProtocol(Http2ClientResponse response) {
        if (response.status().code() != 200 || !Http2Client.PROTOCOL_ID.equals(response.protocolId())) {
            throw new IllegalStateException("Expected successful native HTTP/2 response");
        }
    }

    private static void await(CountDownLatch latch, String operation) {
        try {
            if (!latch.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("Timed out waiting for " + operation);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for " + operation, e);
        }
    }

    private static void shutdown(ExecutorService executor) throws InterruptedException {
        if (executor != null) {
            executor.shutdownNow();
            if (!executor.awaitTermination(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("HTTP/2 benchmark executor did not stop");
            }
        }
    }

    private int measureCohort() throws Exception {
        var cohort = new Cohort(concurrentStreams, observation.measuring);
        outstanding.add(cohort);
        currentCohort = cohort;
        List<Future<Exchange>> requests = new ArrayList<>(concurrentStreams);
        for (int i = 0; i < concurrentStreams; i++) {
            requests.add(workers.submit(() -> consumeMultipart(cohort)));
        }
        for (var request : requests) {
            Exchange exchange = request.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            if (cohort.measuring) {
                finalHasNextNanos += exchange.finalHasNextNanos();
                if (exchange.trailersDelivered()) {
                    trailersDelivered++;
                }
            }
        }
        if (observation.connections.get() != 1) {
            throw new IllegalStateException("Expected one HTTP/2 connection, opened " + observation.connections.get());
        }
        if (cohort.measuring) {
            exchanges += concurrentStreams;
            cohorts++;
        }
        return concurrentStreams;
    }

    private void sendMultipart(ServerRequest request, ServerResponse response) throws IOException {
        Cohort cohort = currentCohort;
        try {
            // Every handler must capture this cohort before any client can finish it.
            cohort.arrivals.countDown();
            await(cohort.arrivals, "all HTTP/2 streams to open");
            response.headers().set(CONNECTION_ID, request.socketId());
            response.headers().set(HeaderNames.CONTENT_TYPE, "multipart/form-data; boundary=" + BOUNDARY);
            response.headers().set(HeaderNames.TRAILER, RESULT_TRAILER.defaultCase());
            response.trailers().set(RESULT_TRAILER, RESULT);
            response.contentLength(MULTIPART.length);
            try (OutputStream output = response.outputStream()) {
                output.write(MULTIPART);
                output.flush();
                if (delayed) {
                    await(cohort.releaseTrailers, "delayed trailer release");
                }
            }
        } finally {
            cohort.responsesFinished.countDown();
            if (cohort.responsesFinished.getCount() == 0) {
                outstanding.remove(cohort);
            }
        }
    }

    private Exchange consumeMultipart(Cohort cohort) {
        long elapsed;
        try {
            try (var response = client.get("/multipart").request(); MultiPart parts = response.as(MultiPart.class)) {
                verifyProtocol(response);
                if (!socketId.equals(response.headers().get(CONNECTION_ID).get())) {
                    throw new IllegalStateException("HTTP/2 benchmark opened another connection");
                }
                if (!VALUE.equals(parts.next().as(String.class))) {
                    throw new IllegalStateException("Invalid HTTP/2 multipart benchmark body");
                }
                if (delayed && cohort.finalIterations.decrementAndGet() == 0) {
                    long scheduled = System.nanoTime();
                    timer.schedule(() -> {
                        if (cohort.measuring) {
                            trailerReleaseDelayNanos.add(System.nanoTime() - scheduled);
                        }
                        cohort.releaseTrailers.countDown();
                    }, TRAILER_DELAY_MILLIS, TimeUnit.MILLISECONDS);
                }
                long started = System.nanoTime();
                boolean anotherPart = parts.hasNext();
                elapsed = System.nanoTime() - started;
                if (anotherPart) {
                    throw new IllegalStateException("Unexpected extra multipart part");
                }
            }
            // The published client can leave its trailer future pending after a local reset.
            var trailers = trailerObservation.capturedTrailers();
            boolean delivered = trailers.state() == Future.State.SUCCESS
                    && trailers.resultNow().value(RESULT_TRAILER).filter(RESULT::equals).isPresent();
            return new Exchange(elapsed, delivered);
        } finally {
            trailerObservation.trailers.remove();
        }
    }

    private void closeResources() throws InterruptedException, ExecutionException, TimeoutException {
        for (Cohort cohort : outstanding) {
            cohort.releaseTrailers.countDown();
        }
        try {
            if (client != null) {
                client.closeResourceAsync().toCompletableFuture().get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            }
        } finally {
            try {
                shutdown(workers);
            } finally {
                try {
                    shutdown(timer);
                } finally {
                    if (server != null) {
                        server.stop();
                    }
                }
            }
        }
    }

    private record Exchange(long finalHasNextNanos, boolean trailersDelivered) {
    }

    private static final class Cohort {
        private final CountDownLatch arrivals;
        private final AtomicInteger finalIterations;
        private final CountDownLatch releaseTrailers = new CountDownLatch(1);
        private final CountDownLatch responsesFinished;
        private final boolean measuring;

        private Cohort(int streams, boolean measuring) {
            arrivals = new CountDownLatch(streams);
            finalIterations = new AtomicInteger(streams);
            responsesFinished = new CountDownLatch(streams);
            this.measuring = measuring;
        }
    }

    private static final class TrailerObservation implements WebClientService {
        private final ThreadLocal<CompletableFuture<ClientResponseTrailers>> trailers = new ThreadLocal<>();

        @Override
        public WebClientServiceResponse handle(Chain chain, WebClientServiceRequest request) {
            var response = chain.proceed(request);
            trailers.set(response.trailers());
            return response;
        }

        private CompletableFuture<ClientResponseTrailers> capturedTrailers() {
            var future = trailers.get();
            if (future == null) {
                throw new IllegalStateException("WebClient service did not capture the HTTP/2 response trailers");
            }
            return future;
        }
    }

    private static final class ClientObservation implements WebClientService, ObserverProvider, ObserverLifecycle {
        private final AtomicInteger connections = new AtomicInteger();
        private final AtomicInteger streamResetOutcomes = new AtomicInteger();
        private volatile boolean measuring;

        @Override
        public WebClientServiceResponse handle(Chain chain, WebClientServiceRequest request) {
            return chain.proceed(request);
        }

        @Override
        public boolean enabled() {
            return true;
        }

        @Override
        public Object scope() {
            return this;
        }

        @Override
        public ObserverLifecycle createObserver() {
            return this;
        }

        @Override
        public HttpTransportObserver start() {
            return (_, _, _) -> {
                connections.incrementAndGet();
                return new ConnectionObservation() {
                    @Override
                    public HandshakeObservation handshakeStarted() {
                        return HandshakeObservation.noop();
                    }

                    @Override
                    public void protocolSelected(String protocol) {
                    }

                    @Override
                    public StreamObservation streamOpened(Direction direction, Initiator initiator) {
                        return outcome -> {
                            if (outcome == StreamOutcome.RESET && measuring) {
                                streamResetOutcomes.incrementAndGet();
                            }
                        };
                    }

                    @Override
                    public void close(ConnectionOutcome outcome) {
                    }
                };
            };
        }

        @Override
        public CompletionStage<Void> stop() {
            return CompletableFuture.completedStage(null);
        }
    }
}
