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
import java.util.Objects;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static java.lang.System.Logger.Level.TRACE;

/**
 * Guard for a scoped operation with a deadline.
 * <p>
 * The guard schedules an action to run when the configured timeout expires. Closing the guard cancels the scheduled
 * action if it has not already run.
 */
final class DeadlineGuard implements AutoCloseable {
    private static final System.Logger LOGGER = System.getLogger(DeadlineGuard.class.getName());
    private static final ThreadFactory THREAD_FACTORY = Thread.ofVirtual()
            .name("helidon-deadline-guard-", 1)
            .inheritInheritableThreadLocals(false)
            .factory();

    private final AtomicReference<State> state = new AtomicReference<>(State.OPEN);

    private final Thread thread;

    private DeadlineGuard(Duration timeout, Runnable timeoutAction) {
        Objects.requireNonNull(timeout, "timeout");
        Objects.requireNonNull(timeoutAction, "timeoutAction");

        if (timeout.isZero() || timeout.isNegative()) {
            this.thread = null;
        } else {
            Thread timeoutThread = THREAD_FACTORY.newThread(() -> this.timeoutAfterSleep(timeoutAction, timeout));
            this.thread = timeoutThread;
            timeoutThread.start();
        }
    }

    /**
     * Creates a new guard and starts its timeout immediately.
     * <p>
     * A zero or negative timeout creates a guard that never expires.
     *
     * @param timeout       timeout to wait before invoking the timeout action
     * @param timeoutAction action to invoke when the timeout expires
     * @return active deadline guard
     */
    static DeadlineGuard create(Duration timeout, Runnable timeoutAction) {
        return new DeadlineGuard(timeout, timeoutAction);
    }

    /**
     * Whether this guard's timeout elapsed and its timeout action was invoked.
     *
     * @return whether the guard timed out
     */
    boolean timedOut() {
        return state.get() == State.TIMED_OUT;
    }

    @Override
    public void close() {
        if (state.compareAndSet(State.OPEN, State.CLOSED)) {
            Thread timeoutThread = thread;
            if (timeoutThread != null) {
                timeoutThread.interrupt();
            }
        }
    }

    private static long timeoutNanos(Duration timeout) {
        try {
            return timeout.toNanos();
        } catch (ArithmeticException ignored) {
            return Long.MAX_VALUE;
        }
    }

    private void timeout(Runnable timeoutAction) {
        if (!state.compareAndSet(State.OPEN, State.TIMED_OUT)) {
            return;
        }
        try {
            timeoutAction.run();
        } catch (Throwable failure) {
            LOGGER.log(TRACE, "Deadline guard timeout action failed", failure);
        }
    }

    private void timeoutAfterSleep(Runnable timeoutAction, Duration timeout) {
        try {
            TimeUnit.NANOSECONDS.sleep(timeoutNanos(timeout));
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            return;
        }
        timeout(timeoutAction);
    }

    private enum State {
        OPEN,
        CLOSED,
        TIMED_OUT
    }
}
