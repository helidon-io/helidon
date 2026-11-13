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

package io.helidon.webclient.http2;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

class DeadlineGuardTest {

    @Test
    void invokesTimeoutActionAfterTimeout() throws Exception {
        CountDownLatch invoked = new CountDownLatch(1);

        try (DeadlineGuard guard = DeadlineGuard.create(Duration.ofMillis(10), invoked::countDown)) {
            assertThat(invoked.await(5, TimeUnit.SECONDS), is(true));
            assertThat(guard.timedOut(), is(true));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closeCancelsTimeoutAction(boolean clearInterrupt) throws Exception {
        Duration timeout = Duration.ofNanos(1);
        Duration controlledTimeout = mock(Duration.class, delegatesTo(timeout));
        CountDownLatch workerEntered = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        AtomicReference<Thread> worker = new AtomicReference<>();
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        AtomicBoolean workerInterrupted = new AtomicBoolean();
        AtomicBoolean invoked = new AtomicBoolean();
        // Conversion happens on the timeout worker, before its sleep and timeout-state transition.
        doAnswer(invocation -> {
            Thread.currentThread().setUncaughtExceptionHandler((thread, failure) -> workerFailure.set(failure));
            worker.set(Thread.currentThread());
            workerEntered.countDown();
            boolean interrupted = false;
            while (true) {
                try {
                    releaseWorker.await();
                    break;
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
            interrupted |= Thread.interrupted();
            workerInterrupted.set(interrupted);
            // Clearing the interrupt separately exercises the CLOSED-state check after a normal sleep.
            if (interrupted && !clearInterrupt) {
                Thread.currentThread().interrupt();
            }
            return timeout.toNanos();
        }).when(controlledTimeout).toNanos();
        DeadlineGuard guard = DeadlineGuard.create(controlledTimeout, () -> invoked.set(true));
        try {
            assertThat(workerEntered.await(5, TimeUnit.SECONDS), is(true));
            guard.close();
            releaseWorker.countDown();
            assertThat(worker.get().join(Duration.ofSeconds(5)), is(true));
            assertThat(workerFailure.get(), nullValue());
            assertThat(workerInterrupted.get(), is(true));
            assertThat(invoked.get(), is(false));
            assertThat(guard.timedOut(), is(false));
        } finally {
            releaseWorker.countDown();
            guard.close();
            Thread timeoutWorker = worker.get();
            if (timeoutWorker != null) {
                assertThat(timeoutWorker.join(Duration.ofSeconds(5)), is(true));
            }
        }
    }

    @Test
    void closePreservesRunningTimeoutActionAndTimeoutState() throws Exception {
        CountDownLatch timeoutActionStarted = new CountDownLatch(1);
        CountDownLatch releaseTimeoutAction = new CountDownLatch(1);
        CountDownLatch timeoutActionFinished = new CountDownLatch(1);
        AtomicBoolean timeoutActionInterrupted = new AtomicBoolean();
        DeadlineGuard guard = DeadlineGuard.create(Duration.ofMillis(10),
                                                   () -> {
                                                       timeoutActionStarted.countDown();
                                                       try {
                                                           releaseTimeoutAction.await();
                                                       } catch (InterruptedException ignored1) {
                                                           timeoutActionInterrupted.set(true);
                                                           Thread.currentThread().interrupt();
                                                       } finally {
                                                           timeoutActionFinished.countDown();
                                                       }
                                                   });
        try {
            assertThat(timeoutActionStarted.await(5, TimeUnit.SECONDS), is(true));
            assertThat(guard.timedOut(), is(true));
            guard.close();
            assertThat(guard.timedOut(), is(true));
            releaseTimeoutAction.countDown();
            assertThat(timeoutActionFinished.await(5, TimeUnit.SECONDS), is(true));
            assertThat(timeoutActionInterrupted.get(), is(false));
        } finally {
            releaseTimeoutAction.countDown();
            guard.close();
        }
    }

    @Test
    void zeroTimeoutDoesNotScheduleTimeoutAction() {
        AtomicBoolean invoked = new AtomicBoolean();

        try (DeadlineGuard guard = DeadlineGuard.create(Duration.ZERO, () -> invoked.set(true))) {
            assertThat(guard.timedOut(), is(false));
        }

        assertThat(invoked.get(), is(false));
    }
}
