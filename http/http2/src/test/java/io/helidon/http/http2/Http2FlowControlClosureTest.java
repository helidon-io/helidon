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

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(20)
class Http2FlowControlClosureTest {
    private static final Duration WAIT_TIMEOUT = Duration.ofSeconds(5);
    private static final int OBSERVERS = 16;

    @ParameterizedTest
    @EnumSource(ConnectionFlowControl.Type.class)
    void concurrentFirstGettersAndWaitersSharePerStreamFailure(ConnectionFlowControl.Type type) throws Exception {
        ConnectionFlowControl connection = connection(type);
        StreamFlowControl first = stream(connection, 1);
        StreamFlowControl second = stream(connection, 3);
        StreamFlowControl sibling = stream(connection, 5);
        first.closeOutbound();
        second.closeOutbound();
        CountDownLatch ready = new CountDownLatch(OBSERVERS);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Http2Exception>> observations = new ArrayList<>();
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            for (int i = 0; i < OBSERVERS; i++) {
                FlowControl.Outbound outbound = (i % 2 == 0 ? first : second).outbound();
                boolean wait = (i / 2) % 2 == 0;
                observations.add(executor.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                    return observe(outbound, wait);
                }));
            }
            assertThat(ready.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
            start.countDown();
            Http2Exception firstFailure = observations.get(0).get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            Http2Exception secondFailure = observations.get(1).get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertGeneric(firstFailure);
            assertGeneric(secondFailure);
            assertThat(firstFailure, not(sameInstance(secondFailure)));
            for (int i = 0; i < observations.size(); i++) {
                assertThat(observations.get(i).get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                           sameInstance(i % 2 == 0 ? firstFailure : secondFailure));
            }
            first.closeOutbound();
            second.closeOutbound();
            assertFailure(first, firstFailure);
            assertFailure(second, secondFailure);
            first.inbound().decrementWindowSize(1);
            first.inbound().incrementWindowSize(1);
            assertThat(first.inbound().getRemainingWindowSize(), is(WindowSize.DEFAULT_WIN_SIZE));
            assertThat(connection.outbound().getRemainingWindowSize(), is(WindowSize.DEFAULT_WIN_SIZE));
            assertThat(sibling.outbound().getRemainingWindowSize(), is(WindowSize.DEFAULT_WIN_SIZE));
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
        }
    }

    @ParameterizedTest
    @CsvSource({"CLIENT,false", "CLIENT,true", "SERVER,false", "SERVER,true"})
    void closureWakesNativeCreditWaiterWithCanonicalFailure(ConnectionFlowControl.Type type,
                                                           boolean connectionCredit) throws Exception {
        ConnectionFlowControl connection = connection(type);
        StreamFlowControl stream = stream(connection, 1);
        StreamFlowControl sibling = stream(connection, 3);
        if (connectionCredit) {
            connection.outbound().decrementWindowSize(WindowSize.DEFAULT_WIN_SIZE);
        } else {
            stream.outbound().resetStreamWindowSize(0);
        }
        FutureTask<Http2Exception> observation = new FutureTask<>(() -> observe(stream.outbound(), true));
        Thread waiter = Thread.ofPlatform().unstarted(observation);
        try {
            waiter.start();
            awaitCreditWait(waiter);
            stream.closeOutbound();
            Http2Exception failure = observe(stream.outbound(), false);
            assertGeneric(failure);
            assertThat(observation.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), sameInstance(failure));
            assertFailure(stream, failure);
            if (connectionCredit) {
                assertThat(sibling.outbound().getRemainingWindowSize(), is(0));
                connection.incrementOutboundConnectionWindowSize(1);
                assertThat(sibling.outbound().getRemainingWindowSize(), is(1));
            } else {
                assertThat(sibling.outbound().getRemainingWindowSize(), is(WindowSize.DEFAULT_WIN_SIZE));
            }
        } finally {
            waiter.interrupt();
            assertThat(waiter.join(WAIT_TIMEOUT), is(true));
        }
    }

    @ParameterizedTest
    @EnumSource(ConnectionFlowControl.Type.class)
    void closurePublicationRejectsCreditBeforeWakeup(ConnectionFlowControl.Type type) {
        StreamFlowControl stream = stream(connection(type), 1);
        FlowControlImpl.Outbound outbound = (FlowControlImpl.Outbound) stream.outbound();
        outbound.publishConnectionClosed();
        Http2Exception failure = observe(outbound, false);
        assertGeneric(failure);
        assertFailure(stream, failure);
        stream.closeOutbound();
        assertFailure(stream, failure);
    }

    @ParameterizedTest
    @EnumSource(ConnectionFlowControl.Type.class)
    void typedCancellationBeforeClosureRetainsExactFailure(ConnectionFlowControl.Type type) {
        StreamFlowControl stream = stream(connection(type), 1);
        TypedFailure failure = new TypedFailure();
        stream.cancelOutbound(failure);
        stream.closeOutbound();
        assertFailure(stream, failure);
        assertThat(assertThrows(TypedFailure.class, stream.outbound()::getRemainingWindowSize), sameInstance(failure));
    }

    @ParameterizedTest
    @EnumSource(ConnectionFlowControl.Type.class)
    void typedCancellationReplacesUnobservedGenericClosure(ConnectionFlowControl.Type type) {
        StreamFlowControl stream = stream(connection(type), 1);
        stream.closeOutbound();
        TypedFailure failure = new TypedFailure();
        stream.cancelOutbound(failure);
        stream.closeOutbound();
        assertFailure(stream, failure);
        assertThat(assertThrows(TypedFailure.class, stream.outbound()::blockTillUpdate), sameInstance(failure));
    }

    @ParameterizedTest
    @EnumSource(ConnectionFlowControl.Type.class)
    void typedCancellationReplacesMaterializedGenericAndEarlierExplicitFailures(ConnectionFlowControl.Type type) {
        StreamFlowControl stream = stream(connection(type), 1);
        stream.closeOutbound();
        Http2Exception generic = observe(stream.outbound(), false);
        assertGeneric(generic);
        assertFailure(stream, generic);
        TypedFailure first = new TypedFailure();
        Http2Exception second = new Http2Exception(Http2ErrorCode.CANCEL, "replacement cancellation");
        stream.cancelOutbound(first);
        assertFailure(stream, first);
        stream.cancelOutbound(second);
        stream.closeOutbound();
        assertFailure(stream, second);
        stream.cancelOutbound(first);
        stream.closeOutbound();
        assertThrows(NullPointerException.class, () -> stream.cancelOutbound(null));
        assertFailure(stream, first);
        assertThat(generic, not(sameInstance(first)));
        assertThat(generic, not(sameInstance(second)));
        assertGeneric(generic);
    }

    private static ConnectionFlowControl connection(ConnectionFlowControl.Type type) {
        BiConsumer<Integer, Http2WindowUpdate> updates = (streamId, update) -> { };
        var builder = switch (type) {
        case CLIENT -> ConnectionFlowControl.clientBuilder(updates);
        case SERVER -> ConnectionFlowControl.serverBuilder(updates);
        };
        return builder.blockTimeout(Duration.ofSeconds(30)).build();
    }

    private static StreamFlowControl stream(ConnectionFlowControl connection, int streamId) {
        return connection.createStreamFlowControl(streamId, WindowSize.DEFAULT_WIN_SIZE, WindowSize.DEFAULT_MAX_FRAME_SIZE);
    }

    private static Http2Exception observe(FlowControl.Outbound outbound, boolean wait) {
        return wait ? assertThrows(Http2Exception.class, outbound::blockTillUpdate)
                : assertThrows(Http2Exception.class, outbound::getRemainingWindowSize);
    }

    private static void assertGeneric(Http2Exception failure) {
        assertThat(failure.getClass(), sameInstance(Http2Exception.class));
        assertThat(failure.code(), is(Http2ErrorCode.STREAM_CLOSED));
        assertThat(failure.getMessage(), is("Connection is closed."));
    }

    private static void assertFailure(StreamFlowControl stream, Http2Exception failure) {
        assertThat(observe(stream.outbound(), false), sameInstance(failure));
        assertThat(observe(stream.outbound(), true), sameInstance(failure));
    }

    private static void awaitCreditWait(Thread waiter) throws InterruptedException {
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        long deadline = System.nanoTime() + WAIT_TIMEOUT.toNanos();
        do {
            ThreadInfo info = threads.getThreadInfo(waiter.threadId(), 32);
            if (info != null && info.getThreadState() == Thread.State.TIMED_WAITING
                    && Arrays.stream(info.getStackTrace()).anyMatch(frame ->
                            frame.getClassName().equals(WindowSizeImpl.Outbound.class.getName())
                                    && frame.getMethodName().equals("blockTillUpdate"))) {
                return;
            }
            TimeUnit.MILLISECONDS.sleep(1);
        } while (waiter.isAlive() && System.nanoTime() < deadline);
        throw new AssertionError("Waiter did not enter native flow-control wait: " + waiter.getState());
    }

    private static final class TypedFailure extends Http2Exception {
        private TypedFailure() {
            super(Http2ErrorCode.PROTOCOL, "typed peer failure");
        }
    }
}
