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

package io.helidon.http.http2;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(15)
class Http2InboundCreditClaimTest {
    private static final int FRAME = 16 * 1024;
    private static final int WINDOW = 4 * FRAME;

    @Test
    void overlappingReturnsPublishEachByteOnlyOnce() throws Exception {
        CountDownLatch firstPublished = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        List<Integer> updates = new CopyOnWriteArrayList<>();
        WindowSize.Inbound inbound = inbound(WINDOW, (streamId, update) -> {
            assertThat(streamId, is(0));
            updates.add(update.windowSizeIncrement());
            if (first.getAndSet(false)) {
                firstPublished.countDown();
                await(releaseFirst);
            }
        });
        debitFrames(inbound, 4);
        inbound.incrementWindowSize(FRAME);
        inbound.incrementWindowSize(FRAME);
        assertThat(updates, is(List.of()));

        try (var executor = Executors.newFixedThreadPool(2)) {
            List<Future<Long>> returns = new ArrayList<>();
            try {
                Future<Long> third = executor.submit(() -> inbound.incrementWindowSize(FRAME));
                returns.add(third);
                assertThat(firstPublished.await(5, TimeUnit.SECONDS), is(true));
                assertThat(updates, is(List.of(3 * FRAME)));
                Future<Long> fourth = executor.submit(() -> inbound.incrementWindowSize(FRAME));
                returns.add(fourth);
                // The callback stays blocked until the overlapping return has completed.
                assertThat(fourth.get(5, TimeUnit.SECONDS), is((long) WINDOW));
                assertThat(releaseFirst.getCount(), is(1L));
                releaseFirst.countDown();
                assertThat(third.get(5, TimeUnit.SECONDS), is(3L * FRAME));

                debitFrames(inbound, 2);
                inbound.incrementWindowSize(FRAME);
                inbound.incrementWindowSize(FRAME);

                assertThat(inbound.getRemainingWindowSize(), is(WINDOW));
                assertThat("six consumed frames return exactly six frames of credit",
                           updates.stream().mapToInt(Integer::intValue).sum(), is(6 * FRAME));
                assertThat(updates, is(List.of(3 * FRAME, 3 * FRAME)));
            } finally {
                releaseFirst.countDown();
                assertAll(returns.stream().map(result -> (Executable) () -> result.get(5, TimeUnit.SECONDS)));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 7})
    void batchedReturnsWaitUntilCreditCrossesHalfTheWindow(int streamId) {
        List<Integer> updates = new ArrayList<>();
        WindowSize.Inbound inbound = WindowSize.createInbound(ConnectionFlowControl.Type.SERVER, streamId, WINDOW, FRAME,
                (actualStreamId, update) -> {
                    assertThat(actualStreamId, is(streamId));
                    updates.add(update.windowSizeIncrement());
                });
        debitFrames(inbound, 4);

        assertThat(inbound.incrementWindowSize(FRAME), is((long) FRAME));
        assertThat(inbound.incrementWindowSize(FRAME), is(2L * FRAME));
        assertThat("exactly half a window remains pending", updates, is(List.of()));
        assertThat(inbound.incrementWindowSize(1), is(2L * FRAME + 1));
        assertThat(updates, is(List.of(2 * FRAME + 1)));
    }

    @Test
    void simpleReturnsPublishImmediately() {
        List<Integer> updates = new ArrayList<>();
        WindowSize.Inbound inbound = inbound(FRAME, (_, update) -> updates.add(update.windowSizeIncrement()));
        debitFrames(inbound, 1);

        assertThat(inbound.incrementWindowSize(1), is(1L));
        assertThat(updates, is(List.of(1)));
        assertThat(inbound.incrementWindowSize(FRAME - 1), is((long) FRAME));
        assertThat(updates, is(List.of(1, FRAME - 1)));
    }

    @ParameterizedTest
    @ValueSource(ints = {FRAME, WINDOW})
    void nonPositiveReturnsDoNotChangeCreditOrPublishUpdates(int initialWindow) {
        List<Integer> updates = new ArrayList<>();
        WindowSize.Inbound inbound = inbound(initialWindow, (_, update) -> updates.add(update.windowSizeIncrement()));
        inbound.decrementWindowSize(FRAME);
        int remaining = initialWindow - FRAME;

        assertThat(inbound.incrementWindowSize(0), is((long) remaining));
        assertThat(inbound.incrementWindowSize(-1), is((long) remaining));
        assertThat(inbound.getRemainingWindowSize(), is(remaining));
        assertThat(updates, is(List.of()));
    }

    @Test
    void reentrantReturnRemainsPendingAfterTheClaimedBatch() {
        List<Integer> updates = new ArrayList<>();
        AtomicReference<WindowSize.Inbound> window = new AtomicReference<>();
        AtomicBoolean first = new AtomicBoolean(true);
        WindowSize.Inbound inbound = inbound(WINDOW, (_, update) -> {
            updates.add(update.windowSizeIncrement());
            if (first.getAndSet(false)) {
                window.get().incrementWindowSize(FRAME);
            }
        });
        window.set(inbound);
        debitFrames(inbound, 4);
        inbound.incrementWindowSize(FRAME);
        inbound.incrementWindowSize(FRAME);
        inbound.incrementWindowSize(FRAME);

        assertThat(inbound.getRemainingWindowSize(), is(WINDOW));
        assertThat("the callback's return belongs to the next batch", updates, is(List.of(3 * FRAME)));
        debitFrames(inbound, 2);
        inbound.incrementWindowSize(FRAME);
        inbound.incrementWindowSize(FRAME);
        assertThat(updates, is(List.of(3 * FRAME, 3 * FRAME)));
        assertThat(inbound.getRemainingWindowSize(), is(WINDOW));
    }

    @Test
    void callbackFailureAfterPublicationDoesNotReplayTheClaimedBatch() {
        List<Integer> attemptedUpdates = new ArrayList<>();
        AtomicBoolean first = new AtomicBoolean(true);
        IllegalStateException failure = new IllegalStateException("publication failed");
        WindowSize.Inbound inbound = inbound(WINDOW, (_, update) -> {
            // Simulate publication followed by a failure; restoring this batch could advertise it twice.
            attemptedUpdates.add(update.windowSizeIncrement());
            if (first.getAndSet(false)) {
                throw failure;
            }
        });
        debitFrames(inbound, 4);
        inbound.incrementWindowSize(FRAME);
        inbound.incrementWindowSize(FRAME);

        assertThat(assertThrows(IllegalStateException.class, () -> inbound.incrementWindowSize(FRAME)), sameInstance(failure));
        assertThat(inbound.getRemainingWindowSize(), is(3 * FRAME));
        inbound.incrementWindowSize(FRAME);
        // A failed callback may have published bytes. Do not replay that uncertain batch on a later return.
        assertThat(attemptedUpdates, is(List.of(3 * FRAME)));
        debitFrames(inbound, 2);
        inbound.incrementWindowSize(FRAME);
        inbound.incrementWindowSize(FRAME);
        assertThat(attemptedUpdates, is(List.of(3 * FRAME, 3 * FRAME)));
        assertThat(inbound.getRemainingWindowSize(), is(WINDOW));
    }

    private static WindowSize.Inbound inbound(int initialWindow, BiConsumer<Integer, Http2WindowUpdate> callback) {
        return WindowSize.createInbound(ConnectionFlowControl.Type.SERVER, 0, initialWindow, FRAME, callback);
    }

    private static void debitFrames(WindowSize.Inbound inbound, int count) {
        for (int i = 0; i < count; i++) {
            inbound.decrementWindowSize(FRAME);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS), is(true));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
