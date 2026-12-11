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

package io.helidon.webserver.websocket;

import java.io.Serial;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.concurrency.limits.FixedLimit;
import io.helidon.common.concurrency.limits.LimitAlgorithm;
import io.helidon.common.socket.PeerInfo;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ListenerContext;
import io.helidon.webserver.Router;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.DirectHandlers;
import io.helidon.webserver.http1.Http1Config;
import io.helidon.webserver.http1.Http1ConnectionSelector;
import io.helidon.webserver.spi.ServerConnection;
import io.helidon.websocket.WsListener;
import io.helidon.websocket.WsSession;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WsQueuedAdmissionTest {
    private static final long TEST_TIMEOUT_SECONDS = 5;

    @Test
    void writeTimeoutReleasesUpgradedConnectionWhileFrameRemainsQueued() throws Exception {
        CountDownLatch readingFrame = new CountDownLatch(1);
        CountDownLatch supplyFrame = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        DataReader reader = DataReader.create(() -> {
            if (reads.getAndIncrement() == 0) {
                return """
                        GET /queued HTTP/1.1\r
                        Host: localhost\r
                        Connection: Upgrade\r
                        Upgrade: websocket\r
                        Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r
                        Sec-WebSocket-Version: 13\r
                        \r
                        """.getBytes(StandardCharsets.US_ASCII);
            }
            readingFrame.countDown();
            await(supplyFrame);
            return new byte[] {(byte) 0x81, (byte) 0x81, 0, 0, 0, 0, 'x'};
        });
        AtomicInteger messages = new AtomicInteger();
        WsListener listener = new WsListener() {
            @Override
            public void onMessage(WsSession session, String text, boolean last) {
                messages.incrementAndGet();
            }
        };
        AtomicBoolean timedOut = new AtomicBoolean();
        ConnectionContext ctx = context(reader, listener, timedOut);
        ServerConnection connection = Http1ConnectionSelector.builder()
                .config(Http1Config.create())
                .addUpgrader(WsUpgrader.create(WsConfig.create()))
                .build()
                .connection(ctx);
        QueuedSemaphore requestSemaphore = new QueuedSemaphore();
        FixedLimit requestLimit = FixedLimit.builder()
                .semaphore(requestSemaphore)
                .queueLength(1)
                .queueTimeout(Duration.ofMinutes(1))
                .build();
        Semaphore connectionSemaphore = new Semaphore(1);
        FixedLimit connectionLimit = FixedLimit.create(connectionSemaphore);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread handler = Thread.ofVirtual().unstarted(() -> {
            try {
                connectionLimit.run(() -> {
                    try {
                        connection.handle(requestLimit);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Connection handler interrupted", e);
                    }
                });
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        LimitAlgorithm.Token heldRequest = null;
        handler.start();
        try {
            assertThat("WebSocket upgrade completed before holding request capacity",
                       readingFrame.await(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS), is(true));
            LimitAlgorithm.Outcome outcome = requestLimit.tryAcquireOutcome(false);
            assertThat("Request capacity is available after onOpen", outcome,
                       instanceOf(LimitAlgorithm.Outcome.Accepted.class));
            heldRequest = ((LimitAlgorithm.Outcome.Accepted) outcome).token();
            supplyFrame.countDown();
            assertThat("Frame admission reached the queued semaphore wait",
                       requestSemaphore.waiting.await(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS), is(true));
            timedOut.set(true);
            connection.onWriteTimeout();
            handler.join(TimeUnit.SECONDS.toMillis(TEST_TIMEOUT_SECONDS));

            assertAll(
                    () -> assertThat("Connection handler exited while request capacity was held", handler.isAlive(), is(false)),
                    () -> assertThat("Connection slot returned before releasing the held request",
                                     connectionSemaphore.availablePermits(), is(1)),
                    () -> assertThat("Request capacity stays occupied by the test", requestSemaphore.availablePermits(), is(0)),
                    () -> assertThat("Queued frame was never dispatched", messages.get(), is(0)),
                    () -> assertThat("Timeout terminates the protocol handler", failure.get(),
                                     instanceOf(CloseConnectionException.class)));
        } finally {
            supplyFrame.countDown();
            if (heldRequest != null) {
                heldRequest.ignore();
            }
            handler.interrupt();
            handler.join(TimeUnit.SECONDS.toMillis(TEST_TIMEOUT_SECONDS));
        }
        assertThat("Connection handler terminated during cleanup", handler.isAlive(), is(false));
    }

    private static ConnectionContext context(DataReader reader, WsListener listener, AtomicBoolean timedOut) {
        ListenerContext listenerContext = mock(ListenerContext.class);
        when(listenerContext.config()).thenReturn(WebServer.builder().writeTimeout(Duration.ofSeconds(1)).buildPrototype());
        when(listenerContext.contentEncodingContext()).thenReturn(ContentEncodingContext.create());
        when(listenerContext.directHandlers()).thenReturn(DirectHandlers.create());
        ConnectionContext ctx = mock(ConnectionContext.class);
        when(ctx.listenerContext()).thenReturn(listenerContext);
        when(ctx.dataReader()).thenReturn(reader);
        when(ctx.dataWriter()).thenReturn(mock(DataWriter.class));
        when(ctx.router()).thenReturn(Router.builder()
                                             .addRouting(WsRouting.builder().endpoint("/queued", listener))
                                             .build());
        PeerInfo peer = mock(PeerInfo.class);
        when(ctx.remotePeer()).thenReturn(peer);
        when(ctx.localPeer()).thenReturn(peer);
        when(ctx.writeTimedOut()).thenAnswer(_ -> timedOut.get());
        return ctx;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat("Test released the inbound frame", latch.await(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS), is(true));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while supplying the frame", e);
        }
    }

    private static final class QueuedSemaphore extends Semaphore {
        @Serial
        private static final long serialVersionUID = 1L;
        private final CountDownLatch waiting = new CountDownLatch(1);

        private QueuedSemaphore() {
            super(1);
        }

        @Override
        public boolean tryAcquire(long timeout, TimeUnit unit) throws InterruptedException {
            waiting.countDown();
            return super.tryAcquire(timeout, unit);
        }
    }
}
