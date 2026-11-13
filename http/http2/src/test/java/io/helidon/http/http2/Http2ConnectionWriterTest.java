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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.SocketContext;
import io.helidon.common.socket.SocketWriterException;
import io.helidon.http.HeaderName;
import io.helidon.http.HeaderNames;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.arrayWithSize;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class Http2ConnectionWriterTest {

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

        HeaderName headerName = HeaderNames.create("x-custom");
        WritableHeaders<?> httpHeaders = WritableHeaders.create();
        httpHeaders.set(headerName, "custom-value");
        Http2Headers headers = Http2Headers.create(httpHeaders)
                .method(Method.GET)
                .scheme("https")
                .path("/")
                .authority("www.example.com");

        clearInvocations(dataWriter);
        writer.writeHeaders(headers,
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
        Http2Headers decoded = decodeHeaderBlock(BufferData.create(firstHeaderBlockBytes), peerTable, 5);
        assertThat(decoded.httpHeaders().get(headerName).get(), is("custom-value"));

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
        doAnswer(_ -> {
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

    @Test
    void batchedHeadersWritePendingHeaderTableSizesOnce() throws InterruptedException {
        RecordingDataWriter dataWriter = new RecordingDataWriter();
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        writer.updateHeaderTableSize(0);
        writer.updateHeaderTableSize(2048);
        writer.write(settingsAckFrame());
        dataWriter.writes.clear();
        byte[] payload = "payload".getBytes(StandardCharsets.UTF_8);

        int written = writer.writeHeaders(requestHeaders(),
                                          1,
                                          Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                          terminalDataFrame(payload),
                                          flowControl());

        assertThat(dataWriter.writes.size(), is(1));
        assertThat(written, is(dataWriter.writes.getFirst().length));
        List<CapturedFrame> frames = parseFrames(dataWriter.writes.getFirst());
        assertThat(frames.stream().map(frame -> frame.header().type()).toList(),
                   is(List.of(Http2FrameType.HEADERS, Http2FrameType.DATA)));
        BufferData headerBlock = BufferData.create(frames.getFirst().data());
        int minimumUpdate = headerBlock.read();
        assertThat(minimumUpdate & 0b11100000, is(0b00100000));
        assertThat(headerBlock.readHpackInt(minimumUpdate, 5), is(0));
        int finalUpdate = headerBlock.read();
        assertThat(finalUpdate & 0b11100000, is(0b00100000));
        assertThat(headerBlock.readHpackInt(finalUpdate, 5), is(2048));
        Http2Headers.DynamicTable peerTable =
                Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
        Http2Headers decoded = decodeHeaderBlock(BufferData.create(frames.getFirst().data()), peerTable, 1);
        assertThat(decoded.authority(), is("www.example.com"));
        assertThat(frames.getLast().data(), is(payload));
        assertThat(frames.getLast().header().flags(Http2FrameTypes.DATA).endOfStream(), is(true));

        dataWriter.writes.clear();
        writer.writeHeaders(requestHeaders(),
                            3,
                            Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                            FlowControl.Outbound.NOOP);

        assertThat(dataWriter.writes.size(), is(1));
        BufferData secondHeaderBlock = BufferData.create(parseFrames(dataWriter.writes.getFirst()).getFirst().data());
        assertThat(secondHeaderBlock.get(0) & 0xff, is(0x82));
        assertThat(decodeHeaderBlock(secondHeaderBlock, peerTable, 3).authority(), is("www.example.com"));
    }

    @Test
    void headerTableSizeDoesNotGrowBeyondLocalDefault() throws InterruptedException {
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());

        writer.updateHeaderTableSize(8192);
        writer.write(settingsAckFrame());

        clearInvocations(dataWriter);
        writer.writeHeaders(requestHeaders(),
                            1,
                            Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                            FlowControl.Outbound.NOOP);

        BufferData headerBlock = capturedHeaderBlock(dataWriter);
        assertThat(headerBlock.read(), is(0x82));
    }

    @Test
    void closesWriterWhenSynchronousWindowUpdateWriteFails() {
        SocketWriterException writeFailure = new SocketWriterException();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(_ -> {
            throw writeFailure;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        Http2WindowUpdate windowUpdate = new Http2WindowUpdate(1);

        SocketWriterException thrown = assertThrows(SocketWriterException.class,
                                                     () -> writer.write(windowUpdate.toFrameData(null,
                                                                                                1,
                                                                                                Http2Flag.NoFlags.create())));

        assertThat(thrown, is(writeFailure));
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

        assertThat(assertThrows(UncheckedIOException.class,
                                () -> {
                                    if (frameType == Http2FrameType.RST_STREAM) {
                                        writer.writeResetGuarded(frame, guardCalls::incrementAndGet);
                                    } else {
                                        writer.tryWrite(frame, guardCalls::incrementAndGet);
                                    }
                                }),
                   sameInstance(writeFailure));
        assertThat(publishedBytes.get(), is(Http2FrameHeader.LENGTH));
        assertThat(assertThrows(IllegalStateException.class,
                                () -> writer.write(Http2Ping.create().toFrameData())).getCause(),
                   sameInstance(writeFailure));
        assertThat(assertThrows(IllegalStateException.class,
                                () -> writer.tryWrite(Http2Ping.create().toFrameData(),
                                                      guardCalls::incrementAndGet)).getCause(),
                   sameInstance(writeFailure));
        Http2FrameData reset = new Http2RstStream(Http2ErrorCode.CANCEL)
                .toFrameData(Http2Settings.create(), 1, Http2Flag.NoFlags.create());
        assertThat(assertThrows(IllegalStateException.class,
                                () -> writer.writeResetGuarded(reset, guardCalls::incrementAndGet)).getCause(),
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
        assertThat(assertThrows(IllegalStateException.class, () -> {
            if (reset) {
                writer.writeResetGuarded(frame, beforeWrite);
            } else {
                writer.tryWrite(frame, beforeWrite);
            }
        }), sameInstance(guardFailure));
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
    void ordinaryFramePublicationFailureRemainsTerminal() {
        DataWriter dataWriter = mock(DataWriter.class);
        SocketWriterException writeFailure = new SocketWriterException();
        doAnswer(_ -> {
            throw writeFailure;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());

        assertThat(assertThrows(SocketWriterException.class,
                                () -> writer.write(Http2Ping.create().toFrameData())), sameInstance(writeFailure));
        assertThat(assertThrows(IllegalStateException.class,
                                () -> writer.write(Http2Ping.create().toFrameData())).getCause(), sameInstance(writeFailure));
        verify(dataWriter).writeNow(any(BufferData.class));
        verify(dataWriter).close();
    }

    @ParameterizedTest
    @EnumSource(InvalidResetInput.class)
    void invalidResetIsRejectedBeforeWaitingForWriter(InvalidResetInput invalidInput) throws InterruptedException {
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        Http2FrameData validReset = new Http2RstStream(Http2ErrorCode.CANCEL)
                .toFrameData(Http2Settings.create(), 1, Http2Flag.NoFlags.create());
        Http2FrameData frame = switch (invalidInput) {
        case NULL_FRAME -> null;
        case NULL_HEADER -> new Http2FrameData(null, validReset.data());
        case NULL_DATA -> new Http2FrameData(validReset.header(), null);
        case NULL_CALLBACK -> validReset;
        case DATA_FRAME -> dataFrame(1, Integer.BYTES);
        case PING_FRAME -> Http2Ping.create().toFrameData();
        case ZERO_STREAM_ID, NEGATIVE_STREAM_ID -> new Http2FrameData(
                Http2FrameHeader.create(Integer.BYTES, Http2FrameTypes.RST_STREAM, Http2Flag.NoFlags.create(),
                                       invalidInput == InvalidResetInput.ZERO_STREAM_ID ? 0 : -1),
                validReset.data());
        case SHORT_HEADER, LONG_HEADER -> new Http2FrameData(
                Http2FrameHeader.create(invalidInput == InvalidResetInput.SHORT_HEADER ? 3 : 5,
                                       Http2FrameTypes.RST_STREAM, Http2Flag.NoFlags.create(), 1),
                validReset.data());
        case SHORT_PAYLOAD, LONG_PAYLOAD -> {
            int payloadLength = invalidInput == InvalidResetInput.SHORT_PAYLOAD ? 3 : 5;
            yield new Http2FrameData(validReset.header(), BufferData.create(new byte[payloadLength]));
        }
        };
        Class<? extends Throwable> expectedFailure = switch (invalidInput) {
        case NULL_FRAME, NULL_HEADER, NULL_DATA, NULL_CALLBACK -> NullPointerException.class;
        default -> IllegalArgumentException.class;
        };
        CountDownLatch writeEntered = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        CountDownLatch rejected = new CountDownLatch(1);
        AtomicInteger guardCalls = new AtomicInteger();
        AtomicReference<Throwable> writeFailure = new AtomicReference<>();
        AtomicReference<Throwable> resetFailure = new AtomicReference<>();
        Runnable beforeWrite = invalidInput == InvalidResetInput.NULL_CALLBACK ? null : guardCalls::incrementAndGet;
        doAnswer(invocation -> {
            BufferData bytes = ((BufferData) invocation.getArgument(0)).copy();
            if (Http2FrameHeader.create(bytes).type() == Http2FrameType.DATA) {
                writeEntered.countDown();
                assertThat(releaseWrite.await(10, TimeUnit.SECONDS), is(true));
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Thread dataWriterThread = Thread.ofVirtual().start(() -> {
            try {
                writer.write(dataFrame(3, 1));
            } catch (Throwable failure) {
                writeFailure.set(failure);
            }
        });
        Thread resetWriter = Thread.ofVirtual().unstarted(() -> {
            try {
                writer.writeResetGuarded(frame, beforeWrite);
            } catch (Throwable failure) {
                resetFailure.set(failure);
            } finally {
                rejected.countDown();
            }
        });
        try {
            assertThat(writeEntered.await(10, TimeUnit.SECONDS), is(true));
            resetWriter.start();
            assertThat("invalid reset must be rejected while serialization is still held",
                       rejected.await(5, TimeUnit.SECONDS), is(true));
            assertThat(releaseWrite.getCount(), is(1L));
            assertThat(dataWriterThread.isAlive(), is(true));
            assertThat(resetFailure.get(), instanceOf(expectedFailure));
            assertThat(guardCalls.get(), is(0));
            verify(dataWriter, times(1)).writeNow(any(BufferData.class));
            verify(dataWriter, never()).close();
        } finally {
            releaseWrite.countDown();
            if (resetWriter.getState() != Thread.State.NEW) {
                resetWriter.interrupt();
                assertThat(resetWriter.join(Duration.ofSeconds(5)), is(true));
            }
            assertThat(dataWriterThread.join(Duration.ofSeconds(5)), is(true));
        }
        assertThat(writeFailure.get(), is(nullValue()));
        writer.writeResetGuarded(validReset, guardCalls::incrementAndGet);
        writer.write(Http2Ping.create().toFrameData());
        assertThat(guardCalls.get(), is(1));
        verify(dataWriter, times(3)).writeNow(any(BufferData.class));
        verify(dataWriter, never()).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resetAfterWriteFailureClosesOutsideOutermostWriterLock(boolean reentrant) throws InterruptedException {
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        Http2FrameData reset = new Http2RstStream(Http2ErrorCode.CANCEL)
                .toFrameData(Http2Settings.create(), 1, Http2Flag.NoFlags.create());
        IllegalStateException callbackFailure = new IllegalStateException("Reset publication callback failed");
        AtomicInteger publishedResets = new AtomicInteger();
        AtomicInteger closeCalls = new AtomicInteger();
        AtomicReference<Thread> competitorThread = new AtomicReference<>();
        AtomicReference<Throwable> competitorFailure = new AtomicReference<>();
        CountDownLatch competitorCompleted = new CountDownLatch(1);
        AtomicBoolean competitorCompletedDuringClose = new AtomicBoolean();
        doAnswer(invocation -> {
            BufferData bytes = ((BufferData) invocation.getArgument(0)).copy();
            assertThat(Http2FrameHeader.create(bytes).type(), is(Http2FrameType.RST_STREAM));
            publishedResets.incrementAndGet();
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        doAnswer(_ -> {
            closeCalls.incrementAndGet();
            Thread competitor = Thread.ofVirtual().unstarted(() -> {
                try {
                    writer.tryWrite(Http2Ping.create().toFrameData(), () -> { });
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
        Runnable resetWrite = () -> writer.writeReset(reset, () -> {
            assertThat(publishedResets.get(), is(1));
            assertThat(closeCalls.get(), is(0));
            throw callbackFailure;
        });
        try {
            assertThat(assertThrows(IllegalStateException.class, () -> {
                if (reentrant) {
                    writer.tryWrite(Http2Ping.create().toFrameData(), resetWrite);
                } else {
                    resetWrite.run();
                }
            }), sameInstance(callbackFailure));
            assertThat(competitorCompletedDuringClose.get(), is(true));
            assertThat(competitorFailure.get(), instanceOf(IllegalStateException.class));
            assertThat(competitorFailure.get().getCause(), sameInstance(callbackFailure));
            assertThat(closeCalls.get(), is(1));
            verify(dataWriter).writeNow(any(BufferData.class));
            verify(dataWriter).close();
        } finally {
            Thread competitor = competitorThread.get();
            if (competitor != null) {
                competitor.interrupt();
                assertThat(competitor.join(Duration.ofSeconds(5)), is(true));
            }
        }
    }

    @Test
    void guardedResetChecksCancellationAfterWaitingForWriter() throws InterruptedException {
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        CountDownLatch writeEntered = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        AtomicInteger guardCalls = new AtomicInteger();
        AtomicReference<Throwable> writeFailure = new AtomicReference<>();
        AtomicReference<Throwable> resetFailure = new AtomicReference<>();
        doAnswer(invocation -> {
            BufferData bytes = ((BufferData) invocation.getArgument(0)).copy();
            if (Http2FrameHeader.create(bytes).type() == Http2FrameType.DATA) {
                writeEntered.countDown();
                assertThat(releaseWrite.await(10, TimeUnit.SECONDS), is(true));
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));

        Thread dataWriterThread = Thread.ofVirtual().start(() -> {
            try {
                writer.write(dataFrame(3, 1));
            } catch (Throwable failure) {
                writeFailure.set(failure);
            }
        });
        Http2FrameData reset = new Http2RstStream(Http2ErrorCode.CANCEL)
                .toFrameData(Http2Settings.create(), 1, Http2Flag.NoFlags.create());
        Thread resetWriter = Thread.ofVirtual().unstarted(() -> {
            try {
                writer.writeResetGuarded(reset, () -> {
                    guardCalls.incrementAndGet();
                    throw new IllegalStateException("Reset cancelled before publication");
                });
            } catch (Throwable failure) {
                resetFailure.set(failure);
            }
        });
        try {
            assertThat(writeEntered.await(10, TimeUnit.SECONDS), is(true));
            resetWriter.start();
            awaitGuardedWriter(resetWriter);
            assertThat(guardCalls.get(), is(0));
            releaseWrite.countDown();
            assertThat(resetWriter.join(Duration.ofSeconds(10)), is(true));
            assertThat(writeFailure.get(), is(nullValue()));
            assertThat(resetFailure.get(), instanceOf(IllegalStateException.class));
            assertThat(guardCalls.get(), is(1));
            verify(dataWriter, times(1)).writeNow(any(BufferData.class));
            writer.write(Http2Ping.create().toFrameData());
            verify(dataWriter, times(2)).writeNow(any(BufferData.class));
        } finally {
            releaseWrite.countDown();
            resetWriter.join(Duration.ofSeconds(10));
            assertThat(dataWriterThread.join(Duration.ofSeconds(10)), is(true));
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void guardedWaitInterruptionLeavesWriterUsable(boolean virtualThread) throws InterruptedException {
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        CountDownLatch writeEntered = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        AtomicReference<Throwable> writeFailure = new AtomicReference<>();
        AtomicReference<Throwable> resetFailure = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicInteger guardCalls = new AtomicInteger();
        doAnswer(invocation -> {
            BufferData bytes = ((BufferData) invocation.getArgument(0)).copy();
            if (Http2FrameHeader.create(bytes).type() == Http2FrameType.DATA) {
                writeEntered.countDown();
                assertThat(releaseWrite.await(10, TimeUnit.SECONDS), is(true));
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Thread dataWriterThread = Thread.ofVirtual().start(() -> {
            try {
                writer.write(dataFrame(3, 1));
            } catch (Throwable failure) {
                writeFailure.set(failure);
            }
        });
        Http2FrameData reset = new Http2RstStream(Http2ErrorCode.CANCEL)
                .toFrameData(Http2Settings.create(), 1, Http2Flag.NoFlags.create());
        Thread.Builder threads = virtualThread ? Thread.ofVirtual() : Thread.ofPlatform();
        Thread resetWriter = threads.unstarted(() -> {
            try {
                writer.writeResetGuarded(reset, guardCalls::incrementAndGet);
            } catch (Throwable failure) {
                resetFailure.set(failure);
                interrupted.set(Thread.currentThread().isInterrupted());
            }
        });
        try {
            assertThat(writeEntered.await(10, TimeUnit.SECONDS), is(true));
            resetWriter.start();
            awaitGuardedWriter(resetWriter);
            resetWriter.interrupt();
            assertThat(resetWriter.join(Duration.ofSeconds(5)), is(true));
            assertThat(releaseWrite.getCount(), is(1L));
            assertThat(dataWriterThread.isAlive(), is(true));
            assertThat(resetFailure.get(), instanceOf(IllegalStateException.class));
            assertThat(resetFailure.get().getCause(), instanceOf(InterruptedException.class));
            assertThat(interrupted.get(), is(true));
            assertThat(guardCalls.get(), is(0));
            verify(dataWriter, never()).close();

            releaseWrite.countDown();
            assertThat(dataWriterThread.join(Duration.ofSeconds(5)), is(true));
            assertThat(writeFailure.get(), is(nullValue()));
            writer.writeResetGuarded(reset, guardCalls::incrementAndGet);
            writer.write(Http2Ping.create().toFrameData());
            assertThat(guardCalls.get(), is(1));
            verify(dataWriter, times(3)).writeNow(any(BufferData.class));
            verify(dataWriter, never()).close();
        } finally {
            releaseWrite.countDown();
            resetWriter.interrupt();
            dataWriterThread.interrupt();
            resetWriter.join(Duration.ofSeconds(5));
            dataWriterThread.join(Duration.ofSeconds(5));
        }
    }

    @Test
    void tryWriteTransportFailureTerminatesWriter() {
        DataWriter dataWriter = mock(DataWriter.class);
        SocketWriterException writeFailure = new SocketWriterException();
        doAnswer(invocation -> {
            BufferData bytes = invocation.getArgument(0);
            bytes.read();
            throw writeFailure;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());

        SocketWriterException failure = assertThrows(SocketWriterException.class,
                                                      () -> writer.tryWrite(dataFrame(1, 1), () -> { }));
        assertThat(failure, sameInstance(writeFailure));
        AtomicBoolean beforeWriteCalled = new AtomicBoolean();
        IllegalStateException terminal = assertThrows(IllegalStateException.class,
                                                       () -> writer.tryWrite(dataFrame(3, 1),
                                                                             () -> beforeWriteCalled.set(true)));
        assertThat(terminal.getCause(), sameInstance(writeFailure));
        assertThat(beforeWriteCalled.get(), is(false));
        IllegalStateException ordinaryWrite = assertThrows(IllegalStateException.class,
                                                            () -> writer.write(dataFrame(5, 1)));
        assertThat(ordinaryWrite.getCause(), sameInstance(writeFailure));
        verify(dataWriter).writeNow(any(BufferData.class));
        verify(dataWriter).close();
        verifyNoMoreInteractions(dataWriter);
    }

    @Test
    void tryWriteCallbackFailureLeavesWriterUsable() {
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        IllegalStateException callbackFailure = new IllegalStateException("before publication");

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                                                       () -> writer.tryWrite(dataFrame(1, 1), () -> {
                                                           throw callbackFailure;
                                                       }));
        assertThat(failure, sameInstance(callbackFailure));
        verify(dataWriter, never()).writeNow(any(BufferData.class));
        verify(dataWriter, never()).close();

        assertThat(writer.tryWrite(dataFrame(3, 1), () -> { }), is(true));
        verify(dataWriter).writeNow(any(BufferData.class));
        verify(dataWriter, never()).close();
        verifyNoMoreInteractions(dataWriter);
    }

    @Test
    void tryWriteWritesFrameWhenWriterIsAvailable() {
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        Http2GoAway goAway = new Http2GoAway(0, Http2ErrorCode.PROTOCOL, "");
        AtomicBoolean beforeWriteCalled = new AtomicBoolean();

        assertThat(writer.tryWrite(goAway.toFrameData(Http2Settings.create(), 0, Http2Flag.NoFlags.create()),
                                   () -> beforeWriteCalled.set(true)),
                   is(true));
        assertThat(beforeWriteCalled.get(), is(true));

        ArgumentCaptor<BufferData> frameCaptor = ArgumentCaptor.forClass(BufferData.class);
        verify(dataWriter).writeNow(frameCaptor.capture());
        BufferData frameData = frameCaptor.getValue().copy();
        Http2FrameHeader frameHeader = Http2FrameHeader.create(frameData);
        assertThat(frameHeader.type(), is(Http2FrameType.GO_AWAY));
        assertThat(frameHeader.streamId(), is(0));
        assertThat(Http2GoAway.create(frameData).errorCode(), is(Http2ErrorCode.PROTOCOL));
    }

    @Test
    void tryWriteDoesNotWaitForActiveWriter() throws InterruptedException {
        CountDownLatch dataWriteStarted = new CountDownLatch(1);
        CountDownLatch releaseDataWrite = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(_ -> {
            dataWriteStarted.countDown();
            releaseDataWrite.await();
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        Thread dataWriterThread = Thread.ofVirtual().start(() -> {
            try {
                writer.write(dataFrame(1, 1024));
            } catch (Throwable t) {
                failure.set(t);
            }
        });

        assertThat("DATA write must start", dataWriteStarted.await(1, TimeUnit.SECONDS), is(true));
        AtomicBoolean beforeWriteCalled = new AtomicBoolean();
        AtomicReference<Boolean> tryWriteResult = new AtomicReference<>();
        Thread tryWriteThread = Thread.ofVirtual().start(() -> {
            Http2GoAway goAway = new Http2GoAway(0, Http2ErrorCode.PROTOCOL, "");
            tryWriteResult.set(writer.tryWrite(goAway.toFrameData(Http2Settings.create(),
                                                                 0,
                                                                 Http2Flag.NoFlags.create()),
                                                     () -> beforeWriteCalled.set(true)));
        });
        try {
            tryWriteThread.join(TimeUnit.SECONDS.toMillis(1));
            assertThat("GOAWAY attempt must terminate", tryWriteThread.isAlive(), is(false));
            assertThat(tryWriteResult.get(), is(false));
            assertThat(beforeWriteCalled.get(), is(false));
            verify(dataWriter).writeNow(any(BufferData.class));
        } finally {
            releaseDataWrite.countDown();
        }

        dataWriterThread.join(TimeUnit.SECONDS.toMillis(2));
        tryWriteThread.join(TimeUnit.SECONDS.toMillis(2));
        assertThat("DATA writer must terminate", dataWriterThread.isAlive(), is(false));
        assertThat("GOAWAY writer must terminate", tryWriteThread.isAlive(), is(false));
        assertThat(failure.get(), is(nullValue()));
    }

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

    @Test
    void closesWriterWhenPendingWindowUpdateFailsBeforeReset() throws InterruptedException {
        AtomicInteger writes = new AtomicInteger();
        AtomicReference<Throwable> dataFailure = new AtomicReference<>();
        AtomicReference<Throwable> resetFailure = new AtomicReference<>();
        CountDownLatch dataWriteStarted = new CountDownLatch(1);
        CountDownLatch releaseDataWrite = new CountDownLatch(1);
        CountDownLatch resetWriteStarted = new CountDownLatch(1);
        SocketWriterException writeFailure = new SocketWriterException();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(_ -> {
            if (writes.incrementAndGet() == 1) {
                dataWriteStarted.countDown();
                releaseDataWrite.await();
                return null;
            }
            throw writeFailure;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        Thread dataWriterThread = Thread.ofVirtual().start(() -> {
            try {
                writer.write(dataFrame(1, 1024));
            } catch (Throwable t) {
                dataFailure.set(t);
            }
        });

        assertThat("DATA write must start", dataWriteStarted.await(1, TimeUnit.SECONDS), is(true));
        Http2RstStream reset = new Http2RstStream(Http2ErrorCode.CANCEL);
        Thread resetWriterThread = Thread.ofVirtual().start(() -> {
            resetWriteStarted.countDown();
            try {
                writer.write(reset.toFrameData(null, 1, Http2Flag.NoFlags.create()));
            } catch (Throwable t) {
                resetFailure.set(t);
            }
        });

        try {
            assertThat("reset write must start", resetWriteStarted.await(1, TimeUnit.SECONDS), is(true));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (resetWriterThread.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertThat("reset writer must wait for the DATA write",
                       resetWriterThread.getState(),
                       is(Thread.State.WAITING));
            Http2WindowUpdate windowUpdate = new Http2WindowUpdate(1);
            writer.write(windowUpdate.toFrameData(null, 1, Http2Flag.NoFlags.create()));
        } finally {
            releaseDataWrite.countDown();
        }

        dataWriterThread.join(TimeUnit.SECONDS.toMillis(2));
        resetWriterThread.join(TimeUnit.SECONDS.toMillis(2));
        assertThat("DATA writer must terminate", dataWriterThread.isAlive(), is(false));
        assertThat("reset writer must terminate", resetWriterThread.isAlive(), is(false));
        assertThat(dataFailure.get(), is(nullValue()));
        assertThat(resetFailure.get(), is(writeFailure));
        assertThat(writes.get(), is(2));
        verify(dataWriter).close();
    }

    @Test
    void writesPendingWindowUpdatesBeforeResetWhileDataWriteBlocked() throws InterruptedException {
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger windowIncrement = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch dataWriteStarted = new CountDownLatch(1);
        CountDownLatch releaseDataWrite = new CountDownLatch(1);
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(_ -> {
            if (writes.incrementAndGet() == 1) {
                dataWriteStarted.countDown();
                releaseDataWrite.await();
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        List<Http2FrameType> frameTypes = new ArrayList<>();
        AtomicReference<Http2FrameType> frameType = new AtomicReference<>();
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
                frameTypes.add(header.type());
                frameType.set(header.type());
            }

            @Override
            public void frame(SocketContext ctx, int streamId, BufferData data) {
                if (frameType.get() == Http2FrameType.WINDOW_UPDATE) {
                    windowIncrement.set(data.copy().readInt32() & Integer.MAX_VALUE);
                }
            }
        };
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of(listener));
        Thread dataWriterThread = Thread.ofVirtual().start(() -> {
            try {
                writer.write(dataFrame(1, 1024));
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        });

        assertThat("DATA write must start", dataWriteStarted.await(1, TimeUnit.SECONDS), is(true));
        for (int i = 0; i < 2; i++) {
            Http2WindowUpdate windowUpdate = new Http2WindowUpdate(1);
            writer.write(windowUpdate.toFrameData(null, 1, Http2Flag.NoFlags.create()));
        }
        Http2RstStream reset = new Http2RstStream(Http2ErrorCode.CANCEL);
        Thread resetWriterThread = Thread.ofVirtual().start(() -> {
            try {
                writer.write(reset.toFrameData(null, 1, Http2Flag.NoFlags.create()));
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        });

        try {
            releaseDataWrite.countDown();
            dataWriterThread.join(TimeUnit.SECONDS.toMillis(2));
            resetWriterThread.join(TimeUnit.SECONDS.toMillis(2));
        } finally {
            releaseDataWrite.countDown();
        }

        assertThat("DATA writer must terminate", dataWriterThread.isAlive(), is(false));
        assertThat("reset writer must terminate", resetWriterThread.isAlive(), is(false));
        assertThat(writes.get(), is(3));
        assertThat(frameTypes, is(List.of(Http2FrameType.DATA,
                                          Http2FrameType.WINDOW_UPDATE,
                                          Http2FrameType.RST_STREAM)));
        assertThat(windowIncrement.get(), is(2));
        assertThat(failure.get(), is(nullValue()));
    }

    @Test
    void doesNotWriteWindowUpdateAfterReset() {
        AtomicReference<Http2ConnectionWriter> writerRef = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<Http2FrameType> frameTypes = new ArrayList<>();
        List<Integer> windowUpdateStreamIds = new ArrayList<>();
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
                frameTypes.add(header.type());
                if (header.type() == Http2FrameType.WINDOW_UPDATE) {
                    windowUpdateStreamIds.add(streamId);
                }
                if (header.type() == Http2FrameType.RST_STREAM) {
                    Thread lateWindowUpdateWriter = Thread.ofVirtual().start(() -> {
                        try {
                            Http2WindowUpdate windowUpdate = new Http2WindowUpdate(1);
                            writerRef.get().write(windowUpdate.toFrameData(null,
                                                                          streamId,
                                                                          Http2Flag.NoFlags.create()));
                        } catch (Throwable t) {
                            failure.compareAndSet(null, t);
                        }
                    });
                    try {
                        lateWindowUpdateWriter.join(TimeUnit.SECONDS.toMillis(2));
                        if (lateWindowUpdateWriter.isAlive()) {
                            failure.compareAndSet(null, new AssertionError("WINDOW_UPDATE writer did not terminate"));
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Interrupted", e);
                    }
                }
            }
        };
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of(listener));
        writerRef.set(writer);

        Http2RstStream reset = new Http2RstStream(Http2ErrorCode.CANCEL);
        writer.write(reset.toFrameData(null, 1, Http2Flag.NoFlags.create()));
        Http2WindowUpdate windowUpdate = new Http2WindowUpdate(1);
        writer.write(windowUpdate.toFrameData(null, 0, Http2Flag.NoFlags.create()));
        writer.write(Http2Ping.create().toFrameData());

        assertThat(frameTypes, is(List.of(Http2FrameType.RST_STREAM,
                                          Http2FrameType.WINDOW_UPDATE,
                                          Http2FrameType.PING)));
        assertThat(windowUpdateStreamIds, is(List.of(0)));
        assertThat(failure.get(), is(nullValue()));
        verify(dataWriter, times(3)).writeNow(any(BufferData.class));
    }

    @Test
    void coalescesWindowUpdateBacklogWhileWriterIsBlocked() throws InterruptedException {
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger windowIncrement = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch dataWriteStarted = new CountDownLatch(1);
        CountDownLatch releaseDataWrite = new CountDownLatch(1);
        CountDownLatch windowUpdateWritten = new CountDownLatch(1);
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(_ -> {
            int write = writes.incrementAndGet();
            if (write == 1) {
                dataWriteStarted.countDown();
                releaseDataWrite.await();
            } else {
                windowUpdateWritten.countDown();
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        AtomicReference<Http2FrameType> frameType = new AtomicReference<>();
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
                frameType.set(header.type());
            }

            @Override
            public void frame(SocketContext ctx, int streamId, BufferData data) {
                if (frameType.get() == Http2FrameType.WINDOW_UPDATE) {
                    windowIncrement.set(data.copy().readInt32() & Integer.MAX_VALUE);
                }
            }
        };
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of(listener));
        Thread dataWriterThread = Thread.ofVirtual().start(() -> {
            try {
                writer.write(dataFrame(1, 1024));
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        });

        assertThat("DATA write must start", dataWriteStarted.await(1, TimeUnit.SECONDS), is(true));
        try {
            for (int i = 0; i < 5000; i++) {
                Http2WindowUpdate windowUpdate = new Http2WindowUpdate(1);
                writer.write(windowUpdate.toFrameData(null, 1, Http2Flag.NoFlags.create()));
            }
        } finally {
            releaseDataWrite.countDown();
        }

        dataWriterThread.join(TimeUnit.SECONDS.toMillis(2));
        assertThat("DATA writer must terminate", dataWriterThread.isAlive(), is(false));
        assertThat("WINDOW_UPDATE must be written", windowUpdateWritten.await(2, TimeUnit.SECONDS), is(true));
        assertThat(writes.get(), is(2));
        assertThat(windowIncrement.get(), is(5000));
        assertThat(failure.get(), is(nullValue()));
    }

    @Test
    void concurrentWritersDoNotReuseConnectionWindowCredit() throws InterruptedException {
        ConnectionFlowControl connection = ConnectionFlowControl.clientBuilder((_, _) -> { })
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
        doAnswer(_ -> {
            connectionWindow.blockTillUpdate();
            return null;
        }).when(connection).blockTillOutboundUpdate(anyLong(), any(FlowControlImpl.Outbound.class));
        doAnswer(_ -> {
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
        doAnswer(_ -> {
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
        var builder = server ? ConnectionFlowControl.serverBuilder((_, _) -> { })
                : ConnectionFlowControl.clientBuilder((_, _) -> { });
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
        var builder = server ? ConnectionFlowControl.serverBuilder((_, _) -> { })
                : ConnectionFlowControl.clientBuilder((_, _) -> { });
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
        var builder = server ? ConnectionFlowControl.serverBuilder((_, _) -> { })
                : ConnectionFlowControl.clientBuilder((_, _) -> { });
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
        var builder = server ? ConnectionFlowControl.serverBuilder((_, _) -> { })
                : ConnectionFlowControl.clientBuilder((_, _) -> { });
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
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((_, _) -> { })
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
        ConnectionFlowControl serverConnection = ConnectionFlowControl.serverBuilder((_, _) -> { })
                .blockTimeout(timeout)
                .build();
        serverConnection.resetInitialWindowSize(1);
        FlowControl.Outbound serverFlowControl = serverConnection
                .createStreamFlowControl(1, WindowSize.DEFAULT_WIN_SIZE, WindowSize.DEFAULT_MAX_FRAME_SIZE)
                .outbound();
        Http2FrameData[] fragments = serverFlowControl.cut(dataFrame(1, 2));
        assertThat(fragments, arrayWithSize(2));
        serverFlowControl.decrementWindowSize(fragments[0].header().length());

        ConnectionFlowControl clientConnection = ConnectionFlowControl.clientBuilder((_, _) -> { })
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void peerReplenishmentDuringDataPublicationPreservesCredit(boolean batched) {
        ConnectionFlowControl connection = ConnectionFlowControl.clientBuilder((_, _) -> { }).build();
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
        ConnectionFlowControl connection = ConnectionFlowControl.clientBuilder((_, _) -> { }).build();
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
                                    flowControl, () -> completed.set(true));
            } else {
                writer.writeData(frame, flowControl, () -> completed.set(true));
            }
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
        verify(dataWriter).writeNow(any(BufferData.class));
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void failedDataWriteClosesTransportOutsideOutermostWriterLock(boolean batched, boolean reentrant)
            throws InterruptedException {
        DataWriter dataWriter = mock(DataWriter.class);
        SocketWriterException writeFailure = new SocketWriterException();
        doAnswer(_ -> {
            throw writeFailure;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        AtomicReference<Thread> competitorThread = new AtomicReference<>();
        AtomicReference<Throwable> competitorFailure = new AtomicReference<>();
        AtomicBoolean competitorCompletedDuringClose = new AtomicBoolean();
        CountDownLatch competitorCompleted = new CountDownLatch(1);
        doAnswer(_ -> {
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
                                    flowControl(), () -> completed.set(true));
            } else {
                writer.writeData(frame, flowControl(), () -> completed.set(true));
            }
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
            verify(dataWriter).writeNow(any(BufferData.class));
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

    @Test
    void endStreamCallbackRunsAfterHeadersAreWritten() {
        DataWriter dataWriter = mock(DataWriter.class);
        AtomicBoolean callbackCalled = new AtomicBoolean();
        AtomicBoolean writeReturned = new AtomicBoolean();
        doAnswer(invocation -> {
            assertThat(callbackCalled.get(), is(false));
            writeReturned.set(true);
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));

        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());

        int written = writer.writeHeaders(headers(),
                                          1,
                                          Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                          flowControl(),
                                          () -> {
                                              assertThat(writeReturned.get(), is(true));
                                              callbackCalled.set(true);
                                          });

        assertThat(callbackCalled.get(), is(true));
        assertThat(written, greaterThan(Http2FrameHeader.LENGTH));
        verify(dataWriter).writeNow(any(BufferData.class));
    }

    @Test
    void endStreamCallbackRunsAfterHeadersAndDataAreWritten() {
        DataWriter dataWriter = mock(DataWriter.class);
        AtomicBoolean callbackCalled = new AtomicBoolean();
        AtomicBoolean flowControlDebited = new AtomicBoolean();
        AtomicInteger writes = new AtomicInteger();
        doAnswer(invocation -> {
            assertThat(callbackCalled.get(), is(false));
            writes.incrementAndGet();
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        byte[] data = "payload".getBytes(StandardCharsets.UTF_8);
        FlowControl.Outbound flowControl = flowControl();
        doAnswer(invocation -> {
            assertThat(callbackCalled.get(), is(false));
            flowControlDebited.set(true);
            return null;
        }).when(flowControl).decrementWindowSize(data.length);

        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(data.length,
                                                                          Http2FrameTypes.DATA,
                                                                          Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                                                          1),
                                                  BufferData.create(data));

        int written = writer.writeHeaders(headers(),
                                          1,
                                          Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                          frame,
                                          flowControl,
                                          () -> {
                                              assertThat(writes.get(), is(1));
                                              assertThat(flowControlDebited.get(), is(true));
                                              callbackCalled.set(true);
                                          });

        assertThat(callbackCalled.get(), is(true));
        assertThat(written, greaterThan(data.length + Http2FrameHeader.LENGTH));
        verify(dataWriter).writeNow(any(BufferData.class));
        verify(flowControl).cut(frame);
        verify(flowControl).decrementWindowSize(data.length);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2, 4})
    void bufferedDataPreservesReadOnlyRangeAcrossFlowControlWindows(int initialWindow) {
        byte[] bytes = {90, 91, 1, 2, 3, 4, 92, 93};
        BufferData source = BufferData.createReadOnly(bytes, 1, 5);
        source.skip(1);
        Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(4,
                                                                          Http2FrameTypes.DATA,
                                                                          Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                                                          1),
                                                  source);
        AtomicInteger remainingWindow = new AtomicInteger(initialWindow);
        FlowControl.Outbound flowControl = flowControl();
        when(flowControl.cut(any(Http2FrameData.class)))
                .thenAnswer(invocation -> ((Http2FrameData) invocation.getArgument(0)).cut(remainingWindow.get()));
        doAnswer(invocation -> {
            int decrement = invocation.getArgument(0);
            remainingWindow.addAndGet(-decrement);
            return null;
        }).when(flowControl).decrementWindowSize(anyInt());
        doAnswer(_ -> {
            remainingWindow.set(4 - initialWindow);
            return null;
        }).when(flowControl).blockTillUpdate();

        List<byte[]> observedData = new ArrayList<>();
        Http2FrameListener listener = new Http2FrameListener() {
            private boolean dataFrame;

            @Override
            public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
                dataFrame = header.type() == Http2FrameType.DATA;
            }

            @Override
            public void frame(SocketContext ctx, int streamId, BufferData data) {
                if (dataFrame) {
                    byte[] observed = data.readBytes();
                    data.rewind();
                    assertThat("binary diagnostics must describe the listener's exact DATA range",
                               data.debugDataBinary(), is(BufferData.create(observed).debugDataBinary()));
                    BufferData expected = BufferData.create(observed);
                    data.skip(1);
                    expected.skip(1);
                    assertThat("hex diagnostics must include every unread DATA byte",
                               data.debugDataHex(false), is(expected.debugDataHex(false)));
                    data.rewind();
                    assertThat("rewinding the listener view must retain its exact range", data.readBytes(), is(observed));
                    data.rewind();
                    observedData.add(observed);
                }
            }
        };
        RecordingDataWriter dataWriter = new RecordingDataWriter();
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of(listener));
        AtomicInteger completions = new AtomicInteger();

        int written = writer.writeHeaders(headers(),
                                          1,
                                          Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                          frame,
                                          flowControl,
                                          () -> {
                                              assertThat("source must be consumed before completion", source.available(), is(0));
                                              assertThat("flow-control debit must precede completion", remainingWindow.get(), is(0));
                                              assertThat("transport must complete before callback", dataWriter.writes.isEmpty(), is(false));
                                              completions.incrementAndGet();
                                          });

        byte[] wire = combineWrites(dataWriter.writes);
        List<CapturedFrame> frames = parseFrames(wire);
        List<CapturedFrame> dataFrames = frames.stream()
                .filter(it -> it.header().type() == Http2FrameType.DATA)
                .toList();
        assertThat("only the selected response range reaches the transport",
                   combineWrites(dataFrames.stream().map(CapturedFrame::data).toList()),
                   is(new byte[] {1, 2, 3, 4}));
        assertThat("listeners must see the same response range", combineWrites(observedData), is(new byte[] {1, 2, 3, 4}));
        assertThat("END_STREAM belongs only to the final DATA frame",
                   dataFrames.stream().filter(it -> it.header().flags(Http2FrameTypes.DATA).endOfStream()).count(),
                   is(1L));
        assertThat(dataFrames.getLast().header().flags(Http2FrameTypes.DATA).endOfStream(), is(true));
        assertThat(written, is(wire.length));
        assertThat(completions.get(), is(1));
        verify(flowControl, times(initialWindow == 4 ? 0 : 1)).blockTillUpdate();
    }

    @Test
    void mutableDataRemainsIsolatedDuringSynchronousWrite() {
        byte[] bytes = {90, 1, 2, 3, 4, 91};
        BufferData source = BufferData.create(bytes, 1, 4);
        Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(4,
                                                                          Http2FrameTypes.DATA,
                                                                          Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                                                          1),
                                                  source);
        DataWriter dataWriter = mock(DataWriter.class);
        AtomicReference<byte[]> wire = new AtomicReference<>();
        doAnswer(invocation -> {
            assertThat("mutable source must be consumed before transport write", source.available(), is(0));
            bytes[1] = 99;
            wire.set(((BufferData) invocation.getArgument(0)).readBytes());
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());

        int written = writer.writeData(frame, flowControl(), () -> { });

        List<CapturedFrame> frames = parseFrames(wire.get());
        assertThat(frames.size(), is(1));
        assertThat("mutable caller storage must remain isolated from the transport", frames.getFirst().data(),
                   is(new byte[] {1, 2, 3, 4}));
        assertThat(written, is(wire.get().length));
    }

    @Test
    void sequentialBufferedResponsesPreservePayloadsAndHeaderSnapshots() {
        List<BufferData> observedHeaders = new ArrayList<>();
        List<byte[]> headerSnapshots = new ArrayList<>();
        Http2FrameListener listener = new Http2FrameListener() {
            private boolean headersFrame;

            @Override
            public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
                headersFrame = header.type() == Http2FrameType.HEADERS;
            }

            @Override
            public void frame(SocketContext ctx, int streamId, BufferData data) {
                if (headersFrame) {
                    observedHeaders.add(data);
                    headerSnapshots.add(data.readBytes());
                    data.rewind();
                }
            }
        };
        RecordingDataWriter dataWriter = new RecordingDataWriter();
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of(listener));
        byte[] bytes = {90, 1, 2, 3, 91};

        for (int streamId : List.of(1, 3)) {
            bytes[1] = (byte) streamId;
            BufferData source = BufferData.createReadOnly(bytes, 1, 3);
            Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(3,
                                                                              Http2FrameTypes.DATA,
                                                                              Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                                                              streamId),
                                                      source);
            WritableHeaders<?> responseHeaders = WritableHeaders.create();
            responseHeaders.set(HeaderNames.SERVER, "response-" + streamId);
            writer.writeHeaders(Http2Headers.create(responseHeaders).status(Status.OK_200),
                                streamId,
                                Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                frame,
                                flowControl());
            assertThat("each response must consume its own source", source.available(), is(0));
        }
        bytes[1] = 99;

        assertThat(dataWriter.writes.size(), is(2));
        for (int i = 0; i < dataWriter.writes.size(); i++) {
            List<CapturedFrame> frames = parseFrames(dataWriter.writes.get(i));
            assertThat(frames.size(), is(2));
            assertThat(frames.getLast().header().streamId(), is(2 * i + 1));
            assertThat("later source reuse must not affect a completed response", frames.getLast().data(),
                       is(new byte[] {(byte) (2 * i + 1), 2, 3}));
            assertThat("reusing the encoder buffer must not change a previous header snapshot",
                       observedHeaders.get(i).rewind().readBytes(), is(headerSnapshots.get(i)));
        }
    }

    @Test
    void endStreamCallbackRunsOnceOutsideWriterLock() {
        AtomicInteger callbackCalls = new AtomicInteger();
        AtomicReference<Throwable> competitorFailure = new AtomicReference<>();
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class),
                                                                  mock(DataWriter.class),
                                                                  List.of());
        Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(1,
                                                                          Http2FrameTypes.DATA,
                                                                          Http2Flag.DataFlags.create(
                                                                                  Http2Flag.END_OF_STREAM),
                                                                          1),
                                                  BufferData.create(new byte[] {1}));

        writer.writeHeaders(headers(),
                            1,
                            Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                            frame,
                            flowControl(),
                            () -> {
                                callbackCalls.incrementAndGet();
                                Thread competitor = Thread.ofVirtual().start(() -> {
                                    try {
                                        writer.write(dataFrame(3, 1));
                                    } catch (Throwable t) {
                                        competitorFailure.set(t);
                                    }
                                });
                                try {
                                    competitor.join(TimeUnit.SECONDS.toMillis(1));
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new AssertionError("Interrupted while waiting for competing writer", e);
                                }
                                assertThat("callback must not retain the writer lock", competitor.isAlive(), is(false));
                            });

        assertThat(callbackCalls.get(), is(1));
        assertThat(competitorFailure.get(), is(nullValue()));
    }

    @Test
    void smallHeadersAndDataAreWrittenWithoutInterleaving() throws InterruptedException {
        CountDownLatch headerWriteStarted = new CountDownLatch(1);
        CountDownLatch releaseHeaderWrite = new CountDownLatch(1);
        AtomicInteger writes = new AtomicInteger();
        AtomicReference<Throwable> responseFailure = new AtomicReference<>();
        AtomicReference<Throwable> competitorFailure = new AtomicReference<>();
        List<Integer> streamIds = new ArrayList<>();
        List<Http2FrameType> frameTypes = new ArrayList<>();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(_ -> {
            if (writes.incrementAndGet() == 1) {
                headerWriteStarted.countDown();
                releaseHeaderWrite.await();
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
                streamIds.add(streamId);
                frameTypes.add(header.type());
            }
        };
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of(listener));
        Http2FrameData responseData = new Http2FrameData(Http2FrameHeader.create(1,
                                                                                 Http2FrameTypes.DATA,
                                                                                 Http2Flag.DataFlags.create(
                                                                                         Http2Flag.END_OF_STREAM),
                                                                                 1),
                                                         BufferData.create(new byte[] {1}));
        Thread responseWriter = Thread.ofVirtual().start(() -> {
            try {
                writer.writeHeaders(headers(),
                                    1,
                                    Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                    responseData,
                                    FlowControl.Outbound.NOOP);
            } catch (Throwable t) {
                responseFailure.set(t);
            }
        });

        assertThat("header write must start", headerWriteStarted.await(1, TimeUnit.SECONDS), is(true));
        Thread competitor = Thread.ofVirtual().start(() -> {
            try {
                writer.write(dataFrame(3, 1));
            } catch (Throwable t) {
                competitorFailure.set(t);
            }
        });

        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (competitor.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertThat("competitor must wait for the writer lock", competitor.getState(), is(Thread.State.WAITING));
        } finally {
            releaseHeaderWrite.countDown();
        }

        responseWriter.join(TimeUnit.SECONDS.toMillis(2));
        competitor.join(TimeUnit.SECONDS.toMillis(2));
        assertThat("response writer must terminate", responseWriter.isAlive(), is(false));
        assertThat("competitor must terminate", competitor.isAlive(), is(false));
        assertThat(responseFailure.get(), is(nullValue()));
        assertThat(competitorFailure.get(), is(nullValue()));
        assertThat(streamIds, is(List.of(1, 1, 3)));
        assertThat(frameTypes, is(List.of(Http2FrameType.HEADERS, Http2FrameType.DATA, Http2FrameType.DATA)));
    }

    @Test
    void windowUpdateArrivingDuringBatchIsWrittenAfterBatch() throws InterruptedException {
        CountDownLatch headerWriteStarted = new CountDownLatch(1);
        CountDownLatch releaseHeaderWrite = new CountDownLatch(1);
        CountDownLatch windowUpdateWritten = new CountDownLatch(1);
        AtomicInteger writes = new AtomicInteger();
        AtomicReference<Throwable> responseFailure = new AtomicReference<>();
        List<Http2FrameType> frameTypes = new ArrayList<>();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(_ -> {
            if (writes.incrementAndGet() == 1) {
                headerWriteStarted.countDown();
                releaseHeaderWrite.await();
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
                frameTypes.add(header.type());
                if (header.type() == Http2FrameType.WINDOW_UPDATE) {
                    windowUpdateWritten.countDown();
                }
            }
        };
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of(listener));
        Http2FrameData responseData = new Http2FrameData(Http2FrameHeader.create(1,
                                                                                 Http2FrameTypes.DATA,
                                                                                 Http2Flag.DataFlags.create(
                                                                                         Http2Flag.END_OF_STREAM),
                                                                                 1),
                                                         BufferData.create(new byte[] {1}));
        Thread responseWriter = Thread.ofVirtual().start(() -> {
            try {
                writer.writeHeaders(headers(),
                                    1,
                                    Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                    responseData,
                                    FlowControl.Outbound.NOOP);
            } catch (Throwable t) {
                responseFailure.set(t);
            }
        });

        try {
            assertThat("header write must start", headerWriteStarted.await(1, TimeUnit.SECONDS), is(true));
            writer.write(new Http2WindowUpdate(1).toFrameData(null, 1, Http2Flag.NoFlags.create()));
        } finally {
            releaseHeaderWrite.countDown();
        }

        responseWriter.join(TimeUnit.SECONDS.toMillis(2));
        assertThat("response writer must terminate", responseWriter.isAlive(), is(false));
        assertThat("WINDOW_UPDATE must be written", windowUpdateWritten.await(2, TimeUnit.SECONDS), is(true));
        assertThat(responseFailure.get(), is(nullValue()));
        assertThat(frameTypes, is(List.of(Http2FrameType.HEADERS,
                                          Http2FrameType.DATA,
                                          Http2FrameType.WINDOW_UPDATE)));
    }

    @Test
    void scheduledWindowUpdateSeparatesHeaderBlockFromData() throws InterruptedException {
        CountDownLatch blockerWriteStarted = new CountDownLatch(1);
        CountDownLatch releaseBlockerWrite = new CountDownLatch(1);
        AtomicInteger writes = new AtomicInteger();
        AtomicReference<Throwable> blockerFailure = new AtomicReference<>();
        AtomicReference<Throwable> responseFailure = new AtomicReference<>();
        List<Http2FrameType> frameTypes = new ArrayList<>();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(_ -> {
            if (writes.incrementAndGet() == 1) {
                blockerWriteStarted.countDown();
                releaseBlockerWrite.await();
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
                frameTypes.add(header.type());
            }
        };
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class),
                                                                  dataWriter,
                                                                  List.of(listener));
        Thread blocker = Thread.ofVirtual().start(() -> {
            try {
                writer.write(dataFrame(3, 1));
            } catch (Throwable t) {
                blockerFailure.set(t);
            }
        });

        assertThat("blocker write must start", blockerWriteStarted.await(1, TimeUnit.SECONDS), is(true));
        WritableHeaders<?> writableHeaders = WritableHeaders.create();
        writableHeaders.add(HeaderNames.create("x-large-header"),
                            "abcdefghijklmnopqrstuvwxyz0123456789".repeat(16));
        Http2Headers headers = Http2Headers.create(writableHeaders)
                .status(Status.OK_200);
        FlowControl.Outbound flowControl = flowControl();
        when(flowControl.maxFrameSize()).thenReturn(32);
        Http2FrameData responseData = new Http2FrameData(Http2FrameHeader.create(1,
                                                                                 Http2FrameTypes.DATA,
                                                                                 Http2Flag.DataFlags.create(
                                                                                         Http2Flag.END_OF_STREAM),
                                                                                 1),
                                                         BufferData.create(new byte[] {1}));
        Thread response = Thread.ofVirtual().start(() -> {
            try {
                writer.writeHeaders(headers,
                                    1,
                                    Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                    responseData,
                                    flowControl);
            } catch (Throwable t) {
                responseFailure.set(t);
            }
        });

        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (response.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertThat("response writer must wait for the writer lock", response.getState(), is(Thread.State.WAITING));
            writer.write(new Http2WindowUpdate(1).toFrameData(null, 1, Http2Flag.NoFlags.create()));
        } finally {
            releaseBlockerWrite.countDown();
        }

        blocker.join(TimeUnit.SECONDS.toMillis(2));
        response.join(TimeUnit.SECONDS.toMillis(2));
        assertThat("blocker writer must terminate", blocker.isAlive(), is(false));
        assertThat("response writer must terminate", response.isAlive(), is(false));
        assertThat(blockerFailure.get(), is(nullValue()));
        assertThat(responseFailure.get(), is(nullValue()));
        assertThat(frameTypes.size() > 4, is(true));
        assertThat(frameTypes.getFirst(), is(Http2FrameType.DATA));
        assertThat(frameTypes.get(1), is(Http2FrameType.HEADERS));
        for (int i = 2; i < frameTypes.size() - 2; i++) {
            assertThat(frameTypes.get(i), is(Http2FrameType.CONTINUATION));
        }
        assertThat(frameTypes.get(frameTypes.size() - 2), is(Http2FrameType.WINDOW_UPDATE));
        assertThat(frameTypes.getLast(), is(Http2FrameType.DATA));
        assertThat("blocker, each header fragment, WINDOW_UPDATE, and DATA must use separate transport writes",
                   writes.get(),
                   is(frameTypes.size()));
    }

    @Test
    void headersAndDataWaitWhenFlowControlWindowIsExhausted() throws InterruptedException {
        RecordingDataWriter dataWriter = new RecordingDataWriter();
        AtomicBoolean callbackCalled = new AtomicBoolean();
        AtomicBoolean creditAvailable = new AtomicBoolean();
        AtomicReference<Integer> bytesWritten = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch waitingForCredit = new CountDownLatch(1);
        CountDownLatch releaseCredit = new CountDownLatch(1);
        byte[] data = "payload".getBytes(StandardCharsets.UTF_8);
        FlowControl.Outbound flowControl = flowControl();
        when(flowControl.cut(any(Http2FrameData.class)))
                .thenAnswer(invocation -> creditAvailable.get()
                        ? new Http2FrameData[] {invocation.getArgument(0)}
                        : new Http2FrameData[0]);
        doAnswer(_ -> {
            waitingForCredit.countDown();
            releaseCredit.await();
            creditAvailable.set(true);
            return null;
        }).when(flowControl).blockTillUpdate();

        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(data.length,
                                                                          Http2FrameTypes.DATA,
                                                                          Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                                                          1),
                                                  BufferData.create(data));
        Thread responseWriter = Thread.ofVirtual().start(() -> {
            try {
                bytesWritten.set(writer.writeHeaders(headers(),
                                                     1,
                                                     Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                                     frame,
                                                     flowControl,
                                                     () -> callbackCalled.set(true)));
            } catch (Throwable t) {
                failure.set(t);
            }
        });

        try {
            assertThat("writer must wait for flow-control credit", waitingForCredit.await(1, TimeUnit.SECONDS), is(true));
            assertThat(callbackCalled.get(), is(false));
            assertThat(dataWriter.writes.size(), is(1));
            List<CapturedFrame> headerFrames = parseFrames(dataWriter.writes.getFirst());
            assertThat(headerFrames.stream().map(captured -> captured.header().type()).toList(),
                       is(List.of(Http2FrameType.HEADERS)));
        } finally {
            releaseCredit.countDown();
        }
        responseWriter.join(TimeUnit.SECONDS.toMillis(2));

        assertThat("response writer must terminate", responseWriter.isAlive(), is(false));
        assertThat(failure.get(), is(nullValue()));
        assertThat(callbackCalled.get(), is(true));
        assertThat(bytesWritten.get(), greaterThan(data.length + Http2FrameHeader.LENGTH));
        assertThat(dataWriter.writes.size(), is(2));
        List<CapturedFrame> finalFrames = parseFrames(dataWriter.writes.getLast());
        assertThat(finalFrames.size(), is(1));
        assertThat(finalFrames.getFirst().header().type(), is(Http2FrameType.DATA));
        assertThat(finalFrames.getFirst().header().flags(Http2FrameTypes.DATA).endOfStream(), is(true));
        assertThat(finalFrames.getFirst().data(), is(data));
        verify(flowControl, times(2)).cut(frame);
        verify(flowControl).blockTillUpdate();
        verify(flowControl).decrementWindowSize(data.length);
    }

    @Test
    void streamCancellationWhileWaitingForConnectionWindowDoesNotTerminateWriter() throws InterruptedException {
        ConnectionFlowControl connection = ConnectionFlowControl.clientBuilder((_, _) -> { })
                .blockTimeout(Duration.ofSeconds(5))
                .build();
        connection.outbound().decrementWindowSize(connection.outbound().getRemainingWindowSize());
        FlowControl.Outbound delegate = connection.createStreamFlowControl(1, 1024, 16384)
                .outbound();
        CountDownLatch waitingForCredit = new CountDownLatch(1);
        FlowControl.Outbound flowControl = mock(FlowControl.Outbound.class, delegatesTo(delegate));
        doAnswer(_ -> {
            waitingForCredit.countDown();
            delegate.blockTillUpdate();
            return null;
        }).when(flowControl).blockTillUpdate();
        DataWriter dataWriter = mock(DataWriter.class);
        AtomicInteger callbackCalls = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        Thread responseWriter = Thread.ofVirtual().start(() -> {
            try {
                writer.writeHeaders(headers(),
                                    1,
                                    Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                    terminalDataFrame(new byte[] {1}),
                                    flowControl,
                                    callbackCalls::incrementAndGet);
            } catch (Throwable t) {
                failure.set(t);
            }
        });

        try {
            assertThat("writer must wait for connection flow-control credit",
                       waitingForCredit.await(1, TimeUnit.SECONDS),
                       is(true));
        } finally {
            flowControl.streamClosed();
        }
        responseWriter.join(TimeUnit.SECONDS.toMillis(2));

        assertThat("response writer must terminate", responseWriter.isAlive(), is(false));
        assertThat(failure.get(), instanceOf(Http2Exception.class));
        assertThat(((Http2Exception) failure.get()).code(), is(Http2ErrorCode.CANCEL));
        assertThat(callbackCalls.get(), is(0));

        int written = writer.writeHeaders(headers(),
                                          3,
                                          Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                          FlowControl.Outbound.NOOP);

        assertThat(written, greaterThan(Http2FrameHeader.LENGTH));
        verify(dataWriter, times(2)).writeNow(any(BufferData.class));
        verify(dataWriter, times(0)).close();
    }

    @ParameterizedTest(name = "server={0}, oversized={1}")
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void cancellationAfterCreditWaitDoesNotTerminateCombinedWriter(boolean server, boolean oversized) {
        var builder = server ? ConnectionFlowControl.serverBuilder((_, _) -> { })
                : ConnectionFlowControl.clientBuilder((_, _) -> { });
        ConnectionFlowControl connection = builder.blockTimeout(Duration.ofSeconds(30)).build();
        int initialConnectionCredit = connection.outbound().getRemainingWindowSize();
        ConnectionFlowControl.Type type = server ? ConnectionFlowControl.Type.SERVER : ConnectionFlowControl.Type.CLIENT;
        FlowControl.Outbound flowControl = new FlowControlImpl.Outbound(type, 1, connection) {
            @Override
            void blockTillUpdate(long waitStartedNanos) {
                incrementStreamWindowSize(1);
                super.blockTillUpdate(waitStartedNanos);
                // Model a reset after credit becomes available but before the writer checks it under its lock.
                streamClosed();
            }
        };
        flowControl.resetStreamWindowSize(1);
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        AtomicInteger callbackCalls = new AtomicInteger();

        Http2Exception thrown = assertThrows(Http2Exception.class,
                                             () -> writer.writeHeaders(headers(),
                                                                       1,
                                                                       Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                                                       terminalDataFrame(new byte[oversized ? 16_385 : 2]),
                                                                       flowControl,
                                                                       callbackCalls::incrementAndGet));

        assertAll(
                () -> assertThat(thrown.code(), is(Http2ErrorCode.CANCEL)),
                () -> assertThat(assertThrows(Http2Exception.class, flowControl::getRemainingWindowSize), sameInstance(thrown)),
                () -> assertThat(callbackCalls.get(), is(0)),
                () -> assertThat(connection.outbound().getRemainingWindowSize(), is(initialConnectionCredit - 1))
        );
        verify(dataWriter, times(0)).close();

        int written = writer.writeHeaders(headers(),
                                          3,
                                          Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                          FlowControl.Outbound.NOOP);

        assertThat(written, greaterThan(Http2FrameHeader.LENGTH));
        verify(dataWriter, times(oversized ? 3 : 2)).writeNow(any(BufferData.class));
    }

    @Test
    void combinedWritePreservesDataWithPartialCredit() {
        AtomicInteger remainingCredit = new AtomicInteger(1);
        AtomicInteger completions = new AtomicInteger();
        RecordingDataWriter dataWriter = new RecordingDataWriter();
        FlowControl.Outbound flowControl = flowControl();
        when(flowControl.cut(any(Http2FrameData.class)))
                .thenAnswer(invocation -> invocation.<Http2FrameData>getArgument(0).cut(remainingCredit.get()));
        doAnswer(invocation -> {
            int decrement = invocation.getArgument(0);
            remainingCredit.addAndGet(-decrement);
            return null;
        }).when(flowControl).decrementWindowSize(anyInt());
        doAnswer(_ -> {
            remainingCredit.set(1);
            return null;
        }).when(flowControl).blockTillUpdate();
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        Http2FrameData frame = terminalDataFrame(new byte[] {1, 2});

        int bytesWritten = writer.writeHeaders(headers(), 1,
                                               Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                               frame, flowControl, completions::incrementAndGet);

        byte[] wire = combineWrites(dataWriter.writes);
        List<CapturedFrame> dataFrames = parseFrames(wire).stream()
                .filter(it -> it.header().type() == Http2FrameType.DATA)
                .toList();
        assertThat(bytesWritten, is(wire.length));
        assertThat(dataFrames.size(), is(2));
        assertThat(dataFrames.getFirst().data(), is(new byte[] {1}));
        assertThat(dataFrames.getFirst().header().flags(Http2FrameTypes.DATA).endOfStream(), is(false));
        assertThat(dataFrames.getLast().data(), is(new byte[] {2}));
        assertThat(dataFrames.getLast().header().flags(Http2FrameTypes.DATA).endOfStream(), is(true));
        assertThat(completions.get(), is(1));
    }

    @Test
    void combinedWriteAccountsForPartialFlowControlWindow() {
        AtomicBoolean callbackCalled = new AtomicBoolean();
        AtomicInteger actualBytes = new AtomicInteger();
        AtomicInteger cuts = new AtomicInteger();
        AtomicInteger debits = new AtomicInteger();
        RecordingDataWriter dataWriter = new RecordingDataWriter();
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
                actualBytes.addAndGet(Http2FrameHeader.LENGTH + header.length());
            }
        };
        FlowControl.Outbound flowControl = flowControl();
        when(flowControl.cut(any(Http2FrameData.class))).thenAnswer(invocation -> {
            Http2FrameData argument = invocation.getArgument(0);
            return cuts.getAndIncrement() == 0
                    ? argument.cut(1)
                    : new Http2FrameData[] {argument};
        });
        doAnswer(invocation -> {
            debits.incrementAndGet();
            return null;
        }).when(flowControl).decrementWindowSize(1);
        byte[] data = new byte[] {1, 2};
        Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(data.length,
                                                                          Http2FrameTypes.DATA,
                                                                          Http2Flag.DataFlags.create(
                                                                                  Http2Flag.END_OF_STREAM),
                                                                          1),
                                                  BufferData.create(data));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class),
                                                                  dataWriter,
                                                                  List.of(listener));

        int written = writer.writeHeaders(headers(),
                                          1,
                                          Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                          frame,
                                          flowControl,
                                          () -> {
                                              assertThat(debits.get(), is(2));
                                              callbackCalled.set(true);
                                          });

        assertThat(written, is(actualBytes.get()));
        assertThat(callbackCalled.get(), is(true));
        assertThat(dataWriter.writes.size(), is(2));
        List<CapturedFrame> firstWrite = parseFrames(dataWriter.writes.getFirst());
        assertThat(firstWrite.getLast().header().type(), is(Http2FrameType.DATA));
        assertThat(firstWrite.getLast().header().length(), is(1));
        assertThat(firstWrite.getLast().header().flags(Http2FrameTypes.DATA).endOfStream(), is(false));
        assertThat(firstWrite.getLast().data(), is(new byte[] {1}));
        List<CapturedFrame> secondWrite = parseFrames(dataWriter.writes.getLast());
        assertThat(secondWrite.size(), is(1));
        assertThat(secondWrite.getFirst().header().type(), is(Http2FrameType.DATA));
        assertThat(secondWrite.getFirst().header().length(), is(1));
        assertThat(secondWrite.getFirst().header().flags(Http2FrameTypes.DATA).endOfStream(), is(true));
        assertThat(secondWrite.getFirst().data(), is(new byte[] {2}));
        verify(flowControl, times(2)).cut(any(Http2FrameData.class));
        verify(flowControl).blockTillUpdate();
        verify(flowControl, times(2)).decrementWindowSize(1);
    }

    @Test
    void combinedWriteReportsEveryDataFrameHeader() {
        AtomicBoolean callbackCalled = new AtomicBoolean();
        AtomicInteger actualBytes = new AtomicInteger();
        DataWriter dataWriter = mock(DataWriter.class);
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
                actualBytes.addAndGet(Http2FrameHeader.LENGTH + header.length());
            }
        };
        FlowControl.Outbound flowControl = flowControl();
        byte[] data = new byte[32768];
        Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(data.length,
                                                                          Http2FrameTypes.DATA,
                                                                          Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                                                          1),
                                                  BufferData.create(data));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of(listener));

        int written = writer.writeHeaders(headers(),
                                          1,
                                          Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                          frame,
                                          flowControl,
                                          () -> callbackCalled.set(true));

        assertThat(written, is(actualBytes.get()));
        assertThat(callbackCalled.get(), is(true));
        verify(dataWriter, times(3)).writeNow(any(BufferData.class));
        verify(flowControl, times(2)).cut(any(Http2FrameData.class));
        verify(flowControl, times(2)).decrementWindowSize(16384);
    }

    @Test
    void largerDataUsesNegotiatedFrameSize() {
        int maxFrameSize = 65535;
        byte[] data = new byte[maxFrameSize];
        List<Integer> dataFrameLengths = new ArrayList<>();
        DataWriter dataWriter = mock(DataWriter.class);
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
                if (header.type() == Http2FrameType.DATA) {
                    dataFrameLengths.add(header.length());
                }
            }
        };
        FlowControl.Outbound flowControl = flowControl();
        when(flowControl.maxFrameSize()).thenReturn(maxFrameSize);
        Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(data.length,
                                                                          Http2FrameTypes.DATA,
                                                                          Http2Flag.DataFlags.create(
                                                                                  Http2Flag.END_OF_STREAM),
                                                                          1),
                                                  BufferData.create(data));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class),
                                                                  dataWriter,
                                                                  List.of(listener));

        writer.writeHeaders(headers(),
                            1,
                            Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                            frame,
                            flowControl);

        assertThat(dataFrameLengths, is(List.of(maxFrameSize)));
        verify(dataWriter, times(2)).writeNow(any(BufferData.class));
        verify(flowControl).cut(any(Http2FrameData.class));
        verify(flowControl).decrementWindowSize(maxFrameSize);
    }

    @Test
    void batchingRespectsEffectiveFrameSizeBoundaries() {
        assertTransportWriteCount(0, 16384, 1);
        assertTransportWriteCount(16384, 16384, 1);
        assertTransportWriteCount(16385, 16384, 3);
        assertTransportWriteCount(33, 32, 3);
    }

    @Test
    void writesSplitHeadersAndDataAsSeparateTransportWrites() {
        int maxFrameSize = 32;
        byte[] data = "payload".getBytes(StandardCharsets.UTF_8);
        AtomicBoolean flowControlDebited = new AtomicBoolean();
        AtomicBoolean callbackCalled = new AtomicBoolean();
        List<Http2FrameType> listenerFrameTypes = new ArrayList<>();
        RecordingDataWriter dataWriter = new RecordingDataWriter();
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
                listenerFrameTypes.add(header.type());
            }
        };
        FlowControl.Outbound flowControl = flowControl();
        when(flowControl.maxFrameSize()).thenReturn(maxFrameSize);
        doAnswer(_ -> {
            flowControlDebited.set(true);
            return null;
        }).when(flowControl).decrementWindowSize(data.length);
        WritableHeaders<?> writableHeaders = WritableHeaders.create();
        writableHeaders.add(HeaderNames.create("x-large-header"),
                            "abcdefghijklmnopqrstuvwxyz0123456789".repeat(16));
        Http2Headers headers = Http2Headers.create(writableHeaders)
                .status(Status.OK_200);
        Http2FrameData dataFrame = new Http2FrameData(Http2FrameHeader.create(data.length,
                                                                               Http2FrameTypes.DATA,
                                                                               Http2Flag.DataFlags.create(
                                                                                       Http2Flag.END_OF_STREAM),
                                                                               1),
                                                       BufferData.create(data));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class),
                                                                  dataWriter,
                                                                  List.of(listener));

        int written = writer.writeHeaders(headers,
                                          1,
                                          Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                          dataFrame,
                                          flowControl,
                                          () -> {
                                              assertThat(flowControlDebited.get(), is(true));
                                              callbackCalled.set(true);
                                          });

        assertThat(callbackCalled.get(), is(true));
        assertThat(dataFrame.data().consumed(), is(true));
        byte[] wireBytes = combineWrites(dataWriter.writes);
        assertThat(written, is(wireBytes.length));
        List<CapturedFrame> frames = parseFrames(wireBytes);
        assertThat("Test setup must force continuation frames", frames.size() > 2, is(true));
        assertThat("Each fragmented header and DATA frame must use its own bounded transport write",
                   dataWriter.writes.size(),
                   is(frames.size()));
        assertThat(frames.getFirst().header().type(), is(Http2FrameType.HEADERS));
        assertThat(frames.getFirst().header().flags(Http2FrameTypes.HEADERS).endOfHeaders(), is(false));
        for (int i = 1; i < frames.size() - 2; i++) {
            CapturedFrame frame = frames.get(i);
            assertThat(frame.header().type(), is(Http2FrameType.CONTINUATION));
            assertThat(frame.header().flags(Http2FrameTypes.CONTINUATION).endOfHeaders(), is(false));
        }
        CapturedFrame finalHeaderFrame = frames.get(frames.size() - 2);
        assertThat(finalHeaderFrame.header().type(), is(Http2FrameType.CONTINUATION));
        assertThat(finalHeaderFrame.header().flags(Http2FrameTypes.CONTINUATION).endOfHeaders(), is(true));
        CapturedFrame finalDataFrame = frames.getLast();
        assertThat(finalDataFrame.header().type(), is(Http2FrameType.DATA));
        assertThat(finalDataFrame.header().flags(Http2FrameTypes.DATA).endOfStream(), is(true));
        assertThat(finalDataFrame.data(), is(data));
        assertThat(listenerFrameTypes,
                   is(frames.stream().map(frame -> frame.header().type()).toList()));
        assertThat(frames.stream().allMatch(frame -> frame.header().length() <= maxFrameSize), is(true));
        verify(flowControl).decrementWindowSize(data.length);
    }

    @Test
    void writesOversizedSingleFrameHeadersBeforeData() {
        int maxFrameSize = 32_768;
        byte[] data = {1};
        RecordingDataWriter dataWriter = new RecordingDataWriter();
        FlowControl.Outbound flowControl = flowControl();
        when(flowControl.maxFrameSize()).thenReturn(maxFrameSize);
        WritableHeaders<?> writableHeaders = WritableHeaders.create();
        writableHeaders.set(HeaderNames.create("x-large-header"), "~".repeat(18_000));
        Http2Headers headers = Http2Headers.create(writableHeaders)
                .status(Status.OK_200);
        Http2FrameData dataFrame = terminalDataFrame(data);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());

        int written = writer.writeHeaders(headers,
                                          1,
                                          Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                          dataFrame,
                                          flowControl);

        byte[] wireBytes = combineWrites(dataWriter.writes);
        List<CapturedFrame> frames = parseFrames(wireBytes);
        assertThat(written, is(wireBytes.length));
        assertThat(dataWriter.writes.size(), is(2));
        assertThat(frames.size(), is(2));
        assertThat(frames.getFirst().header().type(), is(Http2FrameType.HEADERS));
        assertThat(frames.getFirst().header().length(), greaterThan(16_384));
        assertThat(frames.getFirst().header().length(), lessThanOrEqualTo(maxFrameSize));
        assertThat(frames.getFirst().header().flags(Http2FrameTypes.HEADERS).endOfHeaders(), is(true));
        assertThat(frames.getLast().header().type(), is(Http2FrameType.DATA));
        assertThat(frames.getLast().data(), is(data));
        assertThat(dataFrame.data().consumed(), is(true));
        verify(flowControl).decrementWindowSize(data.length);
    }

    @Test
    void headerWriteFailureTerminatesWriter() {
        SocketWriterException writeFailure = new SocketWriterException();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(_ -> {
            throw writeFailure;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());

        SocketWriterException thrown = assertThrows(SocketWriterException.class,
                                                     () -> writer.writeHeaders(headers(),
                                                                               1,
                                                                               Http2Flag.HeaderFlags.create(
                                                                                       Http2Flag.END_OF_HEADERS),
                                                                               flowControl()));
        IllegalStateException terminal = assertThrows(IllegalStateException.class,
                                                       () -> writer.writeHeaders(headers(),
                                                                                 3,
                                                                                 Http2Flag.HeaderFlags.create(
                                                                                         Http2Flag.END_OF_HEADERS),
                                                                                 flowControl()));

        assertThat(thrown, is(writeFailure));
        assertThat(terminal.getCause(), is(writeFailure));
        verify(dataWriter).writeNow(any(BufferData.class));
        verify(dataWriter).close();
    }

    @Test
    void batchedWriteFailureRetainsReservationWithoutCompleting() {
        SocketWriterException writeFailure = new SocketWriterException();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(_ -> {
            throw writeFailure;
        }).when(dataWriter).writeNow(any(BufferData.class));
        AtomicBoolean callbackCalled = new AtomicBoolean();
        FlowControl.Outbound flowControl = flowControl();
        Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(1,
                                                                          Http2FrameTypes.DATA,
                                                                          Http2Flag.DataFlags.create(
                                                                                  Http2Flag.END_OF_STREAM),
                                                                          1),
                                                  BufferData.create(new byte[] {1}));
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());

        SocketWriterException thrown = assertThrows(SocketWriterException.class,
                                                     () -> writer.writeHeaders(headers(),
                                                                               1,
                                                                               Http2Flag.HeaderFlags.create(
                                                                                       Http2Flag.END_OF_HEADERS),
                                                                               frame,
                                                                               flowControl,
                                                                               () -> callbackCalled.set(true)));

        assertThat(thrown, is(writeFailure));
        assertThat(callbackCalled.get(), is(false));
        verify(dataWriter).writeNow(any(BufferData.class));
        verify(dataWriter).close();
        verify(flowControl).decrementWindowSize(1);
    }

    @Test
    void oversizedDataWriteFailureTerminatesWriter() {
        SocketWriterException writeFailure = new SocketWriterException();
        AtomicInteger writes = new AtomicInteger();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(_ -> {
            if (writes.incrementAndGet() == 2) {
                throw writeFailure;
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        FlowControl.Outbound flowControl = flowControl();
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());

        SocketWriterException thrown = assertThrows(SocketWriterException.class,
                                                     () -> writer.writeHeaders(headers(),
                                                                               1,
                                                                               Http2Flag.HeaderFlags.create(
                                                                                       Http2Flag.END_OF_HEADERS),
                                                                               terminalDataFrame(new byte[16_385]),
                                                                               flowControl));
        IllegalStateException terminal = assertThrows(IllegalStateException.class,
                                                       () -> writer.writeHeaders(headers(),
                                                                                 3,
                                                                                 Http2Flag.HeaderFlags.create(
                                                                                         Http2Flag.END_OF_HEADERS),
                                                                                 flowControl));

        assertThat(thrown, is(writeFailure));
        assertThat(terminal.getCause(), is(writeFailure));
        verify(dataWriter, times(2)).writeNow(any(BufferData.class));
        verify(dataWriter).close();
        verify(flowControl).decrementWindowSize(16_384);
    }

    @Test
    void oversizedDataFlowControlCancellationDoesNotTerminateWriter() {
        Http2Exception cancellation = new Http2Exception(Http2ErrorCode.CANCEL,
                                                         "Stream closed while waiting for flow-control credit");
        DataWriter dataWriter = mock(DataWriter.class);
        FlowControl.Outbound flowControl = flowControl();
        when(flowControl.cut(any(Http2FrameData.class))).thenReturn(new Http2FrameData[0]);
        doAnswer(_ -> {
            throw cancellation;
        }).when(flowControl).blockTillUpdate();
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());

        Http2Exception thrown = assertThrows(Http2Exception.class,
                                             () -> writer.writeHeaders(headers(),
                                                                       1,
                                                                       Http2Flag.HeaderFlags.create(
                                                                               Http2Flag.END_OF_HEADERS),
                                                                       terminalDataFrame(new byte[16_385]),
                                                                       flowControl));
        int written = writer.writeHeaders(headers(),
                                          3,
                                          Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                          FlowControl.Outbound.NOOP);

        assertThat(thrown, is(cancellation));
        assertThat(written, greaterThan(Http2FrameHeader.LENGTH));
        verify(dataWriter, times(2)).writeNow(any(BufferData.class));
        verify(dataWriter, times(0)).close();
    }

    @Test
    void preservesBatchedWriteFailureWhenCloseThrowsSameFailure() {
        SocketWriterException writeFailure = new SocketWriterException();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(_ -> {
            throw writeFailure;
        }).when(dataWriter).writeNow(any(BufferData.class));
        doAnswer(_ -> {
            throw writeFailure;
        }).when(dataWriter).close();
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());

        SocketWriterException thrown = assertThrows(SocketWriterException.class,
                                                     () -> writer.writeHeaders(headers(),
                                                                               1,
                                                                               Http2Flag.HeaderFlags.create(
                                                                                       Http2Flag.END_OF_HEADERS),
                                                                               terminalDataFrame(new byte[] {1}),
                                                                               flowControl()));

        assertThat(thrown, is(writeFailure));
        verify(dataWriter).close();
    }

    @Test
    void pendingWindowUpdateFailureClosesBatchedWriterOnce() throws InterruptedException {
        AtomicInteger writes = new AtomicInteger();
        AtomicReference<Http2ConnectionWriter> writerRef = new AtomicReference<>();
        AtomicReference<Throwable> updateFailure = new AtomicReference<>();
        CountDownLatch closeCompleted = new CountDownLatch(1);
        SocketWriterException writeFailure = new SocketWriterException();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(_ -> {
            closeCompleted.countDown();
            return null;
        }).when(dataWriter).close();
        doAnswer(_ -> {
            if (writes.incrementAndGet() == 2) {
                throw writeFailure;
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
                if (header.type() == Http2FrameType.HEADERS) {
                    Thread updateWriter = Thread.ofVirtual().start(() -> {
                        try {
                            Http2WindowUpdate windowUpdate = new Http2WindowUpdate(1);
                            writerRef.get().write(windowUpdate.toFrameData(null,
                                                                          streamId,
                                                                          Http2Flag.NoFlags.create()));
                        } catch (Throwable t) {
                            updateFailure.set(t);
                        }
                    });
                    try {
                        updateWriter.join(TimeUnit.SECONDS.toMillis(2));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Interrupted", e);
                    }
                    assertThat("WINDOW_UPDATE writer must terminate", updateWriter.isAlive(), is(false));
                }
            }
        };
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class),
                                                                  dataWriter,
                                                                  List.of(listener));
        writerRef.set(writer);

        SocketWriterException thrown = assertThrows(SocketWriterException.class,
                                                     () -> writer.writeHeaders(headers(),
                                                                               1,
                                                                               Http2Flag.HeaderFlags.create(
                                                                                       Http2Flag.END_OF_HEADERS),
                                                                               terminalDataFrame(new byte[] {1}),
                                                                               flowControl()));

        assertThat(thrown, is(writeFailure));
        assertThat(updateFailure.get(), is(nullValue()));
        // The asynchronous WINDOW_UPDATE drain can claim cleanup before the throwing caller returns.
        assertThat("writer cleanup must complete", closeCompleted.await(2, TimeUnit.SECONDS), is(true));
        verify(dataWriter, times(2)).writeNow(any(BufferData.class));
        verify(dataWriter, times(1)).close();
    }

    @Test
    void dataListenerFailureClosesBatchedWriter() {
        IllegalStateException listenerFailure = new IllegalStateException("listener failure");
        DataWriter dataWriter = mock(DataWriter.class);
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
                if (header.type() == Http2FrameType.DATA) {
                    throw listenerFailure;
                }
            }
        };
        WritableHeaders<?> writableHeaders = WritableHeaders.create();
        writableHeaders.add(HeaderNames.create("x-indexable-header"), "indexable-value");
        Http2Headers headers = Http2Headers.create(writableHeaders)
                .status(Status.OK_200);
        FlowControl.Outbound flowControl = flowControl();
        AtomicInteger callbackCalls = new AtomicInteger();
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class),
                                                                  dataWriter,
                                                                  List.of(listener));

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                                                     () -> writer.writeHeaders(headers,
                                                                               1,
                                                                               Http2Flag.HeaderFlags.create(
                                                                                       Http2Flag.END_OF_HEADERS),
                                                                               terminalDataFrame(new byte[] {1}),
                                                                               flowControl,
                                                                               callbackCalls::incrementAndGet));

        assertThat(thrown, is(listenerFailure));
        assertThat(callbackCalls.get(), is(0));
        verify(dataWriter, times(0)).writeNow(any(BufferData.class));
        verify(dataWriter).close();
        verify(flowControl, times(0)).decrementWindowSize(1);
    }

    @Test
    void dataWriteFailureAfterZeroWindowRetainsReservationWithoutCompleting() {
        SocketWriterException writeFailure = new SocketWriterException();
        AtomicInteger writes = new AtomicInteger();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(_ -> {
            if (writes.incrementAndGet() == 2) {
                throw writeFailure;
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        AtomicInteger cuts = new AtomicInteger();
        FlowControl.Outbound flowControl = flowControl();
        when(flowControl.cut(any(Http2FrameData.class))).thenAnswer(invocation -> cuts.getAndIncrement() == 0
                ? new Http2FrameData[0]
                : new Http2FrameData[] {invocation.getArgument(0)});
        AtomicInteger callbackCalls = new AtomicInteger();
        Http2FrameData frame = terminalDataFrame(new byte[] {1});
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());

        SocketWriterException thrown = assertThrows(SocketWriterException.class,
                                                     () -> writer.writeHeaders(headers(),
                                                                               1,
                                                                               Http2Flag.HeaderFlags.create(
                                                                                       Http2Flag.END_OF_HEADERS),
                                                                               frame,
                                                                               flowControl,
                                                                               callbackCalls::incrementAndGet));
        IllegalStateException terminal = assertThrows(IllegalStateException.class,
                                                       () -> writer.writeHeaders(headers(),
                                                                                 3,
                                                                                 Http2Flag.HeaderFlags.create(
                                                                                         Http2Flag.END_OF_HEADERS),
                                                                                 flowControl));

        assertThat(thrown, is(writeFailure));
        assertThat(terminal.getCause(), is(writeFailure));
        assertThat(callbackCalls.get(), is(0));
        verify(dataWriter, times(2)).writeNow(any(BufferData.class));
        verify(dataWriter).close();
        verify(flowControl).decrementWindowSize(1);
    }

    @Test
    void finalDataWriteFailureAfterPartialWindowRetainsBothReservations() {
        SocketWriterException writeFailure = new SocketWriterException();
        AtomicInteger writes = new AtomicInteger();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(_ -> {
            if (writes.incrementAndGet() == 2) {
                throw writeFailure;
            }
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        AtomicInteger cuts = new AtomicInteger();
        FlowControl.Outbound flowControl = flowControl();
        when(flowControl.cut(any(Http2FrameData.class))).thenAnswer(invocation -> {
            Http2FrameData frame = invocation.getArgument(0);
            return cuts.getAndIncrement() == 0 ? frame.cut(1) : new Http2FrameData[] {frame};
        });
        AtomicInteger callbackCalls = new AtomicInteger();
        Http2FrameData frame = terminalDataFrame(new byte[] {1, 2});
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());

        SocketWriterException thrown = assertThrows(SocketWriterException.class,
                                                     () -> writer.writeHeaders(headers(),
                                                                               1,
                                                                               Http2Flag.HeaderFlags.create(
                                                                                       Http2Flag.END_OF_HEADERS),
                                                                               frame,
                                                                               flowControl,
                                                                               callbackCalls::incrementAndGet));
        IllegalStateException terminal = assertThrows(IllegalStateException.class,
                                                       () -> writer.writeHeaders(headers(),
                                                                                 3,
                                                                                 Http2Flag.HeaderFlags.create(
                                                                                         Http2Flag.END_OF_HEADERS),
                                                                                 flowControl));

        assertThat(thrown, is(writeFailure));
        assertThat(terminal.getCause(), is(writeFailure));
        assertThat(callbackCalls.get(), is(0));
        verify(dataWriter, times(2)).writeNow(any(BufferData.class));
        verify(dataWriter).close();
        verify(flowControl, times(2)).decrementWindowSize(1);
    }

    @Test
    void writeHeadersWithDataRejectsNullsBeforeWriting() {
        DataWriter dataWriter = mock(DataWriter.class);
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(0,
                                                                          Http2FrameTypes.DATA,
                                                                          Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                                                          1),
                                                  BufferData.empty());

        assertThrows(NullPointerException.class,
                     () -> writer.writeHeaders(headers(),
                                               1,
                                               Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                               null,
                                               flowControl(),
                                               () -> { }));
        assertThrows(NullPointerException.class,
                     () -> writer.writeHeaders(headers(),
                                               1,
                                               Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                               frame,
                                               flowControl(),
                                               null));
        verify(dataWriter, times(0)).writeNow(any(BufferData.class));
    }

    @Test
    void endStreamCallbackRunsAfterDataIsWritten() {
        DataWriter dataWriter = mock(DataWriter.class);
        AtomicBoolean callbackCalled = new AtomicBoolean();
        AtomicBoolean writeReturned = new AtomicBoolean();
        AtomicBoolean flowControlDebited = new AtomicBoolean();
        doAnswer(invocation -> {
            assertThat(callbackCalled.get(), is(false));
            writeReturned.set(true);
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        byte[] data = "payload".getBytes(StandardCharsets.UTF_8);
        FlowControl.Outbound flowControl = mock(FlowControl.Outbound.class);
        when(flowControl.maxFrameSize()).thenReturn(16384);
        when(flowControl.getRemainingWindowSize()).thenReturn(Integer.MAX_VALUE);
        when(flowControl.cut(any(Http2FrameData.class))).thenAnswer(invocation -> new Http2FrameData[] {invocation.getArgument(0)});
        doAnswer(invocation -> {
            assertThat(callbackCalled.get(), is(false));
            flowControlDebited.set(true);
            return null;
        }).when(flowControl).decrementWindowSize(data.length);

        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());
        Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(data.length,
                                                                          Http2FrameTypes.DATA,
                                                                          Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                                                          1),
                                                  BufferData.create(data));

        int written = writer.writeData(frame, flowControl, () -> {
            assertThat(writeReturned.get(), is(true));
            assertThat(flowControlDebited.get(), is(true));
            callbackCalled.set(true);
        });

        assertThat(callbackCalled.get(), is(true));
        assertThat(written, is(data.length + Http2FrameHeader.LENGTH));
        verify(dataWriter).writeNow(any(BufferData.class));
        verify(flowControl).decrementWindowSize(data.length);
    }

    @Test
    void callbackAwareWriteDataRejectsNullArguments() {
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), mock(DataWriter.class), List.of());
        byte[] data = "payload".getBytes(StandardCharsets.UTF_8);
        Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(data.length,
                                                                          Http2FrameTypes.DATA,
                                                                          Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                                                          1),
                                                  BufferData.create(data));

        assertThrows(NullPointerException.class, () -> writer.writeData(null, FlowControl.Outbound.NOOP, () -> { }));
        assertThrows(NullPointerException.class, () -> writer.writeData(frame, null, () -> { }));
        assertThrows(NullPointerException.class, () -> writer.writeData(frame, FlowControl.Outbound.NOOP, (Runnable) null));
    }

    private static void awaitGuardedWriter(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.isAlive() && thread.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(1);
        }
        assertThat("frame serialization must wait without a polling timeout", thread.getState(), is(Thread.State.WAITING));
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

    private static Http2Headers headers() {
        return Http2Headers.create(WritableHeaders.create())
                .status(Status.OK_200);
    }

    private static FlowControl.Outbound flowControl() {
        FlowControl.Outbound flowControl = mock(FlowControl.Outbound.class);
        when(flowControl.maxFrameSize()).thenReturn(16384);
        when(flowControl.getRemainingWindowSize()).thenReturn(Integer.MAX_VALUE);
        when(flowControl.cut(any(Http2FrameData.class)))
                .thenAnswer(invocation -> new Http2FrameData[] {invocation.getArgument(0)});
        return flowControl;
    }

    private static FlowControl.Outbound trackingFlowControl(FlowControl.Outbound delegate,
                                                            AtomicInteger cuts,
                                                            CountDownLatch fourthCut,
                                                            CountDownLatch initialWait,
                                                            CountDownLatch initialWaitsReturned,
                                                            CountDownLatch resumedWait,
                                                            CountDownLatch thirdWait) {
        FlowControl.Outbound flowControl = mock(FlowControl.Outbound.class, delegatesTo(delegate));
        AtomicBoolean firstWait = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (cuts.incrementAndGet() == 4) {
                fourthCut.countDown();
            }
            return delegate.cut(invocation.getArgument(0));
        }).when(flowControl).cut(any(Http2FrameData.class));
        doAnswer(_ -> {
            boolean initial = firstWait.getAndSet(false);
            if (initial) {
                initialWait.countDown();
            } else {
                thirdWait.countDown();
            }
            delegate.blockTillUpdate();
            if (initial) {
                // Both writers must observe credit before either can reserve it for publication.
                initialWaitsReturned.countDown();
                assertThat(initialWaitsReturned.await(10, TimeUnit.SECONDS), is(true));
                resumedWait.countDown();
            }
            return null;
        }).when(flowControl).blockTillUpdate();
        return flowControl;
    }

    private static Http2FrameData dataFrame(int streamId, int length) {
        return new Http2FrameData(Http2FrameHeader.create(length,
                                                          Http2FrameTypes.DATA,
                                                          Http2Flag.DataFlags.create(0),
                                                          streamId),
                                  BufferData.create(new byte[length]));
    }

    private static Http2FrameData terminalDataFrame(byte[] data) {
        return new Http2FrameData(Http2FrameHeader.create(data.length,
                                                          Http2FrameTypes.DATA,
                                                          Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                                          1),
                                  BufferData.create(data));
    }

    private static void assertTransportWriteCount(int dataLength, int maxFrameSize, int expectedWrites) {
        RecordingDataWriter dataWriter = new RecordingDataWriter();
        FlowControl.Outbound flowControl = flowControl();
        when(flowControl.maxFrameSize()).thenReturn(maxFrameSize);
        byte[] data = new byte[dataLength];
        Http2ConnectionWriter writer = new Http2ConnectionWriter(mock(SocketContext.class), dataWriter, List.of());

        writer.writeHeaders(headers(),
                            1,
                            Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                            terminalDataFrame(data),
                            flowControl);

        assertThat("unexpected transport write count for body length " + dataLength
                           + " and maximum frame size " + maxFrameSize,
                   dataWriter.writes.size(),
                   is(expectedWrites));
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

    private static byte[] combineWrites(List<byte[]> writes) {
        int length = writes.stream().mapToInt(it -> it.length).sum();
        BufferData buffer = BufferData.create(length);
        for (byte[] write : writes) {
            buffer.write(write);
        }
        return buffer.readBytes();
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

    private enum InvalidResetInput {
        NULL_FRAME,
        NULL_HEADER,
        NULL_DATA,
        NULL_CALLBACK,
        DATA_FRAME,
        PING_FRAME,
        ZERO_STREAM_ID,
        NEGATIVE_STREAM_ID,
        SHORT_HEADER,
        LONG_HEADER,
        SHORT_PAYLOAD,
        LONG_PAYLOAD
    }

    private record CapturedFrame(Http2FrameHeader header, byte[] data) {
    }

    private static final class RecordingDataWriter implements DataWriter {
        private final List<byte[]> writes = new ArrayList<>();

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
            writes.add(buffer.readBytes());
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
