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

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class FlowControlWatchdogTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closeBeforeFirstFragmentRejectsLateRegistration(boolean connectionClose) {
        try (Fixture fixture = new Fixture(Duration.ofDays(1))) {
            if (connectionClose) {
                fixture.connection.connectionClosed();
            } else {
                fixture.outbound.streamClosed();
            }
            AtomicReference<Throwable> terminal = new AtomicReference<>();
            AtomicInteger callbacks = new AtomicInteger();
            assertThat(fixture.watchdog.start(1, System.nanoTime(), terminal, _ -> callbacks.incrementAndGet()), nullValue());
            Http2Exception failure = assertThrows(Http2Exception.class, fixture.outbound::getRemainingWindowSize);
            assertThat(failure.code(), is(Http2ErrorCode.CANCEL));
            assertThat(terminal.get(), nullValue());
            assertThat(callbacks.get(), is(0));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void connectionCloseClosesEveryNativeWindowBeforeAnyFragmentStarts(boolean indexed) {
        try (Fixture fixture = new Fixture(Duration.ofDays(1))) {
            var second = (FlowControlImpl.Outbound) fixture.connection.createStreamFlowControl(3, 65535, 16384).outbound();
            if (indexed) {
                assertThat(fixture.start(Integer.MAX_VALUE, _ -> { }), nullValue());
            }
            var third = (FlowControlImpl.Outbound) fixture.connection.createStreamFlowControl(5, 65535, 16384).outbound();
            fixture.connection.connectionClosed();
            for (var outbound : List.of((FlowControlImpl.Outbound) fixture.outbound, second, third)) {
                // Exercise each native stream window independently of the already-closed shared connection window.
                var window = (WindowSize.Outbound) outbound.streamWindowSize();
                Http2Exception failure = assertThrows(Http2Exception.class, window::blockTillUpdate);
                assertThat(failure.code(), is(Http2ErrorCode.CANCEL));
            }
        }
    }

    @Test
    void nativeFragmentSurvivesIndexingAndSiblingRetirement() {
        try (Fixture fixture = new Fixture(Duration.ofDays(1))) {
            var sibling = fixture.connection.createStreamFlowControl(3, 65535, 16384).outbound();
            var nativeFragment = fixture.start(1, _ -> { });
            var indexedFragment = fixture.watchdog.start(3, System.nanoTime(), new AtomicReference<>(), _ -> { });
            fixture.outbound.streamClosed();
            fixture.outbound.streamClosed();
            assertNativeCancelled(nativeFragment, fixture.outbound);
            indexedFragment.check();
            sibling.streamClosed();
            assertNativeCancelled(indexedFragment, sibling);
        }
    }

    @Test
    void repeatedNativeRetirementDoesNotAffectLaterMonotonicStreams() {
        try (Fixture fixture = new Fixture(Duration.ofDays(1))) {
            fixture.outbound.streamClosed();
            fixture.outbound.streamClosed();
            assertThat(fixture.start(1, _ -> { }), nullValue());
            assertThat(assertThrows(Http2Exception.class, fixture.outbound::getRemainingWindowSize).code(),
                       is(Http2ErrorCode.CANCEL));
            var next = fixture.connection.createStreamFlowControl(3, 65535, 16384).outbound();
            var fragment = fixture.watchdog.start(3, System.nanoTime(), next, new AtomicReference<>(), _ -> { });
            fixture.outbound.streamClosed();
            fragment.complete();
            next.streamClosed();
        }
    }

    @Test
    void closingDisplacedNativeRetiresCurrentDuplicateId() {
        try (Fixture fixture = new Fixture(Duration.ofDays(1))) {
            var replacement = fixture.connection.createStreamFlowControl(1, 65535, 16384).outbound();
            var fragment = fixture.watchdog.start(1, System.nanoTime(), replacement, new AtomicReference<>(), _ -> { });
            fixture.outbound.streamClosed();
            assertNativeCancelled(fragment, replacement);
            assertThat(fixture.watchdog.start(1, System.nanoTime(), replacement, new AtomicReference<>(), _ -> { }), nullValue());
            replacement.streamClosed();
        }
    }

    @Test
    @Timeout(10)
    void orderedCrossThreadIdReuseKeepsOldHandleRetirement() throws Exception {
        try (Fixture fixture = new Fixture(Duration.ofDays(1))) {
            fixture.outbound.streamClosed();
            AtomicReference<FlowControl.Outbound> current = new AtomicReference<>();
            CountDownLatch registered = new CountDownLatch(1);
            FutureTask<FlowControlWatchdog.Fragment> replacement = new FutureTask<>(() -> {
                var outbound = fixture.connection.createStreamFlowControl(1, 65535, 16384).outbound();
                current.set(outbound);
                var fragment = fixture.watchdog.start(1, System.nanoTime(), outbound, new AtomicReference<>(), _ -> { });
                registered.countDown();
                return fragment;
            });
            FutureTask<Void> oldClose = new FutureTask<>(() -> {
                assertThat(registered.await(5, TimeUnit.SECONDS), is(true));
                fixture.outbound.streamClosed();
                return null;
            });
            Thread registrar = Thread.ofVirtual().unstarted(replacement);
            Thread closer = Thread.ofVirtual().unstarted(oldClose);
            try {
                registrar.start();
                closer.start();
                var fragment = replacement.get(5, TimeUnit.SECONDS);
                oldClose.get(5, TimeUnit.SECONDS);
                assertNativeCancelled(fragment, current.get());
                assertThat(fixture.watchdog.start(1, System.nanoTime(), current.get(), new AtomicReference<>(), _ -> { }),
                           nullValue());
            } finally {
                registered.countDown();
                fixture.connection.connectionClosed();
                assertThat(registrar.join(Duration.ofSeconds(5)), is(true));
                assertThat(closer.join(Duration.ofSeconds(5)), is(true));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void repeatedRetirementStillClosesNativeWindowAndPreservesSiblingUntilShutdown(boolean indexed) {
        try (Fixture fixture = new Fixture(Duration.ofDays(1))) {
            if (indexed) {
                assertThat(fixture.start(Integer.MAX_VALUE, _ -> { }), nullValue());
            }
            var outbound = (FlowControlImpl.Outbound) fixture.outbound;
            var window = (WindowSize.Outbound) outbound.streamWindowSize();
            fixture.watchdog.streamClosed(outbound);
            // Registry retirement publishes failure but leaves this independent native window open.
            window.blockTillUpdate();
            Http2Exception failure = assertThrows(Http2Exception.class, outbound::getRemainingWindowSize);
            outbound.streamClosed();
            assertThat(assertThrows(Http2Exception.class, window::blockTillUpdate).code(), is(Http2ErrorCode.CANCEL));
            var sibling = fixture.connection.createStreamFlowControl(3, 65535, 16384).outbound();
            var fragment = fixture.watchdog.start(3, System.nanoTime(), sibling, new AtomicReference<>(), _ -> { });
            outbound.streamClosed();
            fragment.check();
            assertThat(sibling.getRemainingWindowSize(), is(65535));
            fixture.connection.connectionClosed();
            assertNativeCancelled(fragment, sibling);
            outbound.streamClosed();
            assertThat(assertThrows(Http2Exception.class, outbound::getRemainingWindowSize), sameInstance(failure));
            assertThat(assertThrows(Http2Exception.class, window::blockTillUpdate).code(), is(Http2ErrorCode.CANCEL));
        }
    }

    @Test
    void retiredIdReuseStillUsesCurrentMappingForOldNativeHandle() {
        try (Fixture fixture = new Fixture(Duration.ofDays(1))) {
            fixture.outbound.streamClosed();
            fixture.connection.createStreamFlowControl(3, 65535, 16384);
            var reused = fixture.connection.createStreamFlowControl(1, 65535, 16384).outbound();
            var fragment = fixture.start(1, _ -> { });
            reused.streamClosed();
            assertNativeCancelled(fragment, reused);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void firstNonmonotonicRegistrationRetainsExistingNativeLifetimes(int streamId) {
        try (Fixture fixture = new Fixture(Duration.ofDays(1))) {
            var lower = (FlowControlImpl.Outbound) fixture.connection.createStreamFlowControl(streamId, 65535, 16384).outbound();
            fixture.start(1, _ -> { }).complete();
            fixture.watchdog.start(streamId, System.nanoTime(), lower, new AtomicReference<>(), _ -> { }).complete();
            fixture.connection.connectionClosed();
            for (var outbound : List.of((FlowControlImpl.Outbound) fixture.outbound, lower)) {
                var window = (WindowSize.Outbound) outbound.streamWindowSize();
                assertThat(assertThrows(Http2Exception.class, window::blockTillUpdate).code(), is(Http2ErrorCode.CANCEL));
            }
        }
    }

    @Test
    @Timeout(10)
    void wonExpiryAndQueuedCallbackSurviveIndexingAndConnectionClose() throws Exception {
        try (Fixture fixture = new Fixture(Duration.ofDays(1))) {
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger callbacks = new AtomicInteger();
            AtomicReference<Thread> worker = new AtomicReference<>();
            try {
                var first = fixture.start(1, _ -> {
                    worker.set(Thread.currentThread());
                    entered.countDown();
                    await(release);
                    callbacks.incrementAndGet();
                });
                Http2Exception firstFailure = assertThrows(Http2Exception.class, first::timedOut);
                await(entered);
                var indexed = fixture.watchdog.start(1, System.nanoTime(), new AtomicReference<>(), _ -> callbacks.incrementAndGet());
                Http2Exception indexedFailure = assertThrows(Http2Exception.class, indexed::timedOut);
                fixture.connection.connectionClosed();
                release.countDown();
                fixture.drain();
                assertThat(callbacks.get(), is(2));
                assertThat(first.failure(), sameInstance(firstFailure));
                assertThat(indexed.failure(), sameInstance(indexedFailure));
                assertThat(worker.get().join(Duration.ofSeconds(5)), is(true));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void duplicateSameNativeAndNonmonotonicIdsRemainLiveUntilConnectionClose() {
        try (Fixture fixture = new Fixture(Duration.ofDays(1))) {
            fixture.watchdog.streamOpened(1, (FlowControlImpl.Outbound) fixture.outbound);
            var later = fixture.connection.createStreamFlowControl(7, 65535, 16384).outbound();
            var lower = fixture.connection.createStreamFlowControl(3, 65535, 16384).outbound();
            var negative = fixture.connection.createStreamFlowControl(-1, 65535, 16384).outbound();
            for (var outbound : List.of(later, lower, negative)) {
                var nativeOutbound = (FlowControlImpl.Outbound) outbound;
                fixture.watchdog.start(nativeOutbound.streamId(), System.nanoTime(), outbound,
                                       new AtomicReference<>(), _ -> { }).complete();
            }
            fixture.connection.connectionClosed();
            for (var outbound : List.of(fixture.outbound, later, lower, negative)) {
                var window = (WindowSize.Outbound) ((FlowControlImpl.Outbound) outbound).streamWindowSize();
                assertThat(assertThrows(Http2Exception.class, window::blockTillUpdate).code(), is(Http2ErrorCode.CANCEL));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrapper", "foreign", "mismatched"})
    void fallbackHintsResolveTheOriginalFrameId(String kind) {
        try (Fixture fixture = new Fixture(Duration.ofDays(1));
             Fixture foreign = new Fixture(Duration.ofDays(1))) {
            var sibling = fixture.connection.createStreamFlowControl(3, 65535, 16384).outbound();
            FlowControl.Outbound hint = switch (kind) {
                case "wrapper" -> mock(FlowControl.Outbound.class);
                case "foreign" -> foreign.outbound;
                case "mismatched" -> sibling;
                default -> throw new AssertionError(kind);
            };
            var fragment = fixture.watchdog.start(1, System.nanoTime(), hint, new AtomicReference<>(), _ -> { });
            fixture.outbound.streamClosed();
            assertNativeCancelled(fragment, fixture.outbound);
            fixture.watchdog.start(3, System.nanoTime(), sibling, new AtomicReference<>(), _ -> { }).complete();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nativeCreatedBeforeBindingRetainsIdBasedStartAndRetirement(boolean startWithOldHandle) {
        var connection = ConnectionFlowControl.serverBuilder((_, _) -> { }).blockTimeout(Duration.ofDays(1)).build();
        var old = connection.createStreamFlowControl(1, 65535, 16384).outbound();
        var watchdog = connection.bindWatchdog();
        var current = connection.createStreamFlowControl(1, 65535, 16384).outbound();
        try {
            var fragment = watchdog.start(1, System.nanoTime(), startWithOldHandle ? old : current,
                                          new AtomicReference<>(), _ -> { });
            old.streamClosed();
            assertNativeCancelled(fragment, current);
        } finally {
            current.streamClosed();
            old.streamClosed();
            connection.connectionClosed();
        }
    }

    @Test
    void connectionCloseExcludesDisplacedNativeJustAsIdReplacementDoes() {
        try (Fixture fixture = new Fixture(Duration.ofDays(1))) {
            var replacement = (FlowControlImpl.Outbound) fixture.connection.createStreamFlowControl(1, 65535, 16384).outbound();
            fixture.connection.connectionClosed();
            var currentWindow = (WindowSize.Outbound) replacement.streamWindowSize();
            assertThat(assertThrows(Http2Exception.class, currentWindow::blockTillUpdate).code(), is(Http2ErrorCode.CANCEL));
            // Replacement removed the old registry value; its independent window still has credit and is open.
            var oldWindow = (WindowSize.Outbound) ((FlowControlImpl.Outbound) fixture.outbound).streamWindowSize();
            oldWindow.blockTillUpdate();
            fixture.outbound.streamClosed();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(10)
    void closedFragmentCannotExpire(boolean connectionClose) throws Exception {
        try (Fixture fixture = new Fixture(Duration.ofDays(1))) {
            Thread worker = fixture.expireAndObserveWorker();
            try {
                AtomicInteger callbacks = new AtomicInteger();
                AtomicReference<Throwable> terminal = new AtomicReference<>();
                FlowControlWatchdog.Fragment fragment =
                        fixture.watchdog.start(1, System.nanoTime(), terminal, _ -> callbacks.incrementAndGet());
                assertThat(fragment.failure(), nullValue());

                if (connectionClose) {
                    fixture.connection.connectionClosed();
                } else {
                    fixture.outbound.streamClosed();
                }
                assertThat(worker.join(Duration.ofSeconds(5)), is(true));

                // An explicit expiry attempt exercises retirement without waiting for the original deadline.
                // Cancelled fragments are inert; the native outbound controller supplies canonical cancellation.
                fragment.timedOut();
                assertThat(fragment.failure(), nullValue());
                assertThat(terminal.get(), nullValue());
                assertThat(callbacks.get(), is(0));
                Http2Exception closed = assertThrows(Http2Exception.class, fixture.outbound::getRemainingWindowSize);
                assertThat(closed.code(), is(Http2ErrorCode.CANCEL));
                assertThat(assertThrows(Http2Exception.class, fixture.outbound::blockTillUpdate), sameInstance(closed));
            } finally {
                fixture.connection.connectionClosed();
                assertThat(worker.join(Duration.ofSeconds(5)), is(true));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 2000})
    void earlierDeadlineRegisteredLaterExpiresFirst(long registrationDelayMillis) throws Exception {
        try (Fixture fixture = new Fixture(Duration.ofSeconds(1))) {
            List<Integer> order = new CopyOnWriteArrayList<>();
            List<Thread> workers = new CopyOnWriteArrayList<>();
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch expired = new CountDownLatch(2);
            Thread worker = fixture.expireAndObserveWorker();
            try {
                FlowControlWatchdog.Fragment gate = fixture.start(1, _ -> {
                    entered.countDown();
                    await(release);
                });
                Http2Exception gateFailure = assertThrows(Http2Exception.class, gate::timedOut);
                await(entered);

                // Retained starts model delayed registration; the 2000 ms case is already overdue without sleeping.
                long started = System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(registrationDelayMillis);
                FlowControlWatchdog.Fragment later = fixture.watchdog.start(1, started, new AtomicReference<>(), _ -> {
                    workers.add(Thread.currentThread());
                    order.add(2);
                    expired.countDown();
                });
                FlowControlWatchdog.Fragment earlier =
                        fixture.watchdog.start(1, started - TimeUnit.MILLISECONDS.toNanos(700), new AtomicReference<>(), _ -> {
                            workers.add(Thread.currentThread());
                            order.add(1);
                            expired.countDown();
                        });
                // Both registrations must finish while their stream worker is held inside the existing callback.
                assertThat(later.failure(), nullValue());
                assertThat(earlier.failure(), nullValue());
                assertThat(order, is(List.of()));
                release.countDown();
                await(expired);
                fixture.drain();
                assertThat(gateFailure.getSuppressed().length, is(0));
                assertThat(order, is(List.of(1, 2)));
                assertThat(workers, is(List.of(worker, worker)));
            } finally {
                release.countDown();
                fixture.connection.connectionClosed();
                assertThat(worker.join(Duration.ofSeconds(5)), is(true));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reusesWorkerAcrossCompletedFragmentsAndIdleThenTerminatesOnClose(boolean connectionClose) throws Exception {
        try (Fixture fixture = new Fixture(Duration.ofSeconds(1))) {
            Thread worker = fixture.expireAndObserveWorker();
            assertThat(worker.isVirtual(), is(true));
            assertThat(worker.getName(), is("helidon-http2-flow-control"));
            awaitState(worker, Thread.State.WAITING);

            AtomicInteger unexpected = new AtomicInteger();
            for (int i = 0; i < 8; i++) {
                FlowControlWatchdog.Fragment completed = fixture.start(1, _ -> unexpected.incrementAndGet());
                completed.complete();
                assertThat(completed.failure(), nullValue());
                awaitState(worker, Thread.State.WAITING);
            }

            AtomicReference<Thread> nextWorker = new AtomicReference<>();
            AtomicReference<Http2Exception> notification = new AtomicReference<>();
            CountDownLatch expired = new CountDownLatch(1);
            FlowControlWatchdog.Fragment next = fixture.start(1, failure -> {
                nextWorker.set(Thread.currentThread());
                notification.set(failure);
                expired.countDown();
            });
            // Natural expiry after an observed idle park exercises the new-work wakeup and deadline path.
            await(expired);
            fixture.drain();
            assertThat(nextWorker.get(), sameInstance(worker));
            assertThat(notification.get(), sameInstance(next.failure()));
            assertThat(unexpected.get(), is(0));
            awaitState(worker, Thread.State.WAITING);

            if (connectionClose) {
                fixture.connection.connectionClosed();
            } else {
                fixture.outbound.streamClosed();
            }
            assertThat(worker.join(Duration.ofSeconds(5)), is(true));
            assertThat(worker.getState(), is(Thread.State.TERMINATED));
            assertThat(fixture.start(1, _ -> { }), nullValue());
            Http2Exception closed = assertThrows(Http2Exception.class, fixture.outbound::getRemainingWindowSize);
            assertThat(assertThrows(Http2Exception.class, fixture.outbound::blockTillUpdate), sameInstance(closed));
        }
    }

    @Test
    void concurrentInvocationsKeepDistinctFailuresAndShareOneWorker() throws Exception {
        try (Fixture fixture = new Fixture(Duration.ofDays(1))) {
            int count = 12;
            CountDownLatch ready = new CountDownLatch(count);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch callbacks = new CountDownLatch(count);
            List<Thread> workers = new CopyOnWriteArrayList<>();
            List<Http2Exception> notified = new CopyOnWriteArrayList<>();
            List<Http2Exception> thrown = new CopyOnWriteArrayList<>();
            List<FutureTask<Void>> invocations = new ArrayList<>();
            AtomicReference<Throwable> terminal = new AtomicReference<>();
            try {
                for (int i = 0; i < count; i++) {
                    invocations.add(start(() -> {
                        ready.countDown();
                        await(release);
                        FlowControlWatchdog.Fragment fragment = fixture.watchdog.start(1, System.nanoTime(), terminal, failure -> {
                            workers.add(Thread.currentThread());
                            notified.add(failure);
                            callbacks.countDown();
                        });
                        Http2Exception failure = assertThrows(Http2Exception.class, fragment::timedOut);
                        fragment.cancel();
                        assertThat(assertThrows(Http2Exception.class, fragment::check), sameInstance(failure));
                        thrown.add(failure);
                    }));
                }
                await(ready);
                release.countDown();
                for (FutureTask<Void> invocation : invocations) {
                    invocation.get(5, TimeUnit.SECONDS);
                }
                await(callbacks);
                fixture.drain();
                assertThat(workers.size(), is(count));
                assertThat(new HashSet<>(workers).size(), is(1));
                assertThat(new HashSet<>(notified).size(), is(count));
                assertThat(new HashSet<>(notified), is(new HashSet<>(thrown)));
                assertThat(notified.contains(terminal.get()), is(true));
                fixture.outbound.streamClosed();
                assertThat(workers.getFirst().join(Duration.ofSeconds(5)), is(true));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void completingEarlierFragmentKeepsLaterDeadline() throws Exception {
        try (Fixture fixture = new Fixture(Duration.ofSeconds(1))) {
            AtomicInteger earlierCallbacks = new AtomicInteger();
            AtomicReference<Http2Exception> notification = new AtomicReference<>();
            CountDownLatch expired = new CountDownLatch(1);
            FlowControlWatchdog.Fragment earlier = fixture.start(1, _ -> earlierCallbacks.incrementAndGet());
            FlowControlWatchdog.Fragment later = fixture.start(1, failure -> {
                notification.set(failure);
                expired.countDown();
            });
            earlier.complete();
            await(expired);
            fixture.drain();
            assertThat(earlier.failure(), nullValue());
            assertThat(earlierCallbacks.get(), is(0));
            assertThat(assertThrows(Http2Exception.class, later::complete), sameInstance(notification.get()));
        }
    }

    @Test
    void callbackCanRegisterNestedFragmentOnTheSameWorker() throws Exception {
        try (Fixture fixture = new Fixture(Duration.ofDays(1))) {
            AtomicReference<Thread> outerWorker = new AtomicReference<>();
            AtomicReference<Thread> nestedWorker = new AtomicReference<>();
            AtomicReference<Http2Exception> nestedThrown = new AtomicReference<>();
            AtomicReference<Http2Exception> nestedNotified = new AtomicReference<>();
            CountDownLatch nestedExpired = new CountDownLatch(1);
            FlowControlWatchdog.Fragment outer = fixture.start(1, _ -> {
                outerWorker.set(Thread.currentThread());
                FlowControlWatchdog.Fragment nested = fixture.start(1, failure -> {
                    nestedWorker.set(Thread.currentThread());
                    nestedNotified.set(failure);
                    nestedExpired.countDown();
                });
                nestedThrown.set(assertThrows(Http2Exception.class, nested::timedOut));
            });
            Http2Exception outerThrown = assertThrows(Http2Exception.class, outer::timedOut);
            await(nestedExpired);
            fixture.drain();
            assertThat(nestedWorker.get(), sameInstance(outerWorker.get()));
            assertThat(nestedNotified.get(), sameInstance(nestedThrown.get()));
            assertThat(nestedThrown.get(), not(sameInstance(outerThrown)));
            assertThat(outerThrown.getSuppressed().length, is(0));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void callbackRetirementAndThrowingHookDoNotStrandQueuedExpiries(boolean error) throws Exception {
        try (Fixture fixture = new Fixture(Duration.ofDays(1))) {
            CountDownLatch firstEntered = new CountDownLatch(1);
            CountDownLatch firstRelease = new CountDownLatch(1);
            CountDownLatch callbackRetired = new CountDownLatch(1);
            CountDownLatch secondEntered = new CountDownLatch(1);
            CountDownLatch secondRelease = new CountDownLatch(1);
            CountDownLatch closeEntered = new CountDownLatch(1);
            AtomicReference<Thread> worker = new AtomicReference<>();
            AtomicReference<Thread> closer = new AtomicReference<>();
            List<Integer> callbacks = new CopyOnWriteArrayList<>();
            List<Http2Exception> notifications = new CopyOnWriteArrayList<>();
            IllegalStateException hookFailure = new IllegalStateException("abort hook failed");
            AssertionError hookError = new AssertionError("abort hook error");
            try {
                FlowControlWatchdog.Fragment first = fixture.start(1, failure -> {
                    worker.set(Thread.currentThread());
                    callbacks.add(1);
                    notifications.add(failure);
                    firstEntered.countDown();
                    await(firstRelease);
                    fixture.connection.connectionClosed();
                    callbackRetired.countDown();
                    if (error) {
                        throw hookError;
                    }
                    throw hookFailure;
                });
                Http2Exception firstFailure = assertThrows(Http2Exception.class, first::timedOut);
                await(firstEntered);
                FlowControlWatchdog.Fragment second = fixture.start(1, failure -> {
                    callbacks.add(2);
                    notifications.add(failure);
                    secondEntered.countDown();
                    await(secondRelease);
                });
                FlowControlWatchdog.Fragment third = fixture.start(1, failure -> {
                    callbacks.add(3);
                    notifications.add(failure);
                });
                Http2Exception secondFailure = assertThrows(Http2Exception.class, second::timedOut);
                Http2Exception thirdFailure = assertThrows(Http2Exception.class, third::timedOut);
                second.cancel();
                third.cancel();
                FlowControlWatchdog.Fragment active = fixture.start(1, _ -> callbacks.add(4));

                FutureTask<Void> close = start(() -> {
                    closer.set(Thread.currentThread());
                    fixture.connection.connectionClosed();
                    closeEntered.countDown();
                    fixture.watchdog.awaitExpired();
                });
                await(closeEntered);
                // Observe the external closer parked in its fence before allowing the first hook to return.
                awaitTimeoutFence(closer.get());
                assertThat(close.isDone(), is(false));
                active.check();
                assertThat(active.failure(), nullValue());
                Http2Exception closed = assertThrows(Http2Exception.class, fixture.outbound::getRemainingWindowSize);
                assertThat(assertThrows(Http2Exception.class, fixture.outbound::blockTillUpdate), sameInstance(closed));
                firstRelease.countDown();
                await(callbackRetired);
                await(secondEntered);
                assertThat(close.isDone(), is(false));
                secondRelease.countDown();
                close.get(5, TimeUnit.SECONDS);
                assertThat(callbacks, is(List.of(1, 2, 3)));
                assertThat(notifications, is(List.of(firstFailure, secondFailure, thirdFailure)));
                assertThat(firstFailure.getSuppressed(), is(new Throwable[] {error ? hookError : hookFailure}));
                assertThat(worker.get().join(Duration.ofSeconds(5)), is(true));
            } finally {
                firstRelease.countDown();
                secondRelease.countDown();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void callbacksRetireConnectionsWhileIndependentOwnersAwaitCompletion(boolean separateConnections) throws Exception {
        try (Fixture first = new Fixture(Duration.ofDays(1));
             Fixture other = new Fixture(Duration.ofDays(1))) {
            Fixture second = separateConnections ? other : first;
            second.connection.createStreamFlowControl(3, 65535, 16384);
            CountDownLatch entered = new CountDownLatch(2);
            CountDownLatch retired = new CountDownLatch(2);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch closersEntered = new CountDownLatch(2);
            AtomicReference<Thread> firstCloser = new AtomicReference<>();
            AtomicReference<Thread> secondCloser = new AtomicReference<>();
            List<Thread> workers = new CopyOnWriteArrayList<>();
            List<FutureTask<Void>> closers = new ArrayList<>();
            try {
                FlowControlWatchdog.Fragment left = first.start(1, _ -> {
                    workers.add(Thread.currentThread());
                    entered.countDown();
                    await(entered);
                    second.connection.connectionClosed();
                    retired.countDown();
                    await(release);
                });
                FlowControlWatchdog.Fragment right = second.start(3, _ -> {
                    workers.add(Thread.currentThread());
                    entered.countDown();
                    await(entered);
                    first.connection.connectionClosed();
                    retired.countDown();
                    await(release);
                });
                Http2Exception leftFailure = assertThrows(Http2Exception.class, left::timedOut);
                Http2Exception rightFailure = assertThrows(Http2Exception.class, right::timedOut);
                await(retired);
                FutureTask<Void> firstClose = start(() -> {
                    firstCloser.set(Thread.currentThread());
                    closersEntered.countDown();
                    first.watchdog.awaitExpired();
                });
                closers.add(firstClose);
                FutureTask<Void> secondClose = start(() -> {
                    secondCloser.set(Thread.currentThread());
                    closersEntered.countDown();
                    second.watchdog.awaitExpired();
                });
                closers.add(secondClose);
                await(closersEntered);
                awaitTimeoutFence(firstCloser.get());
                awaitTimeoutFence(secondCloser.get());
                assertThat(firstClose.isDone(), is(false));
                assertThat(secondClose.isDone(), is(false));
                release.countDown();
                firstClose.get(5, TimeUnit.SECONDS);
                secondClose.get(5, TimeUnit.SECONDS);
                first.drain();
                second.drain();
                assertThat(workers.size(), is(2));
                assertThat(workers.get(0), not(sameInstance(workers.get(1))));
                assertThat(leftFailure.getSuppressed().length, is(0));
                assertThat(rightFailure.getSuppressed().length, is(0));
                for (Thread worker : workers) {
                    assertThat(worker.join(Duration.ofSeconds(5)), is(true));
                }
            } finally {
                release.countDown();
                for (FutureTask<Void> closer : closers) {
                    closer.get(5, TimeUnit.SECONDS);
                }
                for (Thread worker : workers) {
                    assertThat(worker.join(Duration.ofSeconds(5)), is(true));
                }
            }
        }
    }

    private static void assertNativeCancelled(FlowControlWatchdog.Fragment fragment, FlowControl.Outbound outbound) {
        // Cancelled 27.x fragments are inert; the native controller supplies canonical cancellation.
        fragment.check();
        assertThat(fragment.failure(), nullValue());
        assertThat(assertThrows(Http2Exception.class, outbound::getRemainingWindowSize).code(), is(Http2ErrorCode.CANCEL));
    }

    private static FutureTask<Void> start(Runnable action) {
        FutureTask<Void> task = new FutureTask<>(action, null);
        Thread.ofVirtual().start(task);
        return task;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS), is(true));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static void awaitState(Thread thread, Thread.State state) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.isAlive() && thread.getState() != state && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertThat(thread.getState(), is(state));
    }

    private static void awaitTimeoutFence(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.isAlive() && System.nanoTime() < deadline) {
            boolean fence = false;
            boolean notificationWait = false;
            for (StackTraceElement frame : thread.getStackTrace()) {
                fence |= frame.getClassName().equals(FlowControlWatchdog.class.getName())
                        && frame.getMethodName().equals("awaitExpired");
                notificationWait |= frame.getClassName().equals(CountDownLatch.class.getName())
                        && frame.getMethodName().equals("await");
            }
            if (thread.getState() == Thread.State.WAITING && fence && notificationWait) {
                return;
            }
            // Polling only paces observation; the fence and notification-wait frames establish entry.
            Thread.sleep(1);
        }
        throw new AssertionError("Close did not enter the timeout callback fence: " + thread.getState());
    }

    private static final class Fixture implements AutoCloseable {
        private final ConnectionFlowControl connection;
        private final FlowControlWatchdog watchdog;
        private final FlowControl.Outbound outbound;

        private Fixture(Duration timeout) {
            connection = ConnectionFlowControl.serverBuilder((_, _) -> { }).blockTimeout(timeout).build();
            watchdog = connection.bindWatchdog();
            outbound = connection.createStreamFlowControl(1, 65535, 16384).outbound();
        }

        @Override
        public void close() {
            connection.connectionClosed();
        }

        private FlowControlWatchdog.Fragment start(int streamId, Consumer<Http2Exception> onTimeout) {
            return watchdog.start(streamId, System.nanoTime(), outbound, new AtomicReference<>(), onTimeout);
        }

        private Thread expireAndObserveWorker() throws Exception {
            AtomicReference<Thread> worker = new AtomicReference<>();
            CountDownLatch expired = new CountDownLatch(1);
            FlowControlWatchdog.Fragment fragment = start(1, _ -> {
                worker.set(Thread.currentThread());
                expired.countDown();
            });
            assertThrows(Http2Exception.class, fragment::timedOut);
            await(expired);
            drain();
            return worker.get();
        }

        private void drain() throws Exception {
            FlowControlWatchdogTest.start(watchdog::awaitExpired).get(5, TimeUnit.SECONDS);
        }
    }
}
