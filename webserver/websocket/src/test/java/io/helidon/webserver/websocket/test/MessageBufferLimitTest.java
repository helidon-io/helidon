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

package io.helidon.webserver.websocket.test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.webserver.WebServer;
import io.helidon.webserver.websocket.WebSocketRouting;

import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerEndpointConfig;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.MatcherAssert.assertThat;

public class MessageBufferLimitTest {
    private static final int LIMIT = 1024 * 1024;
    private static final int FRAGMENT_SIZE = LIMIT / 2;
    private static final int TIMEOUT_SECONDS = 10;

    @Test
    void defaultSessionLimits() throws Exception {
        try (var connection = new Connection(false, 0)) {
            Session session = connection.endpoint.opened.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertThat(session.getMaxTextMessageBufferSize(), is(LIMIT));
            assertThat(session.getMaxBinaryMessageBufferSize(), is(LIMIT));
        }
    }

    @Test
    void textAtDefaultLimitAndBufferReset() throws Exception {
        acceptsDefaultLimit(false);
    }

    @Test
    void binaryAtDefaultLimitAndBufferReset() throws Exception {
        acceptsDefaultLimit(true);
    }

    @Test
    void textOverDefaultLimitClosesBeforeFinalFragment() throws Exception {
        rejectsUnfinishedMessage(false);
    }

    @Test
    void binaryOverDefaultLimitClosesBeforeFinalFragment() throws Exception {
        rejectsUnfinishedMessage(true);
    }

    @Test
    void sessionTextLimitOverride() throws Exception {
        acceptsOverride(false);
    }

    @Test
    void sessionBinaryLimitOverride() throws Exception {
        acceptsOverride(true);
    }

    private static void acceptsDefaultLimit(boolean binary) throws Exception {
        try (var connection = new Connection(binary, 0)) {
            for (int message = 0; message < 2; message++) {
                connection.send(FRAGMENT_SIZE, false).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                connection.send(FRAGMENT_SIZE, true).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                assertThat(connection.endpoint.awaitMessage(), is(LIMIT));
            }
            assertThat(connection.endpoint.completedMessages.get(), is(2));
        }
    }

    private static void rejectsUnfinishedMessage(boolean binary) throws Exception {
        try (var connection = new Connection(binary, 0)) {
            connection.send(FRAGMENT_SIZE, false).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            connection.send(FRAGMENT_SIZE, false).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            var overflowSend = connection.send(1, false);
            // A peer close may race completion of the write that exceeded the limit.
            overflowSend.handle((socket, error) -> null).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            // A pong witnesses that the peer processed the preceding unfinished fragments.
            var pingSend = connection.socket.sendPing(ByteBuffer.wrap(new byte[] {1}));
            assertThat("An oversized unfinished message must close with MESSAGE_TOO_BIG",
                       connection.listener.closeOrPong.get(TIMEOUT_SECONDS, TimeUnit.SECONDS), is(1009));
            pingSend.handle((socket, error) -> null).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertThat(connection.endpoint.completedMessages.get(), is(0));
        }
    }

    private static void acceptsOverride(boolean binary) throws Exception {
        try (var connection = new Connection(binary, 2 * LIMIT)) {
            connection.send(FRAGMENT_SIZE, false).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            connection.send(FRAGMENT_SIZE, false).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            connection.send(1, true).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertThat(connection.endpoint.awaitMessage(), is(LIMIT + 1));
        }
    }

    private static class Connection implements AutoCloseable {
        private final BufferEndpoint endpoint;
        private final ClientListener listener;
        private final WebServer server;
        private final WebSocket socket;
        private final boolean binary;

        private Connection(boolean binary, int override) throws Exception {
            this.binary = binary;
            endpoint = new BufferEndpoint(binary, override);
            listener = new ClientListener(endpoint.messages);
            var config = ServerEndpointConfig.Builder.create(BufferEndpoint.class, "/buffer")
                    .configurator(new ServerEndpointConfig.Configurator() {
                        @Override
                        public <T> T getEndpointInstance(Class<T> endpointClass) {
                            return endpointClass.cast(endpoint);
                        }
                    })
                    .build();
            server = WebServer.builder()
                    .host("localhost")
                    .port(0)
                    .addRouting(WebSocketRouting.builder().endpoint("/tyrus", config).build())
                    .build();
            WebSocket connected = null;
            try {
                server.start().toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                connected = HttpClient.newHttpClient().newWebSocketBuilder()
                        .connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                        .buildAsync(URI.create("ws://localhost:" + server.port() + "/tyrus/buffer"), listener)
                        .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                endpoint.opened.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                socket = connected;
            } catch (Exception e) {
                if (connected != null) {
                    connected.abort();
                }
                server.shutdown().await(Duration.ofSeconds(TIMEOUT_SECONDS));
                throw e;
            }
        }

        @Override
        public void close() {
            socket.abort();
            server.shutdown().await(Duration.ofSeconds(TIMEOUT_SECONDS));
        }

        private CompletableFuture<WebSocket> send(int size, boolean last) {
            return binary ? socket.sendBinary(ByteBuffer.allocate(size), last) : socket.sendText("x".repeat(size), last);
        }
    }

    public static class BufferEndpoint extends Endpoint {
        private final CompletableFuture<Session> opened = new CompletableFuture<>();
        private final BlockingQueue<Object> messages = new LinkedBlockingQueue<>();
        private final AtomicInteger completedMessages = new AtomicInteger();
        private final boolean binary;
        private final int override;

        private BufferEndpoint(boolean binary, int override) {
            this.binary = binary;
            this.override = override;
        }

        @Override
        public void onOpen(Session session, EndpointConfig config) {
            if (override > 0) {
                session.setMaxTextMessageBufferSize(override);
                session.setMaxBinaryMessageBufferSize(override);
            }
            if (binary) {
                session.addMessageHandler(ByteBuffer.class, (MessageHandler.Whole<ByteBuffer>) message -> {
                    completedMessages.incrementAndGet();
                    messages.add(message.remaining());
                });
            } else {
                session.addMessageHandler(String.class, (MessageHandler.Whole<String>) message -> {
                    completedMessages.incrementAndGet();
                    messages.add(message.length());
                });
            }
            opened.complete(session);
        }

        @Override
        public void onError(Session session, Throwable error) {
            opened.completeExceptionally(error);
            messages.add(error);
        }

        private int awaitMessage() throws Exception {
            Object result = messages.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertThat("Completed message or endpoint failure", result, notNullValue());
            if (result instanceof Throwable error) {
                throw new ExecutionException(error);
            }
            return (Integer) result;
        }
    }

    private static class ClientListener implements WebSocket.Listener {
        private final CompletableFuture<Integer> closeOrPong = new CompletableFuture<>();
        private final BlockingQueue<Object> messages;

        private ClientListener(BlockingQueue<Object> messages) {
            this.messages = messages;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closeOrPong.complete(statusCode);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<?> onPong(WebSocket webSocket, ByteBuffer message) {
            closeOrPong.complete(-1);
            webSocket.request(1);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            closeOrPong.completeExceptionally(error);
            messages.add(error);
        }
    }
}
