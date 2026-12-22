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

package io.helidon.webserver;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.common.configurable.AllowList;
import io.helidon.common.socket.SocketOptions;
import io.helidon.http.HttpTransportObserver;
import io.helidon.http.HttpTransportObserver.ConnectionObservation;
import io.helidon.http.HttpTransportObserver.ConnectionOutcome;
import io.helidon.http.HttpTransportObserver.Direction;
import io.helidon.http.HttpTransportObserver.HandshakeObservation;
import io.helidon.http.HttpTransportObserver.Initiator;
import io.helidon.http.HttpTransportObserver.StreamObservation;
import io.helidon.http.Status;
import io.helidon.webserver.HttpTransportObserverSupport.ObserverLifecycle;
import io.helidon.webserver.http1.Http1Config;
import io.helidon.webserver.http1.Http1ConnectionSelector;
import io.helidon.webserver.spi.ServerConnectionSelector;
import io.helidon.webserver.spi.ServerFeature;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.CoreMatchers.startsWith;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AcceptedSocketReadTimeoutTest {
    private static final Duration READ_TIMEOUT = Duration.ofMillis(500);
    private static final String GET = "GET / HTTP/1.1\r\nHost: localhost\r\n";
    private static final String POST = "POST / HTTP/1.1\r\nHost: localhost\r\n";

    @Test
    void negativeReadTimeoutIsRejectedBeforeBinding() {
        var server = WebServer.builder()
                .putSocket("admin", listener -> listener
                        .connectionOptions(options -> options.readTimeout(Duration.ofNanos(-1))));

        var error = assertThrows(IllegalArgumentException.class, server::build);
        assertThat(error.getMessage(), is("Listener admin has connection-options.read-timeout=PT-0.000000001S,"
                                                  + " which must be zero or positive"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void readTimeoutAppliesBeforeFirstRequest(boolean useNio) throws Exception {
        var server = server(useNio).build().start();
        try (var client = new Socket("127.0.0.1", server.port())) {
            client.setSoTimeout(10000);
            assertThat("New connection waiting for its first request", client.getInputStream().read(), is(-1));
        } finally {
            server.stop();
        }
    }

    @Test
    void listenerAppliesReadTimeoutWhileWaitingForProxyPreface() throws Exception {
        var server = proxyServer(Duration.ofMillis(500));
        try (var client = new Socket("127.0.0.1", server.port())) {
            client.setSoTimeout(10000);
            assertThat("Listener closes the connection waiting for the preface", client.getInputStream().read(), is(-1));
        } finally {
            server.stop();
        }
    }

    @ParameterizedTest
    @EnumSource(PendingRead.class)
    void nioTimesOutDuringRequest(PendingRead pending) throws Exception {
        assertRequestTimeout(true, pending);
    }

    @ParameterizedTest
    @EnumSource(PendingRead.class)
    void blockingSocketTimesOutDuringRequest(PendingRead pending) throws Exception {
        assertRequestTimeout(false, pending);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 5})
    void proxyPrefaceHandsOffToHttp(int timeoutSeconds) throws Exception {
        var server = proxyServer(Duration.ofSeconds(timeoutSeconds));
        try (var client = new Socket("127.0.0.1", server.port())) {
            client.setSoTimeout(10000);
            String request = "PROXY TCP4 127.0.0.1 127.0.0.1 1234 80\r\n"
                    + "GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n";
            client.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            var reader = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
            assertThat(reader.readLine(), startsWith("HTTP/1.1 204"));
        } finally {
            server.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void idleKeepAliveConnectionCanBeReusedAfterReadTimeout(boolean useNio) throws Exception {
        var server = server(useNio).build().start();
        try (var client = new Socket("127.0.0.1", server.port())) {
            client.setSoTimeout(10000);
            send(client, GET + "\r\n");
            readResponse(client);
            Thread.sleep(READ_TIMEOUT.multipliedBy(3));
            send(client, GET + "\r\n");
            readResponse(client);
        } finally {
            server.stop();
        }
    }

    private static void assertRequestTimeout(boolean useNio, PendingRead pending) throws Exception {
        var observation = new TimeoutObservation();
        var firstByte = new AtomicInteger(-1);
        // A single selector runs before the first socket read. Queue input before starting the read timeout
        // so a delayed client thread cannot turn the test into a timeout waiting for the first byte.
        var sent = new CompletableFuture<Void>();
        var http1 = Http1ConnectionSelector.builder().config(Http1Config.create()).build();
        var selector = mock(ServerConnectionSelector.class);
        when(selector.supportedApplicationProtocols()).thenReturn(http1.supportedApplicationProtocols());
        when(selector.connection(any())).thenAnswer(invocation -> {
            sent.get(30, TimeUnit.SECONDS);
            return http1.connection(invocation.getArgument(0));
        });
        var server = WebServer.builder()
                .host("127.0.0.1")
                .port(0)
                .useNio(useNio)
                .connectionSelectorProvidersDiscoverServices(false)
                .addConnectionSelector(selector)
                .addFeature(observation)
                .idleConnectionTimeout(Duration.ofMinutes(5))
                .connectionOptions(options -> options.readTimeout(Duration.ofSeconds(2)))
                .routing(routing -> routing
                        .get("/", (_, res) -> res.status(Status.NO_CONTENT_204).send())
                        .post("/", (req, res) -> {
                            var input = req.content().inputStream();
                            firstByte.set(input.read());
                            input.readAllBytes();
                            res.status(Status.NO_CONTENT_204).send();
                        }))
                .build()
                .start();
        try (var client = new Socket("127.0.0.1", server.port())) {
            client.setSoTimeout(30000);
            boolean reuse = pending == PendingRead.REUSED_HEADERS;
            send(client, reuse ? GET + "\r\n" : pending.request);
            sent.complete(null);
            if (reuse) {
                readResponse(client);
                send(client, pending.request);
            }

            // Leave the client open. The server reports the reason independently of TCP EOF or reset.
            assertThat("Server closed the connection for a read timeout",
                       observation.closed.get(30, TimeUnit.SECONDS), is(ConnectionOutcome.TIMEOUT));
            assertThat("Server parsed the incomplete request's prologue",
                       observation.requests, is(reuse ? 2 : 1));
            if (pending == PendingRead.FIXED_LENGTH || pending == PendingRead.CHUNKED) {
                assertThat("Handler read the entity prefix before the timeout", firstByte.get(), is((int) 'a'));
            }
        } finally {
            sent.cancel(false);
            server.stop();
        }
    }

    private static void send(Socket client, String request) throws IOException {
        client.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
        client.getOutputStream().flush();
    }

    private static void readResponse(Socket client) throws IOException {
        var reader = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
        assertThat(reader.readLine(), startsWith("HTTP/1.1 204"));
        String header = reader.readLine();
        while (header != null && !header.isEmpty()) {
            assertThat("Response must allow connection reuse", header.equalsIgnoreCase("Connection: close"), is(false));
            header = reader.readLine();
        }
        assertThat("Complete response headers", header, notNullValue());
    }

    private static WebServerConfig.Builder server(boolean useNio) {
        return WebServer.builder()
                .host("127.0.0.1")
                .port(0)
                .useNio(useNio)
                .idleConnectionTimeout(Duration.ofMinutes(5))
                .connectionOptions(SocketOptions.builder().readTimeout(READ_TIMEOUT))
                .routing(routing -> routing.get("/", (_, res) -> res.status(Status.NO_CONTENT_204).send()));
    }

    private static WebServer proxyServer(Duration timeout) {
        return server(true)
                .connectionOptions(SocketOptions.builder().readTimeout(timeout))
                .proxyProtocol(proxy -> proxy.trustedProxies(AllowList.builder().addAllowed("127.0.0.1").build()))
                .build()
                .start();
    }

    private enum PendingRead {
        HEADERS(GET + "X-Test: a"),
        REUSED_HEADERS(GET + "X-Test: a"),
        FIXED_LENGTH(POST + "Content-Length: 3\r\n\r\na"),
        CHUNKED(POST + "Transfer-Encoding: chunked\r\n\r\n3\r\na");

        private final String request;

        PendingRead(String request) {
            this.request = request;
        }
    }

    private static final class TimeoutObservation implements ServerFeature, ObserverLifecycle, ConnectionObservation {
        private final CompletableFuture<ConnectionOutcome> closed = new CompletableFuture<>();
        private int requests;

        @Override
        public String name() {
            return "read-timeout-test";
        }

        @Override
        public String type() {
            return name();
        }

        @Override
        public void setup(ServerFeatureContext context) {
            assertThat(HttpTransportObserverSupport.addObserver(context, WebServer.DEFAULT_SOCKET_NAME, this), is(true));
        }

        @Override
        public HttpTransportObserver start() {
            return (_, _, _) -> this;
        }

        @Override
        public CompletionStage<Void> stop() {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public HandshakeObservation handshakeStarted() {
            return HandshakeObservation.noop();
        }

        @Override
        public void protocolSelected(String protocol) {
        }

        @Override
        public StreamObservation streamOpened(Direction direction, Initiator initiator) {
            requests++;
            return StreamObservation.noop();
        }

        @Override
        public void close(ConnectionOutcome outcome) {
            closed.complete(outcome);
        }
    }
}
