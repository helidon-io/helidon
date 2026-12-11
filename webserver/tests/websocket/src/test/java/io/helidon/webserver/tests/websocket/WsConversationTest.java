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

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import io.helidon.webserver.WebServer;
import io.helidon.webserver.websocket.WsRouting;

import org.junit.jupiter.api.Test;

import static io.helidon.webserver.tests.websocket.WsAction.Operation.RCV;
import static io.helidon.webserver.tests.websocket.WsAction.OperationType.BINARY;
import static io.helidon.webserver.tests.websocket.WsAction.OperationType.TEXT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WsConversationTest {
    private static final long WAIT_SECONDS = 10L;

    @Test
    void testConversation1() throws Exception {
        testConversation(WsConversation.fromString("SND TEXT 'hi'\n"));
    }

    @Test
    void testConversation100() throws Exception {
        testConversation(WsConversation.createRandom(100, 100));
    }

    @Test
    void testConversation1000() throws Exception {
        testConversation(WsConversation.createRandom(1000, 1000));
    }

    @Test
    void textCallbacksAssembleCompleteMessages() {
        var listener = new WsConversationClient.WsConversationListener();
        listener.onText(null, "first", false);
        assertThat(listener.received.isEmpty(), is(true));
        listener.onText(null, "second", true);
        assertThat(listener.received.remove(), is(new WsAction(RCV, TEXT, "firstsecond")));
        listener.onText(null, "third", true);
        assertThat(listener.received.remove(), is(new WsAction(RCV, TEXT, "third")));
    }

    @Test
    void binaryCallbacksAssembleBytesBeforeDecoding() {
        var listener = new WsConversationClient.WsConversationListener();
        byte[] bytes = "a€b".getBytes(UTF_8);
        listener.onBinary(null, ByteBuffer.wrap(bytes, 0, 2), false);
        assertThat(listener.received.isEmpty(), is(true));
        listener.onBinary(null, ByteBuffer.wrap(bytes, 2, bytes.length - 2), true);
        assertThat(listener.received.remove(), is(new WsAction(RCV, BINARY, "a€b")));
        listener.onBinary(null, ByteBuffer.wrap("next".getBytes(UTF_8)), true);
        assertThat(listener.received.remove(), is(new WsAction(RCV, BINARY, "next")));
    }

    @Test
    void closeReportsTransportFailureAfterFinalMessage() {
        WebSocket socket = mock(WebSocket.class);
        var listener = new WsConversationClient.WsConversationListener();
        var client = new WsConversationClient(socket, listener, WsConversation.fromString("RCV TEXT 'done'"));
        listener.onText(socket, "done", true);
        client.run();

        when(socket.isInputClosed()).thenReturn(true);
        when(socket.isOutputClosed()).thenReturn(true);
        var transportFailure = new IOException("connection lost after final message");
        listener.onError(socket, transportFailure);

        var failure = assertThrows(IllegalStateException.class, client::close);
        assertThat(failure.getCause().getCause(), sameInstance(transportFailure));
    }

    @Test
    void messageMismatchReportsTheFirstAction() {
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> testConversation(WsConversation.fromString("SND TEXT 'unexpected'"),
                                       WsConversation.fromString("RCV TEXT 'expected'")));
        assertThat(failure.getCause().getMessage(), containsString("expected"));
        assertThat(failure.getCause().getMessage(), containsString("unexpected"));
    }

    private static void testConversation(WsConversation conversation) throws Exception {
        testConversation(conversation, conversation.dual());
    }

    private static void testConversation(WsConversation conversation, WsConversation clientConversation) throws Exception {
        var service = new WsConversationService(conversation);
        WebServer server = WebServer.builder()
                .port(0)
                .addRouting(WsRouting.builder().endpoint("/conversation", service))
                .build()
                .start();
        try (HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(WAIT_SECONDS))
                .build()) {
            var listener = new WsConversationClient.WsConversationListener();
            WebSocket socket = httpClient.newWebSocketBuilder()
                    .buildAsync(URI.create("ws://localhost:" + server.port() + "/conversation"), listener)
                    .get(WAIT_SECONDS, TimeUnit.SECONDS);
            try (var client = new WsConversationClient(socket, listener, clientConversation)) {
                try {
                    client.run();
                } catch (RuntimeException e) {
                    try {
                        service.await();
                    } catch (Exception serverFailure) {
                        e.addSuppressed(serverFailure);
                    }
                    throw e;
                }
                service.await();
            }
        } finally {
            server.stop();
        }
    }
}
