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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.SocketContext;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

@Timeout(10)
class Http2ConnectionWriterRemainderTest {
    private static final byte[] PAYLOAD = {0, 1, 2, 3, 4, 5, 6, 7};

    @ParameterizedTest
    @CsvSource({"false, false, 1", "false, true, 1", "true, false, 1", "true, true, 1",
            "false, false, 8", "false, true, 8", "true, false, 8", "true, true, 8"})
    void nativeControllerCopiesOnlyPublishedPrefixes(boolean bound, boolean combined, int initialCredit) {
        try (Fixture fixture = new Fixture(bound, initialCredit)) {
            int written = fixture.write(combined, fixture.outbound);

            fixture.assertResponse(written, combined);
            // read(byte[]) observes the writer's cut copies. Transport preparation uses the offset/length read.
            // Never mutate the submitted source: retaining it is an ownership optimization, not a mutation API.
            List<Integer> expectedCopies = initialCredit == PAYLOAD.length
                    ? List.of() : List.of(1, 1, 1, 1, 1, 1, 1);
            assertThat("cutting must not copy the unsent suffix", fixture.cutCopies, is(expectedCopies));
            assertThat(fixture.dataFrames.get(), is(initialCredit == PAYLOAD.length ? 1 : PAYLOAD.length));
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void decoratedControllerKeepsItsCutAndZeroCreditWait(boolean bound, boolean combined) {
        try (Fixture fixture = new Fixture(bound, 0)) {
            FlowControl.Outbound decorated = mock(FlowControl.Outbound.class, delegatesTo(fixture.outbound));
            AtomicInteger cuts = new AtomicInteger();
            AtomicInteger waits = new AtomicInteger();
            doAnswer(invocation -> {
                cuts.incrementAndGet();
                return fixture.outbound.cut(invocation.getArgument(0));
            }).when(decorated).cut(any(Http2FrameData.class));
            doAnswer(_ -> {
                waits.incrementAndGet();
                if (fixture.outbound.getRemainingWindowSize() == 0) {
                    fixture.outbound.incrementStreamWindowSize(1);
                }
                fixture.outbound.blockTillUpdate();
                return null;
            }).when(decorated).blockTillUpdate();

            int written = fixture.write(combined, decorated);

            fixture.assertResponse(written, combined);
            assertThat("a decorated controller retains ownership of cuts", cuts.get(), greaterThan(0));
            assertThat("initial zero credit uses the decorated wait", waits.get(), greaterThan(0));
        }
    }

    @Test
    void nativeCreditShrinkDuringCombinedCheckPreservesPayload() {
        try (Fixture fixture = new Fixture(true, PAYLOAD.length, true)) {
            int written = fixture.write(true, fixture.outbound);

            fixture.assertResponse(written, true);
            assertThat(fixture.dataFrames.get(), is(PAYLOAD.length));
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final ConnectionFlowControl connection;
        private final Http2ConnectionWriter writer;
        private final FlowControl.Outbound outbound;
        private final List<Integer> cutCopies = new ArrayList<>();
        private final ByteArrayOutputStream received = new ByteArrayOutputStream();
        private final AtomicInteger dataFrames = new AtomicInteger();
        private final AtomicInteger headerFrames = new AtomicInteger();
        private final AtomicInteger endStreams = new AtomicInteger();
        private final AtomicInteger completed = new AtomicInteger();
        private final AtomicInteger wireBytes = new AtomicInteger();
        private final BufferData source;

        private Fixture(boolean bound, int initialCredit) {
            this(bound, initialCredit, false);
        }

        private Fixture(boolean bound, int initialCredit, boolean shrinkCredit) {
            connection = ConnectionFlowControl.serverBuilder((_, _) -> { })
                    .blockTimeout(Duration.ofDays(1))
                    .build();
            DataWriter transport = mock(DataWriter.class);
            writer = bound ? new BoundWriter(transport, connection)
                    : new Http2ConnectionWriter(mock(SocketContext.class), transport, List.of());
            outbound = shrinkCredit ? new ShrinkingOutbound(connection)
                    : connection.createStreamFlowControl(1, 65535, 16384).outbound();
            outbound.resetStreamWindowSize(initialCredit);
            BufferData data = BufferData.create(PAYLOAD.clone());
            source = mock(BufferData.class, delegatesTo(data));
            doAnswer(invocation -> {
                byte[] target = invocation.getArgument(0);
                cutCopies.add(target.length);
                return data.read(target);
            }).when(source).read(any(byte[].class));
            doAnswer(invocation -> {
                consume(invocation.getArgument(0));
                return null;
            }).when(transport).writeNow(any(BufferData.class));
        }

        @Override
        public void close() {
            writer.connectionClosed();
            connection.connectionClosed();
        }

        private int write(boolean combined, FlowControl.Outbound flowControl) {
            Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(PAYLOAD.length, Http2FrameTypes.DATA,
                    Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM), 1), source);
            if (combined) {
                return writer.writeHeaders(Http2Headers.create(WritableHeaders.create()).status(Status.OK_200), 1,
                                           Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                           frame, flowControl, completed::incrementAndGet);
            }
            return writer.writeData(frame, flowControl, completed::incrementAndGet);
        }

        private void consume(BufferData wire) {
            wireBytes.addAndGet(wire.available());
            while (wire.available() > 0) {
                Http2FrameHeader header = Http2FrameHeader.create(wire);
                byte[] payload = new byte[header.length()];
                wire.read(payload, 0, payload.length);
                if (header.type() == Http2FrameType.DATA) {
                    assertThat(header.streamId(), is(1));
                    dataFrames.incrementAndGet();
                    received.writeBytes(payload);
                    boolean terminal = header.flags(Http2FrameTypes.DATA).endOfStream();
                    assertThat("END_STREAM belongs only to the final DATA fragment", terminal,
                               is(received.size() == PAYLOAD.length));
                    if (terminal) {
                        endStreams.incrementAndGet();
                    } else {
                        outbound.incrementStreamWindowSize(1);
                    }
                } else {
                    assertThat(header.type(), is(Http2FrameType.HEADERS));
                    headerFrames.incrementAndGet();
                }
            }
        }

        private void assertResponse(int written, boolean combined) {
            assertThat(received.toByteArray(), is(PAYLOAD));
            assertThat(source.available(), is(0));
            assertThat(endStreams.get(), is(1));
            assertThat(completed.get(), is(1));
            assertThat(headerFrames.get(), is(combined ? 1 : 0));
            assertThat(written, is(wireBytes.get()));
            assertThat(outbound.getRemainingWindowSize(), is(0));
            assertThat(connection.outbound().getRemainingWindowSize(), is(65535 - PAYLOAD.length));
        }
    }

    private static final class ShrinkingOutbound extends FlowControlImpl.Outbound {
        private boolean shrink = true;

        private ShrinkingOutbound(ConnectionFlowControl connection) {
            super(ConnectionFlowControl.Type.SERVER, 1, connection);
        }

        @Override
        public int getRemainingWindowSize() {
            int remaining = super.getRemainingWindowSize();
            if (shrink) {
                shrink = false;
                // Model SETTINGS reducing credit immediately after the optimistic full-credit read.
                resetStreamWindowSize(1);
            }
            return remaining;
        }
    }

    private static final class BoundWriter extends Http2ConnectionWriter {
        private BoundWriter(DataWriter transport, ConnectionFlowControl connection) {
            super(mock(SocketContext.class), transport, List.of(), connection);
        }
    }
}
