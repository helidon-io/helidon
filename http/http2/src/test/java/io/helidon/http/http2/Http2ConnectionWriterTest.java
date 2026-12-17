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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.SocketContext;
import io.helidon.http.HeaderName;
import io.helidon.http.HeaderNames;
import io.helidon.http.Method;
import io.helidon.http.WritableHeaders;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.arrayWithSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Http2ConnectionWriterTest {

    @Test
    void tryWriteResetFlushesAndFencesPendingWindowUpdate() throws InterruptedException {
        List<String> writtenFrames = new CopyOnWriteArrayList<>();
        AtomicInteger beforeWriteCalls = new AtomicInteger();
        AtomicReference<Throwable> updateFailure = new AtomicReference<>();
        CountDownLatch otherStreamWritten = new CountDownLatch(1);
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        Http2FrameData reset = new Http2RstStream(Http2ErrorCode.CANCEL)
                .toFrameData(null, 1, Http2Flag.NoFlags.create());
        doAnswer(invocation -> {
            BufferData bytes = ((BufferData) invocation.getArgument(0)).copy();
            Http2FrameHeader header = Http2FrameHeader.create(bytes);
            writtenFrames.add(header.type() + ":" + header.streamId());
            if (header.type() == Http2FrameType.DATA) {
                // Another thread queues the update while this callback owns the writer lock.
                Thread pendingUpdate = Thread.ofVirtual().start(() -> {
                    try {
                        writer.write(new Http2WindowUpdate(1)
                                             .toFrameData(null, 1, Http2Flag.NoFlags.create()));
                    } catch (Throwable t) {
                        updateFailure.compareAndSet(null, t);
                    }
                });
                try {
                    pendingUpdate.join(TimeUnit.SECONDS.toMillis(10));
                    assertThat(pendingUpdate.isAlive(), is(false));
                } finally {
                    pendingUpdate.interrupt();
                }
                assertThat(writer.tryWrite(reset, beforeWriteCalls::incrementAndGet), is(true));
            } else if (header.type() == Http2FrameType.RST_STREAM) {
                // The reset fence must reject this update while the reset is on the wire.
                Thread lateUpdate = Thread.ofVirtual().start(() -> {
                    try {
                        writer.write(new Http2WindowUpdate(1)
                                             .toFrameData(null, 1, Http2Flag.NoFlags.create()));
                        // A distinct stream marks when all preceding queued updates have been processed.
                        writer.write(new Http2WindowUpdate(1)
                                             .toFrameData(null, 5, Http2Flag.NoFlags.create()));
                    } catch (Throwable t) {
                        updateFailure.compareAndSet(null, t);
                    }
                });
                try {
                    lateUpdate.join(TimeUnit.SECONDS.toMillis(10));
                    assertThat(lateUpdate.isAlive(), is(false));
                } finally {
                    lateUpdate.interrupt();
                }
            } else if (header.type() == Http2FrameType.WINDOW_UPDATE && header.streamId() == 5) {
                otherStreamWritten.countDown();
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));

        writer.write(dataFrame(3, 1));

        assertThat(otherStreamWritten.await(10, TimeUnit.SECONDS), is(true));
        assertThat(beforeWriteCalls.get(), is(1));
        assertThat(updateFailure.get(), is(nullValue()));
        assertThat(writtenFrames, is(List.of("DATA:3", "WINDOW_UPDATE:1", "RST_STREAM:1", "WINDOW_UPDATE:5")));
        verify(dataWriter, times(4)).writeNow(any(BufferData.class));
    }

    @Test
    void concurrentWritersDoNotReuseConnectionWindowCredit() throws InterruptedException {
        ConnectionFlowControl connection = ConnectionFlowControl.clientBuilder((streamId, update) -> { })
                .blockTimeout(Duration.ofSeconds(5))
                .build();
        int connectionWindow = connection.outbound().getRemainingWindowSize();
        connection.outbound().decrementWindowSize(connectionWindow - 1024);

        FlowControl.Outbound firstDelegate = connection.createStreamFlowControl(1, 1024, 16384).outbound();
        FlowControl.Outbound firstFlowControl = mock(FlowControl.Outbound.class, delegatesTo(firstDelegate));
        FlowControl.Outbound secondDelegate = connection.createStreamFlowControl(3, 1024, 16384).outbound();
        FlowControl.Outbound secondFlowControl = mock(FlowControl.Outbound.class, delegatesTo(secondDelegate));
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger writtenBytes = new AtomicInteger();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData frame = ((BufferData) invocation.getArgument(0)).copy();
            Http2FrameHeader header = Http2FrameHeader.create(frame);
            assertThat(header.type(), is(Http2FrameType.DATA));
            assertThat(header.length(), is(1024));
            assertThat(frame.available(), is(header.length()));
            writtenBytes.addAndGet(header.length());
            writes.incrementAndGet();
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));

        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        CountDownLatch firstSelected = new CountDownLatch(1);
        CountDownLatch releaseFirstSelection = new CountDownLatch(1);
        doAnswer(invocation -> {
            Http2FrameData[] selected = firstDelegate.cut(invocation.getArgument(0));
            assertThat("the first writer must select all available connection credit", selected, arrayWithSize(1));
            firstSelected.countDown();
            assertThat("the first credit selection must be released",
                       releaseFirstSelection.await(5, TimeUnit.SECONDS), is(true));
            return selected;
        }).when(firstFlowControl).cut(any(Http2FrameData.class));
        AtomicInteger secondSelections = new AtomicInteger();
        doAnswer(invocation -> {
            secondSelections.incrementAndGet();
            return secondDelegate.cut(invocation.getArgument(0));
        }).when(secondFlowControl).cut(any(Http2FrameData.class));

        AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        AtomicReference<Throwable> secondFailure = new AtomicReference<>();
        Thread firstWriter = Thread.ofPlatform()
                .unstarted(() -> writeData(writer, dataFrame(1, 1024), firstFlowControl, firstFailure));
        Thread secondWriter = Thread.ofPlatform()
                .unstarted(() -> writeData(writer, dataFrame(3, 1024), secondFlowControl, secondFailure));
        try {
            firstWriter.start();
            assertThat("the first writer must select credit before the second starts",
                       firstSelected.await(2, TimeUnit.SECONDS), is(true));
            secondWriter.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (secondWriter.isAlive()
                    && secondWriter.getState() != Thread.State.WAITING
                    && secondSelections.get() == 0
                    && System.nanoTime() < deadline) {
                Thread.yield();
            }
            assertAll(
                    () -> assertThat("another writer must not select connection credit already selected by the first",
                                     secondSelections.get(), is(0)),
                    () -> assertThat("the second writer must wait for frame serialization",
                                     secondWriter.getState(), is(Thread.State.WAITING))
            );

            releaseFirstSelection.countDown();
            firstWriter.join(2000);
            assertThat("the first writer must complete", firstWriter.isAlive(), is(false));
            awaitWindowWaiter(secondWriter);
            assertAll(
                    () -> assertThat(firstFailure.get(), is(nullValue())),
                    () -> assertThat("only the first frame may use the original credit", writes.get(), is(1)),
                    () -> assertThat(connection.outbound().getRemainingWindowSize(), is(0))
            );

            connection.incrementOutboundConnectionWindowSize(1024);
            secondWriter.join(2000);
            assertAll(
                    () -> assertThat("new connection credit must release the second writer", secondWriter.isAlive(), is(false)),
                    () -> assertThat(secondFailure.get(), is(nullValue())),
                    () -> assertThat(writes.get(), is(2)),
                    () -> assertThat("written bytes must equal the total granted connection credit", writtenBytes.get(), is(2048)),
                    () -> assertThat(connection.outbound().getRemainingWindowSize(), is(0))
            );
        } finally {
            releaseFirstSelection.countDown();
            firstWriter.interrupt();
            secondWriter.interrupt();
            firstWriter.join(2000);
            secondWriter.join(2000);
            assertAll(
                    () -> assertThat("the first writer must terminate", firstWriter.isAlive(), is(false)),
                    () -> assertThat("the second writer must terminate", secondWriter.isAlive(), is(false))
            );
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancelledWriterHandsConnectionCreditToNextWaiter(boolean virtualThreads) throws InterruptedException {
        QueuedOutboundWindow connectionWindow = new QueuedOutboundWindow();
        ConnectionFlowControl connection = mock(ConnectionFlowControl.class);
        when(connection.initialWindowSize()).thenReturn(1024);
        when(connection.maxFrameSize()).thenReturn(16384);
        when(connection.timeout()).thenReturn(Duration.ofSeconds(5));
        when(connection.outbound()).thenReturn(connectionWindow);
        doAnswer(invocation -> {
            connectionWindow.blockTillUpdate();
            return null;
        }).when(connection).blockTillOutboundUpdate(anyLong(), any(FlowControlImpl.Outbound.class));
        doAnswer(invocation -> {
            connectionWindow.triggerUpdate();
            return null;
        }).when(connection).signalOutboundWaiterIfWindowAvailable();

        CountDownLatch firstResumed = new CountDownLatch(1);
        CountDownLatch secondResumed = new CountDownLatch(1);
        FlowControl.Outbound firstFlowControl = new ObservedOutbound(connection,
                                                                     1,
                                                                     firstResumed);
        FlowControl.Outbound secondFlowControl = new ObservedOutbound(connection,
                                                                      3,
                                                                      secondResumed);

        AtomicInteger writes = new AtomicInteger();
        CountDownLatch blockerWriteStarted = new CountDownLatch(1);
        CountDownLatch releaseBlockerWrite = new CountDownLatch(1);
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(invocation -> {
            if (writes.incrementAndGet() == 1) {
                blockerWriteStarted.countDown();
                releaseBlockerWrite.await();
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));

        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        AtomicReference<Throwable> cancelledFailure = new AtomicReference<>();
        AtomicReference<Throwable> unexpectedFailure = new AtomicReference<>();
        Thread.Builder threads = virtualThreads ? Thread.ofVirtual() : Thread.ofPlatform();
        Thread firstWriter = threads
                .start(() -> writeData(writer, dataFrame(1, 1024), firstFlowControl, cancelledFailure));
        Thread secondWriter = null;
        Thread blocker = null;
        try {
            assertThat(connectionWindow.awaitRegistration(), is(true));

            secondWriter = threads
                    .start(() -> writeData(writer, dataFrame(3, 1024), secondFlowControl, unexpectedFailure));
            assertThat(connectionWindow.awaitRegistration(), is(true));

            blocker = threads.start(() -> {
                try {
                    writer.write(settingsAckFrame());
                } catch (Throwable t) {
                    unexpectedFailure.compareAndSet(null, t);
                }
            });
            assertThat(blockerWriteStarted.await(1, TimeUnit.SECONDS), is(true));

            connectionWindow.incrementWindowSize(1024);
            assertThat(firstResumed.await(1, TimeUnit.SECONDS), is(true));
            firstWriter.interrupt();
            firstWriter.join(2000);
            assertThat(firstWriter.isAlive(), is(false));
            assertThat("available connection credit must be handed to the next waiter",
                       secondResumed.await(1, TimeUnit.SECONDS),
                       is(true));

            releaseBlockerWrite.countDown();
            blocker.join(2000);
            secondWriter.join(2000);
        } finally {
            releaseBlockerWrite.countDown();
            connectionWindow.incrementWindowSize(1024);
            firstWriter.interrupt();
            firstWriter.join(2000);
            if (secondWriter != null) {
                secondWriter.interrupt();
                secondWriter.join(2000);
            }
            if (blocker != null) {
                blocker.interrupt();
                blocker.join(2000);
            }
        }

        assertThat(secondWriter.isAlive(), is(false));
        assertThat(blocker.isAlive(), is(false));
        assertThat(cancelledFailure.get(), instanceOf(IllegalStateException.class));
        assertAll(
                () -> assertThat(cancelledFailure.get().getCause(), instanceOf(InterruptedException.class)),
                () -> assertThat(unexpectedFailure.get(), is(nullValue())),
                () -> assertThat(writes.get(), is(2))
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void singleWindowUpdateReleasesMultipleWriters(boolean server) throws InterruptedException {
        var builder = server ? ConnectionFlowControl.serverBuilder((streamId, update) -> { })
                : ConnectionFlowControl.clientBuilder((streamId, update) -> { });
        ConnectionFlowControl connection = builder.blockTimeout(Duration.ofSeconds(5)).build();
        connection.outbound().decrementWindowSize(connection.outbound().getRemainingWindowSize());
        FlowControl.Outbound firstFlowControl = connection.createStreamFlowControl(1, 1024, 16384).outbound();
        FlowControl.Outbound secondFlowControl = connection.createStreamFlowControl(3, 1024, 16384).outbound();
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread firstWriter = Thread.ofPlatform().start(() -> writeData(writer, dataFrame(1, 1), firstFlowControl, failure));
        Thread secondWriter = Thread.ofPlatform().start(() -> writeData(writer, dataFrame(3, 1), secondFlowControl, failure));
        try {
            awaitWindowWaiter(firstWriter);
            awaitWindowWaiter(secondWriter);

            connection.incrementOutboundConnectionWindowSize(2);

            firstWriter.join(2000);
            secondWriter.join(2000);
            assertAll(
                    () -> assertThat(firstWriter.isAlive(), is(false)),
                    () -> assertThat(secondWriter.isAlive(), is(false)),
                    () -> assertThat(failure.get(), is(nullValue())),
                    () -> assertThat(connection.outbound().getRemainingWindowSize(), is(0))
            );
            verify(dataWriter, times(2)).writeNow(any(BufferData.class));
        } finally {
            firstWriter.interrupt();
            secondWriter.interrupt();
            firstWriter.join(2000);
            secondWriter.join(2000);
        }
    }

    @ParameterizedTest(name = "server={0}, streamFlowControl={1}, streamCredit={2}")
    @CsvSource({"false, false, false", "false, true, false", "false, true, true",
                "true, false, false", "true, true, false", "true, true, true"})
    void standaloneWaitersObserveAvailableCredit(boolean server,
                                                 boolean streamFlowControl,
                                                 boolean streamCredit) throws InterruptedException {
        var builder = server ? ConnectionFlowControl.serverBuilder((streamId, update) -> { })
                : ConnectionFlowControl.clientBuilder((streamId, update) -> { });
        ConnectionFlowControl connection = builder.blockTimeout(Duration.ofSeconds(5)).build();
        FlowControl.Outbound firstFlowControl = connection.createStreamFlowControl(1, 1024, 16384).outbound();
        FlowControl.Outbound secondFlowControl = streamCredit ? firstFlowControl
                : connection.createStreamFlowControl(3, 1024, 16384).outbound();
        if (streamCredit) {
            int initialCredit = firstFlowControl.getRemainingWindowSize();
            firstFlowControl.decrementWindowSize(initialCredit);
            connection.incrementOutboundConnectionWindowSize(initialCredit);
        } else {
            connection.outbound().decrementWindowSize(connection.outbound().getRemainingWindowSize());
        }
        int expectedConnectionCredit = streamCredit ? connection.outbound().getRemainingWindowSize() : 1;
        Runnable firstWait = streamFlowControl
                ? firstFlowControl::blockTillUpdate
                : connection.outbound()::blockTillUpdate;
        Runnable secondWait = streamFlowControl
                ? secondFlowControl::blockTillUpdate
                : connection.outbound()::blockTillUpdate;
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch completed = new CountDownLatch(2);
        Thread first = Thread.ofPlatform().unstarted(() -> awaitCredit(firstWait, failure, completed));
        Thread second = Thread.ofPlatform().unstarted(() -> awaitCredit(secondWait, failure, completed));
        try {
            first.start();
            awaitWindowWaiter(first);
            second.start();
            awaitWindowWaiter(second);

            if (streamCredit) {
                firstFlowControl.incrementStreamWindowSize(1);
            } else {
                connection.incrementOutboundConnectionWindowSize(1);
            }

            assertThat("both standalone waiters must observe available credit without consuming it",
                       completed.await(2, TimeUnit.SECONDS), is(true));
            assertAll(
                    () -> assertThat(failure.get(), is(nullValue())),
                    () -> assertThat("waiting must not consume available credit",
                                     firstFlowControl.getRemainingWindowSize(), is(1)),
                    () -> assertThat("waiting must not consume connection credit",
                                     connection.outbound().getRemainingWindowSize(), is(expectedConnectionCredit))
            );
        } finally {
            first.interrupt();
            second.interrupt();
            first.join(2000);
            second.join(2000);
            assertAll(
                    () -> assertThat(first.isAlive(), is(false)),
                    () -> assertThat(second.isAlive(), is(false))
            );
        }
    }

    @ParameterizedTest(name = "server={0}, nativeWriter={1}")
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void interruptedWaiterHandsStreamCreditToNextWaiter(boolean server, boolean nativeWriter) throws InterruptedException {
        var builder = server ? ConnectionFlowControl.serverBuilder((streamId, update) -> { })
                : ConnectionFlowControl.clientBuilder((streamId, update) -> { });
        ConnectionFlowControl connection = spy(builder.blockTimeout(Duration.ofSeconds(5)).build());
        FlowControl.Outbound flowControl = connection.createStreamFlowControl(1, 1024, 16384).outbound();
        flowControl.decrementWindowSize(flowControl.getRemainingWindowSize());
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        Runnable wait = nativeWriter
                ? () -> writer.writeData(dataFrame(1, 1), flowControl)
                : flowControl::blockTillUpdate;
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        AtomicReference<Throwable> secondFailure = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean();
        CountDownLatch completed = new CountDownLatch(1);
        Thread first = Thread.ofPlatform().unstarted(() -> {
            try {
                wait.run();
            } catch (Throwable t) {
                firstFailure.set(t);
                interrupted.set(Thread.currentThread().isInterrupted());
            }
        });
        Thread second = Thread.ofPlatform().unstarted(() -> awaitCredit(wait, secondFailure, completed));
        CountDownLatch connectionWaitEntered = new CountDownLatch(1);
        doAnswer(invocation -> {
            if (Thread.currentThread() == first) {
                connectionWaitEntered.countDown();
            }
            return invocation.callRealMethod();
        }).when(connection).blockTillOutboundUpdate(anyLong(), any(FlowControlImpl.Outbound.class));

        try {
            first.start();
            awaitWindowWaiter(first);
            second.start();
            awaitWindowWaiter(second);

            flowControl.incrementStreamWindowSize(1);
            assertThat("the first waiter must move from the stream window to the connection window",
                       connectionWaitEntered.await(2, TimeUnit.SECONDS), is(true));
            awaitWindowWaiter(first);
            first.interrupt();
            first.join(2000);
            assertThat("the interrupted waiter must terminate", first.isAlive(), is(false));
            assertThat(firstFailure.get(), instanceOf(Http2Exception.class));
            assertAll(
                    () -> assertThat(((Http2Exception) firstFailure.get()).code(), is(Http2ErrorCode.FLOW_CONTROL)),
                    () -> assertThat("the interrupted status must be preserved", interrupted.get(), is(true))
            );

            connection.incrementOutboundConnectionWindowSize(1);
            assertThat("the surviving waiter must receive the available stream credit",
                       completed.await(2, TimeUnit.SECONDS), is(true));
            int remainingCredit = nativeWriter ? 0 : 1;
            assertAll(
                    () -> assertThat(secondFailure.get(), is(nullValue())),
                    () -> assertThat(flowControl.getRemainingWindowSize(), is(remainingCredit)),
                    () -> assertThat(connection.outbound().getRemainingWindowSize(), is(remainingCredit))
            );
            verify(dataWriter, times(nativeWriter ? 1 : 0)).writeNow(any(BufferData.class));
        } finally {
            first.interrupt();
            second.interrupt();
            first.join(2000);
            second.join(2000);
            assertAll(
                    () -> assertThat(first.isAlive(), is(false)),
                    () -> assertThat(second.isAlive(), is(false))
            );
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interruptedWriterHandsStreamCreditToNextWaiter(boolean server) throws InterruptedException {
        var builder = server ? ConnectionFlowControl.serverBuilder((streamId, update) -> { })
                : ConnectionFlowControl.clientBuilder((streamId, update) -> { });
        ConnectionFlowControl connection = builder.blockTimeout(Duration.ofSeconds(30)).build();
        int initialConnectionCredit = connection.outbound().getRemainingWindowSize();
        CountDownLatch firstResumed = new CountDownLatch(1);
        AtomicReference<Thread> firstThread = new AtomicReference<>();
        ConnectionFlowControl.Type type = server ? ConnectionFlowControl.Type.SERVER : ConnectionFlowControl.Type.CLIENT;
        FlowControl.Outbound flowControl = new FlowControlImpl.Outbound(type, 1, connection) {
            @Override
            void blockTillUpdate(long waitStartedNanos) {
                super.blockTillUpdate(waitStartedNanos);
                if (Thread.currentThread() == firstThread.get()) {
                    firstResumed.countDown();
                }
            }
        };
        flowControl.resetStreamWindowSize(0);
        CountDownLatch controlWriteStarted = new CountDownLatch(1);
        CountDownLatch releaseControlWrite = new CountDownLatch(1);
        AtomicInteger dataWrites = new AtomicInteger();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData frame = invocation.<BufferData>getArgument(0).copy();
            Http2FrameHeader header = Http2FrameHeader.create(frame);
            if (header.type() == Http2FrameType.SETTINGS) {
                controlWriteStarted.countDown();
                assertThat("the control write must be released", releaseControlWrite.await(5, TimeUnit.SECONDS), is(true));
            } else {
                assertThat(header.type(), is(Http2FrameType.DATA));
                assertThat(header.streamId(), is(1));
                assertThat(header.length(), is(1));
                assertThat(frame.available(), is(1));
                dataWrites.incrementAndGet();
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        AtomicReference<Throwable> secondFailure = new AtomicReference<>();
        AtomicReference<Throwable> controlFailure = new AtomicReference<>();
        AtomicBoolean firstInterrupted = new AtomicBoolean();
        Thread first = Thread.ofPlatform().unstarted(() -> {
            writeData(writer, dataFrame(1, 1), flowControl, firstFailure);
            firstInterrupted.set(Thread.currentThread().isInterrupted());
        });
        firstThread.set(first);
        Thread second = Thread.ofPlatform().unstarted(() -> writeData(writer, dataFrame(1, 1), flowControl, secondFailure));
        Thread control = Thread.ofPlatform().unstarted(() -> {
            try {
                writer.write(settingsAckFrame());
            } catch (Throwable t) {
                controlFailure.set(t);
            }
        });
        try {
            first.start();
            awaitWindowWaiter(first);
            second.start();
            awaitWindowWaiter(second);
            control.start();
            assertThat(controlWriteStarted.await(2, TimeUnit.SECONDS), is(true));

            flowControl.incrementStreamWindowSize(1);
            assertThat("both native credit waits must return before interruption",
                       firstResumed.await(2, TimeUnit.SECONDS), is(true));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (first.isAlive() && first.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
                Thread.yield();
            }
            assertThat("the selected writer must wait for serialization", first.getState(), is(Thread.State.WAITING));
            first.interrupt();
            first.join(2000);
            assertThat(first.isAlive(), is(false));
            assertThat(firstFailure.get(), instanceOf(IllegalStateException.class));
            assertAll(
                    () -> assertThat(firstFailure.get().getCause(), instanceOf(InterruptedException.class)),
                    () -> assertThat(firstInterrupted.get(), is(true)),
                    () -> assertThat("interruption must not consume stream credit", flowControl.getRemainingWindowSize(), is(1))
            );

            releaseControlWrite.countDown();
            control.join(2000);
            second.join(2000);
            assertAll(
                    () -> assertThat(control.isAlive(), is(false)),
                    () -> assertThat(controlFailure.get(), nullValue()),
                    () -> assertThat("the surviving writer must receive the stream credit", second.isAlive(), is(false)),
                    () -> assertThat(secondFailure.get(), nullValue()),
                    () -> assertThat(dataWrites.get(), is(1)),
                    () -> assertThat(flowControl.getRemainingWindowSize(), is(0)),
                    () -> assertThat(connection.outbound().getRemainingWindowSize(), is(initialConnectionCredit - 1))
            );
        } finally {
            releaseControlWrite.countDown();
            first.interrupt();
            second.interrupt();
            control.interrupt();
            first.join(2000);
            second.join(2000);
            control.join(2000);
            assertAll(
                    () -> assertThat(first.isAlive(), is(false)),
                    () -> assertThat(second.isAlive(), is(false)),
                    () -> assertThat(control.isAlive(), is(false))
            );
        }
    }

    @RepeatedTest(20)
    void windowUpdateRacingWithWaiterRegistrationIsNotLost() throws InterruptedException {
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((streamId, update) -> { })
                .blockTimeout(Duration.ofSeconds(5))
                .build();
        connection.outbound().decrementWindowSize(connection.outbound().getRemainingWindowSize());
        FlowControl.Outbound flowControl = connection.createStreamFlowControl(1, 1024, 16384).outbound();
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), mock(DataWriter.class), List.of());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch started = new CountDownLatch(1);
        Thread writerThread = Thread.ofPlatform().start(() -> {
            started.countDown();
            writeData(writer, dataFrame(1, 1), flowControl, failure);
        });
        try {
            assertThat(started.await(2, TimeUnit.SECONDS), is(true));
            connection.incrementOutboundConnectionWindowSize(1);
            writerThread.join(2000);

            assertThat(writerThread.isAlive(), is(false));
            assertThat(failure.get(), is(nullValue()));
            assertThat(connection.outbound().getRemainingWindowSize(), is(0));
        } finally {
            writerThread.interrupt();
            writerThread.join(2000);
        }
    }

    @ParameterizedTest
    @CsvSource({"false, 9, 9", "true, 9, 9", "false, 4, 9", "true, 4, 9", "false, 4, 2", "true, 4, 2"})
    @Timeout(10)
    void dataFragmentsKeepExactRangesDuringPublication(boolean bound, int frameSize, int credit) {
        byte[] bytes = {90, 1, 2, 3, 4, 5, 6, 7, 8, 9, 91};
        byte[] expected = Arrays.copyOfRange(bytes, 1, 10);
        BufferData source = BufferData.create(bytes, 1, expected.length);
        Http2FrameHeader header = Http2FrameHeader.create(expected.length, Http2FrameTypes.DATA,
                                                          Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM), 1);
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((id, update) -> { })
                .blockTimeout(Duration.ofDays(1))
                .build();
        connection.resetMaxFrameSize(frameSize);
        DataWriter transport = mock(DataWriter.class);
        List<Integer> lengths = new ArrayList<>();
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frame(SocketContext ctx, int streamId, BufferData data) {
                // A rewind must not expose the source offset or an already published prefix.
                int remaining = data.available();
                assertThat(data.rewind().available(), is(remaining));
            }
        };
        Http2ConnectionWriter writer = bound
                ? new Http2ConnectionWriter(mock(SocketContext.class), transport, List.of(listener), connection)
                : new Http2ConnectionWriter(mock(SocketContext.class), transport, List.of(listener));
        StreamFlowControl stream = connection.createStreamFlowControl(1, 65535, 16384);
        FlowControl.Outbound outbound = stream.outbound();
        outbound.resetStreamWindowSize(credit);
        AtomicInteger completed = new AtomicInteger();
        BufferData received = BufferData.create(expected.length);
        doAnswer(invocation -> {
            // All fragments must already be isolated from the caller when the first write starts.
            assertThat(source.available(), is(0));
            Arrays.fill(bytes, (byte) 99);
            BufferData wire = invocation.getArgument(0);
            Http2FrameHeader sent = Http2FrameHeader.create(wire);
            assertThat(sent.streamId(), is(1));
            assertThat(sent.length(), is(wire.available()));
            lengths.add(sent.length());
            received.write(wire.readBytes());
            assertThat(sent.flags(Http2FrameTypes.DATA).endOfStream(), is(received.available() == expected.length));
            if (outbound.getRemainingWindowSize() == 0) {
                outbound.incrementStreamWindowSize(expected.length);
            }
            return null;
        }).when(transport).writeNow(any(BufferData.class));
        try {
            Http2StreamWriter target = bound ? writer.streamWriter(1, stream, completed::incrementAndGet) : writer;
            target.writeData(new Http2FrameData(header, source), outbound);
            assertThat(received.readBytes(), is(expected));
            assertThat(completed.get(), is(bound ? 1 : 0));
            assertThat(connection.outbound().getRemainingWindowSize(), is(65535 - expected.length));
            if (credit < frameSize) {
                assertThat(lengths, is(List.of(2, 2, 4, 1)));
            } else {
                assertThat(lengths, is(frameSize == expected.length ? List.of(9) : List.of(4, 4, 1)));
            }
        } finally {
            writer.connectionClosed();
        }
    }

    @ParameterizedTest
    @CsvSource({"2, 4", "4, 2"})
    @Timeout(10)
    void customSourceCannotChangePublishedFragments(int frameSize, int credit) {
        byte[] payload = {1, 2, 3, 4};
        BufferData input = BufferData.create(payload);
        BufferData source = mock(BufferData.class, delegatesTo(input));
        AtomicReference<byte[]> firstDestination = new AtomicReference<>();
        doAnswer(invocation -> {
            byte[] destination = invocation.getArgument(0);
            firstDestination.compareAndSet(null, destination);
            return input.read(destination);
        }).when(source).read(any(byte[].class));

        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((id, update) -> { })
                .blockTimeout(Duration.ofDays(1))
                .build();
        connection.resetMaxFrameSize(frameSize);
        FlowControl.Outbound outbound = connection.createStreamFlowControl(1, 65535, 16384).outbound();
        outbound.resetStreamWindowSize(credit);
        DataWriter transport = mock(DataWriter.class);
        BufferData received = BufferData.create(payload.length);
        doAnswer(invocation -> {
            // Both a frame split and a partial-credit cut pass a destination array to the source.
            firstDestination.get()[0] = 99;
            BufferData wire = invocation.getArgument(0);
            wire.skip(Http2FrameHeader.LENGTH);
            received.write(wire.readBytes());
            outbound.incrementStreamWindowSize(payload.length);
            return null;
        }).when(transport).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), transport, List.of());
        Http2FrameHeader header = Http2FrameHeader.create(payload.length, Http2FrameTypes.DATA,
                                                          Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM), 1);
        writer.writeData(new Http2FrameData(header, source), outbound);
        assertThat(received.readBytes(), is(payload));
    }

    @Test
    @Timeout(10)
    void customControllerCannotChangePublishedFragments() {
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((id, update) -> { }).build();
        connection.resetMaxFrameSize(2);
        FlowControl.Outbound outbound = connection.createStreamFlowControl(1, 65535, 16384).outbound();
        FlowControl.Outbound controller = mock(FlowControl.Outbound.class, delegatesTo(outbound));
        AtomicReference<BufferData> retained = new AtomicReference<>();
        doAnswer(invocation -> {
            Http2FrameData frame = invocation.getArgument(0);
            retained.set(frame.data());
            return outbound.cut(frame);
        }).when(controller).cut(any(Http2FrameData.class));
        DataWriter transport = mock(DataWriter.class);
        BufferData received = BufferData.create(4);
        doAnswer(invocation -> {
            BufferData wire = invocation.getArgument(0);
            wire.skip(Http2FrameHeader.LENGTH);
            retained.get().reset().write(new byte[] {99, 99});
            received.write(wire.readBytes());
            return null;
        }).when(transport).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), transport, List.of());
        byte[] payload = {1, 2, 3, 4};
        Http2FrameHeader header = Http2FrameHeader.create(payload.length, Http2FrameTypes.DATA,
                                                          Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM), 1);
        writer.writeData(new Http2FrameData(header, BufferData.create(payload)), controller);
        assertThat(received.readBytes(), is(new byte[] {1, 2, 3, 4}));
    }

    @Test
    void writerCutCopiesOnlySentDataAndKeepsAdvancedRemainderBuffer() {
        byte[] payload = new byte[] {1, 2, 3, 4};
        BufferData source = mock(BufferData.class, delegatesTo(BufferData.create(payload)));
        Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(payload.length,
                                                                          Http2FrameTypes.DATA,
                                                                          Http2Flag.DataFlags.create(
                                                                                  Http2Flag.END_OF_STREAM),
                                                                          1),
                                                  source);

        Http2FrameData[] frames = frame.cutRetainingRemainder(1);

        verify(source, times(1)).read(any(byte[].class));
        assertThat(frames, arrayWithSize(2));
        assertAll(
                () -> assertThat(frames[0].header().length(), is(1)),
                () -> assertThat(frames[0].header().flags(Http2FrameTypes.DATA).endOfStream(), is(false)),
                () -> assertThat(frames[0].data().readBytes(), is(new byte[] {1})),
                () -> assertThat(frames[1].header().length(), is(3)),
                () -> assertThat(frames[1].header().flags(Http2FrameTypes.DATA).endOfStream(), is(true)),
                () -> assertThat(frames[1].data(), sameInstance(source)),
                () -> assertThat(frames[1].data().readBytes(), is(new byte[] {2, 3, 4}))
        );
    }

    @Test
    void publicCutConsumesSourceAndReturnsIndependentRemainder() {
        byte[] payload = new byte[] {1, 2, 3, 4};
        BufferData source = BufferData.create(payload);
        Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(payload.length,
                                                                          Http2FrameTypes.DATA,
                                                                          Http2Flag.DataFlags.create(
                                                                                  Http2Flag.END_OF_STREAM),
                                                                          1),
                                                  source);

        Http2FrameData[] frames = frame.cut(1);

        assertThat(frames, arrayWithSize(2));
        assertThat(source.available(), is(0));
        assertThat(frames[1].data(), not(sameInstance(source)));
        source.rewind();
        source.read();
        assertAll(
                () -> assertThat(frames[0].data().readBytes(), is(new byte[] {1})),
                () -> assertThat(frames[1].data().readBytes(), is(new byte[] {2, 3, 4}))
        );
    }

    @Test
    void serverBlockTimeoutDoesNotAffectClient() {
        Duration timeout = Duration.ofMillis(100);
        ConnectionFlowControl serverConnection = ConnectionFlowControl.serverBuilder((streamId, update) -> { })
                .blockTimeout(timeout)
                .build();
        serverConnection.resetInitialWindowSize(1);
        FlowControl.Outbound serverFlowControl = serverConnection
                .createStreamFlowControl(1, WindowSize.DEFAULT_WIN_SIZE, WindowSize.DEFAULT_MAX_FRAME_SIZE)
                .outbound();
        Http2FrameData[] fragments = serverFlowControl.cut(dataFrame(1, 2));
        assertThat(fragments, arrayWithSize(2));
        serverFlowControl.decrementWindowSize(fragments[0].header().length());

        ConnectionFlowControl clientConnection = ConnectionFlowControl.clientBuilder((streamId, update) -> { })
                .blockTimeout(timeout)
                .build();
        clientConnection.resetInitialWindowSize(0);
        FlowControl.Outbound clientFlowControl = clientConnection
                .createStreamFlowControl(5, WindowSize.DEFAULT_WIN_SIZE, WindowSize.DEFAULT_MAX_FRAME_SIZE)
                .outbound();
        assertThat(clientFlowControl.cut(dataFrame(5, 1)), arrayWithSize(0));

        clientFlowControl.incrementStreamWindowSize(1);
        Http2Exception serverException = assertThrows(Http2Exception.class,
                                                      serverFlowControl::blockTillUpdate);

        assertAll(
                () -> assertThat(serverException.code(), is(Http2ErrorCode.FLOW_CONTROL)),
                () -> assertThat(serverException.getCause(), instanceOf(TimeoutException.class)),
                () -> assertThat(clientFlowControl.cut(dataFrame(5, 1)), arrayWithSize(1))
        );
    }

    @Test
    void headerTableSizeChangesWaitForAcknowledgmentAndAreWrittenOnce() throws InterruptedException {
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());

        writer.updateHeaderTableSize(4096);
        writer.updateHeaderTableSize(0);
        writer.updateHeaderTableSize(2048);
        writer.writeHeaders(requestHeaders(),
                            1,
                            Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                            FlowControl.Outbound.NOOP);

        BufferData beforeAcknowledgment = capturedHeaderBlock(dataWriter);
        byte[] beforeAcknowledgmentBytes = new byte[beforeAcknowledgment.available()];
        beforeAcknowledgment.read(beforeAcknowledgmentBytes);
        assertThat(beforeAcknowledgmentBytes[0] & 0xff, is(0x82));
        Http2Headers.DynamicTable peerTable =
                Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
        decodeHeaderBlock(BufferData.create(beforeAcknowledgmentBytes), peerTable, 1);

        clearInvocations(dataWriter);
        writer.write(settingsAckFrame());

        HeaderName retryHeaderName = HeaderNames.create("x-retry");
        WritableHeaders<?> retryHttpHeaders = WritableHeaders.create();
        retryHttpHeaders.set(retryHeaderName, "retry-value");
        Http2Headers retryHeaders = Http2Headers.create(retryHttpHeaders)
                .method(Method.GET)
                .scheme("https")
                .path("/")
                .authority("www.example.com");
        clearInvocations(dataWriter);
        writer.writeHeaders(retryHeaders,
                            5,
                            Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                            FlowControl.Outbound.NOOP);

        BufferData firstHeaderBlock = capturedHeaderBlock(dataWriter);
        byte[] firstHeaderBlockBytes = new byte[firstHeaderBlock.available()];
        firstHeaderBlock.read(firstHeaderBlockBytes);
        BufferData headerTableUpdates = BufferData.create(firstHeaderBlockBytes);
        int firstUpdate = headerTableUpdates.read();
        assertThat(firstUpdate & 0b11100000, is(0b00100000));
        assertThat(headerTableUpdates.readHpackInt(firstUpdate, 5), is(0));
        int finalUpdate = headerTableUpdates.read();
        assertThat(finalUpdate & 0b11100000, is(0b00100000));
        assertThat(headerTableUpdates.readHpackInt(finalUpdate, 5), is(2048));
        Http2Headers decodedRetry = decodeHeaderBlock(BufferData.create(firstHeaderBlockBytes), peerTable, 5);
        assertThat(decodedRetry.httpHeaders().get(retryHeaderName).get(), is("retry-value"));

        clearInvocations(dataWriter);
        writer.writeHeaders(requestHeaders(),
                            7,
                            Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                            FlowControl.Outbound.NOOP);

        BufferData secondHeaderBlock = capturedHeaderBlock(dataWriter);
        assertThat(secondHeaderBlock.read(), is(0x82));
    }

    @Test
    void pendingHeaderTableSizeWriteFailureTerminatesWriter() throws InterruptedException {
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        writer.updateHeaderTableSize(0);
        writer.updateHeaderTableSize(2048);
        writer.write(settingsAckFrame());
        clearInvocations(dataWriter);
        UncheckedIOException writeFailure = new UncheckedIOException(new IOException("expected test write failure"));
        doAnswer(ignored -> {
            throw writeFailure;
        }).when(dataWriter).writeNow(any(BufferData.class));

        UncheckedIOException thrown = assertThrows(UncheckedIOException.class,
                                                   () -> writer.writeHeaders(requestHeaders(),
                                                                             1,
                                                                             Http2Flag.HeaderFlags.create(
                                                                                     Http2Flag.END_OF_HEADERS),
                                                                             FlowControl.Outbound.NOOP));
        IllegalStateException terminal = assertThrows(IllegalStateException.class,
                                                      () -> writer.writeHeaders(requestHeaders(),
                                                                                3,
                                                                                Http2Flag.HeaderFlags.create(
                                                                                        Http2Flag.END_OF_HEADERS),
                                                                                FlowControl.Outbound.NOOP));

        assertThat(thrown, is(writeFailure));
        assertThat(terminal.getCause(), is(writeFailure));
        BufferData attemptedHeaderBlock = capturedHeaderBlock(dataWriter);
        int minimumUpdate = attemptedHeaderBlock.read();
        assertThat(minimumUpdate & 0b11100000, is(0b00100000));
        assertThat(attemptedHeaderBlock.readHpackInt(minimumUpdate, 5), is(0));
        int finalUpdate = attemptedHeaderBlock.read();
        assertThat(finalUpdate & 0b11100000, is(0b00100000));
        assertThat(attemptedHeaderBlock.readHpackInt(finalUpdate, 5), is(2048));
        verify(dataWriter).close();
    }

    @ParameterizedTest
    @EnumSource(value = Http2FrameType.class, names = {"DATA", "PING", "GO_AWAY", "RST_STREAM"})
    void guardedPartialTransportFailureIsTerminal(Http2FrameType frameType) {
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        Http2FrameData frame = switch (frameType) {
        case DATA -> dataFrame(1, 1);
        case PING -> Http2Ping.create().toFrameData();
        case GO_AWAY -> new Http2GoAway(1, Http2ErrorCode.NO_ERROR, "")
                .toFrameData(Http2Settings.create(), 0, Http2Flag.NoFlags.create());
        case RST_STREAM -> new Http2RstStream(Http2ErrorCode.CANCEL)
                .toFrameData(Http2Settings.create(), 1, Http2Flag.NoFlags.create());
        default -> throw new IllegalArgumentException("Unexpected frame type " + frameType);
        };
        UncheckedIOException writeFailure = new UncheckedIOException(new IOException("Partial frame publication"));
        AtomicInteger publishedBytes = new AtomicInteger();
        AtomicInteger guardCalls = new AtomicInteger();
        doAnswer(invocation -> {
            BufferData bytes = invocation.getArgument(0);
            // Simulate a transport consuming only the frame header before its next write fails.
            Http2FrameHeader header = Http2FrameHeader.create(bytes);
            assertThat(header.type(), is(frameType));
            assertThat(bytes.available(), is(header.length()));
            publishedBytes.addAndGet(Http2FrameHeader.LENGTH);
            throw writeFailure;
        }).when(dataWriter).writeNow(any(BufferData.class));

        Runnable publication = frameType == Http2FrameType.RST_STREAM
                ? () -> writer.writeResetGuarded(frame, guardCalls::incrementAndGet)
                : () -> writer.tryWrite(frame, guardCalls::incrementAndGet);
        assertThat(assertThrows(UncheckedIOException.class, publication::run),
                   sameInstance(writeFailure));
        assertThat(publishedBytes.get(), is(Http2FrameHeader.LENGTH));
        assertThat(assertThrows(IllegalStateException.class,
                                () -> writer.write(Http2Ping.create().toFrameData())).getCause(),
                   sameInstance(writeFailure));
        assertThat(assertThrows(IllegalStateException.class,
                                () -> writer.tryWrite(Http2Ping.create().toFrameData(),
                                                      guardCalls::incrementAndGet)).getCause(),
                   sameInstance(writeFailure));
        assertThat(guardCalls.get(), is(1));
        verify(dataWriter).writeNow(any(BufferData.class));
        verify(dataWriter).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void guardedValidationFailureLeavesWriterUsable(boolean reset) {
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        Http2FrameData frame = reset
                ? new Http2RstStream(Http2ErrorCode.CANCEL)
                        .toFrameData(Http2Settings.create(), 1, Http2Flag.NoFlags.create())
                : dataFrame(1, 1);
        IllegalStateException guardFailure = new IllegalStateException("Frame no longer eligible");

        Runnable beforeWrite = () -> {
            throw guardFailure;
        };
        Runnable rejectedWrite = reset
                ? () -> writer.writeResetGuarded(frame, beforeWrite)
                : () -> writer.tryWrite(frame, beforeWrite);
        assertThat(assertThrows(IllegalStateException.class, rejectedWrite::run), sameInstance(guardFailure));
        verify(dataWriter, never()).writeNow(any(BufferData.class));
        verify(dataWriter, never()).close();

        if (reset) {
            writer.writeResetGuarded(frame, () -> { });
        } else {
            assertThat(writer.tryWrite(frame, () -> { }), is(true));
        }
        writer.write(Http2Ping.create().toFrameData());
        verify(dataWriter, times(2)).writeNow(any(BufferData.class));
        verify(dataWriter, never()).close();
    }

    @Test
    void guardedResetChecksCancellationAfterWaitingForWriter() throws Exception {
        Duration waitTimeout = Duration.ofSeconds(10);
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        CountDownLatch writeEntered = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        AtomicInteger guardCalls = new AtomicInteger();
        AtomicBoolean cancelled = new AtomicBoolean();
        IllegalStateException cancellation = new IllegalStateException("Reset cancelled before publication");
        doAnswer(invocation -> {
            BufferData bytes = ((BufferData) invocation.getArgument(0)).copy();
            if (Http2FrameHeader.create(bytes).type() == Http2FrameType.DATA) {
                writeEntered.countDown();
                assertThat(releaseWrite.await(waitTimeout.multipliedBy(6).toMillis(), TimeUnit.MILLISECONDS), is(true));
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));

        FutureTask<Void> heldWrite = new FutureTask<>(() -> {
            writer.write(dataFrame(3, 1));
            return null;
        });
        FutureTask<IllegalStateException> resetWrite = new FutureTask<>(() -> assertThrows(IllegalStateException.class,
                () -> writer.writeResetGuarded(new Http2RstStream(Http2ErrorCode.CANCEL)
                                                      .toFrameData(null, 1, Http2Flag.NoFlags.create()), () -> {
                    guardCalls.incrementAndGet();
                    if (cancelled.get()) {
                        throw cancellation;
                    }
                })));
        Thread dataWriterThread = Thread.ofVirtual().start(heldWrite);
        Thread resetWriter = Thread.ofVirtual().unstarted(resetWrite);
        try {
            assertThat(writeEntered.await(waitTimeout.toMillis(), TimeUnit.MILLISECONDS), is(true));
            resetWriter.start();
            awaitInterruptibleWriterWait(resetWriter);
            assertThat(guardCalls.get(), is(0));
            assertThat(releaseWrite.getCount(), is(1L));

            cancelled.set(true);
            releaseWrite.countDown();
            heldWrite.get(waitTimeout.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(resetWrite.get(waitTimeout.toMillis(), TimeUnit.MILLISECONDS), sameInstance(cancellation));
            assertThat(resetWriter.join(waitTimeout), is(true));
            assertThat(guardCalls.get(), is(1));
            verify(dataWriter, times(1)).writeNow(any(BufferData.class));
            writer.write(Http2Ping.create().toFrameData());
            verify(dataWriter, times(2)).writeNow(any(BufferData.class));
            verify(dataWriter, never()).close();
        } finally {
            releaseWrite.countDown();
            dataWriterThread.interrupt();
            resetWriter.interrupt();
            assertThat(dataWriterThread.join(waitTimeout), is(true));
            if (resetWriter.getState() != Thread.State.NEW) {
                assertThat(resetWriter.join(waitTimeout), is(true));
            }
        }
    }

    @Test
    void guardedResetFlushesAndFencesPendingWindowUpdate() throws InterruptedException {
        List<String> writtenFrames = new CopyOnWriteArrayList<>();
        AtomicInteger beforeWriteCalls = new AtomicInteger();
        AtomicReference<Throwable> updateFailure = new AtomicReference<>();
        CountDownLatch otherStreamWritten = new CountDownLatch(1);
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        Http2FrameData reset = new Http2RstStream(Http2ErrorCode.CANCEL)
                .toFrameData(null, 1, Http2Flag.NoFlags.create());
        doAnswer(invocation -> {
            BufferData bytes = ((BufferData) invocation.getArgument(0)).copy();
            Http2FrameHeader header = Http2FrameHeader.create(bytes);
            writtenFrames.add(header.type() + ":" + header.streamId());
            if (header.type() == Http2FrameType.DATA) {
                // Another thread queues the update while this callback owns the writer lock.
                Thread pendingUpdate = Thread.ofVirtual().start(() -> {
                    try {
                        writer.write(new Http2WindowUpdate(1)
                                             .toFrameData(null, 1, Http2Flag.NoFlags.create()));
                    } catch (Throwable t) {
                        updateFailure.compareAndSet(null, t);
                    }
                });
                try {
                    pendingUpdate.join(TimeUnit.SECONDS.toMillis(10));
                    assertThat(pendingUpdate.isAlive(), is(false));
                } finally {
                    pendingUpdate.interrupt();
                }
                writer.writeResetGuarded(reset, beforeWriteCalls::incrementAndGet);
            } else if (header.type() == Http2FrameType.RST_STREAM) {
                // The reset fence must reject this update while the reset is on the wire.
                Thread lateUpdate = Thread.ofVirtual().start(() -> {
                    try {
                        writer.write(new Http2WindowUpdate(1)
                                             .toFrameData(null, 1, Http2Flag.NoFlags.create()));
                        // A distinct stream marks when all preceding queued updates have been processed.
                        writer.write(new Http2WindowUpdate(1)
                                             .toFrameData(null, 5, Http2Flag.NoFlags.create()));
                    } catch (Throwable t) {
                        updateFailure.compareAndSet(null, t);
                    }
                });
                try {
                    lateUpdate.join(TimeUnit.SECONDS.toMillis(10));
                    assertThat(lateUpdate.isAlive(), is(false));
                } finally {
                    lateUpdate.interrupt();
                }
            } else if (header.type() == Http2FrameType.WINDOW_UPDATE && header.streamId() == 5) {
                otherStreamWritten.countDown();
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));

        writer.write(dataFrame(3, 1));

        assertThat(otherStreamWritten.await(10, TimeUnit.SECONDS), is(true));
        assertThat(beforeWriteCalls.get(), is(1));
        assertThat(updateFailure.get(), is(nullValue()));
        assertThat(writtenFrames, is(List.of("DATA:3", "WINDOW_UPDATE:1", "RST_STREAM:1", "WINDOW_UPDATE:5")));
        verify(dataWriter, times(4)).writeNow(any(BufferData.class));
    }

    @Test
    void discardsPendingResetStreamWindowUpdateButKeepsOtherStreamCredit() throws InterruptedException {
        List<String> writtenFrames = new CopyOnWriteArrayList<>();
        AtomicInteger otherStreamCredit = new AtomicInteger();
        AtomicReference<Throwable> updateFailure = new AtomicReference<>();
        CountDownLatch otherStreamWritten = new CountDownLatch(1);
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        doAnswer(invocation -> {
            BufferData bytes = ((BufferData) invocation.getArgument(0)).copy();
            Http2FrameHeader header = Http2FrameHeader.create(bytes);
            writtenFrames.add(header.type() + ":" + header.streamId());
            if (header.type() == Http2FrameType.DATA) {
                // Keep the serialization lock while another thread queues both stream updates.
                Thread initialUpdates = Thread.ofVirtual().start(() -> {
                    try {
                        writer.write(new Http2WindowUpdate(1)
                                             .toFrameData(null, 1, Http2Flag.NoFlags.create()));
                        writer.write(new Http2WindowUpdate(1)
                                             .toFrameData(null, 5, Http2Flag.NoFlags.create()));
                    } catch (Throwable t) {
                        updateFailure.compareAndSet(null, t);
                    }
                });
                try {
                    initialUpdates.join(TimeUnit.SECONDS.toMillis(10));
                    assertThat(initialUpdates.isAlive(), is(false));
                } finally {
                    initialUpdates.interrupt();
                }

                writer.discardPendingWindowUpdates(1);

                // A later update for another stream still has to be accepted and coalesced.
                Thread laterOtherUpdate = Thread.ofVirtual().start(() -> {
                    try {
                        writer.write(new Http2WindowUpdate(1)
                                             .toFrameData(null, 5, Http2Flag.NoFlags.create()));
                    } catch (Throwable t) {
                        updateFailure.compareAndSet(null, t);
                    }
                });
                try {
                    laterOtherUpdate.join(TimeUnit.SECONDS.toMillis(10));
                    assertThat(laterOtherUpdate.isAlive(), is(false));
                } finally {
                    laterOtherUpdate.interrupt();
                }
            } else if (header.type() == Http2FrameType.WINDOW_UPDATE && header.streamId() == 5) {
                otherStreamCredit.set(Http2WindowUpdate.create(bytes).windowSizeIncrement());
                otherStreamWritten.countDown();
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));

        writer.write(dataFrame(3, 1));

        assertThat(otherStreamWritten.await(10, TimeUnit.SECONDS), is(true));
        assertThat(updateFailure.get(), is(nullValue()));
        assertThat(writtenFrames, is(List.of("DATA:3", "WINDOW_UPDATE:5")));
        assertThat(otherStreamCredit.get(), is(2));
        verify(dataWriter, times(2)).writeNow(any(BufferData.class));
    }

    private static void awaitCredit(Runnable wait, AtomicReference<Throwable> failure, CountDownLatch completed) {
        try {
            wait.run();
        } catch (Throwable t) {
            failure.compareAndSet(null, t);
        } finally {
            completed.countDown();
        }
    }

    private static void awaitInterruptibleWriterWait(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.isAlive() && System.nanoTime() < deadline) {
            boolean writer = false;
            boolean lockWait = false;
            for (StackTraceElement frame : thread.getStackTrace()) {
                writer |= frame.getClassName().equals(Http2ConnectionWriter.class.getName())
                        && frame.getMethodName().equals("lock");
                lockWait |= frame.getClassName().equals(ReentrantLock.class.getName())
                        && frame.getMethodName().equals("lockInterruptibly");
            }
            if (thread.getState() == Thread.State.WAITING && writer && lockWait) {
                return;
            }
            // The stack establishes writer contention; polling only paces observation.
            TimeUnit.MILLISECONDS.sleep(1);
        }
        throw new AssertionError("Writer did not enter native interruptible lock wait: " + thread.getState()
                                         + " " + List.of(thread.getStackTrace()));
    }

    private static void awaitWindowWaiter(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (thread.isAlive() && thread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            Thread.yield();
        }
        assertThat(thread.getState(), is(Thread.State.TIMED_WAITING));
    }

    private static BufferData capturedHeaderBlock(DataWriter dataWriter) {
        ArgumentCaptor<BufferData> frameCaptor = ArgumentCaptor.forClass(BufferData.class);
        verify(dataWriter).writeNow(frameCaptor.capture());
        BufferData frameData = frameCaptor.getValue().copy();
        Http2FrameHeader frameHeader = Http2FrameHeader.create(frameData);
        assertThat(frameHeader.type(), is(Http2FrameType.HEADERS));
        return frameData;
    }

    private static Http2Headers requestHeaders() {
        return Http2Headers.create(WritableHeaders.create())
                .method(Method.GET)
                .scheme("https")
                .path("/")
                .authority("www.example.com");
    }

    private static Http2Headers decodeHeaderBlock(BufferData data,
                                                  Http2Headers.DynamicTable table,
                                                  int streamId) {
        Http2FrameHeader header = Http2FrameHeader.create(data.available(),
                                                          Http2FrameTypes.HEADERS,
                                                          Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                                          streamId);
        return Http2Headers.create(mock(Http2Stream.class),
                                   table,
                                   Http2HuffmanDecoder.create(),
                                   new Http2FrameData(header, data));
    }

    private static Http2FrameData settingsAckFrame() {
        Http2FrameHeader header = Http2FrameHeader.create(0,
                                                          Http2FrameTypes.SETTINGS,
                                                          Http2Flag.SettingsFlags.create(Http2Flag.ACK),
                                                          0);
        return new Http2FrameData(header, BufferData.empty());
    }

    private static Http2FrameData dataFrame(int streamId, int length) {
        return new Http2FrameData(Http2FrameHeader.create(length,
                                                           Http2FrameTypes.DATA,
                                                           Http2Flag.DataFlags.create(0),
                                                           streamId),
                                  BufferData.create(new byte[length]));
    }

    private static void writeData(Http2ConnectionWriter writer,
                                  Http2FrameData frame,
                                  FlowControl.Outbound flowControl,
                                  AtomicReference<Throwable> failure) {
        try {
            writer.writeData(frame, flowControl);
        } catch (Throwable t) {
            failure.compareAndSet(null, t);
        }
    }

    private static final class ObservedOutbound extends FlowControlImpl.Outbound {
        private final CountDownLatch resumed;

        private ObservedOutbound(ConnectionFlowControl connection,
                                 int streamId,
                                 CountDownLatch resumed) {
            super(ConnectionFlowControl.Type.CLIENT, streamId, connection);
            this.resumed = resumed;
        }

        @Override
        void blockTillUpdate(long waitStartedNanos) {
            super.blockTillUpdate(waitStartedNanos);
            resumed.countDown();
        }
    }

    private static final class QueuedOutboundWindow implements WindowSize.Outbound {
        private final Queue<CountDownLatch> waiters = new ConcurrentLinkedQueue<>();
        private final Semaphore registrations = new Semaphore(0);
        private final AtomicInteger remaining = new AtomicInteger();

        @Override
        public void resetWindowSize(int size) {
            remaining.set(size);
            triggerUpdate();
        }

        @Override
        public long incrementWindowSize(int increment) {
            long result = remaining.addAndGet(increment);
            triggerUpdate();
            return result;
        }

        @Override
        public int decrementWindowSize(int decrement) {
            return remaining.addAndGet(-decrement);
        }

        @Override
        public int getRemainingWindowSize() {
            return remaining.get();
        }

        @Override
        public void triggerUpdate() {
            if (remaining.get() > 0) {
                CountDownLatch waiter = waiters.poll();
                if (waiter != null) {
                    waiter.countDown();
                }
            }
        }

        @Override
        public void blockTillUpdate() {
            if (remaining.get() > 0) {
                return;
            }
            CountDownLatch waiter = new CountDownLatch(1);
            waiters.add(waiter);
            registrations.release();
            try {
                if (!waiter.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Connection-window waiter was not released");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Connection-window waiter was interrupted", e);
            }
        }

        private boolean awaitRegistration() throws InterruptedException {
            return registrations.tryAcquire(1, 1, TimeUnit.SECONDS);
        }
    }
}
