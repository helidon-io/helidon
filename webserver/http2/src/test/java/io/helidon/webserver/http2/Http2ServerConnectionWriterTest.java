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

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.common.buffers.DataWriter;
import io.helidon.http.HttpTransportObserver.ConnectionOutcome;
import io.helidon.http.http2.ConnectionFlowControl;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.HttpTransportObserverSupport.ConnectionObservationContext;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

@Timeout(15)
class Http2ServerConnectionWriterTest {
    @Test
    void teardownWaitsForInFlightOutcomeAndPublishesOnlyOnce() throws InterruptedException {
        var context = mock(ConnectionContext.class, withSettings().extraInterfaces(ConnectionObservationContext.class));
        when(context.dataWriter()).thenReturn(mock(DataWriter.class));
        var observationContext = (ConnectionObservationContext) context;
        var writer = new Http2ServerConnectionWriter(context,
                                                    List.of(),
                                                    ConnectionFlowControl.serverBuilder((_, _) -> { }).build(),
                                                    mock(Http2Connection.class));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var teardownFinished = new CountDownLatch(1);
        var outcome = new AtomicReference<ConnectionOutcome>();
        var failure = new AtomicReference<Throwable>();
        doAnswer(invocation -> {
            // A custom setter can reenter outcome handling; this must not invoke the setter again.
            writer.connectionOutcome(ConnectionOutcome.ERROR);
            entered.countDown();
            assertThat("setter released", release.await(5, TimeUnit.SECONDS), is(true));
            outcome.compareAndSet(null, invocation.getArgument(0));
            return null;
        }).when(observationContext).httpTransportOutcome(any(ConnectionOutcome.class));
        Thread publisher = Thread.ofVirtual().uncaughtExceptionHandler((_, thrown) -> failure.set(thrown))
                .start(() -> writer.connectionOutcome(ConnectionOutcome.TIMEOUT));
        Thread teardown = null;
        try {
            assertThat("setter entered before teardown", entered.await(5, TimeUnit.SECONDS), is(true));
            teardown = Thread.ofVirtual().uncaughtExceptionHandler((_, thrown) -> failure.set(thrown)).start(() -> {
                writer.closeFlowControl();
                // Model outer ConnectionHandler classification after protocol teardown returns.
                outcome.compareAndSet(null, ConnectionOutcome.ERROR);
                teardownFinished.countDown();
            });
            awaitWaiting(teardown);
            assertThat("teardown cannot pass the setter", teardownFinished.getCount(), is(1L));
            assertThat("setter has not published yet", outcome.get(), is(nullValue()));
            release.countDown();
            assertThat(publisher.join(Duration.ofSeconds(5)), is(true));
            assertThat(teardown.join(Duration.ofSeconds(5)), is(true));
            assertThat(failure.get(), is(nullValue()));
            assertThat(outcome.get(), is(ConnectionOutcome.TIMEOUT));
            verify(observationContext).httpTransportOutcome(any(ConnectionOutcome.class));
        } finally {
            release.countDown();
            assertThat("publisher cleanup", publisher.join(Duration.ofSeconds(5)), is(true));
            if (teardown != null) {
                assertThat("teardown cleanup", teardown.join(Duration.ofSeconds(5)), is(true));
            }
        }
    }

    private static void awaitWaiting(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        Thread.State state = thread.getState();
        while (state != Thread.State.WAITING && state != Thread.State.TERMINATED && System.nanoTime() < deadline) {
            Thread.onSpinWait();
            state = thread.getState();
        }
        assertThat("teardown waits for the in-flight setter", state, is(Thread.State.WAITING));
    }
}
