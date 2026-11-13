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

package io.helidon.webserver.http2;

import java.io.UncheckedIOException;
import java.net.SocketException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.concurrency.limits.FixedLimit;
import io.helidon.common.socket.PeerInfo;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2GoAway;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2HuffmanEncoder;
import io.helidon.http.http2.Http2Ping;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.http.http2.Http2Setting;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.http.http2.Http2StreamWriter;
import io.helidon.http.http2.Http2WindowUpdate;
import io.helidon.http.http2.StreamFlowControl;
import io.helidon.http.http2.WindowSize;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ListenerConfig;
import io.helidon.webserver.ListenerContext;
import io.helidon.webserver.Router;
import io.helidon.webserver.ServerConnectionException;
import io.helidon.webserver.http2.spi.Http2SubProtocolSelector;
import io.helidon.webserver.http2.spi.SubProtocolResult;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Http2WindowUpdateTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final Http2Settings SETTINGS = Http2Settings.builder().build();

    @ParameterizedTest
    @CsvSource({"0, 0, PROTOCOL", "0, 2147483647, FLOW_CONTROL", "3, 1, PROTOCOL"})
    void fatalUpdateStopsDispatchAndAbortsStreams(int streamId, int increment, Http2ErrorCode expectedCode)
            throws InterruptedException {
        try (ConnectionFixture fixture = new ConnectionFixture()) {
            fixture.input.add(requestHeaders());
            fixture.input.add(windowUpdate(streamId, increment));
            fixture.input.add(frameBytes(Http2Ping.create().toFrameData()));
            fixture.input.add(frameBytes(new Http2FrameData(Http2FrameHeader.create(1,
                                                                                   Http2FrameTypes.DATA,
                                                                                   Http2Flag.DataFlags.create(0),
                                                                                   1),
                                                           BufferData.create(new byte[] {1}))));
            fixture.input.add(windowUpdate(0, 0));
            fixture.input.add(peerGoAway());

            fixture.handle();

            List<Http2FrameData> goAwayFrames = fixture.frames(Http2FrameType.GO_AWAY);
            assertThat(goAwayFrames, hasSize(1));
            Http2GoAway goAway = Http2GoAway.create(goAwayFrames.getFirst().data());
            assertAll(
                    () -> assertThat(goAway.errorCode(), is(expectedCode)),
                    () -> assertThat(goAway.lastStreamId(), is(1)),
                    () -> assertThat(fixture.input, hasSize(4)),
                    () -> assertThat(fixture.frames(Http2FrameType.PING), hasSize(0)),
                    () -> assertThat(fixture.connection.canInterrupt(), is(true))
            );
            verify(fixture.handler).close();
            verify(fixture.handler, never()).rstStream(any(Http2RstStream.class));
            verify(fixture.handler, never()).data(any(Http2FrameHeader.class), any(BufferData.class));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void validUpdateKeepsConnectionUsable(int streamId) throws InterruptedException {
        try (ConnectionFixture fixture = new ConnectionFixture()) {
            AtomicInteger remainingCredit = new AtomicInteger();
            fixture.beforeWrite = frame -> {
                if (frame.header().type() == Http2FrameType.PING) {
                    remainingCredit.set(fixture.flowControl.get().outbound().getRemainingWindowSize());
                }
            };
            fixture.input.add(requestHeaders());
            fixture.input.add(windowUpdate(streamId, 1));
            fixture.input.add(windowUpdate(1 - streamId, 1));
            fixture.input.add(frameBytes(Http2Ping.create().toFrameData()));
            fixture.input.add(peerGoAway());

            fixture.handle();

            List<Http2FrameData> pings = fixture.frames(Http2FrameType.PING);
            assertThat(pings, hasSize(1));
            assertAll(
                    () -> assertThat(pings.getFirst().header().flags(Http2FrameTypes.PING).ack(), is(true)),
                    () -> assertThat(fixture.frames(Http2FrameType.GO_AWAY), hasSize(0)),
                    () -> assertThat(remainingCredit.get(), is(WindowSize.DEFAULT_WIN_SIZE + 1)),
                    () -> assertThat(fixture.input, hasSize(0)),
                    () -> assertThat(fixture.connection.canInterrupt(), is(true))
            );
            verify(fixture.handler).close();
            verify(fixture.handler, never()).rstStream(any(Http2RstStream.class));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fatalUpdateWaitsForTransientWriter(boolean earlierFrame) throws InterruptedException {
        try (ConnectionFixture fixture = new ConnectionFixture(Duration.ofDays(1))) {
            CountDownLatch writeEntered = new CountDownLatch(1);
            CountDownLatch releaseWrite = new CountDownLatch(1);
            Http2FrameType blockedType = earlierFrame ? Http2FrameType.PING : Http2FrameType.GO_AWAY;
            fixture.beforeWrite = frame -> {
                if (frame.header().type() == blockedType) {
                    writeEntered.countDown();
                    await(releaseWrite, "transient write must be released");
                }
            };
            fixture.input.add(requestHeaders());
            fixture.input.add(windowUpdate(0, 0));
            fixture.input.add(frameBytes(Http2Ping.create().toFrameData()));
            fixture.input.add(peerGoAway());
            if (earlierFrame) {
                fixture.beforeUpdate = () -> await(writeEntered, "earlier writer must hold the connection writer");
                fixture.startEarlierWrite();
            }
            try {
                fixture.start();
                await(writeEntered, "write must reach the transport");
                if (earlierFrame) {
                    await(fixture.closingStarted, "fatal shutdown must start while the earlier writer is blocked");
                }
                releaseWrite.countDown();
                fixture.awaitCompletion();
                fixture.awaitEarlierWrite();

                assertAll(
                        () -> assertThat(fixture.failure.get(), is(nullValue())),
                        () -> assertThat(fixture.earlierWriteFailure.get(), is(nullValue())),
                        () -> assertThat(fixture.input, hasSize(2)),
                        () -> assertThat(fixture.connection.canInterrupt(), is(true)),
                        () -> assertThat(fixture.frames(Http2FrameType.GO_AWAY), hasSize(1)),
                        () -> assertThat(fixture.frames(Http2FrameType.PING), hasSize(earlierFrame ? 1 : 0))
                );
                Http2GoAway goAway = Http2GoAway.create(fixture.frames(Http2FrameType.GO_AWAY).getFirst().data());
                assertThat(goAway.errorCode(), is(Http2ErrorCode.PROTOCOL));
                verify(fixture.ctx, never()).abortSocket();
                verify(fixture.handler).close();
                verify(fixture.handler, never()).rstStream(any(Http2RstStream.class));
            } finally {
                releaseWrite.countDown();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fatalUpdateAbortsPermanentlyBlockedWriter(boolean earlierFrame) throws InterruptedException {
        try (ConnectionFixture fixture = new ConnectionFixture(Duration.ZERO)) {
            CountDownLatch writeEntered = new CountDownLatch(1);
            CountDownLatch socketAborted = new CountDownLatch(1);
            doAnswer(_ -> {
                socketAborted.countDown();
                return null;
            }).when(fixture.ctx).abortSocket();
            Http2FrameType blockedType = earlierFrame ? Http2FrameType.PING : Http2FrameType.GO_AWAY;
            fixture.beforeWrite = frame -> {
                if (frame.header().type() == blockedType) {
                    writeEntered.countDown();
                    awaitSocketAbort(socketAborted);
                }
                if (socketAborted.getCount() == 0) {
                    throw new UncheckedIOException(new SocketException("Socket closed"));
                }
            };
            fixture.input.add(requestHeaders());
            fixture.input.add(windowUpdate(0, 0));
            fixture.input.add(frameBytes(Http2Ping.create().toFrameData()));
            fixture.input.add(peerGoAway());
            if (earlierFrame) {
                fixture.beforeUpdate = () -> await(writeEntered, "earlier writer must hold the connection writer");
                fixture.startEarlierWrite();
            }
            try {
                fixture.start();
                fixture.awaitCompletion();
                fixture.awaitEarlierWrite();

                assertAll(
                        () -> {
                            Throwable failure = fixture.failure.get();
                            if (earlierFrame && failure instanceof IllegalStateException) {
                                // Transport failure can interrupt a GOAWAY writer still waiting for frame serialization.
                                assertThat(failure.getCause(), anyOf(instanceOf(InterruptedException.class),
                                                                    instanceOf(UncheckedIOException.class)));
                            } else {
                                assertThat(failure, instanceOf(ServerConnectionException.class));
                            }
                        },
                        () -> assertThat(fixture.input, hasSize(2)),
                        () -> assertThat(fixture.connection.canInterrupt(), is(true)),
                        () -> assertThat(fixture.frames(Http2FrameType.GO_AWAY), hasSize(0)),
                        () -> assertThat(fixture.frames(Http2FrameType.PING), hasSize(0))
                );
                if (earlierFrame) {
                    assertThat(fixture.earlierWriteFailure.get(), instanceOf(ServerConnectionException.class));
                }
                verify(fixture.ctx).abortSocket();
                verify(fixture.handler).close();
                verify(fixture.handler, never()).rstStream(any(Http2RstStream.class));
            } finally {
                socketAborted.countDown();
            }
        }
    }

    @Test
    void fatalUpdateWritesGoAwayBeforeInterruptingActiveResponse() throws InterruptedException {
        try (ConnectionFixture fixture = new ConnectionFixture(Duration.ofDays(1))) {
            CountDownLatch writeEntered = new CountDownLatch(1);
            CountDownLatch responseFinished = new CountDownLatch(1);
            AtomicReference<Throwable> responseFailure = new AtomicReference<>();
            AtomicInteger goAwayFramesAtClose = new AtomicInteger(-1);
            fixture.beforeClose = () -> goAwayFramesAtClose.set(fixture.frames(Http2FrameType.GO_AWAY).size());
            fixture.beforeWrite = frame -> {
                if (frame.header().type() == Http2FrameType.HEADERS) {
                    writeEntered.countDown();
                    try {
                        // Hold the actual stream runner in transport I/O until fatal shutdown starts.
                        assertThat(fixture.closingStarted.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                        throw new UncheckedIOException(new SocketException("Response write interrupted before GOAWAY"));
                    }
                }
            };
            doAnswer(_ -> {
                fixture.streamStarted.countDown();
                try {
                    fixture.streamWriter.get().writeHeaders(Http2Headers.create(WritableHeaders.create()).status(Status.OK_200),
                                                            1,
                                                            Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                                            fixture.flowControl.get().outbound());
                } catch (Throwable failure) {
                    responseFailure.set(failure);
                    throw failure;
                } finally {
                    responseFinished.countDown();
                }
                return null;
            }).when(fixture.handler).init();
            fixture.beforeUpdate = () -> await(writeEntered, "response must hold the writer before the fatal update");
            fixture.input.add(requestHeaders());
            fixture.input.add(windowUpdate(0, 0));
            fixture.input.add(frameBytes(Http2Ping.create().toFrameData()));
            fixture.input.add(peerGoAway());

            fixture.start();
            fixture.awaitCompletion();
            await(responseFinished, "response write must finish");

            assertAll(
                    () -> assertThat(responseFailure.get(), is(nullValue())),
                    () -> assertThat(fixture.failure.get(), is(nullValue())),
                    () -> assertThat(goAwayFramesAtClose.get(), is(1)),
                    () -> assertThat(fixture.frames(Http2FrameType.HEADERS), hasSize(1)),
                    () -> assertThat(fixture.frames(Http2FrameType.GO_AWAY), hasSize(1)),
                    () -> assertThat(fixture.frames(Http2FrameType.PING), hasSize(0)),
                    () -> assertThat(fixture.input, hasSize(2)),
                    () -> assertThat(fixture.connection.canInterrupt(), is(true))
            );
            Http2GoAway goAway = Http2GoAway.create(fixture.frames(Http2FrameType.GO_AWAY).getFirst().data());
            assertThat(goAway.errorCode(), is(Http2ErrorCode.PROTOCOL));
            assertThat(goAway.lastStreamId(), is(1));
            verify(fixture.ctx, never()).abortSocket();
            verify(fixture.handler).close();
            verify(fixture.handler, never()).rstStream(any(Http2RstStream.class));
        }
    }

    private static byte[] requestHeaders() {
        Http2Headers headers = Http2Headers.create(WritableHeaders.create())
                .method(Method.POST)
                .path("/")
                .scheme("http")
                .authority("localhost");
        BufferData data = BufferData.growing(128);
        headers.write(Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                      Http2HuffmanEncoder.create(), data);
        return frameBytes(new Http2FrameData(Http2FrameHeader.create(data.available(),
                                                                     Http2FrameTypes.HEADERS,
                                                                     Http2Flag.HeaderFlags.create(
                                                                             Http2Flag.END_OF_HEADERS),
                                                                     1),
                                             data));
    }

    private static byte[] windowUpdate(int streamId, int increment) {
        return frameBytes(new Http2WindowUpdate(increment).toFrameData(SETTINGS, streamId, Http2Flag.NoFlags.create()));
    }

    private static byte[] peerGoAway() {
        return frameBytes(new Http2GoAway(0, Http2ErrorCode.NO_ERROR, "")
                                  .toFrameData(SETTINGS, 0, Http2Flag.NoFlags.create()));
    }

    private static byte[] frameBytes(Http2FrameData frame) {
        return BufferData.create(frame.header().write(), frame.data()).readBytes();
    }

    private static void await(CountDownLatch latch, String message) {
        try {
            assertThat(latch.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(message, failure);
        }
    }

    private static void awaitSocketAbort(CountDownLatch socketAborted) {
        boolean interrupted = false;
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        try {
            while (true) {
                try {
                    assertThat(socketAborted.await(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS),
                               is(true));
                    return;
                } catch (InterruptedException _) {
                    // A blocked platform socket write needs transport closure even if its caller is interrupted.
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static final class ConnectionFixture implements AutoCloseable {
        private final Queue<byte[]> input = new ConcurrentLinkedQueue<>();
        private final Queue<Http2FrameData> written = new ConcurrentLinkedQueue<>();
        private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        private final Http2SubProtocolSelector.SubProtocolHandler handler =
                mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        private final CountDownLatch streamStarted = new CountDownLatch(1);
        private final CountDownLatch closingStarted = new CountDownLatch(1);
        private final AtomicReference<StreamFlowControl> flowControl = new AtomicReference<>();
        private final AtomicReference<Http2StreamWriter> streamWriter = new AtomicReference<>();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final AtomicReference<Throwable> earlierWriteFailure = new AtomicReference<>();
        private final ConnectionContext ctx;
        private final Http2Connection connection;
        private Consumer<Http2FrameData> beforeWrite = _ -> { };
        private Runnable beforeUpdate = () -> { };
        private Runnable beforeClose = () -> { };
        private Thread connectionThread;
        private Thread earlierWriter;

        private ConnectionFixture() {
            this(ListenerConfig.create().shutdownGracePeriod());
        }

        private ConnectionFixture(Duration shutdownGracePeriod) {
            ctx = mock(ConnectionContext.class);
            AtomicInteger reads = new AtomicInteger();
            DataReader reader = DataReader.create(() -> {
                if (reads.getAndIncrement() == 1) {
                    await(streamStarted, "stream must start before the WINDOW_UPDATE is received");
                    beforeUpdate.run();
                }
                return input.poll();
            });
            DataWriter writer = mock(DataWriter.class);
            doAnswer(invocation -> {
                BufferData data = invocation.<BufferData>getArgument(0).copy();
                Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(data), data);
                beforeWrite.accept(frame);
                written.add(frame);
                return null;
            }).when(writer).writeNow(any(BufferData.class));
            when(ctx.router()).thenReturn(Router.empty());
            when(ctx.dataReader()).thenReturn(reader);
            when(ctx.dataWriter()).thenReturn(writer);
            when(ctx.executor()).thenReturn(executor);
            ListenerConfig listenerConfig = spy(ListenerConfig.builder()
                                                        .shutdownGracePeriod(shutdownGracePeriod)
                                                        .build());
            doAnswer(_ -> {
                closingStarted.countDown();
                return shutdownGracePeriod;
            }).when(listenerConfig).shutdownGracePeriod();
            ListenerContext listener = Http2TestFixtures.listenerContext(listenerConfig);
            when(ctx.listenerContext()).thenReturn(listener);
            PeerInfo peer = mock(PeerInfo.class);
            when(peer.tlsCertificates()).thenReturn(Optional.empty());
            when(ctx.remotePeer()).thenReturn(peer);
            when(ctx.proxyProtocolData()).thenReturn(Optional.empty());
            AtomicReference<Http2StreamState> state = new AtomicReference<>(Http2StreamState.OPEN);
            when(handler.streamState()).thenAnswer(_ -> state.get());
            doAnswer(_ -> {
                streamStarted.countDown();
                return null;
            }).when(handler).init();
            doAnswer(_ -> {
                state.set(Http2StreamState.CLOSED);
                return null;
            }).when(handler).rstStream(any(Http2RstStream.class));
            doAnswer(_ -> {
                beforeClose.run();
                state.set(Http2StreamState.CLOSED);
                return null;
            }).when(handler).close();
            Http2SubProtocolSelector selector = (_, _, _, writerForStream, _, _, _, streamFlowControl, _, _) -> {
                streamWriter.set(writerForStream);
                flowControl.set(streamFlowControl);
                return new SubProtocolResult(true, handler);
            };
            connection = new Http2Connection(ctx, Http2Config.create(), List.of(selector));
        }

        @Override
        public void close() throws InterruptedException {
            connection.close(true);
            executor.shutdownNow();
            if (connectionThread != null) {
                assertThat(connectionThread.join(TIMEOUT), is(true));
            }
            if (earlierWriter != null) {
                assertThat(earlierWriter.join(TIMEOUT), is(true));
            }
            assertThat(executor.awaitTermination(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
        }

        private void handle() throws InterruptedException {
            start();
            awaitCompletion();
            assertThat(failure.get(), is(nullValue()));
        }

        private void start() {
            connectionThread = Thread.ofVirtual().start(() -> {
                try {
                    connection.handle(FixedLimit.create());
                } catch (Throwable thrown) {
                    failure.set(thrown);
                }
            });
        }

        private void awaitCompletion() throws InterruptedException {
            assertThat(connectionThread.join(TIMEOUT), is(true));
        }

        private void startEarlierWrite() {
            earlierWriter = Thread.ofVirtual().start(() -> {
                try {
                    await(streamStarted, "stream must initialize before blocking the connection writer");
                    connection.writeConnectionFrame(Http2Ping.create().toFrameData());
                } catch (Throwable thrown) {
                    earlierWriteFailure.set(thrown);
                }
            });
        }

        private void awaitEarlierWrite() throws InterruptedException {
            if (earlierWriter != null) {
                assertThat(earlierWriter.join(TIMEOUT), is(true));
            }
        }

        private List<Http2FrameData> frames(Http2FrameType type) {
            return written.stream().filter(it -> it.header().type() == type).toList();
        }
    }
}
