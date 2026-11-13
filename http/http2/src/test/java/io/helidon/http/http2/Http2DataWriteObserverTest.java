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
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.SocketContext;
import io.helidon.http.http2.Http2ConnectionWriter.DataWriteObserver;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class Http2DataWriteObserverTest {

    @Test
    void observedDataNotifiesStallCompletionAfterPublication() {
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((streamId, update) -> { })
                .blockTimeout(Duration.ofSeconds(5))
                .build();
        connection.outbound().decrementWindowSize(connection.outbound().getRemainingWindowSize());
        FlowControl.Outbound flowControl = connection.createStreamFlowControl(1, 1024, 16384).outbound();
        List<String> events = new ArrayList<>();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(invocation -> {
            events.add("DATA");
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        DataWriteObserver observer = new DataWriteObserver() {
            @Override
            public void stalled() {
                events.add("stalled");
                connection.incrementOutboundConnectionWindowSize(1);
            }

            @Override
            public void stallEnded(boolean completed) {
                events.add("ended " + completed);
            }
        };

        writer.writeData(dataFrame(1, 1), flowControl, observer);

        assertThat(events, contains("stalled", "DATA", "ended true"));
        assertThat(connection.outbound().getRemainingWindowSize(), is(0));
        verify(dataWriter).writeNow(any(BufferData.class));
    }

    @Test
    void nestedWritesNotifyTheirOwnObservers() {
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((streamId, update) -> { })
                .blockTimeout(Duration.ofSeconds(5))
                .build();
        connection.outbound().decrementWindowSize(connection.outbound().getRemainingWindowSize());
        FlowControl.Outbound outerFlowControl = connection.createStreamFlowControl(1, 1024, 16384).outbound();
        FlowControl.Outbound innerFlowControl = connection.createStreamFlowControl(3, 1024, 16384).outbound();
        innerFlowControl.resetStreamWindowSize(0);
        List<String> events = new ArrayList<>();
        DataWriter dataWriter = mock(DataWriter.class);
        ObservedWriter writer = new ObservedWriter(dataWriter);
        DataWriteObserver innerObserver = new DataWriteObserver() {
            @Override
            public void stalled() {
                events.add("inner stalled");
                innerFlowControl.incrementStreamWindowSize(1);
            }

            @Override
            public void stallEnded(boolean completed) {
                events.add("inner ended " + completed);
            }
        };
        DataWriteObserver outerObserver = new DataWriteObserver() {
            @Override
            public void stalled() {
                events.add("outer stalled");
                connection.incrementOutboundConnectionWindowSize(2);
                writer.writeObserved(dataFrame(3, 1), innerFlowControl, innerObserver);
            }

            @Override
            public void stallEnded(boolean completed) {
                events.add("outer ended " + completed);
            }
        };

        writer.writeObserved(dataFrame(1, 1), outerFlowControl, outerObserver);

        assertThat(events, contains("outer stalled", "inner stalled", "inner ended true", "outer ended true"));
        assertThat(connection.outbound().getRemainingWindowSize(), is(0));
        ArgumentCaptor<BufferData> frames = ArgumentCaptor.forClass(BufferData.class);
        verify(dataWriter, times(2)).writeNow(frames.capture());
        assertThat(Http2FrameHeader.create(frames.getAllValues().get(0)).streamId(), is(3));
        assertThat(Http2FrameHeader.create(frames.getAllValues().get(1)).streamId(), is(1));
    }

    @Test
    void nestedWriteCannotSpendCreditSelectedForOuterPartialWrite() throws InterruptedException {
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((streamId, update) -> { })
                .blockTimeout(Duration.ofSeconds(5))
                .build();
        connection.outbound().decrementWindowSize(connection.outbound().getRemainingWindowSize() - 1);
        CountDownLatch waiting = new CountDownLatch(1);
        FlowControl.Outbound outerFlowControl = new FlowControlImpl.Outbound(ConnectionFlowControl.Type.SERVER, 1, connection) {
            @Override
            void blockTillUpdate(long waitStartedNanos) {
                waiting.countDown();
                super.blockTillUpdate(waitStartedNanos);
            }
        };
        FlowControl.Outbound innerFlowControl = connection.createStreamFlowControl(3, 1024, 16384).outbound();
        List<Http2FrameHeader> writtenHeaders = new ArrayList<>();
        List<byte[]> writtenBodies = new ArrayList<>();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData data = invocation.getArgument(0);
            writtenHeaders.add(Http2FrameHeader.create(data));
            writtenBodies.add(data.readBytes());
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        ObservedWriter writer = new ObservedWriter(dataWriter);
        DataWriteObserver innerObserver = mock(DataWriteObserver.class);
        DataWriteObserver outerObserver = new DataWriteObserver() {
            @Override
            public void stalled() {
                writer.writeObserved(dataFrame(3, 1), innerFlowControl, innerObserver);
            }

            @Override
            public void stallEnded(boolean completed) {
                assertThat(completed, is(true));
            }
        };
        Http2FrameHeader outerHeader = Http2FrameHeader.create(2,
                                                              Http2FrameTypes.DATA,
                                                              Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                                              1);
        Http2FrameData outerFrame = new Http2FrameData(outerHeader, BufferData.create(new byte[] {1, 2}));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread writerThread = Thread.ofVirtual().start(() -> {
            try {
                writer.writeObserved(outerFrame, outerFlowControl, outerObserver);
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        try {
            assertThat(waiting.await(2, TimeUnit.SECONDS), is(true));
            assertThat(connection.outbound().getRemainingWindowSize(), is(0));
            connection.incrementOutboundConnectionWindowSize(2);
            writerThread.join(2000);
            assertThat(writerThread.isAlive(), is(false));
            assertThat(failure.get(), is(nullValue()));
            assertThat(connection.outbound().getRemainingWindowSize(), is(0));
            assertThat(writtenHeaders, hasSize(2));
            assertThat(writtenHeaders.get(0).streamId(), is(3));
            assertThat(writtenHeaders.get(1).streamId(), is(1));
            assertThat(writtenHeaders.get(1).flags(Http2FrameTypes.DATA).endOfStream(), is(true));
            assertThat(writtenBodies.get(1), is(new byte[] {1, 2}));
        } finally {
            writerThread.interrupt();
            writerThread.join(2000);
        }
    }

    @Test
    void zeroTimeoutDoesNotAffectFollowingCreditedWrite() {
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((streamId, update) -> { })
                .blockTimeout(Duration.ZERO)
                .build();
        connection.resetInitialWindowSize(1);
        FlowControl.Outbound flowControl = connection.createStreamFlowControl(1, 1024, 16384).outbound();
        DataWriter dataWriter = mock(DataWriter.class);
        ObservedWriter writer = new ObservedWriter(dataWriter);
        DataWriteObserver observer = mock(DataWriteObserver.class);

        Http2Exception exception = assertThrows(Http2Exception.class,
                                                () -> writer.writeObserved(dataFrame(1, 2), flowControl, observer));

        assertThat(exception.code(), is(Http2ErrorCode.FLOW_CONTROL));
        assertThat(exception.getCause(), instanceOf(TimeoutException.class));
        verifyNoMoreInteractions(dataWriter, observer);
        flowControl.incrementStreamWindowSize(1);
        writer.writeObserved(dataFrame(1, 1), flowControl, observer);

        verifyNoMoreInteractions(observer);
        ArgumentCaptor<BufferData> frames = ArgumentCaptor.forClass(BufferData.class);
        verify(dataWriter).writeNow(frames.capture());
        assertThat(Http2FrameHeader.create(frames.getValue()).length(), is(1));
    }

    @Test
    void failingStallObserverDoesNotReceiveCompletionCallback() {
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((streamId, update) -> { })
                .blockTimeout(Duration.ofSeconds(5))
                .build();
        connection.resetInitialWindowSize(1);
        FlowControl.Outbound flowControl = connection.createStreamFlowControl(1, 1024, 16384).outbound();
        DataWriter dataWriter = mock(DataWriter.class);
        ObservedWriter writer = new ObservedWriter(dataWriter);
        DataWriteObserver observer = mock(DataWriteObserver.class);
        IllegalStateException failure = new IllegalStateException("Observer failed");
        doThrow(failure).when(observer).stalled();

        IllegalStateException exception = assertThrows(IllegalStateException.class,
                                                       () -> writer.writeObserved(dataFrame(1, 2), flowControl, observer));

        assertThat(exception, sameInstance(failure));
        verify(observer).stalled();
        verifyNoMoreInteractions(observer, dataWriter);
    }

    @Test
    void failedStalledWriteNotifiesObserver() {
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((streamId, update) -> { })
                .blockTimeout(Duration.ofSeconds(5))
                .build();
        connection.resetInitialWindowSize(1);
        FlowControl.Outbound flowControl = connection.createStreamFlowControl(1, 1024, 16384).outbound();
        DataWriter dataWriter = mock(DataWriter.class);
        ObservedWriter writer = new ObservedWriter(dataWriter);
        DataWriteObserver observer = mock(DataWriteObserver.class);
        IllegalStateException failure = new IllegalStateException("Write failed");
        doThrow(failure).when(dataWriter).writeNow(any(BufferData.class));

        IllegalStateException exception = assertThrows(IllegalStateException.class,
                                                       () -> writer.writeObserved(dataFrame(1, 2), flowControl, observer));

        assertThat(exception, sameInstance(failure));
        InOrder order = inOrder(observer, dataWriter);
        order.verify(observer).stalled();
        order.verify(dataWriter).writeNow(any(BufferData.class));
        order.verify(dataWriter).close();
        order.verify(observer).stallEnded(false);
        order.verifyNoMoreInteractions();
    }

    private static Http2FrameData dataFrame(int streamId, int length) {
        Http2FrameHeader header = Http2FrameHeader.create(length,
                                                        Http2FrameTypes.DATA,
                                                        Http2Flag.DataFlags.create(0),
                                                        streamId);
        return new Http2FrameData(header, BufferData.create(new byte[length]));
    }

    private static final class ObservedWriter extends Http2ConnectionWriter {
        private ObservedWriter(DataWriter dataWriter) {
            super(mock(SocketContext.class), dataWriter, List.of());
        }

        void writeObserved(Http2FrameData frame, FlowControl.Outbound flowControl, DataWriteObserver observer) {
            writeData(frame, flowControl, observer);
        }
    }
}
