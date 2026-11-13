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
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.SocketContext;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class Http2FlowControlWatchdogTest {
    private static final Duration BUDGET = Duration.ofMillis(200);

    @ParameterizedTest
    @ValueSource(ints = {1, 4})
    void boundDataListenerFailureAfterReservationTerminatesWriter(int credit) {
        DataWriter transport = mock(DataWriter.class);
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((ignoredStream, ignoredUpdate) -> { })
                .blockTimeout(Duration.ofSeconds(5))
                .build();
        IllegalStateException listenerFailure = new IllegalStateException("DATA preparation failed");
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
                if (header.type() == Http2FrameType.DATA) {
                    throw listenerFailure;
                }
            }
        };
        TestWriter writer = new TestWriter(transport, connection, List.of(listener));
        FlowControl.Outbound outbound = connection.createStreamFlowControl(1, 65535, 16384).outbound();
        outbound.resetStreamWindowSize(credit);
        AtomicInteger completed = new AtomicInteger();
        try {
            assertThat(assertThrows(IllegalStateException.class,
                                    () -> writer.writeDataAndComplete(frame(1, 4), outbound, completed::incrementAndGet)),
                       is(listenerFailure));
            assertThat(outbound.getRemainingWindowSize(), is(0));
            assertThat(connection.outbound().getRemainingWindowSize(), is(65535 - credit));
            assertThat(completed.get(), is(0));
            verify(transport, never()).writeNow(any(BufferData.class));
            verify(transport).close();
            FlowControl.Outbound sibling = connection.createStreamFlowControl(3, 65535, 16384).outbound();
            IllegalStateException terminal = assertThrows(IllegalStateException.class,
                                                          () -> writer.writeData(frame(3, 1), sibling));
            assertThat(terminal.getCause(), is(listenerFailure));
            assertThat(writer.timeoutCount.get(), is(0));
        } finally {
            writer.connectionClosed();
        }
    }

    @Test
    void closeBetweenCutAndRegistrationDoesNotFailSibling() {
        Fixture fixture = new Fixture(BUDGET, 0);
        FlowControl.Outbound wrapper = fixture.wrapper();
        doAnswer(invocation -> {
            Http2FrameData[] frames = fixture.outbound.cut(invocation.getArgument(0));
            fixture.stream.cancelOutbound(new Http2Exception(Http2ErrorCode.STREAM_CLOSED, "Stream closed"));
            return frames;
        }).when(wrapper).cut(any(Http2FrameData.class));

        Http2Exception failure = assertThrows(Http2Exception.class,
                                              () -> fixture.writer.writeData(frame(1, 4), wrapper));
        assertThat(failure.code(), is(Http2ErrorCode.STREAM_CLOSED));
        fixture.writeSibling();
        verify(fixture.transport, never()).close();
        fixture.writer.connectionClosed();
    }

    @ParameterizedTest
    @ValueSource(ints = {4, 32769})
    @Timeout(10)
    void combinedWaitCancellationDoesNotFailSibling(int length) {
        // Exercise cancellation without allowing wall-clock expiry to preempt the wait callback.
        Fixture fixture = new Fixture(Duration.ofDays(1), 0);
        FlowControl.Outbound wrapper = fixture.wrapper();
        CancellationException cancellation = new CancellationException("gRPC call cancelled");
        doAnswer(ignored -> {
            fixture.stream.cancelOutbound(new Http2Exception(Http2ErrorCode.STREAM_CLOSED, "Stream closed"));
            throw cancellation;
        }).when(wrapper).blockTillUpdate();

        try {
            assertThat(assertThrows(CancellationException.class,
                                    () -> fixture.combined(frame(1, length), wrapper, () -> { })),
                       sameInstance(cancellation));
            verify(wrapper).blockTillUpdate();
            fixture.writeSibling();
            verify(fixture.transport, never()).close();
            assertThat(fixture.writer.timeoutCount.get(), is(0));
            assertThat(fixture.writer.timeout.get(), nullValue());
        } finally {
            fixture.writer.connectionClosed();
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void synchronousExpiryPublishesFailureBeforeCallerCanWriteTrailers(long nanos) throws Exception {
        Fixture fixture = new Fixture(Duration.ofNanos(nanos), 0);
        CountDownLatch hookRelease = new CountDownLatch(1);
        fixture.writer.abort = () -> await(hookRelease);
        try {
            Http2Exception failure = assertThrows(Http2Exception.class,
                                                  () -> fixture.writer.writeData(frame(1, 4), fixture.outbound));
            assertTimeout(failure);
            IllegalStateException terminal = assertThrows(IllegalStateException.class,
                                                          () -> fixture.writer.writeHeaders(headers(), 1,
                                                                  Http2Flag.HeaderFlags.create(Http2Flag.END_OF_STREAM
                                                                                               | Http2Flag.END_OF_HEADERS),
                                                                  fixture.outbound));
            assertThat(terminal.getCause(), sameInstance(failure));
            assertThat(fixture.writer.timedOut.await(5, TimeUnit.SECONDS), is(true));
            assertThat(fixture.writer.timeout.get(), sameInstance(failure));
            assertThat(fixture.writer.timeoutCount.get(), is(1));
        } finally {
            hookRelease.countDown();
            fixture.writer.connectionClosed();
        }
    }

    @Test
    void nativeWaitTimeoutPublishesSameFailureToCallerHookAndWriter() throws Exception {
        Fixture fixture = new Fixture(Duration.ofDays(1), 0);
        FlowControl.Outbound wrapper = fixture.wrapper();
        Http2Exception nativeFailure = new Http2Exception(Http2ErrorCode.FLOW_CONTROL, "Native wait timed out",
                                                        new TimeoutException("Native wait timed out"));
        doAnswer(ignored -> {
            throw nativeFailure;
        }).when(wrapper).blockTillUpdate();
        try {
            Http2Exception failure = assertThrows(Http2Exception.class,
                                                  () -> fixture.writer.writeData(frame(1, 4), wrapper));
            assertTimeout(failure);
            assertThat(failure, not(sameInstance(nativeFailure)));
            verify(wrapper).blockTillUpdate();
            assertThat(fixture.writer.timedOut.await(5, TimeUnit.SECONDS), is(true));
            assertThat(fixture.writer.timeout.get(), sameInstance(failure));
            IllegalStateException terminal = assertThrows(IllegalStateException.class, fixture::writeSibling);
            assertThat(terminal.getCause(), sameInstance(failure));
            assertThat(fixture.writer.timeoutCount.get(), is(1));
        } finally {
            fixture.writer.connectionClosed();
        }
    }

    @Test
    void partialTransportWriteCannotOutliveFragmentDeadlineThroughWrapper() throws Exception {
        List<FlowControlWatchdog.Fragment> fragments = new CopyOnWriteArrayList<>();
        Fixture fixture = controlledFixture(1, fragments::add);
        CountDownLatch inTransport = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        AtomicInteger completed = new AtomicInteger();
        fixture.writer.abort = released::countDown;
        doAnswer(ignored -> {
            inTransport.countDown();
            await(released);
            return null;
        }).when(fixture.transport).writeNow(any(BufferData.class));
        FlowControl.Outbound wrapper = fixture.wrapper();
        FutureTask<Throwable> task = start(() -> fixture.writer.writeDataAndComplete(frame(1, 4), wrapper, completed::incrementAndGet));
        try {
            assertThat(inTransport.await(5, TimeUnit.SECONDS), is(true));
            assertThat(fragments.size(), is(1));
            FlowControlWatchdog.Fragment original = fragments.getFirst();
            // Apply credit while the transport is blocked, then expire the original fragment explicitly.
            for (int i = 0; i < 3; i++) {
                fixture.outbound.incrementStreamWindowSize(1);
                fixture.connection.incrementOutboundConnectionWindowSize(1);
            }
            assertThat(task.isDone(), is(false));
            assertThat(completed.get(), is(0));
            assertThat(fragments.size(), is(1));
            Http2Exception expired = assertThrows(Http2Exception.class, original::timedOut);
            assertTimeout(expired);
            assertThat(fixture.writer.timedOut.await(5, TimeUnit.SECONDS), is(true));
            Throwable failure = task.get(5, TimeUnit.SECONDS);
            assertThat(failure, sameInstance(expired));
            assertThat(fixture.writer.timeout.get(), sameInstance(failure));
            IllegalStateException terminal = assertThrows(IllegalStateException.class, fixture::writeSibling);
            assertThat(terminal.getCause(), sameInstance(failure));
            assertThat(completed.get(), is(0));
            verify(wrapper).cut(any(Http2FrameData.class));
            assertThat(fixture.writer.timeoutCount.get(), is(1));
            assertThat(fragments.size(), is(1));
        } finally {
            released.countDown();
            fixture.writer.connectionClosed();
            task.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void finalCloseWaitsForClaimedTimeoutHook() throws Exception {
        Fixture fixture = new Fixture(BUDGET, 0);
        CountDownLatch hookRelease = new CountDownLatch(1);
        CountDownLatch closeEntered = new CountDownLatch(1);
        AtomicReference<Thread> closer = new AtomicReference<>();
        fixture.writer.abort = () -> await(hookRelease);
        FutureTask<Throwable> write = start(() -> fixture.writer.writeData(frame(1, 4), fixture.outbound));
        try {
            assertThat(fixture.writer.timedOut.await(5, TimeUnit.SECONDS), is(true));
            FutureTask<Throwable> close = start(() -> {
                closer.set(Thread.currentThread());
                closeEntered.countDown();
                fixture.writer.connectionClosed();
            });
            assertThat(closeEntered.await(5, TimeUnit.SECONDS), is(true));
            awaitTimeoutFence(closer.get());
            assertThat("the timeout hook remains held while close waits", hookRelease.getCount(), is(1L));
            assertThat(close.isDone(), is(false));
            hookRelease.countDown();
            assertThat(close.get(5, TimeUnit.SECONDS), nullValue());
            Throwable failure = write.get(5, TimeUnit.SECONDS);
            assertTimeout(failure);
            assertThat(fixture.writer.timeout.get(), sameInstance(failure));
            assertThat(fixture.writer.timeoutCount.get(), is(1));
            assertThat("the timeout hook completed without a hidden assertion failure", failure.getSuppressed().length, is(0));
        } finally {
            hookRelease.countDown();
            fixture.writer.connectionClosed();
            Thread closeThread = closer.get();
            if (closeThread != null) {
                assertThat(closeThread.join(Duration.ofSeconds(5)), is(true));
            }
            write.get(5, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void trickleAcrossWrappedWaitsDoesNotRenewDeadline(boolean depleteConnection) throws Exception {
        // Coordinate progress before explicit expiry; wall-clock expiry is covered by the watchdog tests.
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((ignoredStream, ignoredUpdate) -> { })
                .blockTimeout(Duration.ofDays(1))
                .build();
        FlowControlWatchdog nativeWatchdog = connection.bindWatchdog();
        FlowControlWatchdog watchdog = mock(FlowControlWatchdog.class, delegatesTo(nativeWatchdog));
        AtomicReference<FlowControlWatchdog.Fragment> original = new AtomicReference<>();
        AtomicInteger registrations = new AtomicInteger();
        doAnswer(invocation -> {
            FlowControlWatchdog.Fragment fragment = nativeWatchdog.start(invocation.getArgument(0),
                                                                         invocation.getArgument(1),
                                                                         invocation.getArgument(2));
            original.compareAndSet(null, fragment);
            registrations.incrementAndGet();
            return fragment;
        }).when(watchdog).start(anyInt(), any(), any());
        ConnectionFlowControl boundConnection = mock(ConnectionFlowControl.class, delegatesTo(connection));
        doAnswer(ignored -> watchdog).when(boundConnection).bindWatchdog();
        DataWriter transport = mock(DataWriter.class);
        TestWriter writer = new TestWriter(transport, boundConnection);
        FlowControl.Outbound outbound = connection.createStreamFlowControl(1, 65535, 16384).outbound();
        outbound.resetStreamWindowSize(1);
        if (depleteConnection) {
            connection.outbound().decrementWindowSize(65534);
        }
        AtomicInteger prefixes = new AtomicInteger();
        doAnswer(ignored -> {
            prefixes.incrementAndGet();
            return null;
        }).when(transport).writeNow(any(BufferData.class));
        FlowControl.Outbound wrapper = mock(FlowControl.Outbound.class, delegatesTo(outbound));
        AtomicInteger waits = new AtomicInteger();
        CountDownLatch progressed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(ignored -> {
            if (waits.incrementAndGet() <= 2) {
                outbound.incrementStreamWindowSize(1);
                connection.incrementOutboundConnectionWindowSize(1);
                outbound.blockTillUpdate();
            } else {
                progressed.countDown();
                await(release);
            }
            return null;
        }).when(wrapper).blockTillUpdate();
        FutureTask<Throwable> write = start(() -> writer.writeData(frame(1, 100), wrapper));
        try {
            assertThat(progressed.await(5, TimeUnit.SECONDS), is(true));
            assertThat(prefixes.get(), is(3));
            assertThat(waits.get(), is(3));
            assertThat(registrations.get(), is(1));
            Http2Exception failure = assertThrows(Http2Exception.class, original.get()::timedOut);
            assertTimeout(failure);
            release.countDown();
            assertThat(write.get(5, TimeUnit.SECONDS), sameInstance(failure));
            assertThat(writer.timedOut.await(5, TimeUnit.SECONDS), is(true));
            assertThat(writer.timeout.get(), sameInstance(failure));
            assertThat(writer.timeoutCount.get(), is(1));
            assertThat(registrations.get(), is(1));
        } finally {
            release.countDown();
            writer.connectionClosed();
            write.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void completedFragmentRetiresDeadlineBeforeEndStreamCallback() throws Exception {
        AtomicReference<FlowControlWatchdog.Fragment> fragment = new AtomicReference<>();
        Fixture fixture = controlledFixture(1, fragment::set);
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger completed = new AtomicInteger();
        doAnswer(ignored -> {
            if (writes.incrementAndGet() == 1) {
                fixture.outbound.incrementStreamWindowSize(3);
            }
            return null;
        }).when(fixture.transport).writeNow(any(BufferData.class));
        try {
            fixture.writer.writeDataAndComplete(frame(1, 4), fixture.wrapper(), () -> {
                assertThat(fragment.get(), notNullValue());
                // Attempt expiry before stream closure can independently cancel the fragment.
                fragment.get().timedOut();
                fixture.stream.cancelOutbound(new Http2Exception(Http2ErrorCode.STREAM_CLOSED, "Stream closed"));
                completed.incrementAndGet();
            });
            assertThat(completed.get(), is(1));
            assertThat(fixture.writer.timeoutCount.get(), is(0));
            assertThat(fixture.writer.timeout.get(), nullValue());
            fixture.writeSibling();
        } finally {
            fixture.writer.connectionClosed();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(10)
    void completeDataFramesRetireAndRearmDeadline(boolean expireNext) throws Exception {
        List<FlowControlWatchdog.Fragment> fragments = new CopyOnWriteArrayList<>();
        Fixture fixture = controlledFixture(1, fragments::add);
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger completed = new AtomicInteger();
        CountDownLatch nextWait = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(ignored -> {
            if (writes.incrementAndGet() == 1) {
                fixture.outbound.incrementStreamWindowSize(3);
            }
            return null;
        }).when(fixture.transport).writeNow(any(BufferData.class));
        FlowControl.Outbound wrapper = fixture.wrapper();
        doAnswer(ignored -> {
            if (completed.get() == 1) {
                nextWait.countDown();
                await(release);
            }
            fixture.outbound.blockTillUpdate();
            return null;
        }).when(wrapper).blockTillUpdate();
        FutureTask<Throwable> write = start(() -> {
            fixture.writer.writeData(frame(1, 4, false), wrapper);
            completed.incrementAndGet();
            fixture.writer.writeDataAndComplete(frame(1, 4), wrapper, completed::incrementAndGet);
        });
        try {
            assertThat(nextWait.await(5, TimeUnit.SECONDS), is(true));
            assertThat(completed.get(), is(1));
            assertThat(writes.get(), is(2));
            assertThat(fragments.size(), is(2));
            fragments.getFirst().timedOut();
            if (expireNext) {
                Http2Exception expiry = assertThrows(Http2Exception.class, () -> fragments.get(1).timedOut());
                assertTimeout(expiry);
                release.countDown();
                assertThat(write.get(5, TimeUnit.SECONDS), sameInstance(expiry));
                assertThat(fixture.writer.timedOut.await(5, TimeUnit.SECONDS), is(true));
                assertThat(fixture.writer.timeout.get(), sameInstance(expiry));
                assertThat(fixture.writer.timeoutCount.get(), is(1));
                assertThat(completed.get(), is(1));
            } else {
                fixture.outbound.incrementStreamWindowSize(4);
                release.countDown();
                assertThat(write.get(5, TimeUnit.SECONDS), nullValue());
                fragments.get(1).timedOut();
                assertThat(completed.get(), is(2));
                assertThat(writes.get(), is(3));
                assertThat(fixture.writer.timeoutCount.get(), is(0));
                fixture.writeSibling();
            }
        } finally {
            release.countDown();
            fixture.writer.connectionClosed();
            write.get(5, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(10)
    void closeCancelsRegisteredFragment(boolean connectionClose) throws Exception {
        // Exercise cancellation without letting wall-clock expiry compete with the coordinating thread.
        // FlowControlWatchdogTest.closedFragmentCannotExpire explicitly attempts expiry after closure.
        Fixture fixture = new Fixture(Duration.ofDays(1), 0);
        CountDownLatch waiting = new CountDownLatch(1);
        FlowControl.Outbound wrapper = fixture.wrapper();
        doAnswer(ignored -> {
            waiting.countDown();
            fixture.outbound.blockTillUpdate();
            return null;
        }).when(wrapper).blockTillUpdate();
        FutureTask<Throwable> write = start(() -> fixture.writer.writeData(frame(1, 4), wrapper));
        try {
            assertThat(waiting.await(5, TimeUnit.SECONDS), is(true));
            if (connectionClose) {
                fixture.writer.connectionClosed();
            } else {
                fixture.stream.cancelOutbound(new Http2Exception(Http2ErrorCode.STREAM_CLOSED, "Stream closed"));
            }
            Throwable failure = write.get(5, TimeUnit.SECONDS);
            assertThat(failure, instanceOf(Http2Exception.class));
            assertThat(((Http2Exception) failure).code(), is(Http2ErrorCode.STREAM_CLOSED));
            assertThat(assertThrows(Http2Exception.class, fixture.outbound::getRemainingWindowSize), sameInstance(failure));
            if (!connectionClose) {
                fixture.writeSibling();
            }
        } finally {
            fixture.writer.connectionClosed();
        }
        assertThat(fixture.writer.timeoutCount.get(), is(0));
        assertThat(fixture.writer.timeout.get(), nullValue());
    }

    @Test
    void fullyCreditedTransportWriteHasNoFlowControlDeadline() throws Exception {
        Fixture fixture = new Fixture(BUDGET, 4);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger completed = new AtomicInteger();
        doAnswer(ignored -> {
            entered.countDown();
            await(release);
            return null;
        }).when(fixture.transport).writeNow(any(BufferData.class));
        FutureTask<Throwable> write = start(() -> fixture.writer.writeDataAndComplete(frame(1, 4), fixture.outbound,
                                                                          completed::incrementAndGet));
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS), is(true));
            assertThat(fixture.writer.timedOut.await(350, TimeUnit.MILLISECONDS), is(false));
            release.countDown();
            assertThat(write.get(5, TimeUnit.SECONDS), nullValue());
            assertThat(completed.get(), is(1));
        } finally {
            release.countDown();
            fixture.writer.connectionClosed();
        }
    }

    @Test
    void combinedHeadersRecheckCreditWithoutConsumingPayloadOrStartingDeadline() throws Exception {
        Fixture fixture = new Fixture(BUDGET, 1);
        List<BufferData> writes = new CopyOnWriteArrayList<>();
        CountDownLatch headersEntered = new CountDownLatch(1);
        CountDownLatch releaseHeaders = new CountDownLatch(1);
        AtomicInteger completed = new AtomicInteger();
        AtomicInteger bytesWritten = new AtomicInteger();
        doAnswer(invocation -> {
            BufferData bytes = invocation.getArgument(0);
            writes.add(bytes.copy());
            if (writes.size() == 1) {
                headersEntered.countDown();
                await(releaseHeaders);
            }
            return null;
        }).when(fixture.transport).writeNow(any(BufferData.class));
        FutureTask<Throwable> write = start(() -> bytesWritten.set(fixture.combined(frame(1, 4), fixture.wrapper(),
                                                                                  completed::incrementAndGet)));
        try {
            assertThat(headersEntered.await(5, TimeUnit.SECONDS), is(true));
            fixture.outbound.incrementStreamWindowSize(3);
            assertThat(fixture.writer.timedOut.await(350, TimeUnit.MILLISECONDS), is(false));
            releaseHeaders.countDown();
            assertThat(write.get(5, TimeUnit.SECONDS), nullValue());
            assertThat(completed.get(), is(1));
            assertThat(bytesWritten.get(), is(writes.stream().mapToInt(BufferData::available).sum()));
            assertPayload(writes, 4);
        } finally {
            releaseHeaders.countDown();
            fixture.writer.connectionClosed();
        }
    }



    @Test
    void typedReservationCancellationDoesNotTerminateWriterOrAbortSibling() throws Exception {
        Fixture fixture = new Fixture(BUDGET, 4);
        FlowControl.Outbound wrapper = fixture.wrapper();
        Http2Exception cancelled = new Http2Exception(Http2ErrorCode.REFUSED_STREAM, "Reservation cancelled");
        doAnswer(invocation -> {
            fixture.stream.cancelOutbound(cancelled);
            throw cancelled;
        }).when(wrapper).decrementWindowSize(4);
        try {
            assertThat(assertThrows(Http2Exception.class,
                                    () -> fixture.writer.writeData(frame(1, 4), wrapper)), sameInstance(cancelled));
            assertThat(fixture.connection.outbound().getRemainingWindowSize(), is(65535));
            fixture.writeSibling();
            verify(fixture.transport, never()).close();
            assertThat(fixture.writer.timedOut.await(350, TimeUnit.MILLISECONDS), is(false));
        } finally {
            fixture.writer.connectionClosed();
        }
    }

    @Test
    void observerBridgeRetainsWritingThreadAndIndependentFragmentNotifications() {
        Fixture fixture = new Fixture(Duration.ofSeconds(5), 0);
        fixture.connection.resetMaxFrameSize(65536);
        int length = 2 * WindowSize.DEFAULT_MAX_FRAME_SIZE;
        List<BufferData> writes = new CopyOnWriteArrayList<>();
        List<Boolean> completions = new CopyOnWriteArrayList<>();
        AtomicInteger stalls = new AtomicInteger();
        Thread caller = Thread.currentThread();
        doAnswer(invocation -> {
            writes.add(invocation.<BufferData>getArgument(0).copy());
            return null;
        }).when(fixture.transport).writeNow(any(BufferData.class));
        try {
            fixture.writer.writeData(frame(1, length), fixture.outbound, new Http2ConnectionWriter.DataWriteObserver() {
                @Override
                public void stalled() {
                    assertThat(Thread.currentThread(), sameInstance(caller));
                    stalls.incrementAndGet();
                    fixture.outbound.incrementStreamWindowSize(WindowSize.DEFAULT_MAX_FRAME_SIZE);
                }

                @Override
                public void stallEnded(boolean completed) {
                    assertThat(Thread.currentThread(), sameInstance(caller));
                    completions.add(completed);
                }
            });
            assertThat(stalls.get(), is(2));
            assertThat(completions, is(List.of(true, true)));
            assertThat(writes.size(), is(2));
            for (BufferData write : writes) {
                assertThat(write.available(), is(WindowSize.DEFAULT_MAX_FRAME_SIZE + Http2FrameHeader.LENGTH));
            }
            assertPayload(writes, length);
        } finally {
            fixture.writer.connectionClosed();
        }
    }

    private static Fixture controlledFixture(int credit, Consumer<FlowControlWatchdog.Fragment> fragment) {
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((ignoredStream, ignoredUpdate) -> { })
                .blockTimeout(Duration.ofDays(1))
                .build();
        FlowControlWatchdog nativeWatchdog = connection.bindWatchdog();
        FlowControlWatchdog watchdog = mock(FlowControlWatchdog.class, delegatesTo(nativeWatchdog));
        doAnswer(invocation -> {
            FlowControlWatchdog.Fragment registered = nativeWatchdog.start(invocation.getArgument(0),
                                                                           invocation.getArgument(1),
                                                                           invocation.getArgument(2));
            fragment.accept(registered);
            return registered;
        }).when(watchdog).start(anyInt(), any(), any());
        ConnectionFlowControl boundConnection = mock(ConnectionFlowControl.class, delegatesTo(connection));
        doAnswer(ignored -> watchdog).when(boundConnection).bindWatchdog();
        return new Fixture(boundConnection, credit);
    }

    private static void assertPayload(List<BufferData> writes, int length) {
        BufferData wire = BufferData.create(writes.toArray(BufferData[]::new));
        int received = 0;
        boolean ended = false;
        while (wire.available() != 0) {
            Http2FrameHeader header = Http2FrameHeader.create(wire);
            if (header.type() == Http2FrameType.DATA) {
                for (int i = 0; i < header.length(); i++) {
                    assertThat(wire.read(), is(received++ & 0xff));
                }
                ended = header.flags(Http2FrameTypes.DATA).endOfStream();
            } else {
                byte[] ignored = new byte[header.length()];
                wire.read(ignored);
            }
        }
        assertThat(received, is(length));
        assertThat(ended, is(true));
    }

    private static Http2FrameData frame(int streamId, int length) {
        return frame(streamId, length, true);
    }

    private static Http2FrameData frame(int streamId, int length, boolean endStream) {
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; i++) {
            bytes[i] = (byte) i;
        }
        return new Http2FrameData(Http2FrameHeader.create(length, Http2FrameTypes.DATA,
                                                         Http2Flag.DataFlags.create(endStream ? Http2Flag.END_OF_STREAM : 0), streamId),
                                  BufferData.create(bytes));
    }

    private static Http2Headers headers() {
        return Http2Headers.create(WritableHeaders.create()).status(Status.OK_200);
    }

    private static FutureTask<Throwable> start(Runnable action) {
        FutureTask<Throwable> task = new FutureTask<>(() -> {
            try {
                action.run();
                return null;
            } catch (Throwable t) {
                return t;
            }
        });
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

    private static void assertTimeout(Throwable failure) {
        assertThat(failure, instanceOf(Http2Exception.class));
        Http2Exception exception = (Http2Exception) failure;
        assertThat(exception.code(), is(Http2ErrorCode.FLOW_CONTROL));
        assertThat(exception.getCause(), instanceOf(TimeoutException.class));
    }

    private static final class Fixture {
        private final DataWriter transport = mock(DataWriter.class);
        private final ConnectionFlowControl connection;
        private final TestWriter writer;
        private final StreamFlowControl stream;
        private final FlowControl.Outbound outbound;

        private Fixture(Duration timeout, int credit) {
            this(ConnectionFlowControl.serverBuilder((ignoredStream, ignoredUpdate) -> { }).blockTimeout(timeout).build(), credit);
        }

        private Fixture(ConnectionFlowControl connection, int credit) {
            this.connection = connection;
            writer = new TestWriter(transport, connection);
            stream = connection.createStreamFlowControl(1, 65535, 16384);
            outbound = stream.outbound();
            outbound.resetStreamWindowSize(credit);
        }

        private FlowControl.Outbound wrapper() {
            return mock(FlowControl.Outbound.class, delegatesTo(outbound));
        }

        private int combined(Http2FrameData frame, FlowControl.Outbound flowControl, Runnable complete) {
            int written = writer.writeHeaders(headers(), 1, Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                              frame, flowControl);
            complete.run();
            return written;
        }

        private void writeSibling() {
            StreamFlowControl sibling = connection.createStreamFlowControl(3, 65535, 16384);
            writer.writeData(frame(3, 1), sibling.outbound());
            sibling.cancelOutbound(new Http2Exception(Http2ErrorCode.STREAM_CLOSED, "Sibling complete"));
        }
    }

    private static final class TestWriter extends Http2ConnectionWriter {
        private final CountDownLatch timedOut = new CountDownLatch(1);
        private final AtomicInteger timeoutCount = new AtomicInteger();
        private final AtomicReference<Http2Exception> timeout = new AtomicReference<>();
        private volatile Runnable abort = () -> { };

        private TestWriter(DataWriter writer, ConnectionFlowControl connection) {
            this(writer, connection, List.of());
        }

        private TestWriter(DataWriter writer, ConnectionFlowControl connection, List<Http2FrameListener> listeners) {
            super(mock(SocketContext.class), writer, listeners, connection);
        }

        @Override
        protected void flowControlTimedOut(Http2Exception failure) {
            timeout.set(failure);
            timeoutCount.incrementAndGet();
            timedOut.countDown();
            abort.run();
        }

        private void writeDataAndComplete(Http2FrameData frame, FlowControl.Outbound outbound, Runnable completed) {
            writeData(frame, outbound);
            completed.run();
        }
    }
}
