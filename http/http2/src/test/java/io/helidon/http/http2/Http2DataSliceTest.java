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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.SocketContext;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class Http2DataSliceTest {
    private static final int LENGTH = 32769;
    private static final int FRAGMENT = 16384;
    private static final int OFFSET = 3;

    @ParameterizedTest
    @CsvSource({"DATA,false", "DATA,true", "GUARDED,false", "GUARDED,true",
                "HEADERS,false", "HEADERS,true", "BOUND,false", "BOUND,true"})
    void readOnlyPayloadKeepsExactRangesAcrossWriterEntryPoints(EntryPoint entryPoint, boolean observe) {
        byte[] bytes = guardedPayload();
        byte[] expected = Arrays.copyOfRange(bytes, OFFSET, OFFSET + LENGTH);
        BufferData source = BufferData.createReadOnly(bytes, OFFSET - 1, LENGTH + 1);
        source.skip(1);
        List<byte[]> observed = new ArrayList<>();
        Http2FrameListener listener = new Http2FrameListener() {
            private boolean dataFrame;

            @Override
            public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
                dataFrame = header.type() == Http2FrameType.DATA;
            }

            @Override
            public void frame(SocketContext ctx, int streamId, BufferData data) {
                if (dataFrame) {
                    int length = data.available();
                    byte[] payload = data.readBytes();
                    data.rewind();
                    assertThat(data.available(), is(length));
                    assertThrows(IndexOutOfBoundsException.class, () -> data.get(length));
                    assertThat(data.readBytes(), is(payload));
                    data.rewind();
                    observed.add(payload);
                }
            }
        };
        Fixture fixture = new Fixture(observe ? List.of(listener) : List.of());
        AtomicInteger completed = new AtomicInteger();
        try {
            Http2FrameData frame = frame(source);
            switch (entryPoint) {
                case DATA -> fixture.writer.writeData(frame, fixture.outbound, completed::incrementAndGet);
                case GUARDED -> fixture.writer.writeDataGuarded(frame, fixture.outbound, completed,
                                                               _ -> { }, _ -> { }, completed::incrementAndGet);
                case HEADERS -> fixture.writer.writeHeaders(Http2Headers.create(WritableHeaders.create()).status(Status.OK_200),
                                                           1, Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                                           frame, fixture.outbound, completed::incrementAndGet);
                case BOUND -> fixture.writer.streamWriter(1, fixture.outbound, completed::incrementAndGet)
                        .writeData(frame, fixture.outbound);
            }
            assertThat(source.available(), is(0));
            assertThat(completed.get(), is(1));
            assertWire(fixture, expected, List.of(FRAGMENT, FRAGMENT, 1));
            if (observe) {
                assertThat(join(observed), is(expected));
            }
        } finally {
            fixture.writer.connectionClosed();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"array", "composite", "reader"})
    void allMutableFragmentsAreCapturedBeforeFirstTransportWrite(String kind) {
        byte[] bytes = guardedPayload();
        byte[] expected = Arrays.copyOfRange(bytes, OFFSET, OFFSET + LENGTH);
        BufferData source = switch (kind) {
            case "array" -> BufferData.create(bytes, OFFSET, LENGTH);
            case "composite" -> BufferData.create(BufferData.createReadOnly(bytes, OFFSET, 10000),
                                                   BufferData.createReadOnly(bytes, OFFSET + 10000, LENGTH - 10000));
            case "reader" -> {
                DataReader reader = DataReader.create(() -> bytes);
                reader.skip(OFFSET);
                yield reader.getBuffer(LENGTH);
            }
            default -> throw new IllegalArgumentException(kind);
        };
        Fixture fixture = new Fixture(List.of());
        AtomicInteger writes = new AtomicInteger();
        fixture.transport.beforeWrite = () -> {
            if (writes.incrementAndGet() == 1) {
                assertThat("all input is captured before publication", source.available(), is(0));
                Arrays.fill(bytes, (byte) 99);
            }
        };
        try {
            fixture.writer.writeData(frame(source), fixture.outbound);
            assertWire(fixture, expected, List.of(FRAGMENT, FRAGMENT, 1));
        } finally {
            fixture.writer.connectionClosed();
        }
    }

    @Test
    void listenerOutputTargetCannotMutateLaterFragmentsOrCallerStorage() {
        byte[] bytes = guardedPayload();
        byte[] original = bytes.clone();
        byte[] expected = Arrays.copyOfRange(bytes, OFFSET, OFFSET + LENGTH);
        AtomicInteger observed = new AtomicInteger();
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frame(SocketContext ctx, int streamId, BufferData data) {
                if (observed.getAndIncrement() == 0) {
                    data.writeTo(new OutputStream() {
                        @Override
                        public void write(int value) {
                            // A byte-wise handoff also keeps the backing array private.
                        }

                        @Override
                        public void write(byte[] buffer, int offset, int length) {
                            // Only the first frame belongs to this observer; later fragments must remain isolated.
                            assertThat(Arrays.copyOf(buffer, buffer.length), is(Arrays.copyOf(expected, FRAGMENT)));
                            Arrays.fill(buffer, (byte) 99);
                        }
                    });
                    data.rewind();
                }
            }
        };
        Fixture fixture = new Fixture(List.of(listener));
        try {
            fixture.writer.writeData(frame(BufferData.createReadOnly(bytes, OFFSET, LENGTH)), fixture.outbound);
            assertWire(fixture, expected, List.of(FRAGMENT, FRAGMENT, 1));
            assertThat(bytes, is(original));
        } finally {
            fixture.writer.connectionClosed();
        }
    }

    @Test
    void failedOutputTargetDoesNotConsumeTheListenerSlice() {
        byte[] bytes = guardedPayload();
        byte[] expected = Arrays.copyOfRange(bytes, OFFSET, OFFSET + LENGTH);
        AtomicInteger observed = new AtomicInteger();
        IOException failure = new IOException("output target failed");
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frame(SocketContext ctx, int streamId, BufferData data) {
                if (observed.getAndIncrement() == 0) {
                    int available = data.available();
                    UncheckedIOException thrown = assertThrows(UncheckedIOException.class,
                            () -> data.writeTo(new OutputStream() {
                                @Override
                                public void write(int value) throws IOException {
                                    throw failure;
                                }

                                @Override
                                public void write(byte[] buffer, int offset, int length) throws IOException {
                                    throw failure;
                                }
                            }));
                    assertThat(thrown.getCause(), sameInstance(failure));
                    assertThat("failed output must not consume the slice", data.available(), is(available));
                    assertThat(data.readBytes(), is(Arrays.copyOf(expected, FRAGMENT)));
                    data.rewind();
                }
            }
        };
        Fixture fixture = new Fixture(List.of(listener));
        try {
            fixture.writer.writeData(frame(BufferData.createReadOnly(bytes, OFFSET, LENGTH)), fixture.outbound);
            assertWire(fixture, expected, List.of(FRAGMENT, FRAGMENT, 1));
        } finally {
            fixture.writer.connectionClosed();
        }
    }

    @Test
    void transportOutputTargetCannotMutateLaterFragmentsOrCallerStorage() {
        byte[] bytes = guardedPayload();
        byte[] original = bytes.clone();
        byte[] expected = Arrays.copyOfRange(bytes, OFFSET, OFFSET + LENGTH);
        Fixture fixture = new Fixture(List.of());
        fixture.transport.mutateOutputArray = true;
        try {
            fixture.writer.writeData(frame(BufferData.createReadOnly(bytes, OFFSET, LENGTH)), fixture.outbound);
            assertWire(fixture, expected, List.of(FRAGMENT, FRAGMENT, 1));
            assertThat(bytes, is(original));
        } finally {
            fixture.writer.connectionClosed();
        }
    }

    @Test
    @Timeout(10)
    void partialCreditStillUsesOriginalControllerAndCompletesOnce() {
        byte[] bytes = guardedPayload();
        byte[] expected = Arrays.copyOfRange(bytes, OFFSET, OFFSET + LENGTH);
        Fixture fixture = new Fixture(List.of());
        fixture.outbound.resetStreamWindowSize(8192);
        FlowControl.Outbound wrapper = mock(FlowControl.Outbound.class, delegatesTo(fixture.outbound));
        AtomicInteger updates = new AtomicInteger();
        AtomicInteger completed = new AtomicInteger();
        doAnswer(_ -> {
            updates.incrementAndGet();
            fixture.outbound.incrementStreamWindowSize(8192);
            fixture.outbound.blockTillUpdate();
            return null;
        }).when(wrapper).blockTillUpdate();
        try {
            fixture.writer.writeData(frame(BufferData.createReadOnly(bytes, OFFSET, LENGTH)), wrapper,
                                     completed::incrementAndGet);
            assertWire(fixture, expected, List.of(8192, 8192, 8192, 8192, 1));
            assertThat(updates.get(), is(4));
            assertThat(completed.get(), is(1));
            assertThat(fixture.outbound.getRemainingWindowSize(), is(8191));
            verify(wrapper, atLeastOnce()).cut(any(Http2FrameData.class));
        } finally {
            fixture.writer.connectionClosed();
        }
    }

    private static byte[] guardedPayload() {
        byte[] bytes = new byte[LENGTH + 2 * OFFSET];
        Arrays.fill(bytes, (byte) 90);
        // Include the high byte of the offset so the 8 KiB and 16 KiB ranges have distinct contents.
        for (int i = 0; i < LENGTH; i++) {
            bytes[OFFSET + i] = (byte) (i ^ (i >>> Byte.SIZE));
        }
        return bytes;
    }

    private static Http2FrameData frame(BufferData source) {
        return new Http2FrameData(Http2FrameHeader.create(LENGTH, Http2FrameTypes.DATA,
                                                        Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM), 1), source);
    }

    private static void assertWire(Fixture fixture, byte[] expected, List<Integer> lengths) {
        BufferData wire = BufferData.create(join(fixture.transport.writes));
        List<byte[]> payloads = new ArrayList<>();
        List<Integer> actualLengths = new ArrayList<>();
        List<Boolean> endStream = new ArrayList<>();
        while (!wire.consumed()) {
            Http2FrameHeader header = Http2FrameHeader.create(wire);
            byte[] payload = new byte[header.length()];
            wire.read(payload);
            if (header.type() == Http2FrameType.DATA) {
                assertThat(header.streamId(), is(1));
                payloads.add(payload);
                actualLengths.add(header.length());
                endStream.add(header.flags(Http2FrameTypes.DATA).endOfStream());
            }
        }
        assertThat(actualLengths, is(lengths));
        assertThat(join(payloads), is(expected));
        assertThat(endStream.stream().filter(Boolean::booleanValue).count(), is(1L));
        assertThat(endStream.getLast(), is(true));
        assertThat(fixture.connection.outbound().getRemainingWindowSize(), is(65535 - LENGTH));
    }

    private static byte[] join(List<byte[]> arrays) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        arrays.forEach(output::writeBytes);
        return output.toByteArray();
    }

    private enum EntryPoint {
        DATA, GUARDED, HEADERS, BOUND
    }

    private static final class Fixture {
        private final RecordingWriter transport = new RecordingWriter();
        private final ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((_, _) -> { })
                .blockTimeout(Duration.ofDays(1)).maxFrameSize(1024 * 1024).build();
        private final Http2ConnectionWriter writer;
        private final FlowControl.Outbound outbound;

        private Fixture(List<Http2FrameListener> listeners) {
            writer = new Http2ConnectionWriter(mock(SocketContext.class), transport, listeners, connection);
            outbound = connection.createStreamFlowControl(1, 65535, 1024 * 1024).outbound();
        }
    }

    private static final class RecordingWriter implements DataWriter {
        private final List<byte[]> writes = new ArrayList<>();
        private Runnable beforeWrite = () -> { };
        private boolean mutateOutputArray;
        private boolean firstPayload = true;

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
            beforeWrite.run();
            if (mutateOutputArray) {
                ByteArrayOutputStream output = new ByteArrayOutputStream() {
                    @Override
                    public void write(byte[] bytes, int offset, int length) {
                        super.write(bytes, offset, length);
                        if (length > Http2FrameHeader.LENGTH && firstPayload) {
                            firstPayload = false;
                            Arrays.fill(bytes, (byte) 99);
                        }
                    }
                };
                buffer.writeTo(output);
                writes.add(output.toByteArray());
            } else {
                writes.add(buffer.readBytes());
            }
        }
    }
}
