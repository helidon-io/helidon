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

package io.helidon.webserver.http2;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import io.helidon.http.http2.ConnectionFlowControl;
import io.helidon.http.http2.FlowControl;
import io.helidon.http.http2.Http2WindowUpdate;
import io.helidon.http.http2.WindowSize;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

@Timeout(20)
class Http2InboundFlowControlTest {
    private static final int FRAME_SIZE = WindowSize.DEFAULT_MAX_FRAME_SIZE;

    @Test
    void publishesTheRecordedPairAfterBothWindowsAreRestored() {
        List<Integer> callbacks = new ArrayList<>();
        List<Http2WindowUpdate> records = new ArrayList<>();
        AtomicReference<FlowControl.Inbound> stream = new AtomicReference<>();
        AtomicInteger publications = new AtomicInteger();
        Http2InboundFlowControl inbound = new Http2InboundFlowControl((streamId, connectionUpdate, streamUpdate) -> {
            assertThat(streamId, is(1));
            assertThat(stream.get().getRemainingWindowSize(), is(8));
            assertThat(callbacks, contains(0, 1));
            assertThat(connectionUpdate, sameInstance(records.get(0)));
            assertThat(streamUpdate, sameInstance(records.get(1)));
            publications.incrementAndGet();
        }, failure -> {
            throw new AssertionError(failure);
        });
        ConnectionFlowControl connection = connection(8, (streamId, update) -> {
            // The ordinary callback is still synchronous and connection-first; it only records in this server path.
            assertThat(stream.get().getRemainingWindowSize(), is(streamId == 0 ? 7 : 8));
            callbacks.add(streamId);
            records.add(update);
            inbound.record(streamId, update);
            assertThat(publications.get(), is(0));
        });
        stream.set(stream(connection, 1, 8));
        stream.get().decrementWindowSize(1);

        inbound.incrementWindowSize(stream.get(), 1);
        inbound.incrementWindowSize(stream.get(), 0);

        assertThat(publications.get(), is(1));
        assertThat(connection.decrementInboundConnectionWindowSize(0), is(8L));
    }

    @ParameterizedTest
    @CsvSource({"65535, 65536, 0", "65536, 65535, 1"})
    void publishesALoneReadyUpdateWithoutWaitingForAnotherReturn(int connectionWindow, int streamWindow, int readyStream) {
        Fixture fixture = new Fixture(connectionWindow);
        FlowControl.Inbound stream = stream(fixture.connection, 1, streamWindow);
        stream.decrementWindowSize(FRAME_SIZE);

        fixture.inbound.incrementWindowSize(stream, FRAME_SIZE);

        assertThat(fixture.publications, hasSize(1));
        Publication publication = fixture.publications.remove();
        assertThat(publication.connectionIncrement(), is(readyStream == 0 ? FRAME_SIZE : 0));
        assertThat(publication.streamIncrement(), is(readyStream == 1 ? FRAME_SIZE : 0));
        assertThat(stream.getRemainingWindowSize(), is(Math.min(connectionWindow, streamWindow)));
    }

    @Test
    void returnsConnectionAndStreamCreditSeparatelyWithoutDoubleAccounting() {
        Fixture fixture = new Fixture(8);
        FlowControl.Inbound stream = stream(fixture.connection, 1, 8);
        stream.decrementWindowSize(2);

        fixture.connection.incrementInboundConnectionWindowSize(2);

        assertThat(fixture.publications, contains(new Publication(0, 2, 0)));
        assertThat(stream.getRemainingWindowSize(), is(6));
        assertThat(fixture.connection.decrementInboundConnectionWindowSize(0), is(8L));

        stream.incrementStreamWindowSize(2);

        assertThat(fixture.publications, contains(new Publication(0, 2, 0), new Publication(1, 0, 2)));
        assertThat(stream.getRemainingWindowSize(), is(8));
        assertThat(fixture.connection.decrementInboundConnectionWindowSize(0), is(8L));
    }

    @Test
    void suppressesEmptyAndSubthresholdPublicationsWithoutLosingPendingCredit() {
        Fixture fixture = new Fixture(65536);
        FlowControl.Inbound stream = stream(fixture.connection, 1, 65536);
        fixture.inbound.incrementWindowSize(stream, 0);
        stream.incrementStreamWindowSize(0);
        fixture.connection.incrementInboundConnectionWindowSize(0);
        stream.decrementWindowSize(32768);
        fixture.inbound.incrementWindowSize(stream, 32768);

        assertThat(fixture.publications, empty());
        assertThat(stream.getRemainingWindowSize(), is(65536));

        stream.decrementWindowSize(1);
        fixture.inbound.incrementWindowSize(stream, 1);
        fixture.inbound.incrementWindowSize(stream, 0);

        assertThat(fixture.publications, contains(new Publication(1, 32769, 32769)));
    }

    @Test
    void blockedPublisherDoesNotPreventAnotherStreamFromRestoringAndPublishingCredit() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Queue<Publication> publications = new ConcurrentLinkedQueue<>();
        Http2InboundFlowControl inbound = new Http2InboundFlowControl((streamId, connectionUpdate, streamUpdate) -> {
            if (streamId == 1) {
                entered.countDown();
                await(release);
            }
            publications.add(publication(streamId, connectionUpdate, streamUpdate));
        }, failure -> {
            throw new AssertionError(failure);
        });
        ConnectionFlowControl connection = connection(16, inbound::record);
        FlowControl.Inbound first = stream(connection, 1, 8);
        FlowControl.Inbound second = stream(connection, 3, 8);
        first.decrementWindowSize(1);
        second.decrementWindowSize(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> blocked = executor.submit(() -> inbound.incrementWindowSize(first, 1));
            try {
                await(entered);
                assertThat(first.getRemainingWindowSize(), is(8));
                executor.submit(() -> inbound.incrementWindowSize(second, 1)).get(5, TimeUnit.SECONDS);
                assertThat(second.getRemainingWindowSize(), is(8));
                assertThat(connection.decrementInboundConnectionWindowSize(0), is(16L));
                assertThat(publications, contains(new Publication(3, 1, 1)));
            } finally {
                release.countDown();
            }
            blocked.get(5, TimeUnit.SECONDS);
        }
        assertThat(publications, contains(new Publication(3, 1, 1), new Publication(1, 1, 1)));
    }

    @Test
    void singleWindowReturnsProgressWhileAnotherThreadCapturesACombinedReturn() throws Exception {
        CountDownLatch capturedConnection = new CountDownLatch(1);
        CountDownLatch releaseCapture = new CountDownLatch(1);
        AtomicBoolean pauseFirstConnectionUpdate = new AtomicBoolean(true);
        Fixture fixture = new Fixture(16, (inbound, streamId, update) -> {
            inbound.record(streamId, update);
            if (streamId == 0 && pauseFirstConnectionUpdate.compareAndSet(true, false)) {
                capturedConnection.countDown();
                await(releaseCapture);
            }
        });
        FlowControl.Inbound combined = stream(fixture.connection, 1, 8);
        FlowControl.Inbound separate = stream(fixture.connection, 3, 8);
        combined.decrementWindowSize(1);
        separate.decrementWindowSize(2);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> blocked = executor.submit(() -> fixture.inbound.incrementWindowSize(combined, 1));
            try {
                await(capturedConnection);
                assertThat(fixture.publications, empty());
                assertThat(combined.getRemainingWindowSize(), is(7));
                executor.submit(() -> {
                    fixture.connection.incrementInboundConnectionWindowSize(2);
                    separate.incrementStreamWindowSize(2);
                }).get(5, TimeUnit.SECONDS);

                // Both single returns must publish while the other thread still owns the combined capture.
                assertThat(fixture.publications, contains(new Publication(0, 2, 0), new Publication(3, 0, 2)));
                assertThat(fixture.connection.decrementInboundConnectionWindowSize(0), is(16L));
                assertThat(separate.getRemainingWindowSize(), is(8));
                assertThat(combined.getRemainingWindowSize(), is(7));
            } finally {
                releaseCapture.countDown();
            }
            blocked.get(5, TimeUnit.SECONDS);
        }

        assertThat(fixture.publications, contains(new Publication(0, 2, 0), new Publication(3, 0, 2), new Publication(1, 1, 1)));
        assertThat(fixture.publications.stream().mapToInt(Publication::connectionIncrement).sum(), is(3));
        assertThat(fixture.publications.stream().mapToInt(Publication::streamIncrement).sum(), is(3));
        assertThat(fixture.connection.decrementInboundConnectionWindowSize(0), is(16L));
        assertThat(combined.getRemainingWindowSize(), is(8));
        assertThat(separate.getRemainingWindowSize(), is(8));
        assertThat(fixture.failures.get(), is(0));
    }

    @Test
    void conservesConcurrentCreditAcrossStreams() throws Exception {
        Fixture fixture = new Fixture(16);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> tasks = new ArrayList<>();
        List<FlowControl.Inbound> streams = new ArrayList<>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int streamId = 1; streamId < 8; streamId += 2) {
                FlowControl.Inbound stream = stream(fixture.connection, streamId, 8);
                streams.add(stream);
                tasks.add(executor.submit(() -> {
                    await(start);
                    for (int i = 0; i < 256; i++) {
                        stream.decrementWindowSize(1);
                        fixture.inbound.incrementWindowSize(stream, 1);
                    }
                }));
            }
            start.countDown();
            for (Future<?> task : tasks) {
                task.get(5, TimeUnit.SECONDS);
            }
        }
        assertThat(fixture.connection.decrementInboundConnectionWindowSize(0), is(16L));
        assertThat(fixture.publications.stream().mapToInt(Publication::connectionIncrement).sum(), is(1024));
        for (int streamId = 1; streamId < 8; streamId += 2) {
            int id = streamId;
            assertThat(fixture.publications.stream().filter(update -> update.streamId() == id)
                               .mapToInt(Publication::streamIncrement).sum(), is(256));
        }
        streams.forEach(stream -> assertThat(stream.getRemainingWindowSize(), is(8)));
        assertThat(fixture.failures.get(), is(0));
    }

    @Test
    void accountingFailureAfterClaimClosesCaptureBeforeCleanupAndRetainsOriginalFailure() {
        IllegalStateException original = new IllegalStateException("after connection claim");
        IllegalArgumentException cleanup = new IllegalArgumentException("close failure");
        AtomicReference<Http2InboundFlowControl> helper = new AtomicReference<>();
        AtomicInteger publications = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        CountDownLatch rejected = new CountDownLatch(1);
        AtomicReference<Throwable> laterFailure = new AtomicReference<>();
        Http2InboundFlowControl inbound = new Http2InboundFlowControl((_, _, _) -> publications.incrementAndGet(), failure -> {
            assertThat(failure, sameInstance(original));
            failures.incrementAndGet();
            Thread.ofVirtual().start(() -> {
                try {
                    helper.get().incrementWindowSize(mock(FlowControl.Inbound.class), 1);
                } catch (Throwable thrown) {
                    laterFailure.set(thrown);
                } finally {
                    rejected.countDown();
                }
            });
            // A different thread must acquire the lock and see terminal state before cleanup finishes.
            await(rejected);
            throw cleanup;
        });
        helper.set(inbound);
        ConnectionFlowControl connection = connection(8, inbound::record);
        FlowControl.Inbound stream = stream(connection, 1, 8);
        stream.decrementWindowSize(1);
        FlowControl.Inbound broken = mock(FlowControl.Inbound.class);
        doAnswer(_ -> {
            connection.incrementInboundConnectionWindowSize(1);
            throw original;
        }).when(broken).incrementWindowSize(1);

        assertThat(assertThrows(IllegalStateException.class, () -> inbound.incrementWindowSize(broken, 1)),
                   sameInstance(original));
        assertThat(List.of(original.getSuppressed()), contains(cleanup));
        assertThat(laterFailure.get().getMessage(), is("Receive-credit capture has failed"));
        assertThat(connection.decrementInboundConnectionWindowSize(0), is(8L));
        assertThat(stream.getRemainingWindowSize(), is(7));

        stream.decrementWindowSize(1);
        assertThrows(IllegalStateException.class, () -> inbound.incrementWindowSize(stream, 1));
        assertThat(connection.decrementInboundConnectionWindowSize(0), is(7L));
        assertThat(publications.get(), is(0));
        assertThat(failures.get(), is(1));
    }

    @Test
    void recordingFailureIsTerminalAndDoesNotPublishAnIncompleteCapture() {
        Fixture fixture = new Fixture(8);
        FlowControl.Inbound stream = stream(fixture.connection, 1, 8);
        FlowControl.Inbound broken = mock(FlowControl.Inbound.class);
        doAnswer(_ -> {
            fixture.connection.incrementInboundConnectionWindowSize(1);
            fixture.inbound.record(0, new Http2WindowUpdate(1));
            return null;
        }).when(broken).incrementWindowSize(1);
        stream.decrementWindowSize(1);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                                                     () -> fixture.inbound.incrementWindowSize(broken, 1));

        assertThat(failure.getMessage(), is("Duplicate connection update in one receive-credit return"));
        assertThat(fixture.publications, empty());
        assertThat(fixture.failures.get(), is(1));
        assertThrows(IllegalStateException.class,
                     () -> fixture.inbound.incrementWindowSize(stream, 1));
        assertThat(fixture.connection.decrementInboundConnectionWindowSize(0), is(8L));
        assertThat(stream.getRemainingWindowSize(), is(7));
    }

    @Test
    void rejectedReentryCannotClearTheOuterCapture() {
        AtomicReference<FlowControl.Inbound> stream = new AtomicReference<>();
        Fixture fixture = new Fixture(8, (inbound, streamId, update) -> {
            inbound.record(streamId, update);
            if (streamId == 0) {
                IllegalStateException failure = assertThrows(IllegalStateException.class,
                                                             () -> inbound.incrementWindowSize(stream.get(), 1));
                assertThat(failure.getMessage(), is("Reentrant receive-credit return"));
            }
        });
        stream.set(stream(fixture.connection, 1, 8));
        stream.get().decrementWindowSize(1);

        fixture.inbound.incrementWindowSize(stream.get(), 1);

        assertThat(fixture.publications, contains(new Publication(1, 1, 1)));
        assertThat(fixture.failures.get(), is(0));
        assertThat(stream.get().getRemainingWindowSize(), is(8));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void directPublisherFailureDoesNotReplayCreditOrFailCombinedCapture(boolean connectionOnly) {
        // Simulate a nonterminal writer rejection without imposing a terminal capture policy on direct returns.
        IllegalStateException guardFailure = new IllegalStateException("direct writer guard");
        AtomicInteger attempts = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        List<Publication> publications = new ArrayList<>();
        Http2InboundFlowControl inbound = new Http2InboundFlowControl((streamId, connectionUpdate, streamUpdate) -> {
            if (attempts.getAndIncrement() == 0) {
                assertThat(publication(streamId, connectionUpdate, streamUpdate),
                           is(connectionOnly ? new Publication(0, 1, 0) : new Publication(1, 0, 1)));
                throw guardFailure;
            }
            publications.add(publication(streamId, connectionUpdate, streamUpdate));
        }, _ -> failures.incrementAndGet());
        ConnectionFlowControl connection = connection(8, inbound::record);
        FlowControl.Inbound stream = stream(connection, 1, 8);
        stream.decrementWindowSize(1);

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> {
            if (connectionOnly) {
                connection.incrementInboundConnectionWindowSize(1);
            } else {
                stream.incrementStreamWindowSize(1);
            }
        });

        assertThat(failure, sameInstance(guardFailure));
        assertThat(connection.decrementInboundConnectionWindowSize(0), is(connectionOnly ? 8L : 7L));
        assertThat(stream.getRemainingWindowSize(), is(7));
        connection.incrementInboundConnectionWindowSize(0);
        stream.incrementStreamWindowSize(0);
        assertThat(attempts.get(), is(1));
        if (connectionOnly) {
            stream.incrementStreamWindowSize(1);
        } else {
            connection.incrementInboundConnectionWindowSize(1);
        }
        stream.decrementWindowSize(2);
        inbound.incrementWindowSize(stream, 2);

        assertThat(publications, contains(connectionOnly ? new Publication(1, 0, 1) : new Publication(0, 1, 0),
                                          new Publication(1, 2, 2)));
        assertThat(stream.getRemainingWindowSize(), is(8));
        assertThat(connection.decrementInboundConnectionWindowSize(0), is(8L));
        assertThat(attempts.get(), is(3));
        assertThat(failures.get(), is(0));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void directPublisherCanReenterACombinedReturnWithoutSharingCapture(boolean connectionOnly) {
        // This publisher permits reentry; direct returns must leave that policy to the publisher.
        AtomicReference<Http2InboundFlowControl> helper = new AtomicReference<>();
        AtomicReference<FlowControl.Inbound> reentrantStream = new AtomicReference<>();
        AtomicBoolean reenter = new AtomicBoolean(true);
        AtomicInteger failures = new AtomicInteger();
        List<Publication> publications = new ArrayList<>();
        Http2InboundFlowControl inbound = new Http2InboundFlowControl((streamId, connectionUpdate, streamUpdate) -> {
            if (reenter.compareAndSet(true, false)) {
                helper.get().incrementWindowSize(reentrantStream.get(), 1);
            }
            publications.add(publication(streamId, connectionUpdate, streamUpdate));
        }, _ -> failures.incrementAndGet());
        helper.set(inbound);
        ConnectionFlowControl connection = connection(16, inbound::record);
        FlowControl.Inbound direct = stream(connection, 1, 8);
        FlowControl.Inbound combined = stream(connection, 3, 8);
        reentrantStream.set(combined);
        direct.decrementWindowSize(1);
        combined.decrementWindowSize(1);

        if (connectionOnly) {
            connection.incrementInboundConnectionWindowSize(1);
        } else {
            direct.incrementStreamWindowSize(1);
        }

        assertThat(publications, contains(new Publication(3, 1, 1),
                                          connectionOnly ? new Publication(0, 1, 0) : new Publication(1, 0, 1)));
        assertThat(combined.getRemainingWindowSize(), is(8));
        assertThat(connection.decrementInboundConnectionWindowSize(0), is(connectionOnly ? 16L : 15L));
        if (connectionOnly) {
            direct.incrementStreamWindowSize(1);
        } else {
            connection.incrementInboundConnectionWindowSize(1);
        }

        assertThat(publications, contains(new Publication(3, 1, 1),
                                          connectionOnly ? new Publication(0, 1, 0) : new Publication(1, 0, 1),
                                          connectionOnly ? new Publication(1, 0, 1) : new Publication(0, 1, 0)));
        assertThat(connection.decrementInboundConnectionWindowSize(0), is(16L));
        assertThat(direct.getRemainingWindowSize(), is(8));
        assertThat(combined.getRemainingWindowSize(), is(8));
        assertThat(failures.get(), is(0));
    }

    @Test
    void publisherFailureDoesNotReplayCreditOrAddTerminalPolicy() {
        IllegalStateException guardFailure = new IllegalStateException("writer guard");
        AtomicInteger attempts = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        List<Publication> publications = new ArrayList<>();
        Http2InboundFlowControl inbound = new Http2InboundFlowControl((streamId, connectionUpdate, streamUpdate) -> {
            if (attempts.getAndIncrement() == 0) {
                throw guardFailure;
            }
            publications.add(publication(streamId, connectionUpdate, streamUpdate));
        }, _ -> failures.incrementAndGet());
        ConnectionFlowControl connection = connection(8, inbound::record);
        FlowControl.Inbound stream = stream(connection, 1, 8);
        stream.decrementWindowSize(1);

        assertThat(assertThrows(IllegalStateException.class, () -> inbound.incrementWindowSize(stream, 1)),
                   sameInstance(guardFailure));
        assertThat(stream.getRemainingWindowSize(), is(8));
        inbound.incrementWindowSize(stream, 0);
        stream.decrementWindowSize(2);
        inbound.incrementWindowSize(stream, 2);

        assertThat(publications, contains(new Publication(1, 2, 2)));
        assertThat(attempts.get(), is(2));
        assertThat(failures.get(), is(0));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ordinaryCallbacksKeepSequentialAccountingAndFailureIdentity(boolean wrapped) {
        IllegalStateException expected = new IllegalStateException("ordinary callback");
        AtomicReference<FlowControl.Inbound> stream = new AtomicReference<>();
        List<Integer> callbacks = new ArrayList<>();
        BiConsumer<Integer, Http2WindowUpdate> callback = new BiConsumer<>() {
            @Override
            public void accept(Integer streamId, Http2WindowUpdate update) {
                callbacks.add(streamId);
                assertThat(update.windowSizeIncrement(), is(1));
                assertThat(stream.get().getRemainingWindowSize(), is(7));
                throw expected;
            }
        };
        ConnectionFlowControl connection = connection(8, wrapped ? callback::accept : callback);
        stream.set(stream(connection, 1, 8));
        stream.get().decrementWindowSize(1);

        assertThat(assertThrows(IllegalStateException.class, () -> stream.get().incrementWindowSize(1)),
                   sameInstance(expected));
        assertThat(callbacks, contains(0));
        assertThat(connection.decrementInboundConnectionWindowSize(0), is(8L));
        assertThat(stream.get().getRemainingWindowSize(), is(7));
    }

    private static ConnectionFlowControl connection(int window, BiConsumer<Integer, Http2WindowUpdate> recorder) {
        return ConnectionFlowControl.serverBuilder(recorder)
                .initialWindowSize(window)
                .maxFrameSize(FRAME_SIZE)
                .build();
    }

    private static FlowControl.Inbound stream(ConnectionFlowControl connection, int streamId, int window) {
        return connection.createStreamFlowControl(streamId, window, FRAME_SIZE).inbound();
    }

    private static Publication publication(int streamId, Http2WindowUpdate connectionUpdate, Http2WindowUpdate streamUpdate) {
        return new Publication(streamId,
                               connectionUpdate == null ? 0 : connectionUpdate.windowSizeIncrement(),
                               streamUpdate == null ? 0 : streamUpdate.windowSizeIncrement());
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS), is(true));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    @FunctionalInterface
    private interface Callback {
        void accept(Http2InboundFlowControl inbound, int streamId, Http2WindowUpdate update);
    }

    private record Publication(int streamId, int connectionIncrement, int streamIncrement) {
    }

    private static final class Fixture {
        private final Queue<Publication> publications = new ConcurrentLinkedQueue<>();
        private final AtomicInteger failures = new AtomicInteger();
        private final Http2InboundFlowControl inbound = new Http2InboundFlowControl(
                (streamId, connectionUpdate, streamUpdate) -> publications.add(publication(streamId, connectionUpdate, streamUpdate)),
                _ -> failures.incrementAndGet());
        private final ConnectionFlowControl connection;

        private Fixture(int connectionWindow) {
            this(connectionWindow, Http2InboundFlowControl::record);
        }

        private Fixture(int connectionWindow, Callback callback) {
            connection = connection(connectionWindow, (streamId, update) -> callback.accept(inbound, streamId, update));
        }
    }
}
