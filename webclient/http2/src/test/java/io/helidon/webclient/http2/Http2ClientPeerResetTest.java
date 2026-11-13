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

package io.helidon.webclient.http2;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.HelidonSocket;
import io.helidon.http.HeaderNames;
import io.helidon.http.Headers;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.ConnectionFlowControl;
import io.helidon.http.http2.FlowControl;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameListener;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2HuffmanEncoder;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.http.http2.Http2Setting;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.http.http2.Http2WindowUpdate;
import io.helidon.http.http2.StreamFlowControl;
import io.helidon.http.http2.WindowSize;
import io.helidon.webclient.api.ClientConnection;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class Http2ClientPeerResetTest {
    private static final Duration WAIT_TIMEOUT = Duration.ofSeconds(10);
    private static final Http2StreamConfig STREAM_CONFIG = new Http2StreamConfig() {
        @Override
        public boolean priorKnowledge() {
            return true;
        }

        @Override
        public int priority() {
            return 0;
        }

        @Override
        public Duration readTimeout() {
            return WAIT_TIMEOUT;
        }
    };

    @ParameterizedTest
    @CsvSource({"false,false,CANCEL", "true,false,REFUSED_STREAM", "false,true,REFUSED_STREAM", "true,true,CANCEL"})
    void peerResetReleasesUploadWaitingForCredit(boolean connectionCredit,
                                                boolean endOfStream,
                                                Http2ErrorCode errorCode) throws Exception {
        try (Fixture fixture = new Fixture()) {
            Http2ClientStream stream = fixture.openStream();
            Http2ClientStream sibling = fixture.openStream();
            if (connectionCredit) {
                fixture.connection.flowControl().outbound().decrementWindowSize(WindowSize.DEFAULT_WIN_SIZE);
            } else {
                stream.flowControl().outbound().resetStreamWindowSize(0);
            }
            fixture.writes.clear();
            fixture.uploadStreamId = stream.streamId();
            FutureTask<Http2Exception> upload = new FutureTask<>(() -> assertThrows(Http2Exception.class,
                    () -> stream.writeData(BufferData.create("request body"), endOfStream)));
            Thread uploadThread = Thread.ofVirtual().start(upload);
            try {
                await(fixture.creditWaitEntered);
                // The delegate checks its closed predicate even if cancellation wins before it parks.
                fixture.receiveReset(stream, errorCode);

                assertThat(upload.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).code(), is(errorCode));
                fixture.assertRetired(stream, sibling);
                fixture.assertNoTargetDataOrReset(stream);

                if (connectionCredit) {
                    fixture.receive(new Http2WindowUpdate(WindowSize.DEFAULT_WIN_SIZE)
                                            .toFrameData(null, 0, Http2Flag.NoFlags.create()));
                }
                fixture.completeSibling(sibling);
                fixture.assertNoTargetDataOrReset(stream);
            } finally {
                uploadThread.interrupt();
                join(uploadThread);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(UploadFrame.class)
    void peerResetPreventsUploadQueuedBehindAnotherWriter(UploadFrame uploadFrame) throws Exception {
        try (Fixture fixture = new Fixture()) {
            Http2ClientStream stream = fixture.openStream();
            Http2ClientStream sibling = fixture.openStream();
            fixture.writes.clear();
            BlockedWrite blocked = new BlockedWrite();
            fixture.nextWriteBlock.set(blocked);
            FutureTask<Void> siblingWrite = new FutureTask<>(() -> {
                sibling.writeData(BufferData.create("earlier request"), false);
                return null;
            });
            Thread siblingWriter = Thread.ofVirtual().start(siblingWrite);
            FutureTask<Http2Exception> upload = new FutureTask<>(() -> assertThrows(Http2Exception.class,
                    () -> stream.writeData(uploadFrame == UploadFrame.EMPTY_FINAL_DATA
                                                   ? BufferData.empty() : BufferData.create("request body"),
                                           uploadFrame != UploadFrame.DATA)));
            Thread uploadThread = Thread.ofVirtual().unstarted(upload);
            FutureTask<Void> peerFrames = new FutureTask<>(() -> {
                fixture.receiveReset(stream, Http2ErrorCode.CANCEL);
                fixture.receive(responseFrame(sibling.streamId(), false));
                return null;
            });
            Thread frameReader = Thread.ofVirtual().unstarted(peerFrames);
            try {
                await(blocked.entered);
                fixture.uploadStreamId = stream.streamId();
                uploadThread.start();
                // maxFrameSize is called after the upload starts, before acquiring writer serialization.
                await(fixture.uploadStarted);
                frameReader.start();
                peerFrames.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                assertThat(blocked.release.getCount(), is(1L));
                fixture.assertRetired(stream, sibling);

                blocked.release.countDown();
                siblingWrite.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(upload.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).code(), is(Http2ErrorCode.CANCEL));
                fixture.assertNoTargetDataOrReset(stream);
                sibling.writeData(BufferData.empty(), true);
                fixture.receive(dataFrame(sibling.streamId(), "sibling response", true));
                assertBody(sibling, "sibling response");
            } finally {
                blocked.release.countDown();
                uploadThread.interrupt();
                siblingWriter.interrupt();
                frameReader.interrupt();
                join(uploadThread);
                join(siblingWriter);
                join(frameReader);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = Http2ErrorCode.class, names = {"NO_ERROR", "REFUSED_STREAM"})
    @Timeout(30)
    void peerResetDoesNotReplaceSelectedDataPublicationFailure(Http2ErrorCode errorCode) throws Exception {
        try (Fixture fixture = new Fixture()) {
            Http2ClientStream stream = fixture.openStream();
            Http2ClientStream sibling = fixture.openStream();
            fixture.queueResponseWithTrailers(stream);
            assertBody(stream, "queued response");
            Headers trailers = stream.trailers().get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            Http2Exception publicationFailure = new Http2Exception(Http2ErrorCode.CANCEL, "Selected DATA publication failed");
            BlockedWrite blocked = new BlockedWrite();
            doAnswer(invocation -> {
                BufferData data = invocation.getArgument(0);
                Http2FrameHeader header = Http2FrameHeader.create(data.copy());
                assertThat(header.type(), is(Http2FrameType.DATA));
                assertThat(header.streamId(), is(stream.streamId()));
                // DATA has passed the writer's checks and obtained credit before entering the transport.
                blocked.entered.countDown();
                await(blocked.release);
                throw publicationFailure;
            }).when(fixture.writer).writeNow(any(BufferData.class));
            FutureTask<Http2Exception> upload = new FutureTask<>(() -> assertThrows(Http2Exception.class,
                    () -> stream.writeData(BufferData.create("request body"), false)));
            Thread uploadThread = Thread.ofVirtual().start(upload);
            try {
                await(blocked.entered);
                fixture.receiveReset(stream, errorCode);
                fixture.assertRetired(stream, sibling);
                assertThat(blocked.release.getCount(), is(1L));
                assertThat(upload.isDone(), is(false));
                if (errorCode == Http2ErrorCode.REFUSED_STREAM) {
                    assertThat(assertThrows(Http2Exception.class, stream::read).code(), is(errorCode));
                }

                blocked.release.countDown();
                assertThat(upload.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), sameInstance(publicationFailure));
                if (errorCode == Http2ErrorCode.NO_ERROR) {
                    assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                    assertThat(stream.read().available(), is(0));
                    assertThat(stream.trailers().get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), sameInstance(trailers));
                }
            } finally {
                blocked.release.countDown();
                uploadThread.interrupt();
                join(uploadThread);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,CANCEL", "true,REFUSED_STREAM"})
    void peerResetFailsConsumedResponseWhileFinalUploadWaitsForCredit(boolean connectionCredit,
                                                                    Http2ErrorCode errorCode) throws Exception {
        try (Fixture fixture = new Fixture()) {
            Http2ClientStream stream = fixture.openStream();
            Http2ClientStream sibling = fixture.openStream();
            fixture.receive(responseFrame(stream.streamId(), false));
            fixture.receive(dataFrame(stream.streamId(), "complete response", true));
            assertBody(stream, "complete response");
            if (connectionCredit) {
                fixture.connection.flowControl().outbound().decrementWindowSize(WindowSize.DEFAULT_WIN_SIZE);
            } else {
                stream.flowControl().outbound().resetStreamWindowSize(0);
            }
            fixture.writes.clear();
            fixture.uploadStreamId = stream.streamId();
            FutureTask<Http2Exception> upload = new FutureTask<>(() -> assertThrows(Http2Exception.class,
                    () -> stream.writeData(BufferData.create("request body"), true)));
            Thread uploadThread = Thread.ofVirtual().start(upload);
            try {
                await(fixture.creditWaitEntered);
                // The protocol state advances before the terminal request frame obtains credit.
                assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
                fixture.receiveReset(stream, errorCode);

                assertThat(upload.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).code(), is(errorCode));
                assertThat(assertThrows(Http2Exception.class, () -> stream.readHeaders(WAIT_TIMEOUT)).code(), is(errorCode));
                assertThat(assertThrows(Http2Exception.class, stream::read).code(), is(errorCode));
                fixture.assertRetired(stream, sibling);
                fixture.assertNoTargetDataOrReset(stream);
                if (connectionCredit) {
                    fixture.receive(new Http2WindowUpdate(WindowSize.DEFAULT_WIN_SIZE)
                                            .toFrameData(null, 0, Http2Flag.NoFlags.create()));
                }
                fixture.completeSibling(sibling);
                fixture.assertNoTargetDataOrReset(stream);
            } finally {
                uploadThread.interrupt();
                join(uploadThread);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = Http2ErrorCode.class, names = {"CANCEL", "REFUSED_STREAM"})
    void peerErrorResetFailsQueuedTrailersAfterRequestEnd(Http2ErrorCode errorCode) throws Exception {
        try (Fixture fixture = new Fixture()) {
            Http2ClientStream stream = fixture.openStream();
            Http2ClientStream sibling = fixture.openStream();
            fixture.queueResponseWithTrailers(stream);
            fixture.completeRequest(stream);
            assertThat(stream.trailers().isDone(), is(false));
            fixture.writes.clear();

            fixture.receiveReset(stream, errorCode);

            Http2Exception bodyFailure = assertThrows(Http2Exception.class, () -> stream.readOne(WAIT_TIMEOUT));
            assertThat(bodyFailure.code(), is(errorCode));
            assertThat(assertThrows(Http2Exception.class, () -> stream.readHeaders(WAIT_TIMEOUT)), sameInstance(bodyFailure));
            ExecutionException trailersFailure = assertThrows(ExecutionException.class,
                    () -> stream.trailers().get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
            assertThat(trailersFailure.getCause(), sameInstance(bodyFailure));
            fixture.assertRetired(stream, sibling);
            fixture.completeSibling(sibling);
            fixture.assertNoTargetDataOrReset(stream);
        }
    }

    @ParameterizedTest
    @EnumSource(value = Http2ErrorCode.class, names = {"CANCEL", "REFUSED_STREAM"})
    void peerResetTrailersCallbackDoesNotBlockStreamOrSibling(Http2ErrorCode errorCode) throws Exception {
        try (Fixture fixture = new Fixture()) {
            Http2ClientStream stream = fixture.openStream();
            Http2ClientStream sibling = fixture.openStream();
            fixture.queueResponseWithTrailers(stream);
            fixture.completeRequest(stream);
            assertThat(stream.trailers().isDone(), is(false));
            fixture.writes.clear();
            CountDownLatch callbackEntered = new CountDownLatch(1);
            CountDownLatch releaseCallback = new CountDownLatch(1);
            CompletableFuture<Throwable> callback = stream.trailers().handle((_, failure) -> {
                fixture.assertRetired(stream, sibling);
                callbackEntered.countDown();
                try {
                    assertThat(releaseCallback.await(WAIT_TIMEOUT.multipliedBy(6).toMillis(), TimeUnit.MILLISECONDS), is(true));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while waiting to release trailers callback", e);
                }
                return failure;
            });
            FutureTask<Http2Exception> peerFrames = new FutureTask<>(() -> {
                fixture.receiveReset(stream, errorCode);
                await(callbackEntered);
                Http2Exception failure = assertThrows(Http2Exception.class, () -> stream.readOne(WAIT_TIMEOUT));
                assertThat(assertThrows(Http2Exception.class, () -> stream.readHeaders(WAIT_TIMEOUT)), sameInstance(failure));
                fixture.completeSibling(sibling);
                return failure;
            });
            Thread frameReader = Thread.ofVirtual().start(peerFrames);
            Http2Exception bodyFailure;
            try {
                await(callbackEntered);
                bodyFailure = peerFrames.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(bodyFailure.code(), is(errorCode));
                assertThat(releaseCallback.getCount(), is(1L));
                assertThat(callback.isDone(), is(false));
                fixture.assertNoTargetDataOrReset(stream);
            } finally {
                releaseCallback.countDown();
                frameReader.interrupt();
                join(frameReader);
            }
            assertThat(callback.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), sameInstance(bodyFailure));
        }
    }

    @ParameterizedTest
    @EnumSource(value = Http2ErrorCode.class, names = {"CANCEL", "REFUSED_STREAM"})
    void latePeerErrorResetPreservesConsumedTrailers(Http2ErrorCode errorCode) throws Exception {
        try (Fixture fixture = new Fixture()) {
            Http2ClientStream stream = fixture.openStream();
            Http2ClientStream sibling = fixture.openStream();
            fixture.queueResponseWithTrailers(stream);
            fixture.completeRequest(stream);
            assertBody(stream, "queued response");
            Headers trailers = stream.trailers().get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(trailers.get(HeaderNames.create("x-check")).get(), is("done"));
            fixture.writes.clear();

            fixture.receiveReset(stream, errorCode);

            assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            assertThat(stream.read().available(), is(0));
            assertThat(stream.trailers().get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), sameInstance(trailers));
            fixture.assertRetired(stream, sibling);
            fixture.completeSibling(sibling);
            fixture.assertNoTargetDataOrReset(stream);
        }
    }

    @Test
    void latePeerResetPreservesCompletedResponse() {
        try (Fixture fixture = new Fixture()) {
            Http2ClientStream stream = fixture.openStream();
            Http2ClientStream sibling = fixture.openStream();
            stream.writeData(BufferData.empty(), true);
            fixture.receive(responseFrame(stream.streamId(), false));
            fixture.receive(dataFrame(stream.streamId(), "complete response", true));
            assertBody(stream, "complete response");
            fixture.writes.clear();

            fixture.receiveReset(stream, Http2ErrorCode.CANCEL);

            assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            assertThat(stream.read().available(), is(0));
            fixture.assertRetired(stream, sibling);
            fixture.assertNoTargetDataOrReset(stream);
            fixture.completeSibling(sibling);
            fixture.assertNoTargetDataOrReset(stream);
        }
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertThat(latch.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
    }

    private static void join(Thread thread) throws InterruptedException {
        if (thread.getState() != Thread.State.NEW) {
            assertThat(thread.join(WAIT_TIMEOUT), is(true));
        }
    }

    private static void assertBody(Http2ClientStream stream, String expected) {
        assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
        BufferData body = stream.read();
        assertThat(body.readString(body.available()), is(expected));
        assertThat(stream.read().available(), is(0));
    }

    private static Http2FrameData responseFrame(int streamId, boolean endOfStream) {
        Http2Headers headers = Http2Headers.create(WritableHeaders.create()).status(Status.OK_200);
        return headersFrame(streamId, headers, endOfStream);
    }

    private static Http2FrameData headersFrame(int streamId, Http2Headers headers, boolean endOfStream) {
        BufferData data = BufferData.create(256);
        headers.write(Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                      Http2HuffmanEncoder.create(),
                      data);
        data.rewind();
        int flags = Http2Flag.END_OF_HEADERS | (endOfStream ? Http2Flag.END_OF_STREAM : 0);
        return new Http2FrameData(Http2FrameHeader.create(data.available(),
                                                         Http2FrameTypes.HEADERS,
                                                         Http2Flag.HeaderFlags.create(flags),
                                                         streamId),
                                  data);
    }

    private static Http2FrameData dataFrame(int streamId, String content, boolean endOfStream) {
        BufferData data = BufferData.create(content);
        return new Http2FrameData(Http2FrameHeader.create(data.available(),
                                                         Http2FrameTypes.DATA,
                                                         Http2Flag.DataFlags.create(endOfStream ? Http2Flag.END_OF_STREAM : 0),
                                                         streamId),
                                  data);
    }

    private enum UploadFrame {
        DATA,
        FINAL_DATA,
        EMPTY_FINAL_DATA
    }

    private static final class Fixture implements AutoCloseable {
        private final List<BufferData> writes = new CopyOnWriteArrayList<>();
        private final DataWriter writer = mock(DataWriter.class);
        private final CountDownLatch creditWaitEntered = new CountDownLatch(1);
        private final CountDownLatch uploadStarted = new CountDownLatch(1);
        private final AtomicReference<BlockedWrite> nextWriteBlock = new AtomicReference<>();
        private final Http2ClientConfig config = Http2ClientConfig.create();
        private final Http2ClientConnection connection;

        private volatile int uploadStreamId;

        private Fixture() {
            ClientConnection physical = mock(ClientConnection.class);
            doAnswer(invocation -> {
                BlockedWrite blocked = nextWriteBlock.getAndSet(null);
                if (blocked != null) {
                    blocked.entered.countDown();
                    assertThat(blocked.release.await(WAIT_TIMEOUT.multipliedBy(6).toMillis(), TimeUnit.MILLISECONDS), is(true));
                }
                writes.add(((BufferData) invocation.getArgument(0)).copy());
                return null;
            }).when(writer).writeNow(any(BufferData.class));
            HelidonSocket socket = mock(HelidonSocket.class);
            when(socket.socketId()).thenReturn("peer-reset-test");
            when(socket.childSocketId()).thenReturn("0");
            when(physical.helidonSocket()).thenReturn(socket);
            when(physical.writer()).thenReturn(writer);
            when(physical.reader()).thenReturn(DataReader.create(() -> BufferData.EMPTY_BYTES));
            Http2ClientImpl client = mock(Http2ClientImpl.class);
            when(client.clientConfig()).thenReturn(config);
            when(client.protocolConfig()).thenReturn(config.protocolConfig());
            when(client.sendListener()).thenReturn(Http2FrameListener.create(List.of()));
            when(client.recvListener()).thenReturn(Http2FrameListener.create(List.of()));
            connection = new Http2ClientConnection(client, physical) {
                private final ConnectionFlowControl decorated = decorate(super.flowControl());

                @Override
                ConnectionFlowControl flowControl() {
                    return decorated;
                }
            };
            receive(Http2Settings.create().toFrameData(null, 0, Http2Flag.SettingsFlags.create(0)));
        }

        @Override
        public void close() {
            connection.closeNow();
        }

        private ConnectionFlowControl decorate(ConnectionFlowControl flowControl) {
            ConnectionFlowControl decorated = spy(flowControl);
            doAnswer(invocation -> {
                int streamId = invocation.getArgument(0);
                StreamFlowControl streamFlowControl = spy((StreamFlowControl) invocation.callRealMethod());
                FlowControl.Outbound outbound = streamFlowControl.outbound();
                FlowControl.Outbound observed = mock(FlowControl.Outbound.class, delegatesTo(outbound));
                doAnswer(_ -> {
                    if (streamId == uploadStreamId) {
                        creditWaitEntered.countDown();
                    }
                    outbound.blockTillUpdate();
                    return null;
                }).when(observed).blockTillUpdate();
                doAnswer(_ -> {
                    if (streamId == uploadStreamId) {
                        uploadStarted.countDown();
                    }
                    return outbound.maxFrameSize();
                }).when(observed).maxFrameSize();
                doReturn(observed).when(streamFlowControl).outbound();
                return streamFlowControl;
            }).when(decorated).createStreamFlowControl(anyInt(), anyInt(), anyInt());
            return decorated;
        }

        private Http2ClientStream openStream() {
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(Http2Headers.create(WritableHeaders.create())
                                        .method(Method.POST)
                                        .scheme("http")
                                        .path("/")
                                        .authority("localhost"), false);
            return stream;
        }

        private void receive(Http2FrameData frame) {
            connection.handle(frame.header(), frame.data());
        }

        private void receiveReset(Http2ClientStream stream, Http2ErrorCode errorCode) {
            receive(new Http2RstStream(errorCode).toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
        }

        private void queueResponseWithTrailers(Http2ClientStream stream) {
            WritableHeaders<?> headers = WritableHeaders.create();
            headers.set(HeaderNames.TRAILER, "x-check");
            receive(headersFrame(stream.streamId(), Http2Headers.create(headers).status(Status.OK_200), false));
            assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            assertThat(stream.readHeaders(WAIT_TIMEOUT).httpHeaders().get(HeaderNames.TRAILER).get(), is("x-check"));
            receive(dataFrame(stream.streamId(), "queued response", false));
            WritableHeaders<?> trailers = WritableHeaders.create();
            trailers.set(HeaderNames.create("x-check"), "done");
            receive(headersFrame(stream.streamId(), Http2Headers.create(trailers), true));
        }

        private void completeRequest(Http2ClientStream stream) {
            stream.writeData(BufferData.create("request end"), true);
            assertThat(frames().stream()
                               .filter(frame -> frame.header().streamId() == stream.streamId()
                                       && frame.header().type() == Http2FrameType.DATA)
                               .map(frame -> frame.header().flags(Http2FrameTypes.DATA).endOfStream())
                               .toList(), is(List.of(true)));
        }

        private void completeSibling(Http2ClientStream sibling) {
            sibling.writeData(BufferData.create("healthy request"), true);
            receive(responseFrame(sibling.streamId(), false));
            receive(dataFrame(sibling.streamId(), "healthy response", true));
            assertBody(sibling, "healthy response");
            assertThat(frames().stream()
                               .filter(frame -> frame.header().streamId() == sibling.streamId()
                                       && frame.header().type() == Http2FrameType.DATA)
                               .toList(), hasSize(1));
        }

        private void assertRetired(Http2ClientStream stream, Http2ClientStream sibling) {
            assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
            assertThat(connection.stream(stream.streamId()), is(nullValue()));
            assertThat(connection.stream(sibling.streamId()), sameInstance(sibling));
        }

        private void assertNoTargetDataOrReset(Http2ClientStream stream) {
            for (Http2FrameData frame : frames()) {
                assertThat(frame.header().type(), not(Http2FrameType.GO_AWAY));
                assertThat(frame.header().type(), not(Http2FrameType.RST_STREAM));
                if (frame.header().type() == Http2FrameType.DATA) {
                    assertThat(frame.header().streamId(), not(stream.streamId()));
                }
            }
        }

        private List<Http2FrameData> frames() {
            List<Http2FrameData> frames = new ArrayList<>();
            for (BufferData written : writes) {
                written.rewind();
                BufferData serialized = written.copy();
                written.rewind();
                while (serialized.available() != 0) {
                    Http2FrameHeader header = Http2FrameHeader.create(serialized);
                    byte[] data = new byte[header.length()];
                    serialized.read(data);
                    frames.add(new Http2FrameData(header, BufferData.create(data)));
                }
            }
            return frames;
        }
    }

    private static final class BlockedWrite {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
    }
}
