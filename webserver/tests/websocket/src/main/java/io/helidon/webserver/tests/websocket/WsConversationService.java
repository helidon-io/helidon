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

import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

import io.helidon.common.buffers.BufferData;
import io.helidon.websocket.WsListener;
import io.helidon.websocket.WsSession;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * A websocket service that is driven by a conversation instance.
 */
class WsConversationService implements WsListener {
    private static final Long WAIT_SECONDS = 10L;
    private static final Logger LOGGER = Logger.getLogger(WsConversationService.class.getName());

    private final WsConversation conversation;
    private final BlockingQueue<WsAction> received = new LinkedBlockingQueue<>();
    private final CompletableFuture<Void> completed = new CompletableFuture<>();
    private volatile Thread worker;

    WsConversationService(WsConversation conversation) {
        this.conversation = Objects.requireNonNull(conversation);
    }

    @Override
    public void onOpen(WsSession session) {
        worker = Thread.ofVirtual().unstarted(() -> {
            try {
                var actions = conversation.actions();
                while (actions.hasNext()) {
                    WsAction action = actions.next();
                    switch (action.op) {
                        case SND -> sendMessage(action, session);
                        case RCV -> waitMessage(action);
                    }
                }
                completed.complete(null);
            } catch (Throwable t) {
                completed.completeExceptionally(t);
                session.terminate();
            }
        });
        worker.start();
    }

    @Override
    public void onClose(WsSession session, int status, String reason) {
        fail(new IllegalStateException("Connection closed before the server conversation completed"));
    }

    @Override
    public void onMessage(WsSession session, String text, boolean last) {
        received.add(new WsAction(WsAction.Operation.RCV, WsAction.OperationType.TEXT, text));
    }

    @Override
    public void onMessage(WsSession session, BufferData buffer, boolean last) {
        int n = buffer.available();
        received.add(new WsAction(WsAction.Operation.RCV, WsAction.OperationType.BINARY, buffer.readString(n, UTF_8)));
    }

    @Override
    public void onError(WsSession session, Throwable t) {
        fail(t);
    }

    void await() throws Exception {
        completed.get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    private void fail(Throwable failure) {
        if (completed.completeExceptionally(failure) && worker != null) {
            worker.interrupt();
        }
    }

    private void sendMessage(WsAction action, WsSession session) {
        switch (action.opType) {
            case TEXT -> session.send(action.message, true);
            case BINARY -> session.send(BufferData.create(action.message.getBytes(UTF_8)), true);
        }
        LOGGER.log(Level.FINE, () -> "Server: " + action);
    }

    private void waitMessage(WsAction action) throws InterruptedException {
        LOGGER.log(Level.FINE, () -> "Server: " + action);
        WsAction actual = received.poll(WAIT_SECONDS, TimeUnit.SECONDS);
        if (!action.equals(actual)) {
            throw new IllegalStateException("Server expected " + action + " but received " + actual);
        }
    }
}
