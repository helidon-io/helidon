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
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class Http2FlowControlWatchdogTest {
    private static final Duration BUDGET = Duration.ofMillis(200);

    @ParameterizedTest
    @EnumSource(DataPath.class)
    void watchdogLimitsDataFragmentsEvenWhenPeerAllowsLargerFrames(DataPath path) {
        DataWriter transport = mock(DataWriter.class);
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((_, _) -> { })
                .blockTimeout(Duration.ofSeconds(5))
                .build();
        TestWriter writer = new TestWriter(transport, connection);
        connection.resetMaxFrameSize(1024 * 1024);
        FlowControl.Outbound outbound = connection.createStreamFlowControl(1, 65535, 16384).outbound();
        assertThat(outbound.maxFrameSize(), is(1024 * 1024));
        List<BufferData> writes = new CopyOnWriteArrayList<>();
        AtomicInteger completed = new AtomicInteger();
        doAnswer(invocation -> {
            BufferData bytes = invocation.getArgument(0);
            writes.add(bytes.copy());
            return null;
        }).when(transport).writeNow(any(BufferData.class));
        try {
            Http2FrameData data = frame(1, 32769);
            Http2Flag.HeaderFlags flags = Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS);
            switch (path) {
            case DATA -> writer.writeData(data, outbound, completed::incrementAndGet);
            case GUARDED -> writer.writeDataGuarded(data, outbound, completed, _ -> { }, _ -> { },
                                                    completed::incrementAndGet);
            case HEADERS_DATA -> writer.writeHeaders(headers(), 1, flags, data, outbound, completed::incrementAndGet);
            case STREAM_DATA -> writer.streamWriter(1, outbound, completed::incrementAndGet).writeData(data, outbound);
            case STREAM_HEADERS_DATA -> writer.streamWriter(1, outbound, completed::incrementAndGet)
                    .writeHeaders(headers(), 1, flags, data, outbound);
            }
            assertThat(completed.get(), is(1));
            assertDataFragments(writes, List.of(16384, 16384, 1));
            assertThat(outbound.getRemainingWindowSize(), is(65535 - 32769));
            assertThat(connection.outbound().getRemainingWindowSize(), is(65535 - 32769));
        } finally {
            writer.connectionClosed();
        }
    }

    @Test
    void writerWithoutWatchdogUsesPeerFrameLimit() {
        DataWriter transport = mock(DataWriter.class);
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((_, _) -> { }).build();
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), transport, List.of());
        connection.resetMaxFrameSize(1024 * 1024);
        FlowControl.Outbound outbound = connection.createStreamFlowControl(1, 65535, 16384).outbound();
        assertThat(outbound.maxFrameSize(), is(1024 * 1024));
        List<BufferData> writes = new CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            BufferData bytes = invocation.getArgument(0);
            writes.add(bytes.copy());
            return null;
        }).when(transport).writeNow(any(BufferData.class));
        writer.writeData(frame(1, 32769), outbound);
        assertDataFragments(writes, List.of(32769));
        assertThat(outbound.getRemainingWindowSize(), is(65535 - 32769));
        assertThat(connection.outbound().getRemainingWindowSize(), is(65535 - 32769));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 4})
    void boundDataListenerFailureAfterReservationTerminatesWriter(int credit) {
        DataWriter transport = mock(DataWriter.class);
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((_, _) -> { })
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
                                    () -> writer.writeData(frame(1, 4), outbound, completed::incrementAndGet)),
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closeBetweenCutAndFirstRegistrationRejectsFragment(boolean connectionClose) {
        Fixture fixture = new Fixture(BUDGET, 0);
        FlowControl.Outbound wrapper = fixture.wrapper();
        doAnswer(invocation -> {
            Http2FrameData[] frames = fixture.outbound.cut(invocation.getArgument(0));
            if (connectionClose) {
                fixture.writer.connectionClosed();
            } else {
                fixture.outbound.streamClosed();
            }
            return frames;
        }).when(wrapper).cut(any(Http2FrameData.class));

        Http2Exception failure = assertThrows(Http2Exception.class,
                                              () -> fixture.writer.writeData(frame(1, 4), wrapper));
        assertThat(failure.code(), is(Http2ErrorCode.CANCEL));
        if (!connectionClose) {
            fixture.writeSibling();
        }
        verify(fixture.transport, never()).close();
        fixture.writer.connectionClosed();
    }

    @ParameterizedTest
    @ValueSource(ints = {4, 32769})
    @Timeout(10)
    void combinedWaitCancellationDoesNotFailSibling(int length) {
        // Test cancellation without allowing watchdog expiry to compete with the wait callback.
        Fixture fixture = new Fixture(Duration.ofDays(1), 0);
        FlowControl.Outbound wrapper = fixture.wrapper();
        CancellationException cancellation = new CancellationException("gRPC call cancelled");
        doAnswer(_ -> {
            fixture.outbound.streamClosed();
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
    @ValueSource(booleans = {false, true})
    void combinedPreflightCancellationPreservesSiblingAndPendingHeaderUpdates(boolean cancelCut) throws Exception {
        Fixture fixture = new Fixture(Duration.ofDays(1), 4);
        FlowControl.Outbound wrapper = fixture.wrapper();
        CancellationException cancellation = new CancellationException("request cancelled before publication");
        AtomicInteger completed = new AtomicInteger();
        List<BufferData> writes = new CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            writes.add(((BufferData) invocation.getArgument(0)).copy());
            return null;
        }).when(fixture.transport).writeNow(any(BufferData.class));
        fixture.writer.updateHeaderTableSize(0);
        fixture.writer.updateHeaderTableSize(2048);
        fixture.writer.write(new Http2FrameData(Http2FrameHeader.create(0,
                Http2FrameTypes.SETTINGS, Http2Flag.SettingsFlags.create(Http2Flag.ACK), 0), BufferData.empty()));
        writes.clear();
        if (cancelCut) {
            doAnswer(_ -> {
                throw cancellation;
            }).when(wrapper).cut(any(Http2FrameData.class));
        } else {
            doAnswer(_ -> {
                throw cancellation;
            }).when(wrapper).getRemainingWindowSize();
        }
        try {
            Http2FrameData data = frame(1, 4);
            assertThat(assertThrows(CancellationException.class,
                    () -> fixture.combined(data, wrapper, completed::incrementAndGet)), sameInstance(cancellation));
            assertThat(writes.size(), is(0));
            assertThat(data.data().available(), is(4));
            assertThat(fixture.outbound.getRemainingWindowSize(), is(4));
            assertThat(fixture.connection.outbound().getRemainingWindowSize(), is(65535));
            assertThat(completed.get(), is(0));
            verify(fixture.transport, never()).close();

            FlowControl.Outbound sibling = fixture.connection.createStreamFlowControl(3, 65535, 16384).outbound();
            int written = fixture.writer.writeHeaders(headers(), 3,
                    Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS), frame(3, 4), sibling,
                    completed::incrementAndGet);
            assertThat(written, is(writes.stream().mapToInt(BufferData::available).sum()));
            assertThat(completed.get(), is(1));
            assertThat(writes.size(), is(1));
            BufferData wire = writes.getFirst().copy();
            assertThat(Http2FrameHeader.create(wire).type(), is(Http2FrameType.HEADERS));
            int update = wire.read();
            assertThat(update & 0xe0, is(0x20));
            assertThat(wire.readHpackInt(update, 5), is(0));
            update = wire.read();
            assertThat(update & 0xe0, is(0x20));
            assertThat(wire.readHpackInt(update, 5), is(2048));
            assertThat(wire.read(), is(0x88)); // Static HPACK entry for :status 200.
            Http2FrameHeader dataHeader = Http2FrameHeader.create(wire);
            assertThat(dataHeader.type(), is(Http2FrameType.DATA));
            assertThat(dataHeader.streamId(), is(3));
            assertThat(dataHeader.length(), is(4));
            assertThat(dataHeader.flags(Http2FrameTypes.DATA).endOfStream(), is(true));
            for (int i = 0; i < 4; i++) {
                assertThat(wire.read(), is(i));
            }
            assertThat(wire.available(), is(0));
            writes.clear();
            fixture.writer.writeHeaders(headers(), 5,
                    Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS), FlowControl.Outbound.NOOP);
            wire = writes.getFirst().copy();
            assertThat(Http2FrameHeader.create(wire).type(), is(Http2FrameType.HEADERS));
            assertThat(wire.read(), is(0x88));
            verify(fixture.transport, never()).close();
        } finally {
            fixture.writer.connectionClosed();
        }
    }

    @ParameterizedTest
    @EnumSource(CombinedFailureStage.class)
    void combinedFailureAfterPreflightRemainsFatal(CombinedFailureStage stage) {
        CancellationException failure = new CancellationException("failure after publication preflight");
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
                if (stage == CombinedFailureStage.HEADERS && header.type() == Http2FrameType.HEADERS) {
                    throw failure;
                }
            }
        };
        Fixture fixture = new Fixture(Duration.ofDays(1), 4, List.of(listener));
        FlowControl.Outbound wrapper = fixture.wrapper();
        AtomicInteger completed = new AtomicInteger();
        AtomicInteger writes = new AtomicInteger();
        if (stage == CombinedFailureStage.RESERVATION) {
            doAnswer(_ -> {
                fixture.outbound.decrementWindowSize(4);
                throw failure;
            }).when(wrapper).decrementWindowSize(4);
        }
        doAnswer(_ -> {
            writes.incrementAndGet();
            throw failure;
        }).when(fixture.transport).writeNow(any(BufferData.class));
        try {
            assertThat(assertThrows(CancellationException.class,
                    () -> fixture.combined(frame(1, 4), wrapper, completed::incrementAndGet)), sameInstance(failure));
            assertThat(completed.get(), is(0));
            assertThat(fixture.outbound.getRemainingWindowSize(), is(0));
            assertThat(fixture.connection.outbound().getRemainingWindowSize(), is(65531));
            assertThat(writes.get(), is(stage == CombinedFailureStage.TRANSPORT ? 1 : 0));
            verify(fixture.transport).close();
            IllegalStateException siblingFailure = assertThrows(IllegalStateException.class, fixture::writeSibling);
            assertThat(siblingFailure.getCause(), sameInstance(failure));
        } finally {
            fixture.writer.connectionClosed();
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1, 999999})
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
        doAnswer(_ -> {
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
        Fixture fixture = new Fixture(controlledConnection(fragments::add), 1, List.of());
        CountDownLatch inTransport = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        AtomicInteger completed = new AtomicInteger();
        fixture.writer.abort = released::countDown;
        doAnswer(_ -> {
            inTransport.countDown();
            await(released);
            return null;
        }).when(fixture.transport).writeNow(any(BufferData.class));
        FlowControl.Outbound wrapper = fixture.wrapper();
        FutureTask<Throwable> task = start(() -> fixture.writer.writeData(frame(1, 4), wrapper, completed::incrementAndGet));
        try {
            assertThat(inTransport.await(5, TimeUnit.SECONDS), is(true));
            assertThat(fragments.size(), is(1));
            FlowControlWatchdog.Fragment original = fragments.getFirst();
            // Credit arriving during a blocked transport write must not retire its original deadline.
            for (int i = 0; i < 3; i++) {
                fixture.outbound.incrementStreamWindowSize(1);
                fixture.connection.incrementOutboundConnectionWindowSize(1);
            }
            assertThat(task.isDone(), is(false));
            assertThat(completed.get(), is(0));
            assertThat(fragments.size(), is(1));
            Http2Exception expiry = assertThrows(Http2Exception.class, original::timedOut);
            assertThat(fixture.writer.timedOut.await(5, TimeUnit.SECONDS), is(true));
            Throwable failure = task.get(5, TimeUnit.SECONDS);
            assertTimeout(failure);
            assertThat(failure, sameInstance(expiry));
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
        ConnectionFlowControl nativeConnection = ConnectionFlowControl.serverBuilder((_, _) -> { })
                .blockTimeout(Duration.ofDays(1))
                .build();
        FlowControlWatchdog nativeWatchdog = nativeConnection.bindWatchdog();
        FlowControlWatchdog watchdog = mock(FlowControlWatchdog.class, delegatesTo(nativeWatchdog));
        ConnectionFlowControl connection = mock(ConnectionFlowControl.class, delegatesTo(nativeConnection));
        doReturn(watchdog).when(connection).bindWatchdog();
        AtomicReference<FlowControlWatchdog.Fragment> original = new AtomicReference<>();
        AtomicInteger registrations = new AtomicInteger();
        doAnswer(invocation -> {
            FlowControlWatchdog.Fragment fragment = nativeWatchdog.start(invocation.getArgument(0),
                                                                          invocation.getArgument(1),
                                                                          invocation.getArgument(2),
                                                                          invocation.getArgument(3));
            registrations.incrementAndGet();
            original.compareAndSet(null, fragment);
            return fragment;
        }).when(watchdog).start(anyInt(), any(), any(), any());
        DataWriter transport = mock(DataWriter.class);
        TestWriter writer = new TestWriter(transport, connection);
        FlowControl.Outbound outbound = nativeConnection.createStreamFlowControl(1, 65535, 16384).outbound();
        outbound.resetStreamWindowSize(1);
        if (depleteConnection) {
            nativeConnection.outbound().decrementWindowSize(65534);
        }
        AtomicInteger prefixes = new AtomicInteger();
        doAnswer(_ -> {
            prefixes.incrementAndGet();
            return null;
        }).when(transport).writeNow(any(BufferData.class));
        FlowControl.Outbound wrapper = mock(FlowControl.Outbound.class, delegatesTo(outbound));
        AtomicInteger waits = new AtomicInteger();
        CountDownLatch thirdWait = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(_ -> {
            if (waits.incrementAndGet() <= 2) {
                outbound.incrementStreamWindowSize(1);
                nativeConnection.incrementOutboundConnectionWindowSize(1);
                outbound.blockTillUpdate();
            } else {
                thirdWait.countDown();
                await(release);
            }
            return null;
        }).when(wrapper).blockTillUpdate();
        FutureTask<Throwable> write = start(() -> writer.writeData(frame(1, 100), wrapper));
        try {
            assertThat(thirdWait.await(5, TimeUnit.SECONDS), is(true));
            assertThat(prefixes.get(), is(3));
            assertThat(registrations.get(), is(1));
            Http2Exception failure = assertThrows(Http2Exception.class, original.get()::timedOut);
            assertTimeout(failure);
            assertThat(writer.timedOut.await(5, TimeUnit.SECONDS), is(true));
            release.countDown();
            assertThat(write.get(5, TimeUnit.SECONDS), sameInstance(failure));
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
        Fixture fixture = new Fixture(controlledConnection(fragment::set), 1, List.of());
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger completed = new AtomicInteger();
        doAnswer(_ -> {
            if (writes.incrementAndGet() == 1) {
                fixture.outbound.incrementStreamWindowSize(3);
            }
            return null;
        }).when(fixture.transport).writeNow(any(BufferData.class));
        try {
            int bytes = fixture.writer.writeData(frame(1, 4), fixture.wrapper(), () -> {
                fragment.get().timedOut();
                fixture.outbound.streamClosed();
                completed.incrementAndGet();
            });
            assertThat(bytes, is(4 + 2 * Http2FrameHeader.LENGTH));
            assertThat(completed.get(), is(1));
            assertThat(fixture.writer.timeoutCount.get(), is(0));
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
        Fixture fixture = new Fixture(controlledConnection(fragments::add), 1, List.of());
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger completed = new AtomicInteger();
        CountDownLatch nextWait = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(_ -> {
            if (writes.incrementAndGet() == 1) {
                fixture.outbound.incrementStreamWindowSize(3);
            }
            return null;
        }).when(fixture.transport).writeNow(any(BufferData.class));
        FlowControl.Outbound wrapper = fixture.wrapper();
        doAnswer(_ -> {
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
            fixture.writer.writeData(frame(1, 4), wrapper);
            completed.incrementAndGet();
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
    void closeWhileFirstRegistrationReturnsCancelsFragment(boolean connectionClose) throws Exception {
        CountDownLatch registered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ConnectionFlowControl connection = controlledConnection(_ -> {
            registered.countDown();
            await(release);
        });
        Fixture fixture = new Fixture(connection, 0, List.of());
        FutureTask<Throwable> write = start(() -> fixture.writer.writeData(frame(1, 4), fixture.wrapper()));
        try {
            assertThat(registered.await(5, TimeUnit.SECONDS), is(true));
            if (connectionClose) {
                fixture.writer.connectionClosed();
            } else {
                fixture.outbound.streamClosed();
            }
            release.countDown();
            Throwable failure = write.get(5, TimeUnit.SECONDS);
            assertThat(failure, instanceOf(Http2Exception.class));
            assertThat(((Http2Exception) failure).code(), is(Http2ErrorCode.CANCEL));
            assertThat(fixture.writer.timeoutCount.get(), is(0));
            if (!connectionClose) {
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
        doAnswer(_ -> {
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
                fixture.outbound.streamClosed();
            }
            Throwable failure = write.get(5, TimeUnit.SECONDS);
            assertThat(failure, instanceOf(Http2Exception.class));
            assertThat(((Http2Exception) failure).code(), is(Http2ErrorCode.CANCEL));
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
        doAnswer(_ -> {
            entered.countDown();
            await(release);
            return null;
        }).when(fixture.transport).writeNow(any(BufferData.class));
        FutureTask<Throwable> write = start(() -> fixture.writer.writeData(frame(1, 4), fixture.outbound,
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
    void combinedSettingsShrinkDuringOptimisticCreditCheckPreservesPayload() {
        Fixture fixture = new Fixture(BUDGET, 4);
        List<BufferData> writes = new CopyOnWriteArrayList<>();
        FlowControl.Outbound wrapper = fixture.wrapper();
        AtomicInteger cuts = new AtomicInteger();
        AtomicInteger complete = new AtomicInteger();
        doAnswer(invocation -> {
            if (cuts.incrementAndGet() == 1) {
                fixture.outbound.resetStreamWindowSize(2);
            }
            return fixture.outbound.cut(invocation.getArgument(0));
        }).when(wrapper).cut(any(Http2FrameData.class));
        doAnswer(invocation -> {
            BufferData bytes = invocation.getArgument(0);
            writes.add(bytes.copy());
            if (writes.size() == 1) {
                fixture.outbound.incrementStreamWindowSize(2);
            }
            return null;
        }).when(fixture.transport).writeNow(any(BufferData.class));
        try {
            int written = fixture.combined(frame(1, 4), wrapper, complete::incrementAndGet);
            assertThat(complete.get(), is(1));
            assertThat(written, is(writes.stream().mapToInt(BufferData::available).sum()));
            assertPayload(writes, 4);
        } finally {
            fixture.writer.connectionClosed();
        }
    }

    @Test
    void creditedCombinedResponseRetainsSingleTransportWrite() throws Exception {
        Fixture fixture = new Fixture(BUDGET, 4);
        List<BufferData> writes = new CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            BufferData bytes = invocation.getArgument(0);
            writes.add(bytes.copy());
            return null;
        }).when(fixture.transport).writeNow(any(BufferData.class));
        try {
            fixture.combined(frame(1, 4), fixture.wrapper(), () -> { });
            assertThat(writes.size(), is(1));
            assertPayload(writes, 4);
            assertThat(fixture.writer.timedOut.await(350, TimeUnit.MILLISECONDS), is(false));
        } finally {
            fixture.writer.connectionClosed();
        }
    }

    private static void assertDataFragments(List<BufferData> writes, List<Integer> expectedLengths) {
        BufferData wire = BufferData.create(writes.toArray(BufferData[]::new));
        int received = 0;
        int dataFrames = 0;
        while (wire.available() != 0) {
            Http2FrameHeader header = Http2FrameHeader.create(wire);
            if (header.type() == Http2FrameType.DATA) {
                assertThat(header.length(), is(expectedLengths.get(dataFrames)));
                assertThat(header.flags(Http2FrameTypes.DATA).endOfStream(), is(dataFrames == expectedLengths.size() - 1));
                dataFrames++;
                for (int i = 0; i < header.length(); i++) {
                    assertThat(wire.read(), is(received++ & 0xff));
                }
            } else {
                byte[] ignored = new byte[header.length()];
                wire.read(ignored);
            }
        }
        assertThat(dataFrames, is(expectedLengths.size()));
        assertThat(received, is(expectedLengths.stream().mapToInt(Integer::intValue).sum()));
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

    private static ConnectionFlowControl controlledConnection(Consumer<FlowControlWatchdog.Fragment> onRegistration) {
        ConnectionFlowControl nativeConnection = ConnectionFlowControl.serverBuilder((_, _) -> { })
                .blockTimeout(Duration.ofDays(1))
                .build();
        FlowControlWatchdog nativeWatchdog = nativeConnection.bindWatchdog();
        FlowControlWatchdog watchdog = mock(FlowControlWatchdog.class, delegatesTo(nativeWatchdog));
        ConnectionFlowControl connection = mock(ConnectionFlowControl.class, delegatesTo(nativeConnection));
        doReturn(watchdog).when(connection).bindWatchdog();
        doAnswer(invocation -> {
            FlowControlWatchdog.Fragment registered = nativeWatchdog.start(invocation.getArgument(0),
                                                                           invocation.getArgument(1),
                                                                           invocation.getArgument(2),
                                                                           invocation.getArgument(3));
            onRegistration.accept(registered);
            return registered;
        }).when(watchdog).start(anyInt(), any(), any(), any());
        return connection;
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
                                                         Http2Flag.DataFlags.create(endStream ? Http2Flag.END_OF_STREAM : 0),
                                                         streamId),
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

    private enum CombinedFailureStage {
        RESERVATION, HEADERS, TRANSPORT
    }

    private enum DataPath {
        DATA, GUARDED, HEADERS_DATA, STREAM_DATA, STREAM_HEADERS_DATA
    }

    private static final class Fixture {
        private final DataWriter transport = mock(DataWriter.class);
        private final ConnectionFlowControl connection;
        private final TestWriter writer;
        private final FlowControl.Outbound outbound;

        private Fixture(Duration timeout, int credit) {
            this(timeout, credit, List.of());
        }

        private Fixture(Duration timeout, int credit, List<Http2FrameListener> listeners) {
            this(ConnectionFlowControl.serverBuilder((_, _) -> { }).blockTimeout(timeout).build(), credit, listeners);
        }

        private Fixture(ConnectionFlowControl connection, int credit, List<Http2FrameListener> listeners) {
            this.connection = connection;
            writer = new TestWriter(transport, connection, listeners);
            outbound = connection.createStreamFlowControl(1, 65535, 16384).outbound();
            outbound.resetStreamWindowSize(credit);
        }

        private FlowControl.Outbound wrapper() {
            return mock(FlowControl.Outbound.class, delegatesTo(outbound));
        }

        private int combined(Http2FrameData frame, FlowControl.Outbound flowControl, Runnable complete) {
            return writer.writeHeaders(headers(), 1, Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                       frame, flowControl, complete);
        }

        private void writeSibling() {
            FlowControl.Outbound sibling = connection.createStreamFlowControl(3, 65535, 16384).outbound();
            writer.writeData(frame(3, 1), sibling);
            sibling.streamClosed();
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
    }
}
