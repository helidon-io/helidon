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

package io.helidon.webserver.http1;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.security.cert.Certificate;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.concurrency.limits.LimitAlgorithm;
import io.helidon.common.context.Context;
import io.helidon.common.socket.PeerInfo;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderName;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Method;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.media.MediaContext;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ListenerConfig;
import io.helidon.webserver.ListenerContext;
import io.helidon.webserver.Router;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.DirectHandlers;
import io.helidon.webserver.http.ErrorHandlers;
import io.helidon.webserver.http.Filter;
import io.helidon.webserver.http.Filters;
import io.helidon.webserver.http.HttpSecurity;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

/**
 * Isolates filter dispatch and HTTP/1 response accounting using the real request, response, and error-handler implementations.
 * No sockets, mocks, proxy dispatch, or failing requests participate in the measured operations.
 * Run identical benchmark bytecode against the baseline and candidate webserver JARs.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class HttpObservationJmhBenchmark {
    private static final Http1ConnectionListener SEND_LISTENER = new Http1ConnectionListener() { };
    private static final Filter PROCEED = (chain, _, _) -> chain.proceed();

    @Benchmark
    public long filterDispatch(FilterState state) throws Exception {
        state.response = state.response();
        state.writer.bytes = 0;
        state.filters.filter(state.ctx, state.request, state.response, state.route);
        return state.response.bytesWritten();
    }

    @Benchmark
    public long responseWrite(ResponseState state) throws Exception {
        state.response = state.response();
        state.writer.bytes = 0;
        switch (state.mode) {
        case "direct" -> state.response.send(state.payload);
        case "buffered" -> {
            try (OutputStream output = state.response.outputStream()) {
                output.write(state.payload);
            }
            state.response.commit();
        }
        case "chunked" -> {
            try (OutputStream output = state.response.outputStream()) {
                output.write(state.payload);
                output.flush();
                output.write(state.payload);
            }
            state.response.commit();
        }
        default -> throw new IllegalStateException("Unknown benchmark response mode");
        }
        return state.response.bytesWritten();
    }

    @State(Scope.Thread)
    public static class FilterState extends ExchangeState {
        @Param({"0", "1", "4", "16"})
        public int filterCount;

        private Filters filters;
        private final Callable<Void> route = () -> {
            response.send(payload);
            return null;
        };

        @Setup
        public void setup() throws Exception {
            initialize(32);
            filters = Filters.create(ErrorHandlers.create(Map.of()), Collections.nCopies(filterCount, PROCEED));
            new HttpObservationJmhBenchmark().filterDispatch(this);
            verify(1);
        }
    }

    @State(Scope.Thread)
    public static class ResponseState extends ExchangeState {
        @Param({"32", "16384"})
        public int payloadSize;

        @Param({"direct", "buffered", "chunked"})
        public String mode;

        @Setup
        public void setup() throws Exception {
            initialize(payloadSize);
            new HttpObservationJmhBenchmark().responseWrite(this);
            verify(mode.equals("chunked") ? 2 : 1);
        }
    }

    public static class ExchangeState {
        final BenchmarkContext ctx = new BenchmarkContext(true, 0);
        final ConsumingWriter writer = new ConsumingWriter();
        Http1ServerRequest request;
        Http1ServerResponse response;
        byte[] payload;

        void initialize(int size) {
            payload = new byte[size];
            Arrays.fill(payload, (byte) 'x');
            var outcome = LimitAlgorithm.Outcome.immediateAcceptance("benchmark", "unlimited", new LimitAlgorithm.Token() {
                @Override
                public void dropped() {
                }

                @Override
                public void ignore() {
                }

                @Override
                public void success() {
                }
            });
            request = Http1ServerRequest.create(ctx,
                                               HttpSecurity.create(),
                                               HttpPrologue.create("HTTP/1.1", "HTTP", "1.1", Method.GET, "/", true),
                                               WritableHeaders.create(), 1, outcome);
            writer.recording = new ByteArrayOutputStream();
        }

        Http1ServerResponse response() {
            return new Http1ServerResponse(ctx, SEND_LISTENER, writer, request, true, true);
        }

        void verify(int copies) {
            byte[] wire = writer.recording.toByteArray();
            String text = new String(wire, StandardCharsets.US_ASCII);
            int separator = text.indexOf("\r\n\r\n");
            long entityBytes = 0;
            for (int i = separator + 4; i < wire.length; i++) {
                if (wire[i] == 'x') {
                    entityBytes++;
                }
            }
            if (!text.startsWith("HTTP/1.1 200 OK\r\n") || separator < 0
                    || entityBytes != (long) copies * payload.length || writer.bytes != wire.length
                    || !response.isSent() || response.bytesWritten() <= 0) {
                throw new IllegalStateException("Benchmark did not complete the expected HTTP response");
            }
            writer.recording = null;
        }
    }

    /**
     * Native HTTP/1 exchange for the CORS-package benchmark, including a fresh request and completed response per operation.
     */
    public static class CorsExchange extends ExchangeState {
        private static final HeaderName LISTENER_HEADER = HeaderNames.create("x-benchmark-listener");
        private final Filters filters;
        private final boolean existingListener;
        private final HttpSecurity security = HttpSecurity.create();
        private final HttpPrologue prologue = HttpPrologue.create("HTTP/1.1", "HTTP", "1.1", Method.OPTIONS, "/", true);
        private final WritableHeaders<?> headers = WritableHeaders.create()
                .set(HeaderNames.HOST, "localhost:8080")
                .set(HeaderNames.ORIGIN, "https://example.com")
                .set(HeaderNames.ACCESS_CONTROL_REQUEST_METHOD, "GET");
        private final LimitAlgorithm.Outcome outcome = LimitAlgorithm.Outcome.immediateAcceptance(
                "benchmark", "unlimited", new LimitAlgorithm.Token() {
                    @Override
                    public void success() {
                    }

                    @Override
                    public void dropped() {
                        throw new IllegalStateException("Benchmark request was dropped");
                    }

                    @Override
                    public void ignore() {
                        throw new IllegalStateException("Benchmark request was ignored");
                    }
                });
        private final Callable<Void> route = () -> { response.send(); return null; };

        public CorsExchange(Filter filter) {
            this(filter, "https://example.com", false);
        }

        public CorsExchange(Filter filter, String origin, boolean existingListener) {
            this.existingListener = existingListener;
            headers.set(HeaderNames.ORIGIN, origin);
            initialize(0);
            filters = Filters.create(ErrorHandlers.create(Map.of()), List.of(filter));
            invoke();
            if (!response.headers().first(HeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN).orElseThrow()
                    .equals(origin)) {
                throw new IllegalStateException("Benchmark did not validate the cross-origin preflight");
            }
            if (response.headers().contains(LISTENER_HEADER) != existingListener) {
                throw new IllegalStateException("Benchmark did not run the configured before-send listener");
            }
            verify(0);
        }

        public long invoke() {
            request = Http1ServerRequest.create(ctx, security, prologue, headers, 1, outcome);
            response = response();
            if (existingListener) {
                var currentResponse = response;
                response.beforeSend(() -> currentResponse.headers().set(LISTENER_HEADER, "present"));
            }
            writer.bytes = 0;
            filters.filter(ctx, request, response, route);
            return response.bytesWritten();
        }
    }

    private static final class ConsumingWriter implements DataWriter {
        private long bytes;
        private ByteArrayOutputStream recording;

        @Override
        public void write(BufferData buffer) {
            bytes += buffer.available();
            if (recording != null) {
                buffer.writeTo(recording);
            } else {
                buffer.skip(buffer.available());
            }
        }

        @Override
        public void write(BufferData... buffers) {
            for (var buffer : buffers) {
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
    }

    private static final class BenchmarkContext implements ConnectionContext, ListenerContext {
        private static final PeerInfo LOCAL = new BenchmarkPeer(new InetSocketAddress("127.0.0.1", 8080));
        private static final PeerInfo REMOTE = new BenchmarkPeer(new InetSocketAddress("127.0.0.1", 12345));

        private final Context context = Context.create();
        private final ListenerConfig config;
        private final MediaContext mediaContext = MediaContext.builder()
                .mediaSupportsDiscoverServices(false)
                .build();
        private final ContentEncodingContext encodingContext = ContentEncodingContext.builder()
                .contentEncodingsDiscoverServices(false)
                .build();

        private BenchmarkContext(boolean nio, int writeQueueLength) {
            config = WebServer.builder().useNio(nio).writeQueueLength(writeQueueLength).buildPrototype();
        }

        @Override
        public ListenerContext listenerContext() {
            return this;
        }

        @Override
        public Context context() {
            return context;
        }

        @Override
        public MediaContext mediaContext() {
            return mediaContext;
        }

        @Override
        public ContentEncodingContext contentEncodingContext() {
            return encodingContext;
        }

        @Override
        public ListenerConfig config() {
            return config;
        }

        @Override
        public String socketId() {
            return "benchmark-listener";
        }

        @Override
        public String childSocketId() {
            return "benchmark-connection";
        }

        @Override
        public boolean isSecure() {
            return false;
        }

        @Override
        public ExecutorService executor() {
            throw new UnsupportedOperationException("Benchmark does not execute asynchronous tasks");
        }

        @Override
        public DataWriter dataWriter() {
            throw new UnsupportedOperationException("Benchmark supplies the response writer directly");
        }

        @Override
        public DataReader dataReader() {
            throw new UnsupportedOperationException("Benchmark does not read socket data");
        }

        @Override
        public Router router() {
            throw new UnsupportedOperationException("Benchmark does not route requests");
        }

        @Override
        public DirectHandlers directHandlers() {
            throw new UnsupportedOperationException("Benchmark does not handle connection failures");
        }

        @Override
        public PeerInfo remotePeer() {
            return REMOTE;
        }

        @Override
        public PeerInfo localPeer() {
            return LOCAL;
        }
    }
    private record BenchmarkPeer(InetSocketAddress address) implements PeerInfo {
        @Override
        public String host() {
            return address.getHostString();
        }

        @Override
        public int port() {
            return address.getPort();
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
