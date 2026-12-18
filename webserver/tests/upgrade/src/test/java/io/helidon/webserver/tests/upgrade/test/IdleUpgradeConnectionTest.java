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

package io.helidon.webserver.tests.upgrade.test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import io.helidon.common.socket.SocketOptions;
import io.helidon.webserver.Router;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;
import io.helidon.webserver.websocket.WsRouting;
import io.helidon.websocket.WsListener;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

@ServerTest
class IdleUpgradeConnectionTest {
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(1);

    @SetUpServer
    static void setup(WebServerConfig.Builder server) {
        server.useNio(true)
                .connectionOptions(SocketOptions.builder().readTimeout(READ_TIMEOUT));
    }

    @SetUpRoute
    static void routing(HttpRouting.Builder routing) {
        routing.get("/connection", (req, res) -> res.send(req.socketId()));
        routing.get("/delayed-response", (req, res) -> {
            Thread.sleep(READ_TIMEOUT.multipliedBy(3));
            res.send(req.socketId());
        });
    }

    @SetUpRoute
    static void webSocketRouting(Router.RouterBuilder<?> router) {
        router.addRouting(WsRouting.builder().endpoint("/ws", new WsListener() { }));
    }

    @Test
    void http2ReusesConnectionAfterReadTimeout(URI uri) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(uri.resolve("/connection"))
                    .version(HttpClient.Version.HTTP_2)
                    .timeout(Duration.ofSeconds(10))
                    .build();
            var first = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(first.version(), is(HttpClient.Version.HTTP_2));
            assertThat(first.statusCode(), is(200));

            Thread.sleep(READ_TIMEOUT.multipliedBy(3));
            var second = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(second.version(), is(HttpClient.Version.HTTP_2));
            assertThat(second.statusCode(), is(200));
            assertThat("Same HTTP/2 connection", second.body(), is(first.body()));

            var delayed = HttpRequest.newBuilder(request, (name, value) -> true)
                    .uri(uri.resolve("/delayed-response"))
                    .build();
            var response = client.send(delayed, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode(), is(200));
            assertThat("Same connection while producing a response", response.body(), is(first.body()));
        }
    }

    @Test
    void webSocketCanCloseNormallyAfterReadTimeout(WebServer server) throws Exception {
        var closed = new CompletableFuture<Integer>();
        try (var client = HttpClient.newHttpClient()) {
            var socket = client.newWebSocketBuilder()
                    .buildAsync(URI.create("ws://localhost:" + server.port() + "/ws"), new WebSocket.Listener() {
                        @Override
                        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                            closed.complete(statusCode);
                            return null;
                        }
                    })
                    .get(10, TimeUnit.SECONDS);
            try {
                Thread.sleep(READ_TIMEOUT.multipliedBy(3));
                socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
                assertThat(closed.get(10, TimeUnit.SECONDS), is(WebSocket.NORMAL_CLOSURE));
            } finally {
                socket.abort();
            }
        }
    }
}
