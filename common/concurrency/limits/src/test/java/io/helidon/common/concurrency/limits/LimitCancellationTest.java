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

package io.helidon.common.concurrency.limits;

import java.io.Serial;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.metrics.api.MeterRegistry;
import io.helidon.metrics.api.MetricsConfig;
import io.helidon.metrics.api.MetricsFactory;
import io.helidon.service.registry.Services;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class LimitCancellationTest {
    private static final Duration QUEUE_TIMEOUT = Duration.ofMinutes(1);
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(5);

    @ParameterizedTest
    @EnumSource(Kind.class)
    void cancelledWaitDoesNotAffectImmediateAdmission(Kind kind) {
        Limit limit = kind.create(new Semaphore(1));
        LimitCancellation cancellation = LimitCancellation.create();
        cancellation.cancel();

        var outcome = limit.tryAcquireOutcome(cancellation);

        assertThat(outcome.disposition(), is(LimitAlgorithm.Outcome.Disposition.ACCEPTED));
        assertThat(outcome.timing(), is(LimitAlgorithm.Outcome.Timing.IMMEDIATE));
        ((LimitAlgorithm.Outcome.Accepted) outcome).token().ignore();
        assertThat(Thread.currentThread().isInterrupted(), is(false));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void cancellationBeforeContendedAdmissionPreventsWaiting(Kind kind) {
        Limit limit = kind.create(new Semaphore(1));
        MeterRegistry meters = meters(limit);
        var held = (LimitAlgorithm.Outcome.Accepted) limit.tryAcquireOutcome(true);
        LimitCancellation cancellation = LimitCancellation.create();
        cancellation.cancel();
        try {
            var outcome = assertTimeoutPreemptively(TEST_TIMEOUT, () -> limit.tryAcquireOutcome(cancellation));

            assertThat(outcome.disposition(), is(LimitAlgorithm.Outcome.Disposition.REJECTED));
            assertThat("Cancellation before waiting is an immediate rejection",
                       outcome.timing(),
                       is(LimitAlgorithm.Outcome.Timing.IMMEDIATE));
            assertThat("Cancellation records one rejected acquisition",
                       meters.gauge(limit.name() + "_rejected_requests", List.of()).orElseThrow().value().intValue(),
                       is(1));
        } finally {
            held.token().ignore();
            meters.close();
        }
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = {"FIXED", "THROUGHPUT"})
    void cancellationWakesBlockedAdmission(Kind kind) throws Exception {
        var semaphore = new WaitingSemaphore();
        Limit limit = kind.create(semaphore);
        LimitCancellation cancellation = LimitCancellation.create();
        var acquisition = new FutureTask<>(() -> limit.tryAcquireOutcome(cancellation));
        Thread waiter = Thread.ofVirtual().start(acquisition);
        try {
            assertThat("Admission reached the blocking semaphore acquisition",
                       semaphore.waiting.await(5, TimeUnit.SECONDS),
                       is(true));

            cancellation.cancel();

            var outcome = acquisition.get(5, TimeUnit.SECONDS);
            assertThat(outcome.disposition(), is(LimitAlgorithm.Outcome.Disposition.REJECTED));
            assertThat(outcome.timing(), is(LimitAlgorithm.Outcome.Timing.DEFERRED));
            assertThat(semaphore.availablePermits(), is(0));
            assertThat("Cancellation records one rejected acquisition",
                       ((SemaphoreLimitBase) limit).rejectedRequests().get(),
                       is(1));
        } finally {
            waiter.interrupt();
            waiter.join(TEST_TIMEOUT);
        }
    }

    @Test
    void cancellationWakesContendedAimdAdmission() throws Exception {
        CountDownLatch startingWait = new CountDownLatch(1);
        AtomicInteger clockCalls = new AtomicInteger();
        Limit limit = AimdLimit.builder()
                .initialLimit(1)
                .minLimit(1)
                .maxLimit(1)
                .queueLength(1)
                .queueTimeout(QUEUE_TIMEOUT)
                .enableMetrics(true)
                .clock(() -> {
                    // The held token reads the clock first. The registered queue wait reads it next.
                    if (clockCalls.incrementAndGet() == 2) {
                        startingWait.countDown();
                    }
                    return 0L;
                })
                .build();
        MeterRegistry meters = meters(limit);
        var held = (LimitAlgorithm.Outcome.Accepted) limit.tryAcquireOutcome(true);
        LimitCancellation cancellation = LimitCancellation.create();
        var acquisition = new FutureTask<>(() -> limit.tryAcquireOutcome(cancellation));
        Thread waiter = Thread.ofVirtual().start(acquisition);
        try {
            assertThat("AIMD admission started its registered queue wait",
                       startingWait.await(5, TimeUnit.SECONDS),
                       is(true));

            cancellation.cancel();

            var outcome = acquisition.get(5, TimeUnit.SECONDS);
            assertThat(outcome.disposition(), is(LimitAlgorithm.Outcome.Disposition.REJECTED));
            assertThat(outcome.timing(), is(LimitAlgorithm.Outcome.Timing.DEFERRED));
            assertThat("Cancellation records one rejected acquisition",
                       meters.gauge(limit.name() + "_rejected_requests", List.of()).orElseThrow().value().intValue(),
                       is(1));
        } finally {
            waiter.interrupt();
            waiter.join(TEST_TIMEOUT);
            held.token().ignore();
            meters.close();
        }
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = {"FIXED", "THROUGHPUT"})
    void completedAdmissionIsUnregisteredBeforeApplicationWork(Kind kind) throws Exception {
        CountDownLatch finish = new CountDownLatch(1);
        var semaphore = new WaitingSemaphore();
        Limit limit = kind.create(semaphore);
        LimitCancellation cancellation = LimitCancellation.create();
        var acquired = new CompletableFuture<LimitAlgorithm.Outcome>();
        var application = new FutureTask<>(() -> {
            acquired.complete(limit.tryAcquireOutcome(cancellation));
            return finish.await(5, TimeUnit.SECONDS);
        });
        Thread waiter = Thread.ofVirtual().start(application);
        try {
            assertThat("Admission reached the blocking semaphore acquisition",
                       semaphore.waiting.await(5, TimeUnit.SECONDS),
                       is(true));
            semaphore.release();
            var outcome = acquired.get(5, TimeUnit.SECONDS);
            assertThat(outcome, instanceOf(LimitAlgorithm.Outcome.Accepted.class));

            cancellation.cancel();
            finish.countDown();

            assertThat("Cancellation cannot interrupt subsequent application work",
                       application.get(5, TimeUnit.SECONDS),
                       is(true));
            ((LimitAlgorithm.Outcome.Accepted) outcome).token().ignore();
        } finally {
            finish.countDown();
            waiter.interrupt();
            waiter.join(TEST_TIMEOUT);
        }
    }

    @Test
    void defaultCancellationOverloadInvokesExistingCustomAcquisitionOnce() {
        LegacyLimit limit = new LegacyLimit();
        LimitCancellation cancellation = LimitCancellation.create();

        var outcome = limit.tryAcquireOutcome(cancellation);
        cancellation.cancel();

        assertThat(outcome.disposition(), is(LimitAlgorithm.Outcome.Disposition.ACCEPTED));
        assertThat(limit.acquisitions, is(1));
        assertThat(limit.waitRequested, is(true));
        assertThat("A completed custom acquisition is unregistered", Thread.interrupted(), is(false));
        ((LimitAlgorithm.Outcome.Accepted) outcome).token().ignore();
    }

    @Test
    void defaultCancellationOverloadSkipsCustomAcquisitionWhenAlreadyCancelled() {
        LegacyLimit limit = new LegacyLimit();
        LimitCancellation cancellation = LimitCancellation.create();
        cancellation.cancel();

        var outcome = limit.tryAcquireOutcome(cancellation);

        assertThat(outcome.disposition(), is(LimitAlgorithm.Outcome.Disposition.REJECTED));
        assertThat(limit.acquisitions, is(0));
        assertThat("Pre-cancelled admission does not interrupt the caller", Thread.interrupted(), is(false));
    }

    @ParameterizedTest
    @CsvSource({"FIXED, false", "FIXED, true", "THROUGHPUT, false", "THROUGHPUT, true"})
    void executionCancellationWakesBlockedAdmission(Kind kind, boolean runnable) throws Exception {
        var semaphore = new WaitingSemaphore();
        verifyBlockedExecutionCancellation(kind.create(semaphore), semaphore, runnable);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void defaultExecutionCancellationWakesCustomAdmission(boolean runnable) throws Exception {
        var semaphore = new WaitingSemaphore();
        var limit = new LegacyLimit(Kind.FIXED.create(semaphore));
        verifyBlockedExecutionCancellation(limit, semaphore, runnable);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void defaultExecutionUnregistersBeforeCallback(boolean runnable) throws Exception {
        LegacyLimit limit = new LegacyLimit();
        LimitCancellation cancellation = LimitCancellation.create();
        AtomicInteger callbacks = new AtomicInteger();
        try {
            execute(limit, cancellation, runnable, () -> {
                cancellation.cancel();
                assertThat("Cancellation cannot interrupt application work",
                           Thread.currentThread().isInterrupted(),
                           is(false));
                callbacks.incrementAndGet();
            });

            assertThat(callbacks.get(), is(1));
            assertThat(limit.acquisitions, is(1));
        } finally {
            Thread.interrupted();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void defaultExecutionUnregistersAfterRejection(boolean runnable) {
        LegacyLimit limit = new LegacyLimit();
        limit.reject = true;
        LimitCancellation cancellation = LimitCancellation.create();
        AtomicInteger callbacks = new AtomicInteger();
        try {
            assertThrows(LimitException.class, () -> execute(limit, cancellation, runnable, callbacks::incrementAndGet));

            cancellation.cancel();

            assertThat("Rejected execution is unregistered", Thread.currentThread().isInterrupted(), is(false));
            assertThat(callbacks.get(), is(0));
            assertThat(limit.acquisitions, is(1));
        } finally {
            Thread.interrupted();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancelledDefaultExecutionSkipsAcquisitionAndCallback(boolean runnable) {
        LegacyLimit limit = new LegacyLimit();
        LimitCancellation cancellation = LimitCancellation.create();
        AtomicInteger callbacks = new AtomicInteger();
        cancellation.cancel();

        assertThrows(LimitException.class, () -> execute(limit, cancellation, runnable, callbacks::incrementAndGet));

        assertThat(limit.acquisitions, is(0));
        assertThat(callbacks.get(), is(0));
        assertThat(Thread.currentThread().isInterrupted(), is(false));
    }

    private static void verifyBlockedExecutionCancellation(Limit limit, WaitingSemaphore semaphore, boolean runnable)
            throws Exception {
        LimitCancellation cancellation = LimitCancellation.create();
        AtomicInteger callbacks = new AtomicInteger();
        var execution = new FutureTask<>(() -> assertThrows(LimitException.class,
                () -> execute(limit, cancellation, runnable, callbacks::incrementAndGet)));
        Thread waiter = Thread.ofVirtual().start(execution);
        try {
            assertThat("Execution reached queued admission",
                       semaphore.waiting.await(5, TimeUnit.SECONDS),
                       is(true));

            cancellation.cancel();

            LimitException failure = execution.get(5, TimeUnit.SECONDS);
            assertThat(failure.outcome().disposition(), is(LimitAlgorithm.Outcome.Disposition.REJECTED));
            assertThat(failure.outcome().timing(), is(LimitAlgorithm.Outcome.Timing.DEFERRED));
            assertThat("Cancelled work was not dispatched", callbacks.get(), is(0));
            assertThat("Cancellation did not create a permit", semaphore.availablePermits(), is(0));
        } finally {
            waiter.interrupt();
            waiter.join(TEST_TIMEOUT);
        }
    }

    private static void execute(Limit limit, LimitCancellation cancellation, boolean runnable, Runnable callback)
            throws Exception {
        if (runnable) {
            limit.run(callback, cancellation);
        } else {
            limit.call(() -> {
                callback.run();
                return null;
            }, cancellation);
        }
    }

    private static MeterRegistry meters(Limit limit) {
        MeterRegistry meters = Services.get(MetricsFactory.class).createMeterRegistry(MetricsConfig.create());
        limit.init(Limit.InitializationContext.create("cancellation", List.of(), () -> meters));
        return meters;
    }

    private static final class WaitingSemaphore extends Semaphore {
        @Serial
        private static final long serialVersionUID = 1L;
        private final CountDownLatch waiting = new CountDownLatch(1);

        private WaitingSemaphore() {
            super(0);
        }

        @Override
        public boolean tryAcquire(long timeout, TimeUnit unit) throws InterruptedException {
            waiting.countDown();
            return super.tryAcquire(timeout, unit);
        }
    }

    private static final class LegacyLimit implements Limit {
        private final Limit delegate;
        private int acquisitions;
        private boolean waitRequested;
        private boolean reject;

        private LegacyLimit() {
            this(FixedLimit.create());
        }

        private LegacyLimit(Limit delegate) {
            this.delegate = delegate;
        }

        @Override
        public Limit copy() {
            return new LegacyLimit();
        }

        @Override
        public String name() {
            return "legacy";
        }

        @Override
        public String type() {
            return "legacy";
        }

        @Override
        public Outcome tryAcquireOutcome(boolean wait) {
            this.waitRequested = wait;
            acquisitions++;
            if (reject) {
                return Outcome.immediateRejection(name(), type());
            }
            return delegate.tryAcquireOutcome(wait);
        }
    }

    private enum Kind {
        FIXED,
        THROUGHPUT,
        AIMD;

        Limit create(Semaphore semaphore) {
            return switch (this) {
                case FIXED -> FixedLimit.builder()
                        .semaphore(semaphore)
                        .enableMetrics(true)
                        .queueLength(1)
                        .queueTimeout(QUEUE_TIMEOUT)
                        .build();
                case THROUGHPUT -> ThroughputLimit.builder()
                        .semaphore(semaphore)
                        .enableMetrics(true)
                        .amount(1)
                        .duration(Duration.ofDays(1))
                        .clock(() -> 0L)
                        .queueLength(1)
                        .queueTimeout(QUEUE_TIMEOUT)
                        .build();
                case AIMD -> AimdLimit.builder()
                        .enableMetrics(true)
                        .initialLimit(1)
                        .minLimit(1)
                        .maxLimit(1)
                        .queueLength(1)
                        .queueTimeout(QUEUE_TIMEOUT)
                        .clock(() -> 0L)
                        .build();
            };
        }
    }
}
