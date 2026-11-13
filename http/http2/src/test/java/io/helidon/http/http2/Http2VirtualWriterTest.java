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
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.SocketContext;
import io.helidon.http.http2.Http2ConnectionWriter.DataWriteObserver;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.sameInstance;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

class Http2VirtualWriterTest {
    private static final int PAYLOAD_LENGTH = 13;
    private static final Duration JOIN_TIMEOUT = Duration.ofSeconds(5);

    @ParameterizedTest(name = "writers={0}, shared stream={1}")
    @CsvSource({"64, false", "256, false", "64, true", "256, true"})
    @Timeout(45)
    void singleCreditGrantCompletesUncancelledVirtualWriters(int writerCount, boolean sharedStream) throws InterruptedException {
        for (int round = 0; round < 3; round++) {
            runWriters(writerCount, sharedStream, round);
        }
    }

    private static void runWriters(int writerCount, boolean sharedStream, int round) throws InterruptedException {
        int cancelledCount = writerCount / 4;
        int expectedBytes = (writerCount - cancelledCount) * PAYLOAD_LENGTH;
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((streamId, update) -> {
            throw new AssertionError("Unexpected inbound window update for stream " + streamId + ": " + update);
        })
                .blockTimeout(Duration.ofSeconds(40))
                .build();
        connection.outbound().decrementWindowSize(connection.outbound().getRemainingWindowSize());
        StreamFlowControl sharedFlowControl = connection.createStreamFlowControl(1, 65535, 16384);
        CountDownLatch allStalled = new CountDownLatch(writerCount);
        CountDownLatch cancelledFinished = new CountDownLatch(cancelledCount);
        CountDownLatch allFinished = new CountDownLatch(writerCount);
        List<WriteInvocation> invocations = new ArrayList<>(writerCount);
        AtomicInteger writtenBytes = new AtomicInteger();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData buffer = invocation.getArgument(0);
            Http2FrameHeader header = Http2FrameHeader.create(buffer);
            assertThat(header.type(), is(Http2FrameType.DATA));
            assertThat(header.length(), is(PAYLOAD_LENGTH));
            assertThat(header.length(), lessThanOrEqualTo(expectedBytes - writtenBytes.get()));
            assertThat(connection.outbound().getRemainingWindowSize(),
                       is(expectedBytes - writtenBytes.get() - header.length()));
            byte[] payload = buffer.readBytes();
            assertThat(payload.length, is(PAYLOAD_LENGTH));
            WriteInvocation owner = invocations.get(Byte.toUnsignedInt(payload[0]));
            assertThat(Thread.currentThread(), sameInstance(owner.thread));
            assertThat(owner.cancelled, is(false));
            assertThat(header.streamId(), is(owner.streamId));
            assertThat(payload, is(owner.payload));
            owner.writes++;
            writtenBytes.addAndGet(header.length());
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        ObservedWriter writer = new ObservedWriter(dataWriter);
        for (int index = 0; index < writerCount; index++) {
            int streamId = sharedStream ? 1 : index * 2 + 1;
            StreamFlowControl flowControl = sharedStream
                    ? sharedFlowControl
                    : connection.createStreamFlowControl(streamId, 65535, 16384);
            invocations.add(new WriteInvocation(index,
                                                round,
                                                streamId,
                                                writer,
                                                flowControl.outbound(),
                                                allStalled,
                                                cancelledFinished,
                                                allFinished));
        }

        try {
            for (WriteInvocation invocation : invocations) {
                invocation.thread.start();
            }
            assertThat("all virtual writers entered their own stall observer", allStalled.await(10, TimeUnit.SECONDS), is(true));
            assertThat(writtenBytes.get(), is(0));
            for (WriteInvocation invocation : invocations) {
                if (invocation.cancelled) {
                    invocation.thread.interrupt();
                }
            }
            assertThat("cancelled writers finished before the credit grant",
                       cancelledFinished.await(10, TimeUnit.SECONDS),
                       is(true));
            assertThat(writtenBytes.get(), is(0));
            assertThat(connection.outbound().getRemainingWindowSize(), is(0));

            connection.incrementOutboundConnectionWindowSize(expectedBytes);

            assertThat("one credit grant released every remaining writer", allFinished.await(10, TimeUnit.SECONDS), is(true));
        } finally {
            for (WriteInvocation invocation : invocations) {
                if (invocation.thread.isAlive()) {
                    invocation.thread.interrupt();
                }
            }
            joinWriters(invocations);
        }

        for (WriteInvocation invocation : invocations) {
            invocation.verifyResult();
        }
        assertThat(writtenBytes.get(), is(expectedBytes));
        assertThat(connection.outbound().getRemainingWindowSize(), is(0));
    }

    private static void joinWriters(List<WriteInvocation> invocations) throws InterruptedException {
        long deadline = System.nanoTime() + JOIN_TIMEOUT.toNanos();
        List<String> alive = new ArrayList<>();
        for (WriteInvocation invocation : invocations) {
            long remaining = deadline - System.nanoTime();
            if (remaining > 0) {
                invocation.thread.join(Duration.ofNanos(remaining));
            }
            if (invocation.thread.isAlive()) {
                alive.add(invocation.thread.getName());
            }
        }
        assertThat("virtual writers terminated within the shared join deadline", alive, empty());
    }

    private static final class ObservedWriter extends Http2ConnectionWriter {
        private ObservedWriter(DataWriter dataWriter) {
            super(mock(SocketContext.class), dataWriter, List.of());
        }

        void writeObserved(Http2FrameData frame, FlowControl.Outbound flowControl, DataWriteObserver observer) {
            writeData(frame, flowControl, observer);
        }
    }

    private static final class WriteInvocation implements DataWriteObserver {
        private final int streamId;
        private final ObservedWriter writer;
        private final FlowControl.Outbound flowControl;
        private final CountDownLatch allStalled;
        private final CountDownLatch cancelledFinished;
        private final CountDownLatch allFinished;
        private final boolean cancelled;
        private final byte[] payload = new byte[PAYLOAD_LENGTH];
        private final Thread thread;
        private int stallStarts;
        private int stallEnds;
        private int writes;
        private Boolean completed;
        private Throwable failure;
        private boolean interrupted;

        private WriteInvocation(int index,
                                int round,
                                int streamId,
                                ObservedWriter writer,
                                FlowControl.Outbound flowControl,
                                CountDownLatch allStalled,
                                CountDownLatch cancelledFinished,
                                CountDownLatch allFinished) {
            this.streamId = streamId;
            this.writer = writer;
            this.flowControl = flowControl;
            this.allStalled = allStalled;
            this.cancelledFinished = cancelledFinished;
            this.allFinished = allFinished;
            this.cancelled = index % 4 == 0;
            Arrays.fill(payload, (byte) index);
            this.thread = Thread.ofVirtual().name("http2-writer-" + round + "-" + index).unstarted(this::write);
        }

        @Override
        public void stalled() {
            stallStarts++;
            allStalled.countDown();
            assertThat(Thread.currentThread(), sameInstance(thread));
            assertThat(Thread.currentThread().isVirtual(), is(true));
        }

        @Override
        public void stallEnded(boolean completed) {
            assertThat(Thread.currentThread(), sameInstance(thread));
            assertThat(Thread.currentThread().isVirtual(), is(true));
            stallEnds++;
            this.completed = completed;
        }

        private void write() {
            try {
                Http2FrameHeader header = Http2FrameHeader.create(PAYLOAD_LENGTH,
                                                                Http2FrameTypes.DATA,
                                                                Http2Flag.DataFlags.create(0),
                                                                streamId);
                writer.writeObserved(new Http2FrameData(header, BufferData.create(payload)), flowControl, this);
            } catch (Throwable t) {
                failure = t;
            } finally {
                interrupted = Thread.currentThread().isInterrupted();
                if (cancelled) {
                    cancelledFinished.countDown();
                }
                allFinished.countDown();
            }
        }

        private void verifyResult() {
            String name = thread.getName();
            if (cancelled) {
                if (failure instanceof Http2Exception exception) {
                    assertThat(name, exception.code(), is(Http2ErrorCode.FLOW_CONTROL));
                    assertThat(name, exception.getMessage(), is("Flow control update wait interrupted."));
                } else {
                    assertThat(name, failure, instanceOf(IllegalStateException.class));
                    assertThat(name, failure.getMessage(), is("Interrupted"));
                    assertThat(name, failure.getCause(), instanceOf(InterruptedException.class));
                }
            } else if (failure != null) {
                throw new AssertionError("Virtual writer failed: " + name, failure);
            }
            assertThat(name, interrupted, is(cancelled));
            assertThat(name, stallStarts, is(1));
            assertThat(name, stallEnds, is(1));
            assertThat(name, completed, is(!cancelled));
            assertThat(name, writes, is(cancelled ? 0 : 1));
        }
    }
}
