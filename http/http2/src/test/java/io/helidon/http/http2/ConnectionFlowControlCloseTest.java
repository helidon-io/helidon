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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ConnectionFlowControlCloseTest {
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(5);

    @Test
    void connectionCloseWakesBothStreamAndConnectionWindowWaiters() throws InterruptedException {
        ConnectionFlowControl connection = connection();
        FlowControl.Outbound streamWindowWait = stream(connection, 1);
        streamWindowWait.resetStreamWindowSize(0);
        FlowControl.Outbound connectionWindowWait = stream(connection, 3);
        AtomicReference<Throwable> streamFailure = new AtomicReference<>();
        AtomicReference<Throwable> connectionFailure = new AtomicReference<>();
        Thread streamThread = blocker(streamWindowWait, streamFailure);
        Thread connectionThread = blocker(connectionWindowWait, connectionFailure);
        try {
            streamThread.start();
            awaitWait(streamThread);
            connection.outbound().decrementWindowSize(WindowSize.DEFAULT_WIN_SIZE);
            connectionThread.start();
            awaitWait(connectionThread);

            connection.connectionClosed();
            connection.connectionClosed();

            assertThat("Stream window waiter terminates", streamThread.join(TEST_TIMEOUT), is(true));
            assertThat("Connection window waiter terminates", connectionThread.join(TEST_TIMEOUT), is(true));
            assertCancellation(streamFailure.get());
            assertCancellation(connectionFailure.get());
            assertThat("Closing does not manufacture connection credit", connection.outbound().getRemainingWindowSize(), is(0));
        } finally {
            cleanup(streamThread);
            cleanup(connectionThread);
        }
    }

    @Test
    void connectionCloseRetainsSiblingAfterOneStreamWindowWaiterIsInterrupted() throws InterruptedException {
        ConnectionFlowControl connection = connection();
        FlowControl.Outbound stream = stream(connection, 1);
        stream.resetStreamWindowSize(0);
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        AtomicReference<Throwable> secondFailure = new AtomicReference<>();
        Thread first = blocker(stream, firstFailure);
        Thread second = blocker(stream, secondFailure);
        try {
            first.start();
            second.start();
            awaitWait(first);
            awaitWait(second);
            first.interrupt();
            assertThat("Interrupted waiter terminates", first.join(TEST_TIMEOUT), is(true));
            assertThat(firstFailure.get(), instanceOf(Http2Exception.class));
            assertThat(((Http2Exception) firstFailure.get()).code(), is(Http2ErrorCode.FLOW_CONTROL));
            assertThat("Sibling retains its stream window wait", second.isAlive(), is(true));

            connection.connectionClosed();

            assertThat("Connection closure reaches the remaining registered waiter", second.join(TEST_TIMEOUT), is(true));
            assertCancellation(secondFailure.get());
        } finally {
            cleanup(first);
            cleanup(second);
        }
    }

    @Test
    void connectionCloseCancelsExistingAndFutureStreamWindows() {
        ConnectionFlowControl connection = connection();
        FlowControl.Outbound stream = stream(connection, 1);

        connection.connectionClosed();

        assertStreamWindowClosed(stream);
        assertStreamWindowClosed(stream(connection, 3));
    }

    @Test
    void repeatedClientConnectionCloseStillClosesEachStreamWindow() {
        ConnectionFlowControl connection = ConnectionFlowControl.clientBuilder((_, _) -> { }).build();
        FlowControl.Outbound first = stream(connection, 1);
        FlowControl.Outbound second = stream(connection, 3);

        first.connectionClosed();
        assertStreamWindowClosed(first);
        assertCancellation(assertThrows(Http2Exception.class, second::blockTillUpdate));

        second.connectionClosed();
        assertStreamWindowClosed(second);
    }

    private static void assertStreamWindowClosed(FlowControl.Outbound stream) {
        // Check the stream window directly so the closed connection window cannot mask a missing stream close.
        WindowSize.Outbound window = (WindowSize.Outbound) ((FlowControlImpl.Outbound) stream).streamWindowSize();
        assertCancellation(assertThrows(Http2Exception.class, window::blockTillUpdate));
    }

    private static ConnectionFlowControl connection() {
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((_, _) -> { })
                .blockTimeout(Duration.ofMinutes(1))
                .build();
        connection.bindWatchdog();
        return connection;
    }

    private static FlowControl.Outbound stream(ConnectionFlowControl connection, int streamId) {
        return connection.createStreamFlowControl(streamId, WindowSize.DEFAULT_WIN_SIZE,
                                                   WindowSize.DEFAULT_MAX_FRAME_SIZE).outbound();
    }

    private static Thread blocker(FlowControl.Outbound outbound, AtomicReference<Throwable> failure) {
        return Thread.ofVirtual().unstarted(() -> {
            try {
                outbound.blockTillUpdate();
            } catch (Throwable t) {
                failure.set(t);
            }
        });
    }

    private static void assertCancellation(Throwable failure) {
        assertThat(failure, instanceOf(Http2Exception.class));
        assertThat(((Http2Exception) failure).code(), is(Http2ErrorCode.CANCEL));
    }

    private static void awaitWait(Thread thread) {
        long deadline = System.nanoTime() + TEST_TIMEOUT.toNanos();
        Thread.State state = thread.getState();
        while (state != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            state = thread.getState();
        }
        assertThat("Writer reached its flow-control condition", state, is(Thread.State.TIMED_WAITING));
    }

    private static void cleanup(Thread thread) throws InterruptedException {
        if (thread.isAlive()) {
            thread.interrupt();
            assertThat("Flow-control writer terminates during cleanup", thread.join(TEST_TIMEOUT), is(true));
        }
    }
}
