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
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.SocketContext;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

@Timeout(30)
class Http2WindowUpdateInterruptionTest {
    private static final int CREDIT = 48 * 1024;

    @ParameterizedTest
    @ValueSource(ints = {0, 7})
    void interruptedCallerPublishesUpdateAndRemainsInterrupted(int streamId) throws Exception {
        Fixture fixture = new Fixture(List.of());
        try {
            Thread.currentThread().interrupt();
            try {
                fixture.writer.write(update(streamId));
                assertThat(Thread.currentThread().isInterrupted(), is(true));
            } finally {
                Thread.interrupted();
            }

            fixture.assertUpdate(streamId);
            fixture.assertUsable();
        } finally {
            fixture.writer.connectionClosed();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 7})
    void interruptedCallerQueuesWhileWriterIsContended(int streamId) throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Fixture fixture = new Fixture(List.of(), entered, release);
        FutureTask<Void> outer = new FutureTask<>(() -> {
            fixture.writer.write(Http2Ping.create().toFrameData());
            return null;
        });
        FutureTask<Boolean> interrupted = new FutureTask<>(() -> {
            Thread.currentThread().interrupt();
            try {
                fixture.writer.write(update(streamId));
                return Thread.currentThread().isInterrupted();
            } finally {
                Thread.interrupted();
            }
        });
        Thread outerThread = Thread.ofVirtual().start(outer);
        Thread updateThread = null;
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS), is(true));
            updateThread = Thread.ofVirtual().start(interrupted);
            assertThat(interrupted.get(5, TimeUnit.SECONDS), is(true));
            assertThat(fixture.frames.isEmpty(), is(true));
            release.countDown();
            outer.get(5, TimeUnit.SECONDS);
            fixture.assertFrame(Http2FrameType.PING, 0, 0);
            fixture.assertUpdate(streamId);
            fixture.assertUsable();
        } finally {
            release.countDown();
            try {
                outerThread.join(TimeUnit.SECONDS.toMillis(5));
                assertThat(outerThread.isAlive(), is(false));
                if (updateThread != null) {
                    updateThread.join(TimeUnit.SECONDS.toMillis(5));
                    assertThat(updateThread.isAlive(), is(false));
                }
                outer.get(5, TimeUnit.SECONDS);
            } finally {
                fixture.writer.connectionClosed();
            }
        }
    }

    @Test
    void interruptedReentrantListenerPublishesAfterOuterFrame() throws Exception {
        AtomicReference<Http2ConnectionWriter> writer = new AtomicReference<>();
        AtomicBoolean invoked = new AtomicBoolean();
        AtomicBoolean preserved = new AtomicBoolean();
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
                if (header.type() == Http2FrameType.PING && invoked.compareAndSet(false, true)) {
                    Thread.currentThread().interrupt();
                    try {
                        writer.get().write(update(0));
                        preserved.set(Thread.currentThread().isInterrupted());
                    } finally {
                        Thread.interrupted();
                    }
                }
            }
        };
        Fixture fixture = new Fixture(List.of(listener));
        try {
            writer.set(fixture.writer);
            fixture.writer.write(Http2Ping.create().toFrameData());
            assertThat(invoked.get(), is(true));
            assertThat(preserved.get(), is(true));
            fixture.assertFrame(Http2FrameType.PING, 0, 0);
            fixture.assertUpdate(0);
            fixture.assertUsable();
        } finally {
            fixture.writer.connectionClosed();
        }
    }

    private static Http2FrameData update(int streamId) {
        return new Http2WindowUpdate(CREDIT).toFrameData(Http2Settings.create(), streamId, Http2Flag.NoFlags.create());
    }

    private record Frame(Http2FrameType type, int streamId, int increment) {
    }

    private static final class Fixture {
        private final BlockingQueue<Frame> frames = new LinkedBlockingQueue<>();
        private final Http2ConnectionWriter writer;

        private Fixture(List<Http2FrameListener> listeners) {
            this(listeners, null, null);
        }

        private Fixture(List<Http2FrameListener> listeners, CountDownLatch entered, CountDownLatch release) {
            DataWriter transport = mock(DataWriter.class);
            doAnswer(invocation -> {
                BufferData bytes = ((BufferData) invocation.getArgument(0)).copy();
                Http2FrameHeader header = Http2FrameHeader.create(bytes);
                if (entered != null && header.type() == Http2FrameType.PING) {
                    entered.countDown();
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to release the writer");
                    }
                }
                int increment = header.type() == Http2FrameType.WINDOW_UPDATE
                        ? Http2WindowUpdate.create(bytes).windowSizeIncrement() : 0;
                frames.add(new Frame(header.type(), header.streamId(), increment));
                return null;
            }).when(transport).writeNow(any(BufferData.class));
            writer = new Http2ConnectionWriter(mock(SocketContext.class), transport, listeners);
        }

        private void assertUpdate(int streamId) throws InterruptedException {
            assertFrame(Http2FrameType.WINDOW_UPDATE, streamId, CREDIT);
        }

        private void assertUsable() throws InterruptedException {
            writer.write(Http2Ping.create().toFrameData());
            assertFrame(Http2FrameType.PING, 0, 0);
            assertThat(frames.isEmpty(), is(true));
        }

        private void assertFrame(Http2FrameType type, int streamId, int increment) throws InterruptedException {
            Frame frame = frames.poll(5, TimeUnit.SECONDS);
            assertThat(frame, is(notNullValue()));
            assertThat(frame, is(new Frame(type, streamId, increment)));
        }
    }
}
