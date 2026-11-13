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

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.SocketContext;
import io.helidon.common.socket.SocketWriterException;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class Http2ConnectionWriterLivenessTest {
    private static final int WAIT_SECONDS = 5;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(10)
    void tryWritePartialPublicationFailureClosesAndRejectsFurtherWrites(boolean reset) {
        SocketWriterException expected = new SocketWriterException();
        byte[] publishedHeader = new byte[Http2FrameHeader.LENGTH];
        DataWriter transport = mock(DataWriter.class);
        doAnswer(invocation -> {
            // The transport publishes a header before failing; subsequent frames cannot reuse the connection.
            invocation.<BufferData>getArgument(0).read(publishedHeader);
            throw expected;
        }).when(transport).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), transport, List.of());
        Http2FrameData frame = reset ? resetFrame() : Http2Ping.create().toFrameData();
        Runnable guard = mock(Runnable.class);

        assertThat(assertThrows(SocketWriterException.class, () -> writer.tryWrite(frame, guard)), sameInstance(expected));

        assertThat(Http2FrameHeader.create(BufferData.create(publishedHeader)).type(),
                   is(reset ? Http2FrameType.RST_STREAM : Http2FrameType.PING));
        assertTerminalWrites(writer, expected);
        assertThat(assertThrows(IllegalStateException.class, () -> writer.tryWrite(frame, guard)).getCause(),
                   sameInstance(expected));
        verify(guard).run();
        verify(transport).writeNow(any(BufferData.class));
        verify(transport).close();
        verifyNoMoreInteractions(transport, guard);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(10)
    void tryWriteGuardFailureLeavesWriterUsable(boolean reset) {
        IllegalStateException expected = new IllegalStateException("Guard rejected the frame");
        DataWriter transport = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), transport, List.of());
        Http2FrameData frame = reset ? resetFrame() : Http2Ping.create().toFrameData();

        assertThat(assertThrows(IllegalStateException.class, () -> writer.tryWrite(frame, () -> {
            throw expected;
        })), sameInstance(expected));
        verifyNoMoreInteractions(transport);

        Runnable guard = mock(Runnable.class);
        assertThat(writer.tryWrite(frame, guard), is(true));
        InOrder order = inOrder(guard, transport);
        order.verify(guard).run();
        order.verify(transport).writeNow(any(BufferData.class));
        verifyNoMoreInteractions(transport, guard);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(20)
    void tryWriteDoesNotWaitOrInvokeGuardWhileAnotherFrameIsWriting(boolean reset) throws Exception {
        BlockedDataWriter transport = new BlockedDataWriter(0, 0);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), transport, List.of());
        AtomicReference<Throwable> dataFailure = new AtomicReference<>();
        Thread dataWriter = startDataWrite(writer, dataFailure);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Http2FrameData frame = reset ? resetFrame() : Http2Ping.create().toFrameData();
        Runnable guard = mock(Runnable.class);
        try {
            await(transport.dataEntered, "DATA must hold the transport before the nonblocking attempt");
            Future<Boolean> attempt = executor.submit(() -> writer.tryWrite(frame, guard));

            assertThat(attempt.get(WAIT_SECONDS, TimeUnit.SECONDS), is(false));
            verifyNoMoreInteractions(guard);
            assertThat(transport.writeCalls.get(), is(1));
            transport.releaseData.countDown();
            join(dataWriter, "DATA writer");

            assertThat(writer.tryWrite(frame, guard), is(true));
            verify(guard).run();
            assertThat(dataFailure.get(), nullValue());
            assertThat(frameTypes(transport.frames),
                       contains(Http2FrameType.DATA, reset ? Http2FrameType.RST_STREAM : Http2FrameType.PING));
            assertThat(transport.closeCalls.get(), is(0));
        } finally {
            transport.releaseData.countDown();
            executor.shutdownNow();
            dataWriter.interrupt();
            join(dataWriter, "DATA writer cleanup");
            assertThat(executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
        }
    }

    @Test
    void tryWriteRejectsNullArgumentsBeforePublication() {
        DataWriter transport = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), transport, List.of());
        Runnable guard = mock(Runnable.class);

        assertThrows(NullPointerException.class, () -> writer.tryWrite(null, guard));
        assertThrows(NullPointerException.class, () -> writer.tryWrite(Http2Ping.create().toFrameData(), null));

        verifyNoMoreInteractions(transport, guard);
    }

    @Test
    void resetPublicationRejectsOtherFramesAndNullsWithoutCallingCallback() {
        DataWriter transport = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), transport, List.of());
        Runnable callback = mock(Runnable.class);

        assertThrows(IllegalArgumentException.class, () -> writer.writeReset(Http2Ping.create().toFrameData(), callback));
        assertThrows(NullPointerException.class, () -> writer.writeReset(null, callback));
        assertThrows(NullPointerException.class, () -> writer.writeReset(resetFrame(), null));
        verifyNoMoreInteractions(transport, callback);

        writer.writeReset(resetFrame(), callback);

        verify(transport).writeNow(any(BufferData.class));
        verify(callback).run();
        verifyNoMoreInteractions(transport, callback);
    }

    @Test
    @Timeout(20)
    void guardedResetRejectsInvalidArgumentsBeforeWaitingForWriter() throws Exception {
        BlockedDataWriter transport = new BlockedDataWriter(0, 0);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), transport, List.of());
        AtomicReference<Throwable> dataFailure = new AtomicReference<>();
        Thread dataWriter = startDataWrite(writer, dataFailure);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Runnable guard = mock(Runnable.class);
        List<Http2FrameData> invalidFrames = List.of(
                dataFrame(),
                Http2Ping.create().toFrameData(),
                new Http2GoAway(1, Http2ErrorCode.NO_ERROR, "")
                        .toFrameData(Http2Settings.create(), 0, Http2Flag.NoFlags.create()),
                updateFrame(1, 1),
                resetFrame(0, 4, 4),
                resetFrame(-1, 4, 4),
                resetFrame(1, 0, 4),
                resetFrame(1, 3, 4),
                resetFrame(1, 5, 4),
                resetFrame(1, 4, 0),
                resetFrame(1, 4, 3),
                resetFrame(1, 4, 5));
        try {
            await(transport.dataEntered, "DATA must hold serialization before argument validation");
            Future<?> validation = executor.submit(() -> {
                for (Http2FrameData frame : invalidFrames) {
                    assertThrows(IllegalArgumentException.class, () -> writer.writeResetGuarded(frame, guard));
                }
                assertThrows(NullPointerException.class, () -> writer.writeResetGuarded(null, guard));
                assertThrows(NullPointerException.class,
                             () -> writer.writeResetGuarded(new Http2FrameData(null, BufferData.create(new byte[4])), guard));
                assertThrows(NullPointerException.class,
                             () -> writer.writeResetGuarded(new Http2FrameData(resetFrame().header(), null), guard));
                assertThrows(NullPointerException.class, () -> writer.writeResetGuarded(resetFrame(), null));
            });

            validation.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertThat("invalid resets must finish before DATA releases serialization",
                       transport.releaseData.getCount(), is(1L));
            assertThat(dataWriter.isAlive(), is(true));
            assertThat(transport.writeCalls.get(), is(1));
            assertThat(transport.closeCalls.get(), is(0));
            verifyNoMoreInteractions(guard);

            transport.releaseData.countDown();
            join(dataWriter, "DATA writer");
            writer.writeResetGuarded(resetFrame(), guard);
            verify(guard).run();
            verifyNoMoreInteractions(guard);
            assertThat(dataFailure.get(), nullValue());
            assertThat(frameTypes(transport.frames), contains(Http2FrameType.DATA, Http2FrameType.RST_STREAM));
            assertThat(transport.closeCalls.get(), is(0));
        } finally {
            transport.releaseData.countDown();
            executor.shutdownNow();
            dataWriter.interrupt();
            join(dataWriter, "DATA writer cleanup");
            assertThat(executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
        }
    }

    @Test
    void resetCompletionFailureTerminatesWriterAfterPublication() {
        DataWriter transport = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), transport, List.of());
        IllegalStateException expected = new IllegalStateException("Reset completion failed");
        Runnable callback = () -> {
            verify(transport).writeNow(any(BufferData.class));
            throw expected;
        };

        assertThat(assertThrows(IllegalStateException.class, () -> writer.writeReset(resetFrame(), callback)),
                   sameInstance(expected));
        assertTerminalWrites(writer, expected);
        verify(transport).writeNow(any(BufferData.class));
        verify(transport).close();
        verifyNoMoreInteractions(transport);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(20)
    void windowUpdateAdmissionDoesNotWaitForBlockedData(boolean paired) throws Exception {
        BlockedDataWriter transport = new BlockedDataWriter(paired ? 7 : 0, paired ? 11 : 7);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), transport, List.of());
        AtomicReference<Throwable> dataFailure = new AtomicReference<>();
        Thread dataWriter = startDataWrite(writer, dataFailure);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            await(transport.dataEntered, "DATA must hold the transport before credit is returned");
            Future<?> admitted = executor.submit(() -> {
                if (paired) {
                    writer.writeWindowUpdates(updateFrame(0, 7), updateFrame(1, 11));
                } else {
                    writer.write(updateFrame(1, 7));
                }
            });

            admitted.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertThat("admitting receive credit must not wait for the blocked DATA transport",
                       transport.writeCalls.get(), is(1));
            transport.releaseData.countDown();
            join(dataWriter, "DATA writer");
            await(transport.creditWritten, "admitted credit must eventually reach the transport");

            assertThat(dataFailure.get(), nullValue());
            List<Credit> credits = credits(transport.frames);
            assertThat(credits, is(paired ? List.of(new Credit(0, 7), new Credit(1, 11)) : List.of(new Credit(1, 7))));
            assertThat(transport.frames, hasSize(paired ? 3 : 2));
        } finally {
            transport.releaseData.countDown();
            executor.shutdownNow();
            dataWriter.interrupt();
            join(dataWriter, "DATA writer cleanup");
            assertThat(executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(20)
    void coalescesPendingCreditWithoutLosingEitherWindow(boolean paired) throws Exception {
        int updates = 5_000;
        BlockedDataWriter transport = new BlockedDataWriter(updates, updates * 3L);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), transport, List.of());
        AtomicReference<Throwable> dataFailure = new AtomicReference<>();
        Thread dataWriter = startDataWrite(writer, dataFailure);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            await(transport.dataEntered, "DATA must hold serialization before updates accumulate");
            Future<?> admitted = executor.submit(() -> {
                for (int index = 0; index < updates; index++) {
                    if (paired) {
                        writer.writeWindowUpdates(updateFrame(0, 1), updateFrame(1, 3));
                    } else {
                        writer.write(updateFrame(0, 1));
                        writer.write(updateFrame(1, 3));
                    }
                }
            });
            admitted.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertThat(transport.writeCalls.get(), is(1));
            transport.releaseData.countDown();
            join(dataWriter, "DATA writer");
            await(transport.creditWritten, "all accumulated credit must be written");

            assertThat(dataFailure.get(), nullValue());
            assertThat("each window's backlog must coalesce without changing its total",
                       credits(transport.frames), contains(new Credit(0, updates), new Credit(1, updates * 3)));
            assertThat(transport.frames, hasSize(3));
        } finally {
            transport.releaseData.countDown();
            executor.shutdownNow();
            dataWriter.interrupt();
            join(dataWriter, "DATA writer cleanup");
            assertThat(executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
        }
    }

    @Test
    void synchronousWindowUpdateFailureClosesAndRejectsFurtherWrites() {
        SocketWriterException expected = new SocketWriterException();
        DataWriter transport = mock(DataWriter.class);
        doAnswer(invocation -> {
            throw expected;
        }).when(transport).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), transport, List.of());

        assertThat(assertThrows(SocketWriterException.class, () -> writer.write(updateFrame(1, 7))), sameInstance(expected));
        assertTerminalWrites(writer, expected);

        verify(transport, times(1)).writeNow(any(BufferData.class));
        verify(transport, times(1)).close();
    }

    @Test
    @Timeout(20)
    void pendingUpdateFailureBeforeResetClosesWriterWithoutSendingReset() throws Exception {
        SocketWriterException expected = new SocketWriterException();
        BlockedDataWriter transport = new BlockedDataWriter(0, 7, expected);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), transport, List.of());
        AtomicReference<Throwable> dataFailure = new AtomicReference<>();
        AtomicReference<Throwable> resetFailure = new AtomicReference<>();
        AtomicBoolean resetCallback = new AtomicBoolean();
        Thread dataWriter = startDataWrite(writer, dataFailure);
        Thread resetWriter = Thread.ofVirtual().unstarted(() -> {
            try {
                writer.writeReset(resetFrame(), () -> resetCallback.set(true));
            } catch (Throwable t) {
                resetFailure.set(t);
            }
        });
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            await(transport.dataEntered, "DATA must start before the reset");
            resetWriter.start();
            awaitSerializationWaiter(resetWriter);
            Future<?> admitted = executor.submit(() -> writer.write(updateFrame(1, 7)));
            admitted.get(WAIT_SECONDS, TimeUnit.SECONDS);
            transport.releaseData.countDown();
            join(dataWriter, "DATA writer");
            join(resetWriter, "reset writer");
            await(transport.closed, "failed pending credit must close the transport");

            assertAll(
                    () -> assertThat(dataFailure.get(), nullValue()),
                    () -> assertThat(resetFailure.get(), sameInstance(expected)),
                    () -> assertThat(resetCallback.get(), is(false)),
                    () -> assertThat(transport.writeCalls.get(), is(2)),
                    () -> assertThat(transport.closeCalls.get(), is(1)),
                    () -> assertThat(frameTypes(transport.frames), contains(Http2FrameType.DATA))
            );
            assertTerminalWrites(writer, expected);
        } finally {
            transport.releaseData.countDown();
            executor.shutdownNow();
            dataWriter.interrupt();
            resetWriter.interrupt();
            join(dataWriter, "DATA writer cleanup");
            join(resetWriter, "reset writer cleanup");
            assertThat(executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
        }
    }

    @Test
    @Timeout(20)
    void resetFlushesOlderStreamCreditAndFencesReentrantLateCredit() throws Exception {
        BlockedDataWriter transport = new BlockedDataWriter(13 + 17 + 29, 7 + 11);
        AtomicReference<Http2ConnectionWriter> writerRef = new AtomicReference<>();
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
                if (header.type() == Http2FrameType.RST_STREAM) {
                    writerRef.get().write(updateFrame(1, 19));
                    writerRef.get().writeWindowUpdates(updateFrame(0, 17), updateFrame(1, 23));
                }
            }
        };
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), transport, List.of(listener));
        writerRef.set(writer);
        AtomicReference<Throwable> dataFailure = new AtomicReference<>();
        AtomicReference<Throwable> resetFailure = new AtomicReference<>();
        AtomicInteger callbackCalls = new AtomicInteger();
        Thread dataWriter = startDataWrite(writer, dataFailure);
        Thread resetWriter = Thread.ofVirtual().unstarted(() -> {
            try {
                writer.writeReset(resetFrame(), () -> {
                    assertThat("reset completion must follow its physical write",
                               frameTypes(transport.frames).contains(Http2FrameType.RST_STREAM), is(true));
                    callbackCalls.incrementAndGet();
                    writer.writeWindowUpdates(updateFrame(0, 29), updateFrame(1, 31));
                });
            } catch (Throwable t) {
                resetFailure.set(t);
            }
        });
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            await(transport.dataEntered, "DATA must hold the writer before credit and reset are submitted");
            Future<?> admitted = executor.submit(() -> {
                writer.writeWindowUpdates(updateFrame(0, 13), updateFrame(1, 7));
                writer.write(updateFrame(1, 11));
            });
            admitted.get(WAIT_SECONDS, TimeUnit.SECONDS);
            resetWriter.start();
            awaitSerializationWaiter(resetWriter);
            transport.releaseData.countDown();
            join(dataWriter, "DATA writer");
            join(resetWriter, "reset writer");
            await(transport.creditWritten, "connection credit must survive reset fencing");
            // Wait behind the drain's serialization lock before checking that it emitted no late stream update.
            writer.write(Http2Ping.create().toFrameData());

            assertAll(
                    () -> assertThat(dataFailure.get(), nullValue()),
                    () -> assertThat(resetFailure.get(), nullValue()),
                    () -> assertThat(callbackCalls.get(), is(1)),
                    () -> assertThat(transport.connectionCredit.get(), is(59L)),
                    () -> assertThat(transport.streamCredit.get(), is(18L))
            );
            List<CapturedFrame> frames = List.copyOf(transport.frames);
            int resetIndex = frameTypes(frames).indexOf(Http2FrameType.RST_STREAM);
            List<Credit> streamCredits = new ArrayList<>();
            for (int index = 0; index < frames.size(); index++) {
                CapturedFrame frame = frames.get(index);
                if (frame.header().type() == Http2FrameType.WINDOW_UPDATE && frame.header().streamId() == 1) {
                    assertThat("older stream credit must precede RST_STREAM", index, lessThan(resetIndex));
                    streamCredits.add(credit(frame));
                }
            }
            assertThat("late stream credit must be discarded by both reset listener and completion callback",
                       streamCredits, contains(new Credit(1, 18)));
        } finally {
            transport.releaseData.countDown();
            executor.shutdownNow();
            dataWriter.interrupt();
            resetWriter.interrupt();
            join(dataWriter, "DATA writer cleanup");
            join(resetWriter, "reset writer cleanup");
            assertThat(executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
        }
    }

    @Test
    @Timeout(20)
    void resetCompletionCallbackRetainsFrameSerialization() throws InterruptedException {
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch releaseCallback = new CountDownLatch(1);
        Queue<CapturedFrame> frames = new ConcurrentLinkedQueue<>();
        DataWriter transport = mock(DataWriter.class);
        doAnswer(invocation -> {
            frames.addAll(parseFrames(invocation.<BufferData>getArgument(0).readBytes()));
            return null;
        }).when(transport).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), transport, List.of());
        AtomicReference<Throwable> resetFailure = new AtomicReference<>();
        AtomicReference<Throwable> pingFailure = new AtomicReference<>();
        Thread resetWriter = Thread.ofVirtual().unstarted(() -> {
            try {
                writer.writeReset(resetFrame(), () -> {
                    assertThat(frameTypes(frames), contains(Http2FrameType.RST_STREAM));
                    callbackEntered.countDown();
                    await(releaseCallback, "reset completion callback must be released");
                });
            } catch (Throwable t) {
                resetFailure.set(t);
            }
        });
        Thread pingWriter = Thread.ofVirtual().unstarted(() -> {
            try {
                writer.write(Http2Ping.create().toFrameData());
            } catch (Throwable t) {
                pingFailure.set(t);
            }
        });
        try {
            resetWriter.start();
            await(callbackEntered, "the reset must reach its completion callback");
            pingWriter.start();
            awaitSerializationWaiter(pingWriter);
            assertThat(frameTypes(frames), contains(Http2FrameType.RST_STREAM));
            releaseCallback.countDown();
            join(resetWriter, "reset writer");
            join(pingWriter, "PING writer");
            assertAll(
                    () -> assertThat(resetFailure.get(), nullValue()),
                    () -> assertThat(pingFailure.get(), nullValue()),
                    () -> assertThat(frameTypes(frames), contains(Http2FrameType.RST_STREAM, Http2FrameType.PING))
            );
        } finally {
            releaseCallback.countDown();
            resetWriter.interrupt();
            pingWriter.interrupt();
            join(resetWriter, "reset writer cleanup");
            join(pingWriter, "PING writer cleanup");
        }
    }

    @Test
    @Timeout(20)
    void asynchronousWindowUpdateFailureClosesAndRejectsFutureWrites() throws Exception {
        SocketWriterException expected = new SocketWriterException();
        BlockedDataWriter transport = new BlockedDataWriter(7, 11, expected);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), transport, List.of());
        AtomicReference<Throwable> dataFailure = new AtomicReference<>();
        Thread dataWriter = startDataWrite(writer, dataFailure);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            await(transport.dataEntered, "DATA must hold the transport before asynchronous admission");
            Future<?> admitted = executor.submit(() -> writer.writeWindowUpdates(updateFrame(0, 7), updateFrame(1, 11)));
            admitted.get(WAIT_SECONDS, TimeUnit.SECONDS);
            transport.releaseData.countDown();
            join(dataWriter, "DATA writer");
            await(transport.closed, "asynchronous WINDOW_UPDATE failure must close the transport");

            assertTerminalWrites(writer, expected);
            assertAll(
                    () -> assertThat(dataFailure.get(), nullValue()),
                    () -> assertThat(transport.writeCalls.get(), is(2)),
                    () -> assertThat(transport.closeCalls.get(), is(1)),
                    () -> assertThat(frameTypes(transport.frames), contains(Http2FrameType.DATA))
            );
        } finally {
            transport.releaseData.countDown();
            executor.shutdownNow();
            dataWriter.interrupt();
            join(dataWriter, "DATA writer cleanup");
            assertThat(executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
        }
    }

    private static void assertTerminalWrites(Http2ConnectionWriter writer, Throwable expected) {
        Http2Headers headers = Http2Headers.create(WritableHeaders.create()).status(Status.OK_200);
        List<Runnable> writes = List.of(
                () -> writer.write(Http2Ping.create().toFrameData()),
                () -> writer.tryWrite(Http2Ping.create().toFrameData(), () -> { }),
                () -> writer.writeResetGuarded(resetFrame(), () -> { }),
                () -> writer.write(updateFrame(0, 1)),
                () -> writer.writeWindowUpdates(updateFrame(0, 1), updateFrame(1, 1)),
                () -> writer.writeData(dataFrame(), FlowControl.Outbound.NOOP),
                () -> writer.writeHeaders(headers, 3, Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                          FlowControl.Outbound.NOOP)
        );
        for (Runnable write : writes) {
            IllegalStateException terminal = assertThrows(IllegalStateException.class, write::run);
            assertThat("subsequent writes must preserve the original terminal cause", terminal.getCause(), sameInstance(expected));
        }
    }

    private static Thread startDataWrite(Http2ConnectionWriter writer, AtomicReference<Throwable> failure) {
        return Thread.ofVirtual().start(() -> {
            try {
                writer.write(dataFrame());
            } catch (Throwable t) {
                failure.set(t);
            }
        });
    }

    private static Http2FrameData dataFrame() {
        return new Http2FrameData(Http2FrameHeader.create(1024,
                                                         Http2FrameTypes.DATA,
                                                         Http2Flag.DataFlags.create(0),
                                                         5),
                                  BufferData.create(new byte[1024]));
    }

    private static Http2FrameData updateFrame(int streamId, int increment) {
        return new Http2WindowUpdate(increment).toFrameData(null, streamId, Http2Flag.NoFlags.create());
    }

    private static Http2FrameData resetFrame() {
        return new Http2RstStream(Http2ErrorCode.CANCEL).toFrameData(null, 1, Http2Flag.NoFlags.create());
    }

    private static Http2FrameData resetFrame(int streamId, int declaredLength, int dataLength) {
        return new Http2FrameData(Http2FrameHeader.create(declaredLength,
                                                         Http2FrameTypes.RST_STREAM,
                                                         Http2Flag.NoFlags.create(),
                                                         streamId),
                                  BufferData.create(new byte[dataLength]));
    }

    private static List<CapturedFrame> parseFrames(byte[] bytes) {
        BufferData buffer = BufferData.create(bytes);
        List<CapturedFrame> frames = new ArrayList<>();
        while (!buffer.consumed()) {
            Http2FrameHeader header = Http2FrameHeader.create(buffer);
            byte[] data = new byte[header.length()];
            buffer.read(data);
            frames.add(new CapturedFrame(header, data));
        }
        return frames;
    }

    private static List<Http2FrameType> frameTypes(Iterable<CapturedFrame> frames) {
        List<Http2FrameType> types = new ArrayList<>();
        frames.forEach(frame -> types.add(frame.header().type()));
        return types;
    }

    private static List<Credit> credits(Iterable<CapturedFrame> frames) {
        List<Credit> credits = new ArrayList<>();
        for (CapturedFrame frame : frames) {
            if (frame.header().type() == Http2FrameType.WINDOW_UPDATE) {
                credits.add(credit(frame));
            }
        }
        return credits;
    }

    private static Credit credit(CapturedFrame frame) {
        return new Credit(frame.header().streamId(), Http2WindowUpdate.create(BufferData.create(frame.data())).windowSizeIncrement());
    }

    private static void awaitSerializationWaiter(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (thread.isAlive() && thread.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            Thread.yield();
        }
        assertThat("the competing writer must wait for frame serialization", thread.getState(), is(Thread.State.WAITING));
    }

    private static void await(CountDownLatch latch, String message) {
        try {
            assertThat(message, latch.await(WAIT_SECONDS * 2L, TimeUnit.SECONDS), is(true));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(message, e);
        }
    }

    private static void join(Thread thread, String message) throws InterruptedException {
        thread.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        assertThat(message + " must terminate", thread.isAlive(), is(false));
    }

    private record CapturedFrame(Http2FrameHeader header, byte[] data) {
    }

    private record Credit(int streamId, int increment) {
    }

    private static final class BlockedDataWriter implements DataWriter {
        private final Queue<CapturedFrame> frames = new ConcurrentLinkedQueue<>();
        private final CountDownLatch dataEntered = new CountDownLatch(1);
        private final CountDownLatch releaseData = new CountDownLatch(1);
        private final CountDownLatch creditWritten = new CountDownLatch(1);
        private final CountDownLatch closed = new CountDownLatch(1);
        private final AtomicInteger writeCalls = new AtomicInteger();
        private final AtomicInteger closeCalls = new AtomicInteger();
        private final AtomicLong connectionCredit = new AtomicLong();
        private final AtomicLong streamCredit = new AtomicLong();
        private final long expectedConnectionCredit;
        private final long expectedStreamCredit;
        private final SocketWriterException updateFailure;

        private BlockedDataWriter(long connectionCredit, long streamCredit) {
            this(connectionCredit, streamCredit, null);
        }

        private BlockedDataWriter(long connectionCredit, long streamCredit, SocketWriterException updateFailure) {
            this.expectedConnectionCredit = connectionCredit;
            this.expectedStreamCredit = streamCredit;
            this.updateFailure = updateFailure;
        }

        @Override
        public void write(BufferData... buffers) {
            writeNow(buffers);
        }

        @Override
        public void write(BufferData buffer) {
            writeNow(buffer);
        }

        @Override
        public void writeNow(BufferData... buffers) {
            writeNow(BufferData.create(buffers));
        }

        @Override
        public void writeNow(BufferData buffer) {
            List<CapturedFrame> written = parseFrames(buffer.readBytes());
            if (writeCalls.incrementAndGet() == 1) {
                assertThat(frameTypes(written), contains(Http2FrameType.DATA));
                dataEntered.countDown();
                await(releaseData, "the initial DATA write must be released");
            }
            if (updateFailure != null && frameTypes(written).contains(Http2FrameType.WINDOW_UPDATE)) {
                throw updateFailure;
            }
            frames.addAll(written);
            for (Credit update : credits(written)) {
                if (update.streamId() == 0) {
                    connectionCredit.addAndGet(update.increment());
                } else {
                    assertThat(update.streamId(), is(1));
                    streamCredit.addAndGet(update.increment());
                }
            }
            if (connectionCredit.get() >= expectedConnectionCredit && streamCredit.get() >= expectedStreamCredit) {
                creditWritten.countDown();
            }
        }

        @Override
        public void close() {
            closeCalls.incrementAndGet();
            closed.countDown();
        }
    }
}
