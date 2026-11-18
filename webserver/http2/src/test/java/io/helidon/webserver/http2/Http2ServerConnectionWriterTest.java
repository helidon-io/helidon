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

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.http.HttpTransportObserver.ConnectionOutcome;
import io.helidon.http.http2.ConnectionFlowControl;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.HttpTransportObserverSupport.ConnectionObservationContext;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

@Timeout(15)
class Http2ServerConnectionWriterTest {
    @Test
    void publishedResetNotifiesConnectionAfterTransportWrite() {
        DataWriter transport = mock(DataWriter.class);
        Http2Connection connection = mock(Http2Connection.class);
        Http2ServerConnectionWriter writer = writer(transport, connection);
        try {
            writer.write(reset());
            InOrder order = inOrder(transport, connection);
            order.verify(transport).writeNow(any(BufferData.class));
            order.verify(connection).resetSent(7);
        } finally {
            writer.closeFlowControl();
        }
    }

    @Test
    void failedResetDoesNotNotifyConnection() {
        DataWriter transport = mock(DataWriter.class);
        Http2Connection connection = mock(Http2Connection.class);
        IllegalStateException failure = new IllegalStateException("reset write failed");
        doThrow(failure).when(transport).writeNow(any(BufferData.class));
        Http2ServerConnectionWriter writer = writer(transport, connection);
        try {
            assertThat(assertThrows(IllegalStateException.class, () -> writer.write(reset())), is(failure));
            verify(connection, never()).resetSent(7);
        } finally {
            writer.closeFlowControl();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedResetPingClosesConnectionAndPreservesFailure(boolean closeFails) {
        DataWriter transport = mock(DataWriter.class);
        Http2Connection connection = mock(Http2Connection.class);
        IllegalStateException failure = new IllegalStateException("reset ping failed");
        IllegalStateException closeFailure = new IllegalStateException("close failed");
        doThrow(failure).when(connection).resetSent(7);
        if (closeFails) {
            doThrow(closeFailure).when(connection).close(true);
        }
        Http2ServerConnectionWriter writer = writer(transport, connection);
        try {
            assertThat(assertThrows(IllegalStateException.class, () -> writer.write(reset())), is(failure));
            verify(connection).close(true);
            assertThat(failure.getSuppressed(), is(closeFails ? new Throwable[] {closeFailure} : new Throwable[0]));
        } finally {
            writer.closeFlowControl();
        }
    }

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

    private static Http2ServerConnectionWriter writer(DataWriter transport, Http2Connection connection) {
        ConnectionContext context = mock(ConnectionContext.class);
        when(context.dataWriter()).thenReturn(transport);
        return new Http2ServerConnectionWriter(context,
                                               List.of(),
                                               ConnectionFlowControl.serverBuilder((_, _) -> { }).build(),
                                               connection);
    }

    private static Http2FrameData reset() {
        return new Http2RstStream(Http2ErrorCode.CANCEL).toFrameData(null, 7, Http2Flag.NoFlags.create());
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
