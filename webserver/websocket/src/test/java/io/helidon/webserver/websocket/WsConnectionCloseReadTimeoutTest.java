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

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.concurrency.limits.FixedLimit;
import io.helidon.http.Headers;
import io.helidon.http.HttpPrologue;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.websocket.WsCloseCodes;
import io.helidon.websocket.WsListener;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WsConnectionCloseReadTimeoutTest {
    private final ConnectionContext ctx = mock(ConnectionContext.class);
    private final DataWriter writer = mock(DataWriter.class);
    // Client Close with no payload and a zero masking key.
    private final AtomicReference<byte[]> input = new AtomicReference<>(new byte[] {(byte) 0x88, (byte) 0x80, 0, 0, 0, 0});

    @Test
    void serverCloseTimesPendingReadUntilReply() throws Exception {
        assertCloseReplyWait(true);
    }

    @Test
    void disconnectReleasesCloseReplyWait() throws Exception {
        assertCloseReplyWait(false);
    }

    @Test
    void failedCloseWriteReleasesIdleProtection() {
        var connection = connection();
        var failure = new IllegalStateException("write failed");
        doAnswer(_ -> {
            assertThat("idle sweep during the Close write",
                       connection.tryClaimIdleTimeout(Duration.ZERO, () -> true), is(false));
            throw failure;
        }).when(writer).writeNow(any(BufferData.class));
        doAnswer(_ -> {
            awaitClockTick();
            assertThat("reader is idle before Close", connection.idleTime().isPositive(), is(true));
            assertThat(assertThrows(IllegalStateException.class, () -> connection.close(WsCloseCodes.NORMAL_CLOSE, "done")),
                       sameInstance(failure));
            awaitClockTick();
            assertThat("idle sweep after the failed write",
                       connection.tryClaimIdleTimeout(Duration.ZERO, () -> true), is(true));
            return null;
        }).when(ctx).awaitNextMessage();

        connection.handle(FixedLimit.create());
        verify(writer).writeNow(any(BufferData.class));
        verify(ctx, never()).readDemand(anyBoolean());
    }

    @Test
    void replyToPeerCloseDoesNotWaitForAnotherClose() {
        var connection = connection();
        connection.handle(FixedLimit.create());
        verify(writer).writeNow(any(BufferData.class));
        verify(ctx, never()).readDemand(anyBoolean());
    }

    @Test
    void peerReplyDuringCloseWriteEndsTheWait() throws Exception {
        var connection = connection();
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(_ -> {
            writing.countDown();
            assertThat("writer released", release.await(5, TimeUnit.SECONDS), is(true));
            return null;
        }).when(writer).writeNow(any(BufferData.class));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var close = executor.submit(() -> connection.close(WsCloseCodes.NORMAL_CLOSE, "done"));
            try {
                assertThat("server Close write started", writing.await(5, TimeUnit.SECONDS), is(true));
                var handler = executor.submit(() -> connection.handle(FixedLimit.create()));
                handler.get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            close.get(5, TimeUnit.SECONDS);
        }
        verify(ctx, never()).readDemand(anyBoolean());
    }

    private void assertCloseReplyWait(boolean peerReplies) throws Exception {
        var connection = connection();
        var reading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(_ -> {
            reading.countDown();
            assertThat("reader released", release.await(5, TimeUnit.SECONDS), is(true));
            return null;
        }).when(ctx).awaitNextMessage();

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var handler = executor.submit(() -> connection.handle(FixedLimit.create()));
            try {
                assertThat("reader entered the idle wait", reading.await(5, TimeUnit.SECONDS), is(true));
                verify(ctx, never()).readDemand(anyBoolean());
                connection.close(WsCloseCodes.NORMAL_CLOSE, "done");
                connection.close(WsCloseCodes.NORMAL_CLOSE, "done");
                var order = inOrder(writer, ctx);
                order.verify(writer).writeNow(any(BufferData.class));
                order.verify(ctx).readDemand(true);
                awaitClockTick();
                assertThat("idle sweep while waiting for the peer's Close",
                           connection.tryClaimIdleTimeout(Duration.ZERO, () -> true), is(false));
                if (!peerReplies) {
                    input.set(null);
                }
            } finally {
                release.countDown();
            }
            if (peerReplies) {
                handler.get(5, TimeUnit.SECONDS);
            } else {
                var failure = assertThrows(ExecutionException.class, () -> handler.get(5, TimeUnit.SECONDS));
                assertThat(failure.getCause(), instanceOf(CloseConnectionException.class));
            }
        }
        verify(ctx).readDemand(true);
        verify(ctx).readDemand(false);
    }

    private static void awaitClockTick() {
        long start = System.nanoTime();
        while (System.nanoTime() == start) {
            Thread.onSpinWait();
        }
    }

    private WsConnection connection() {
        when(ctx.dataReader()).thenReturn(DataReader.create(() -> input.getAndSet(null)));
        when(ctx.dataWriter()).thenReturn(writer);
        return WsConnection.create(ctx, mock(HttpPrologue.class), mock(Headers.class), "key",
                                   mock(WsListener.class), WsConfig.create());
    }
}
