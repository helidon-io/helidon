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

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.SocketContext;
import io.helidon.common.socket.SocketWriterException;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class Http2DataPublicationTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void peerReplenishmentDuringDataPublicationPreservesCredit(boolean batched) {
        ConnectionFlowControl connection = ConnectionFlowControl.clientBuilder((ignored1, ignored2) -> { }).build();
        FlowControl.Outbound flowControl = connection.createStreamFlowControl(1,
                                                                               WindowSize.DEFAULT_WIN_SIZE,
                                                                               WindowSize.DEFAULT_MAX_FRAME_SIZE)
                .outbound();
        connection.incrementOutboundConnectionWindowSize(WindowSize.MAX_WIN_SIZE - WindowSize.DEFAULT_WIN_SIZE);
        flowControl.incrementStreamWindowSize(WindowSize.MAX_WIN_SIZE - WindowSize.DEFAULT_WIN_SIZE);
        DataWriter dataWriter = mock(DataWriter.class);
        AtomicInteger receivedDataFrames = new AtomicInteger();
        doAnswer(invocation -> {
            BufferData received = ((BufferData) invocation.getArgument(0)).copy();
            while (received.available() > 0) {
                Http2FrameHeader header = Http2FrameHeader.create(received);
                received.read(new byte[header.length()]);
                if (header.type() == Http2FrameType.DATA) {
                    // A peer can replenish received DATA before the sender's writeNow call returns.
                    receivedDataFrames.incrementAndGet();
                    long connectionCredit = connection.incrementOutboundConnectionWindowSize(header.length());
                    long streamCredit = flowControl.incrementStreamWindowSize(header.length());
                    assertThat(connectionCredit, is((long) WindowSize.MAX_WIN_SIZE));
                    assertThat(streamCredit, is((long) WindowSize.MAX_WIN_SIZE));
                }
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        Http2FrameData frame = terminalDataFrame(new byte[] {1, 2});

        if (batched) {
            writer.writeHeaders(headers(), 1, Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS), frame, flowControl);
        } else {
            writer.writeData(frame, flowControl);
        }

        assertThat(receivedDataFrames.get(), is(1));
        assertThat(connection.outbound().getRemainingWindowSize(), is(WindowSize.MAX_WIN_SIZE));
        assertThat(flowControl.getRemainingWindowSize(), is(WindowSize.MAX_WIN_SIZE));
        verify(dataWriter, times(0)).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void partialDataWriteFailureRetainsReservedCreditAndTerminatesWriter(boolean batched) {
        ConnectionFlowControl connection = ConnectionFlowControl.clientBuilder((ignored3, ignored4) -> { }).build();
        FlowControl.Outbound flowControl = connection.createStreamFlowControl(1,
                                                                               WindowSize.DEFAULT_WIN_SIZE,
                                                                               WindowSize.DEFAULT_MAX_FRAME_SIZE)
                .outbound();
        connection.incrementOutboundConnectionWindowSize(WindowSize.MAX_WIN_SIZE - WindowSize.DEFAULT_WIN_SIZE);
        flowControl.incrementStreamWindowSize(WindowSize.MAX_WIN_SIZE - WindowSize.DEFAULT_WIN_SIZE);
        DataWriter dataWriter = mock(DataWriter.class);
        SocketWriterException writeFailure = new SocketWriterException();
        doAnswer(invocation -> {
            BufferData received = ((BufferData) invocation.getArgument(0)).copy();
            while (received.available() > 0) {
                Http2FrameHeader header = Http2FrameHeader.create(received);
                if (header.type() == Http2FrameType.DATA) {
                    assertThat(header.length(), is(2));
                    received.read();
                    // The peer has received and replenished one byte before the transport fails.
                    connection.incrementOutboundConnectionWindowSize(1);
                    flowControl.incrementStreamWindowSize(1);
                    throw writeFailure;
                }
                received.read(new byte[header.length()]);
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        AtomicBoolean completed = new AtomicBoolean();
        Http2FrameData frame = terminalDataFrame(new byte[] {1, 2});

        SocketWriterException failure = assertThrows(SocketWriterException.class, () -> {
            if (batched) {
                writer.writeHeaders(headers(), 1, Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS), frame,
                                    flowControl);
            } else {
                writer.writeData(frame, flowControl);
            }
            completed.set(true);
        });

        assertThat(failure, is(writeFailure));
        assertThat(completed.get(), is(false));
        assertThat(connection.outbound().getRemainingWindowSize(), is(WindowSize.MAX_WIN_SIZE - 1));
        assertThat(flowControl.getRemainingWindowSize(), is(WindowSize.MAX_WIN_SIZE - 1));
        IllegalStateException terminal = assertThrows(IllegalStateException.class,
                                                       () -> writer.writeHeaders(headers(), 3,
                                                                                 Http2Flag.HeaderFlags.create(
                                                                                         Http2Flag.END_OF_HEADERS),
                                                                                 flowControl));
        assertThat(terminal.getCause(), is(writeFailure));
        verify(dataWriter).close();
        verify(dataWriter, times(batched ? 2 : 1)).writeNow(any(BufferData.class));
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void failedDataWriteClosesTransportOutsideOutermostWriterLock(boolean batched, boolean reentrant)
            throws InterruptedException {
        DataWriter dataWriter = mock(DataWriter.class);
        SocketWriterException writeFailure = new SocketWriterException();
        doAnswer(invocation -> {
            BufferData bytes = ((BufferData) invocation.getArgument(0)).copy();
            while (bytes.available() > 0) {
                Http2FrameHeader header = Http2FrameHeader.create(bytes);
                if (header.type() == Http2FrameType.DATA) {
                    throw writeFailure;
                }
                bytes.read(new byte[header.length()]);
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        AtomicReference<Thread> competitorThread = new AtomicReference<>();
        AtomicReference<Throwable> competitorFailure = new AtomicReference<>();
        AtomicBoolean competitorCompletedDuringClose = new AtomicBoolean();
        CountDownLatch competitorCompleted = new CountDownLatch(1);
        doAnswer(ignored5 -> {
            Thread competitor = Thread.ofVirtual().unstarted(() -> {
                try {
                    writer.tryWrite(dataFrame(3, 1), () -> { });
                } catch (Throwable failure) {
                    competitorFailure.set(failure);
                } finally {
                    competitorCompleted.countDown();
                }
            });
            competitorThread.set(competitor);
            competitor.start();
            competitorCompletedDuringClose.set(competitorCompleted.await(10, TimeUnit.SECONDS));
            return null;
        }).when(dataWriter).close();
        AtomicBoolean completed = new AtomicBoolean();
        Http2FrameData frame = terminalDataFrame(new byte[] {1});
        Runnable failedWrite = () -> {
            if (batched) {
                writer.writeHeaders(headers(), 1, Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS), frame,
                                    flowControl());
            } else {
                writer.writeData(frame, flowControl());
            }
            completed.set(true);
        };

        try {
            SocketWriterException failure = assertThrows(SocketWriterException.class, () -> {
                if (reentrant) {
                    writer.tryWrite(dataFrame(1, 1), failedWrite);
                } else {
                    failedWrite.run();
                }
            });

            assertThat(failure, is(writeFailure));
            assertThat(competitorCompletedDuringClose.get(), is(true));
            assertThat(competitorFailure.get(), instanceOf(IllegalStateException.class));
            assertThat(competitorFailure.get().getCause(), is(writeFailure));
            assertThat(completed.get(), is(false));
            verify(dataWriter, times(batched ? 2 : 1)).writeNow(any(BufferData.class));
            verify(dataWriter).close();
        } finally {
            Thread competitor = competitorThread.get();
            if (competitor != null) {
                competitor.interrupt();
                competitor.join(TimeUnit.SECONDS.toMillis(10));
                assertThat(competitor.isAlive(), is(false));
            }
        }
    }

    private static Http2FrameData terminalDataFrame(byte[] bytes) {
        return new Http2FrameData(Http2FrameHeader.create(bytes.length,
                                                          Http2FrameTypes.DATA,
                                                          Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                                          1),
                                   BufferData.create(bytes));
    }

    private static Http2FrameData dataFrame(int streamId, int length) {
        return new Http2FrameData(Http2FrameHeader.create(length,
                                                          Http2FrameTypes.DATA,
                                                          Http2Flag.DataFlags.create(0),
                                                          streamId),
                                   BufferData.create(new byte[length]));
    }

    private static Http2Headers headers() {
        return Http2Headers.create(WritableHeaders.create()).status(Status.OK_200);
    }

    private static FlowControl.Outbound flowControl() {
        return FlowControl.Outbound.NOOP;
    }
}
