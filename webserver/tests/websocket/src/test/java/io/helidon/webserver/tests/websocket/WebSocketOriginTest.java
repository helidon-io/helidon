/*
 * Copyright (c) 2022, 2026 Oracle and/or its affiliates.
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

package io.helidon.webserver.tests.websocket;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;
import io.helidon.webserver.Router;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http1.Http1Config;
import io.helidon.webserver.http1.Http1ConnectionSelector;
import io.helidon.webserver.websocket.WsConfig;
import io.helidon.websocket.WsListener;
import io.helidon.websocket.WsSession;
import io.helidon.webserver.websocket.WsRouting;
import io.helidon.webserver.websocket.WsUpgrader;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@ServerTest
class WebSocketOriginTest {
    private static final String ALLOWED_ORIGIN = "http://allowed.example";
    private static final String BLOCKED_ORIGIN = "http://blocked.example";
    private final HttpClient client;
    private final WebServer webServer;

    public WebSocketOriginTest(WebServer webServer) {
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        this.webServer = webServer;
    }

    @SetUpServer
    static void updateServer(WebServerConfig.Builder builder) {
        builder.addConnectionSelector(Http1ConnectionSelector.builder()
                                              .config(Http1Config.create())
                                              .addUpgrader(WsUpgrader.create(WsConfig.builder()
                                                                                     .addOrigin(ALLOWED_ORIGIN)
                                                                                     .build()))
                                              .build());
    }

    @SetUpRoute
    static void routing(Router.RouterBuilder<?> router) {
        router.addRouting(WsRouting.builder()
                                  .endpoint("/single", WebSocketOriginTest::single));
    }

    /**
     * Verify that an allowlisted origin is accepted.
     */
    @Test
    void testSingle() throws ExecutionException, InterruptedException, TimeoutException {
        int port = webServer.port();
        OriginTestListener listener = new OriginTestListener();

        WebSocket webSocket = client.newWebSocketBuilder()
                .header("Origin", ALLOWED_ORIGIN)
                .buildAsync(URI.create("ws://localhost:" + port + "/single"),
                            listener)
                .get(5, TimeUnit.SECONDS);
        listener.verifyEcho(webSocket);
    }

    /**
     * Verify that a non-allowlisted origin is rejected.
     */
    @Test
    void testRejectedOrigin() {
        int port = webServer.port();
        CompletableFuture<WebSocket> future = client.newWebSocketBuilder()
                .header("Origin", BLOCKED_ORIGIN)
                .buildAsync(URI.create("ws://localhost:" + port + "/single"),
                            new WebSocket.Listener() {
                            });

        ExecutionException exception = assertThrows(ExecutionException.class,
                                                    () -> future.get(5, TimeUnit.SECONDS));
        assertThat(exception.getCause(), instanceOf(WebSocketHandshakeException.class));
        WebSocketHandshakeException handshakeException = (WebSocketHandshakeException) exception.getCause();
        assertThat(handshakeException.getResponse().statusCode(), is(403));
    }

    /**
     * Verify that same-host origins are still rejected when an explicit allowlist is configured.
     */
    @Test
    void testSameHostNotAllowlistedRejected() {
        int port = webServer.port();
        CompletableFuture<WebSocket> future = client.newWebSocketBuilder()
                .header("Origin", "http://localhost:" + port)
                .buildAsync(URI.create("ws://localhost:" + port + "/single"),
                            new WebSocket.Listener() {
                            });

        ExecutionException exception = assertThrows(ExecutionException.class,
                                                    () -> future.get(5, TimeUnit.SECONDS));
        assertThat(exception.getCause(), instanceOf(WebSocketHandshakeException.class));
        WebSocketHandshakeException handshakeException = (WebSocketHandshakeException) exception.getCause();
        assertThat(handshakeException.getResponse().statusCode(), is(403));
    }

    /**
     * Verify that requests without an origin header are allowed.
     */
    @Test
    void testMissingOriginAllowed() throws ExecutionException, InterruptedException, TimeoutException {
        int port = webServer.port();
        OriginTestListener listener = new OriginTestListener();

        WebSocket webSocket = client.newWebSocketBuilder()
                .buildAsync(URI.create("ws://localhost:" + port + "/single"),
                            listener)
                .get(5, TimeUnit.SECONDS);
        listener.verifyEcho(webSocket);
    }

    private static WsListener single() {
        return new WsListener() {
            @Override
            public void onMessage(WsSession session, String text, boolean last) {
                String response = text.toUpperCase(Locale.ROOT);
                int middle = response.length() / 2;
                session.send(response.substring(0, middle), false);
                session.send(response.substring(middle), true);
            }
        };
    }
}
