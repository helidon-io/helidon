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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.PlainSocket;
import io.helidon.common.socket.SocketContext;
import io.helidon.common.socket.SocketWriter;
import io.helidon.http.HeaderNames;
import io.helidon.http.Method;
import io.helidon.http.WritableHeaders;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class Http2WindowUpdateBatchTest {
    private static final int WAIT_SECONDS = 10;
    private static final int DEFAULT_WINDOW = WindowSize.DEFAULT_WIN_SIZE;
    private static final int READY_CREDIT = DEFAULT_WINDOW / 2 + 1;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void returnedByteUnblocksSiblingAtDefaultConnectionWindow(boolean server) {
        List<Credit> updates = new ArrayList<>();
        ConnectionFlowControl peer = connection(!server, (_, _) -> { });
        ConnectionFlowControl receiver = connection(server, (streamId, update) -> {
            updates.add(new Credit(streamId, update.windowSizeIncrement()));
            if (streamId == 0) {
                peer.incrementOutboundConnectionWindowSize(update.windowSizeIncrement());
            }
        });
        FlowControl.Inbound first = stream(receiver, 1, DEFAULT_WINDOW);
        FlowControl.Outbound sibling = peer.createStreamFlowControl(3, DEFAULT_WINDOW,
                                                                    WindowSize.DEFAULT_MAX_FRAME_SIZE).outbound();
        first.decrementWindowSize(DEFAULT_WINDOW);
        peer.outbound().decrementWindowSize(DEFAULT_WINDOW);
        assertThat(sibling.getRemainingWindowSize(), is(0));

        // The application reads one byte, then waits for the sibling before draining stream 1.
        first.incrementWindowSize(1);

        assertThat(updates, contains(new Credit(0, 1), new Credit(1, 1)));
        assertThat(sibling.getRemainingWindowSize(), is(1));
        Http2FrameData response = new Http2FrameData(
                Http2FrameHeader.create(1, Http2FrameTypes.DATA, Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM), 3),
                BufferData.create(new byte[] {7}));
        assertThat(sibling.cut(response).length, is(1));
        sibling.decrementWindowSize(1);
        assertThat(peer.outbound().getRemainingWindowSize(), is(0));
        assertThat(first.getRemainingWindowSize(), is(1));
    }

    @Test
    void publishesReadyConnectionAndStreamCreditInOrder() {
        List<Credit> updates = new ArrayList<>();
        ConnectionFlowControl connection = connection(DEFAULT_WINDOW, updates);
        FlowControl.Inbound stream = stream(connection, 1, DEFAULT_WINDOW);

        consume(stream, READY_CREDIT);

        assertThat(updates, contains(new Credit(0, READY_CREDIT), new Credit(1, READY_CREDIT)));
        assertThat(stream.getRemainingWindowSize(), is(DEFAULT_WINDOW));
        assertThat(connection.inbound().getRemainingWindowSize(), is(DEFAULT_WINDOW));
    }

    @Test
    void preservesImmediatePartialStreamCredit() {
        int frameSize = WindowSize.DEFAULT_MAX_FRAME_SIZE;
        List<Credit> updates = new ArrayList<>();
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((streamId, update) ->
                updates.add(new Credit(streamId, update.windowSizeIncrement()))).build();
        FlowControl.Inbound stream = stream(connection, 1, DEFAULT_WINDOW);

        consume(stream, frameSize - 1);
        assertThat(updates, contains(new Credit(0, frameSize - 1), new Credit(1, frameSize - 1)));
        consume(stream, 1);

        assertThat(updates, contains(new Credit(0, frameSize - 1), new Credit(1, frameSize - 1),
                                     new Credit(0, 1), new Credit(1, 1)));
    }

    @ParameterizedTest
    @CsvSource({"131072, 65535, 3", "65535, 131072, 0"})
    void publishesLoneReadyCreditWithoutWaitingForTheOtherWindow(int connectionWindow,
                                                                 int streamWindow,
                                                                 int updatedStreamId) {
        List<Credit> updates = new ArrayList<>();
        ConnectionFlowControl connection = connection(connectionWindow, updates);
        FlowControl.Inbound stream = stream(connection, 3, streamWindow);

        consume(stream, READY_CREDIT);

        assertThat("a lone ready update must be published by the same consumption operation",
                   updates, contains(new Credit(updatedStreamId, READY_CREDIT)));
        assertThat(connection.inbound().getRemainingWindowSize(), is(connectionWindow));
        assertThat(stream.getRemainingWindowSize(), is(Math.min(connectionWindow, streamWindow)));
    }

    @Test
    void publishesConnectionOnlyCreditOutsideStreamConsumption() {
        List<Credit> updates = new ArrayList<>();
        ConnectionFlowControl connection = connection(DEFAULT_WINDOW, updates);

        connection.decrementInboundConnectionWindowSize(READY_CREDIT);
        connection.incrementInboundConnectionWindowSize(READY_CREDIT);

        assertThat(updates, contains(new Credit(0, READY_CREDIT)));
        assertThat(connection.inbound().getRemainingWindowSize(), is(DEFAULT_WINDOW));
    }

    @Test
    void doesNotPublishZeroOrSubthresholdCredit() {
        int initialWindow = 65_536;
        List<Credit> updates = new ArrayList<>();
        ConnectionFlowControl connection = connection(initialWindow, updates);
        FlowControl.Inbound stream = stream(connection, 1, initialWindow);

        stream.incrementWindowSize(0);
        consume(stream, initialWindow / 2);
        stream.incrementWindowSize(0);
        connection.incrementInboundConnectionWindowSize(0);

        assertThat("neither window has a positive batch ready to publish", updates, empty());
        assertThat(stream.getRemainingWindowSize(), is(initialWindow));
        assertThat(connection.inbound().getRemainingWindowSize(), is(initialWindow));
    }

    @ParameterizedTest
    @CsvSource({"false, -1", "false, 0", "false, 1", "true, -1", "true, 0", "true, 1"})
    void callbacksPreserveAccountingOrderAndFailureIdentity(boolean server, int failedStreamId) {
        List<Credit> updates = new ArrayList<>();
        AtomicReference<FlowControl.Inbound> streamRef = new AtomicReference<>();
        AtomicReference<ConnectionFlowControl> connectionRef = new AtomicReference<>();
        IllegalStateException failure = new IllegalStateException("Window update failed");
        ConnectionFlowControl connection = connection(server, (streamId, update) -> {
            updates.add(new Credit(streamId, update.windowSizeIncrement()));
            assertThat(connectionRef.get().inbound().getRemainingWindowSize(), is(DEFAULT_WINDOW));
            assertThat(streamRef.get().getRemainingWindowSize(),
                       is(streamId == 0 ? DEFAULT_WINDOW - READY_CREDIT : DEFAULT_WINDOW));
            if (streamId == failedStreamId) {
                throw failure;
            }
        });
        FlowControl.Inbound stream = stream(connection, 1, DEFAULT_WINDOW);
        connectionRef.set(connection);
        streamRef.set(stream);
        stream.decrementWindowSize(READY_CREDIT);

        if (failedStreamId < 0) {
            stream.incrementWindowSize(READY_CREDIT);
        } else {
            assertThat(assertThrows(IllegalStateException.class, () -> stream.incrementWindowSize(READY_CREDIT)),
                       sameInstance(failure));
        }

        if (failedStreamId == 0) {
            assertThat(updates, contains(new Credit(0, READY_CREDIT)));
            assertThat(stream.getRemainingWindowSize(), is(DEFAULT_WINDOW - READY_CREDIT));
        } else {
            assertThat(updates, contains(new Credit(0, READY_CREDIT), new Credit(1, READY_CREDIT)));
            assertThat(stream.getRemainingWindowSize(), is(DEFAULT_WINDOW));
        }
        assertThat(connection.inbound().getRemainingWindowSize(), is(DEFAULT_WINDOW));
        stream.incrementWindowSize(0);
        assertThat("zero credit must not replay a failed callback", updates, hasSize(failedStreamId == 0 ? 1 : 2));
    }

    @ParameterizedTest
    @CsvSource({"false, 0", "false, 1", "true, 0", "true, 1"})
    void callbackFailureDoesNotReplayClaimedCredit(boolean server, int failedStreamId) {
        int initialWindow = 65_536;
        int readyCredit = initialWindow / 2 + 1;
        List<Credit> updates = new ArrayList<>();
        IllegalStateException failure = new IllegalStateException("Window update failed");
        BiConsumer<Integer, Http2WindowUpdate> updateWriter = (streamId, update) -> {
            updates.add(new Credit(streamId, update.windowSizeIncrement()));
            if (streamId == failedStreamId) {
                throw failure;
            }
        };
        ConnectionFlowControl connection = (server ? ConnectionFlowControl.serverBuilder(updateWriter)
                : ConnectionFlowControl.clientBuilder(updateWriter))
                .initialWindowSize(initialWindow)
                .build();
        FlowControl.Inbound stream = stream(connection, 1, initialWindow);
        stream.decrementWindowSize(readyCredit);

        assertThat(assertThrows(IllegalStateException.class, () -> stream.incrementWindowSize(readyCredit)),
                   sameInstance(failure));
        List<Credit> expected = failedStreamId == 0 ? List.of(new Credit(0, readyCredit))
                : List.of(new Credit(0, readyCredit), new Credit(1, readyCredit));
        assertThat(updates, is(expected));

        // The peer still has initial credit for this byte; failed publication must not replay the claimed batch.
        consume(stream, 1);

        assertThat(updates, is(expected));
        assertThat(connection.inbound().getRemainingWindowSize(), is(initialWindow));
        assertThat(stream.getRemainingWindowSize(), is(failedStreamId == 0 ? initialWindow - readyCredit : initialWindow));
    }

    @Test
    void callbackFactoriesRejectNullAtTheBoundary() {
        assertThrows(NullPointerException.class, () -> ConnectionFlowControl.serverBuilder(null));
        assertThrows(NullPointerException.class, () -> ConnectionFlowControl.clientBuilder(null));
    }

    @Test
    void writesTwoFramesWithOneDataWriterAndOutputStreamCall() throws IOException {
        RecordingOutputStream output = new RecordingOutputStream();
        Socket socket = mock(Socket.class);
        when(socket.getInputStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(socket.getOutputStream()).thenReturn(output);
        PlainSocket plainSocket = PlainSocket.server(socket, "batch", "test");
        DataWriter dataWriter = mock(DataWriter.class, delegatesTo(SocketWriter.create(plainSocket)));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(plainSocket, dataWriter, List.of());

        writer.writeWindowUpdates(updateFrame(0, 17), updateFrame(3, 19));

        verify(dataWriter, times(1)).writeNow(any(BufferData.class));
        verify(dataWriter, never()).writeNow(any(BufferData[].class));
        assertThat("the plain socket must receive the complete batch in one OutputStream write", output.writeCalls, is(1));
        // These are Java writer-call boundaries, not TCP packet boundaries.
        List<Http2FrameData> frames = decode(BufferData.create(output.bytes.toByteArray()));
        assertThat(frames, hasSize(2));
        assertUpdate(frames.get(0), 0, 17);
        assertUpdate(frames.get(1), 3, 19);
    }

    @Test
    void rejectsNullBatchFramesWithoutWriting() {
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());

        assertThrows(NullPointerException.class, () -> writer.writeWindowUpdates(null, updateFrame(1, 1)));
        assertThrows(NullPointerException.class, () -> writer.writeWindowUpdates(updateFrame(0, 1), null));

        verifyNoMoreInteractions(dataWriter);
    }

    @Test
    @Timeout(30)
    void preservesConcurrentCreditWhileFirstConnectionCallbackIsBlocked() throws Exception {
        int initialWindow = 65_536;
        int readyCredit = initialWindow / 2 + 1;
        Queue<Credit> updates = new ConcurrentLinkedQueue<>();
        CountDownLatch firstCallbackEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstCallback = new CountDownLatch(1);
        AtomicInteger callbacks = new AtomicInteger();
        BiConsumer<Integer, Http2WindowUpdate> updateWriter = (streamId, update) -> {
            updates.add(new Credit(streamId, update.windowSizeIncrement()));
            if (callbacks.incrementAndGet() == 1) {
                firstCallbackEntered.countDown();
                await(releaseFirstCallback, "the first connection callback must be released");
            }
        };
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder(updateWriter)
                .initialWindowSize(initialWindow)
                .build();
        FlowControl.Inbound first = stream(connection, 1, initialWindow);
        FlowControl.Inbound second = stream(connection, 3, initialWindow);
        first.decrementWindowSize(readyCredit);
        second.decrementWindowSize(initialWindow - readyCredit);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Future<?> firstReturn = executor.submit(() -> first.incrementWindowSize(readyCredit));
            assertThat("the first consumer must reach the connection callback",
                       firstCallbackEntered.await(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
            Future<?> secondReturn = executor.submit(() -> second.incrementWindowSize(initialWindow - readyCredit));
            secondReturn.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertThat("the concurrent return must not reuse the first consumer's claimed credit",
                       updates, contains(new Credit(0, readyCredit)));

            releaseFirstCallback.countDown();
            firstReturn.get(WAIT_SECONDS, TimeUnit.SECONDS);
            // The first published update permits the peer to send these two additional bytes.
            consume(second, 2);

            assertThat("both stream and shared connection credit must be published exactly once",
                       updates, contains(new Credit(0, readyCredit), new Credit(1, readyCredit),
                                         new Credit(0, readyCredit), new Credit(3, readyCredit)));
            assertAll(
                    () -> assertThat(connection.inbound().getRemainingWindowSize(), is(initialWindow)),
                    () -> assertThat(first.getRemainingWindowSize(), is(initialWindow)),
                    () -> assertThat(second.getRemainingWindowSize(), is(initialWindow))
            );
        } finally {
            releaseFirstCallback.countDown();
            executor.shutdownNow();
            assertThat("all credit-return tasks must terminate",
                       executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
        }
    }

    @Test
    @Timeout(30)
    void keepsBatchAfterCompleteHeadersAndContinuationSequence() throws Exception {
        Queue<BufferData> writes = new ConcurrentLinkedQueue<>();
        CountDownLatch firstHeaderEntered = new CountDownLatch(1);
        CountDownLatch releaseHeaders = new CountDownLatch(1);
        CountDownLatch creditWritten = new CountDownLatch(2);
        AtomicInteger writeCount = new AtomicInteger();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData data = invocation.getArgument(0);
            byte[] bytes = data.readBytes();
            writes.add(BufferData.create(bytes));
            if (writeCount.incrementAndGet() == 1) {
                firstHeaderEntered.countDown();
                await(releaseHeaders, "the header writer must be released");
            }
            for (Http2FrameData frame : decode(BufferData.create(bytes))) {
                if (frame.header().type() == Http2FrameType.WINDOW_UPDATE) {
                    creditWritten.countDown();
                }
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        WritableHeaders<?> httpHeaders = WritableHeaders.create();
        httpHeaders.set(HeaderNames.create("x-large"), "a".repeat(65_536));
        Http2Headers headers = Http2Headers.create(httpHeaders)
                .method(Method.GET).scheme("https").path("/").authority("example.test");
        FlowControl.Outbound outbound = mock(FlowControl.Outbound.class);
        when(outbound.maxFrameSize()).thenReturn(WindowSize.DEFAULT_MAX_FRAME_SIZE);
        AtomicReference<Throwable> headerFailure = new AtomicReference<>();
        AtomicReference<Throwable> batchFailure = new AtomicReference<>();
        Thread headerWriter = Thread.ofPlatform().unstarted(() -> {
            try {
                writer.writeHeaders(headers, 1, Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS), outbound);
            } catch (Throwable t) {
                headerFailure.set(t);
            }
        });
        Thread batchWriter = Thread.ofPlatform().unstarted(() -> {
            try {
                writer.writeWindowUpdates(updateFrame(0, 17), updateFrame(3, 19));
            } catch (Throwable t) {
                batchFailure.set(t);
            }
        });
        try {
            headerWriter.start();
            assertThat("the HEADERS frame must hold serialization before the batch starts",
                       firstHeaderEntered.await(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
            batchWriter.start();
            batchWriter.join(TimeUnit.SECONDS.toMillis(2));
            assertThat("credit admission must complete while HEADERS remains blocked", batchWriter.isAlive(), is(false));
            assertThat(writes, hasSize(1));
            releaseHeaders.countDown();
            headerWriter.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
            assertThat("both queued updates must follow the complete header block",
                       creditWritten.await(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
            assertAll(
                    () -> assertThat(headerWriter.isAlive(), is(false)),
                    () -> assertThat(batchWriter.isAlive(), is(false)),
                    () -> assertThat(headerFailure.get(), nullValue()),
                    () -> assertThat(batchFailure.get(), nullValue())
            );

            List<Http2FrameData> frames = new ArrayList<>();
            writes.forEach(data -> frames.addAll(decode(data)));
            assertThat("the header block must require CONTINUATION frames", frames.size(), greaterThan(3));
            assertThat(frames.get(0).header().type(), is(Http2FrameType.HEADERS));
            assertThat(frames.get(0).header().flags(Http2FrameTypes.HEADERS).endOfHeaders(), is(false));
            int lastHeader = frames.size() - 3;
            for (int index = 1; index <= lastHeader; index++) {
                Http2FrameHeader header = frames.get(index).header();
                assertThat(header.type(), is(Http2FrameType.CONTINUATION));
                assertThat(header.streamId(), is(1));
                assertThat(header.flags(Http2FrameTypes.CONTINUATION).endOfHeaders(), is(index == lastHeader));
            }
            assertUpdate(frames.get(frames.size() - 2), 0, 17);
            assertUpdate(frames.get(frames.size() - 1), 3, 19);
            // Contended updates may drain individually; uncontended batching has separate single-write coverage.
        } finally {
            releaseHeaders.countDown();
            headerWriter.interrupt();
            batchWriter.interrupt();
            headerWriter.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
            batchWriter.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
            assertAll(
                    () -> assertThat("the header writer must terminate", headerWriter.isAlive(), is(false)),
                    () -> assertThat("the batch writer must terminate", batchWriter.isAlive(), is(false))
            );
        }
    }

    @Test
    @Timeout(30)
    void failedBatchClosesWriterAndRejectsSubsequentWrites() throws Exception {
        UncheckedIOException expected = new UncheckedIOException(new IOException("Expected batch write failure"));
        AtomicInteger writes = new AtomicInteger();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(_ -> {
            if (writes.getAndIncrement() == 0) {
                throw expected;
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());

        assertThat(assertThrows(UncheckedIOException.class,
                                () -> writer.writeWindowUpdates(updateFrame(0, 17), updateFrame(3, 19))), sameInstance(expected));
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<IllegalStateException> subsequentWrite = executor.submit(() ->
                    assertThrows(IllegalStateException.class, () -> writer.write(updateFrame(0, 23))));
            assertThat("another thread must observe the original terminal failure",
                       subsequentWrite.get(WAIT_SECONDS, TimeUnit.SECONDS).getCause(), sameInstance(expected));
            assertThat("a failed writer must not submit additional transport writes", writes.get(), is(1));
            verify(dataWriter, times(1)).close();
        } finally {
            executor.shutdownNow();
            assertThat("the subsequent writer must terminate",
                       executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
        }
    }

    private static ConnectionFlowControl connection(boolean server, BiConsumer<Integer, Http2WindowUpdate> writer) {
        return (server ? ConnectionFlowControl.serverBuilder(writer) : ConnectionFlowControl.clientBuilder(writer)).build();
    }

    private static ConnectionFlowControl connection(int initialWindow, Collection<Credit> updates) {
        BiConsumer<Integer, Http2WindowUpdate> writer = (streamId, update) ->
                updates.add(new Credit(streamId, update.windowSizeIncrement()));
        return ConnectionFlowControl.serverBuilder(writer).initialWindowSize(initialWindow).build();
    }

    private static FlowControl.Inbound stream(ConnectionFlowControl connection, int streamId, int initialWindow) {
        return connection.createStreamFlowControl(streamId, initialWindow, WindowSize.DEFAULT_MAX_FRAME_SIZE).inbound();
    }

    private static void consume(FlowControl.Inbound stream, int bytes) {
        stream.decrementWindowSize(bytes);
        stream.incrementWindowSize(bytes);
    }

    private static Http2FrameData updateFrame(int streamId, int increment) {
        return new Http2WindowUpdate(increment).toFrameData(Http2Settings.create(), streamId, Http2Flag.NoFlags.create());
    }

    private static List<Http2FrameData> decode(BufferData data) {
        List<Http2FrameData> frames = new ArrayList<>();
        while (data.available() > 0) {
            Http2FrameHeader header = Http2FrameHeader.create(data);
            byte[] payload = new byte[header.length()];
            data.read(payload);
            frames.add(new Http2FrameData(header, BufferData.create(payload)));
        }
        return frames;
    }

    private static void assertUpdate(Http2FrameData frame, int streamId, int increment) {
        assertThat(frame.header().type(), is(Http2FrameType.WINDOW_UPDATE));
        assertThat(frame.header().streamId(), is(streamId));
        assertThat(frame.header().length(), is(Integer.BYTES));
        assertThat(Http2WindowUpdate.create(frame.data()).windowSizeIncrement(), is(increment));
        assertThat("the frame must contain exactly one increment", frame.data().available(), is(0));
    }

    private static void await(CountDownLatch latch, String message) {
        try {
            assertThat(message, latch.await(WAIT_SECONDS, TimeUnit.SECONDS), is(true));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(message, e);
        }
    }

    private record Credit(int streamId, int increment) {
    }

    private static final class RecordingOutputStream extends OutputStream {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private int writeCalls;

        @Override
        public void write(int value) {
            writeCalls++;
            bytes.write(value);
        }

        @Override
        public void write(byte[] data, int offset, int length) {
            writeCalls++;
            bytes.write(data, offset, length);
        }
    }
}
