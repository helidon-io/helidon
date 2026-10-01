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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.SocketContext;
import io.helidon.http.http2.ConnectionFlowControl.Type;
import io.helidon.http.http2.Http2ConnectionWriter.DataWriteObserver;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

class Http2FlowControlCancellationTest {
    private static final int CANCELLED_WRITERS = 128;
    private static final int SURVIVING_WRITERS = 8;
    private static final int PAYLOAD_LENGTH = 13;
    private static final Duration WAIT_TIMEOUT = Duration.ofSeconds(10);

    @Test
    @Timeout(10)
    void cancellationTakesPrecedenceOverAnExpiredServerStall() {
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((streamId, update) -> { })
                .blockTimeout(Duration.ofSeconds(1))
                .build();
        StreamFlowControl stream = connection.createStreamFlowControl(1, 65535, 16384);
        stream.outbound().resetStreamWindowSize(0);
        Http2Exception cancellation = new Http2Exception(Http2ErrorCode.STREAM_CLOSED, "Stream was reset");
        DataWriteObserver observer = mock(DataWriteObserver.class);
        doAnswer(invocation -> {
            stream.cancelOutbound(cancellation);
            TimeUnit.MILLISECONDS.sleep(1100);
            return null;
        }).when(observer).stalled();
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), mock(DataWriter.class), List.of());

        Http2Exception failure = assertThrows(Http2Exception.class,
                                              () -> writer.writeData(dataFrame(1, new byte[] {42}),
                                                                     stream.outbound(),
                                                                     observer));

        assertThat("cancellation must not become a connection-closing flow-control timeout", failure, sameInstance(cancellation));
    }

    @ParameterizedTest(name = "{0}, depleted connection window={1}")
    @CsvSource({"CLIENT, true", "SERVER, true", "CLIENT, false", "SERVER, false"})
    @Timeout(45)
    void cancellationWakesSharedStreamWritersAndPreservesOtherStreams(Type type, boolean depletedConnection) throws Exception {
        BiConsumer<Integer, Http2WindowUpdate> unexpectedUpdate = (streamId, update) -> {
            throw new AssertionError("Unexpected inbound window update for stream " + streamId + ": " + update);
        };
        var builder = switch (type) {
        case CLIENT -> ConnectionFlowControl.clientBuilder(unexpectedUpdate);
        case SERVER -> ConnectionFlowControl.serverBuilder(unexpectedUpdate);
        };
        ConnectionFlowControl connection = builder.blockTimeout(Duration.ofSeconds(40)).build();
        StreamFlowControl cancelledStream = connection.createStreamFlowControl(1, 65535, 16384);
        if (depletedConnection) {
            connection.outbound().decrementWindowSize(connection.outbound().getRemainingWindowSize());
        } else {
            cancelledStream.outbound().resetStreamWindowSize(0);
        }
        int initialCredit = connection.outbound().getRemainingWindowSize();
        Http2Exception cancellation = new Http2Exception(Http2ErrorCode.CANCEL, "Request upload cancelled");
        StallObserver cancelledObserver = new StallObserver(CANCELLED_WRITERS, false);
        StallObserver survivingObserver = new StallObserver(SURVIVING_WRITERS, true);
        Queue<Http2FrameData> writtenFrames = new ConcurrentLinkedQueue<>();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData data = invocation.getArgument(0);
            Http2FrameHeader header = Http2FrameHeader.create(data);
            writtenFrames.add(new Http2FrameData(header, BufferData.create(data.readBytes())));
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        List<Future<Boolean>> cancelledWrites = new ArrayList<>(CANCELLED_WRITERS);
        List<Future<Boolean>> survivingWrites = new ArrayList<>(SURVIVING_WRITERS);
        Map<Integer, byte[]> expectedPayloads = new HashMap<>();

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int index = 0; index < CANCELLED_WRITERS; index++) {
                    cancelledWrites.add(executor.submit(() -> {
                        Http2Exception failure = assertThrows(Http2Exception.class,
                                                               () -> writer.writeData(dataFrame(1, new byte[PAYLOAD_LENGTH]),
                                                                                      cancelledStream.outbound(),
                                                                                      cancelledObserver));
                        assertThat(failure, sameInstance(cancellation));
                        return Thread.currentThread().isInterrupted();
                    }));
                }
                for (int index = 0; index < SURVIVING_WRITERS; index++) {
                    int streamId = index * 2 + 3;
                    byte[] payload = new byte[PAYLOAD_LENGTH];
                    Arrays.fill(payload, (byte) streamId);
                    expectedPayloads.put(streamId, payload);
                    StreamFlowControl survivingStream = connection.createStreamFlowControl(streamId, 65535, 16384);
                    survivingWrites.add(executor.submit(() -> {
                        writer.writeData(dataFrame(streamId, payload), survivingStream.outbound(), survivingObserver);
                        return Thread.currentThread().isInterrupted();
                    }));
                }

                assertThat("every cancelled writer reached its flow-control stall",
                           cancelledObserver.stalled.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                           is(true));
                if (depletedConnection) {
                    assertThat("every surviving writer reached its connection-window stall",
                               survivingObserver.stalled.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                               is(true));
                    assertThat(writtenFrames, empty());
                } else {
                    awaitWriters(survivingWrites);
                }
                int creditBeforeCancellation = connection.outbound().getRemainingWindowSize();

                cancelledStream.cancelOutbound(cancellation);

                awaitWriters(cancelledWrites);
                assertThat(cancelledObserver.ended.get(), is(CANCELLED_WRITERS));
                assertThat(connection.outbound().getRemainingWindowSize(), is(creditBeforeCancellation));
                Http2Exception subsequentFailure = assertThrows(Http2Exception.class,
                                                                 () -> writer.writeData(dataFrame(1, new byte[PAYLOAD_LENGTH]),
                                                                                        cancelledStream.outbound()));
                assertThat(subsequentFailure, sameInstance(cancellation));

                int expectedBytes = SURVIVING_WRITERS * PAYLOAD_LENGTH;
                if (depletedConnection) {
                    assertThat(writtenFrames, empty());
                    for (Future<Boolean> survivingWrite : survivingWrites) {
                        assertThat(survivingWrite.isDone(), is(false));
                    }
                    connection.incrementOutboundConnectionWindowSize(expectedBytes);
                    awaitWriters(survivingWrites);
                    assertThat(survivingObserver.ended.get(), is(SURVIVING_WRITERS));
                }

                assertThat(writtenFrames, hasSize(SURVIVING_WRITERS));
                Set<Integer> writtenStreams = new HashSet<>();
                int writtenBytes = 0;
                for (Http2FrameData frame : writtenFrames) {
                    assertThat(frame.header().type(), is(Http2FrameType.DATA));
                    assertThat(expectedPayloads, hasKey(frame.header().streamId()));
                    assertThat(frame.header().length(), is(PAYLOAD_LENGTH));
                    assertThat(frame.data().readBytes(), is(expectedPayloads.get(frame.header().streamId())));
                    writtenStreams.add(frame.header().streamId());
                    writtenBytes += frame.header().length();
                }
                assertThat(writtenStreams, is(expectedPayloads.keySet()));
                assertThat(writtenBytes, is(expectedBytes));
                assertThat(connection.outbound().getRemainingWindowSize(),
                           is(depletedConnection ? 0 : initialCredit - expectedBytes));
            } finally {
                executor.shutdownNow();
            }
        }
    }

    private static Http2FrameData dataFrame(int streamId, byte[] payload) {
        Http2FrameHeader header = Http2FrameHeader.create(payload.length,
                                                         Http2FrameTypes.DATA,
                                                         Http2Flag.DataFlags.create(0),
                                                         streamId);
        return new Http2FrameData(header, BufferData.create(payload));
    }

    private static void awaitWriters(List<Future<Boolean>> writes) throws Exception {
        long deadline = System.nanoTime() + WAIT_TIMEOUT.toNanos();
        for (Future<Boolean> write : writes) {
            assertThat("flow-control cancellation must not interrupt a writing thread",
                       write.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS),
                       is(false));
        }
    }

    private static final class StallObserver implements DataWriteObserver {
        private final CountDownLatch stalled;
        private final AtomicInteger ended = new AtomicInteger();
        private final boolean expectedCompletion;

        private StallObserver(int writerCount, boolean expectedCompletion) {
            this.stalled = new CountDownLatch(writerCount);
            this.expectedCompletion = expectedCompletion;
        }

        @Override
        public void stalled() {
            assertThat(Thread.currentThread().isVirtual(), is(true));
            stalled.countDown();
        }

        @Override
        public void stallEnded(boolean completed) {
            assertThat(completed, is(expectedCompletion));
            ended.incrementAndGet();
        }
    }
}
