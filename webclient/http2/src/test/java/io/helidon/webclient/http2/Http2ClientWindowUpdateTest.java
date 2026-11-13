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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.HelidonSocket;
import io.helidon.common.socket.SocketContext;
import io.helidon.http.ClientResponseTrailers;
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
import io.helidon.http.http2.Http2Ping;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.http.http2.Http2Setting;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.http.http2.Http2WindowUpdate;
import io.helidon.http.http2.StreamFlowControl;
import io.helidon.http.http2.WindowSize;
import io.helidon.webclient.api.ClientConnection;
import io.helidon.webclient.api.WebClient;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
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

class Http2ClientWindowUpdateTest {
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
            return Duration.ofSeconds(30);
        }
    };

    @Test
    void transportReadFailurePreservesOriginalCauseAndCompletedResponse() throws Exception {
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream incomplete = test.openStream();
            Http2ClientStream completed = test.openStream();
            test.offerInbound(responseFrame(completed.streamId(), responseHeaders(), true));
            assertThat(completed.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            test.awaitInboundProcessed();
            test.writer.writes.clear();
            test.connection.flowControl().outbound().decrementWindowSize(WindowSize.DEFAULT_WIN_SIZE);
            FutureTask<RuntimeException> uploadFailure = new FutureTask<>(() ->
                    assertThrows(RuntimeException.class, () -> incomplete.writeData(BufferData.create("body"), false)));
            Thread uploader = Thread.ofVirtual().start(uploadFailure);
            try {
                awaitBlocked(uploader);
                assertThat(uploadFailure.isDone(), is(false));

                UncheckedIOException readFailure = new UncheckedIOException(new IOException("Injected transport read failure"));
                test.nextReadFailure.set(readFailure);
                test.offerInbound(Http2Ping.create().toFrameData());
                assertThat(test.transportClosed.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));

                assertThat(assertThrows(UncheckedIOException.class, () -> incomplete.readHeaders(WAIT_TIMEOUT)),
                           sameInstance(readFailure));
                assertThat(uploadFailure.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), sameInstance(readFailure));
                assertThat(assertThrows(UncheckedIOException.class,
                                        () -> incomplete.writeData(BufferData.create("after close"), false)),
                           sameInstance(readFailure));
                assertThat(completed.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                assertNoResetOrGoAway(test);
                assertThat(test.transportClosed.getCount(), is(0L));
            } finally {
                uploader.interrupt();
                uploader.join(WAIT_TIMEOUT);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, WindowSize.MAX_WIN_SIZE})
    void invalidUpdateReleasesHeaderAndOutboundWaiters(int increment) throws Exception {
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream stream = test.openStream();
            Http2ClientStream sibling = test.openStream();
            test.writer.writes.clear();
            test.connection.flowControl().outbound().decrementWindowSize(WindowSize.DEFAULT_WIN_SIZE);

            FutureTask<Http2Exception> headerFailure = new FutureTask<>(
                    () -> assertThrows(Http2Exception.class, stream::readHeaders));
            FutureTask<Http2Exception> writeFailure = new FutureTask<>(
                    () -> assertThrows(Http2Exception.class, () -> stream.writeData(BufferData.create("data"), false)));
            Thread headerReader = Thread.ofVirtual().start(headerFailure);
            Thread dataWriter = Thread.ofVirtual().start(writeFailure);
            try {
                awaitBlocked(headerReader);
                awaitBlocked(dataWriter);

                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));

                Http2Exception failure = headerFailure.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(failure.code(), is(errorCode(increment)));
                assertThat(writeFailure.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).code(),
                           is(Http2ErrorCode.CANCEL));
                assertTrailersFailure(stream, failure);
                assertResetAndRetirement(test, stream, sibling, errorCode(increment));
                test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));
                assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            } finally {
                headerReader.interrupt();
                dataWriter.interrupt();
                headerReader.join(WAIT_TIMEOUT);
                dataWriter.join(WAIT_TIMEOUT);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"0,false,false", "0,true,false", "2147483647,true,false",
                "0,false,true", "0,true,true", "2147483647,true,true"})
    void invalidUpdateCancelsNativeCreditWaitBeforeResetCanAcquireWriter(int increment,
                                                                         boolean connectionCredit,
                                                                         boolean completedResponse) throws Exception {
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream stream = test.openStream();
            Http2ClientStream sibling = test.openStream();
            if (completedResponse) {
                offerCompletedResponseWithTrailers(test, stream);
            }
            test.awaitInboundProcessed();
            test.writer.writes.clear();
            if (connectionCredit) {
                test.connection.flowControl().outbound().decrementWindowSize(WindowSize.DEFAULT_WIN_SIZE);
            } else {
                stream.flowControl().outbound().resetStreamWindowSize(0);
            }

            FutureTask<Http2Exception> uploadFailure = new FutureTask<>(
                    () -> assertThrows(Http2Exception.class, () -> stream.writeData(BufferData.create("upload"), false)));
            Thread uploader = Thread.ofVirtual().start(uploadFailure);
            FutureTask<Void> heldWrite = new FutureTask<>(() -> {
                // A sibling control frame can hold serialization even when connection DATA credit is exhausted.
                sibling.sendPing();
                return null;
            });
            Thread siblingWriter = Thread.ofVirtual().unstarted(heldWrite);
            BlockedWrite blockedWrite = test.writer.blockNextWrite(false);
            try {
                awaitNativeCreditWait(uploader, stream.flowControl().outbound());
                siblingWriter.start();
                assertThat(blockedWrite.entered.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));

                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));
                assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));

                Http2Exception cancellation = uploadFailure.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(cancellation.code(), is(Http2ErrorCode.CANCEL));
                assertThat(assertThrows(Http2Exception.class, () -> stream.flowControl().outbound().getRemainingWindowSize()),
                           sameInstance(cancellation));
                assertThat(assertThrows(Http2Exception.class, () -> stream.writeData(BufferData.create("retry"), false)),
                           sameInstance(cancellation));
                Http2Exception responseFailure = null;
                if (completedResponse) {
                    assertCompleteResponseWithTrailers(stream);
                } else {
                    responseFailure = assertThrows(Http2Exception.class, () -> stream.readHeaders(WAIT_TIMEOUT));
                    assertThat(responseFailure.code(), is(errorCode(increment)));
                    assertThat(assertThrows(Http2Exception.class, stream::read), sameInstance(responseFailure));
                }
                assertThat("cancellation must not depend on releasing writer serialization",
                           blockedWrite.releaseWrite.getCount(), is(1L));
                assertThat(heldWrite.isDone(), is(false));
                assertThat(test.writer.writes, hasSize(0));

                blockedWrite.release();
                heldWrite.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                awaitStreamRetired(test, stream);
                assertStreamResets(test, stream.streamId(), errorCode(increment), 1);
                if (!completedResponse) {
                    assertTrailersFailure(stream, responseFailure);
                }
                assertThat(test.transportClosed.getCount(), is(1L));
            } finally {
                blockedWrite.release();
                uploader.interrupt();
                assertThat(uploader.join(WAIT_TIMEOUT), is(true));
                if (siblingWriter.getState() != Thread.State.NEW) {
                    siblingWriter.interrupt();
                    assertThat(siblingWriter.join(WAIT_TIMEOUT), is(true));
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, WindowSize.MAX_WIN_SIZE})
    void invalidUpdateReleasesEntityAndSiblingBeforeTrailerCallbackCompletes(int increment) throws Exception {
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream stream = test.openStream();
            Http2ClientStream sibling = test.openStream();
            WritableHeaders<?> responseHeaders = WritableHeaders.create();
            responseHeaders.set(HeaderNames.TRAILER, "x-trailer");
            test.offerInbound(responseFrame(stream.streamId(),
                                            Http2Headers.create(responseHeaders).status(Status.OK_200),
                                            false));
            assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            test.writer.writes.clear();

            CountDownLatch callbackStarted = new CountDownLatch(1);
            CountDownLatch releaseCallback = new CountDownLatch(1);
            CountDownLatch callbackFinished = new CountDownLatch(1);
            // Match the trailers future exposed to WebClientService after response headers advertise trailers.
            stream.trailers().thenApply(ClientResponseTrailers::create).whenComplete((ignored1, ignored2) -> {
                callbackStarted.countDown();
                try {
                    releaseCallback.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                } finally {
                    callbackFinished.countDown();
                }
            });
            FutureTask<Http2Exception> entityFailure = new FutureTask<>(
                    () -> assertThrows(Http2Exception.class, stream::read));
            Thread entityReader = Thread.ofVirtual().start(entityFailure);
            try {
                awaitBlocked(entityReader);
                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                assertThat(callbackStarted.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));

                Http2Exception failure = entityFailure.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(failure.code(), is(errorCode(increment)));
                assertTrailersFailure(stream, failure);
                assertResetAndRetirement(test, stream, sibling, errorCode(increment));
                test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));
                assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                assertThat(callbackFinished.getCount(), is(1L));
            } finally {
                releaseCallback.countDown();
                entityReader.interrupt();
                entityReader.join(WAIT_TIMEOUT);
            }
            assertThat(callbackFinished.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, WindowSize.MAX_WIN_SIZE})
    void invalidUpdateDoesNotBlockInboundAccessBehindActiveWriter(int increment) throws Exception {
        try (TestConnection test = new TestConnection()) {
            CountDownLatch resetAttempted = new CountDownLatch(1);
            Http2FrameListener sendListener = new Http2FrameListener() {
                @Override
                public void frame(SocketContext ctx, int streamId, Http2RstStream rstStream) {
                    resetAttempted.countDown();
                }
            };
            Http2ClientStream stream = test.openStream(false, sendListener);
            Http2ClientStream sibling = test.openStream();
            test.writer.writes.clear();
            BlockedWrite blockedWrite = test.writer.blockNextWrite(false);
            FutureTask<Void> heldWrite = new FutureTask<>(() -> {
                sibling.writeData(BufferData.create("pending"), false);
                return null;
            });
            Thread dataWriter = Thread.ofVirtual().start(heldWrite);
            try {
                assertThat(blockedWrite.entered.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                // The sibling response proves the invalid update was processed without needing a write.
                test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));
                assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                assertThat(resetAttempted.getCount(), is(1L));

                Http2Exception failure = assertInboundAccessBeforeWriteReleased(stream, blockedWrite);
                assertThat(failure.code(), is(errorCode(increment)));
                heldWrite.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(resetAttempted.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertTrailersFailure(stream, failure);
                assertResetAndRetirement(test, stream, sibling, errorCode(increment), 2);
            } finally {
                blockedWrite.release();
                dataWriter.interrupt();
                dataWriter.join(WAIT_TIMEOUT);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, WindowSize.MAX_WIN_SIZE})
    void invalidUpdateDoesNotBlockInboundAccessDuringFailingResetWrite(int increment) throws Exception {
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream stream = test.openStream();
            Http2ClientStream sibling = test.openStream();
            test.writer.writes.clear();
            BlockedWrite blockedWrite = test.writer.blockNextWrite(true);
            try {
                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                assertThat(blockedWrite.entered.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));

                Http2Exception failure = assertInboundAccessBeforeWriteReleased(stream, blockedWrite);
                assertThat(failure.code(), is(errorCode(increment)));
                assertTrailersFailure(stream, failure);
                assertThat(test.transportClosed.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertThrows(Http2Exception.class, () -> sibling.readHeaders(WAIT_TIMEOUT));
                assertThrows(ExecutionException.class,
                             () -> sibling.trailers().get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
                assertThat(test.connection.stream(stream.streamId()), is(nullValue()));
                assertThat(test.connection.stream(sibling.streamId()), is(nullValue()));
            } finally {
                blockedWrite.release();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"0, false", "0, true", "2147483647, false", "2147483647, true"})
    void invalidUpdateNotifiesWaitingReaderBeforeActiveWriterCompletes(int increment, boolean readingEntity) throws Exception {
        try (TestConnection test = new TestConnection()) {
            CountDownLatch resetAttempted = new CountDownLatch(1);
            Http2FrameListener sendListener = new Http2FrameListener() {
                @Override
                public void frame(SocketContext ctx, int streamId, Http2RstStream rstStream) {
                    resetAttempted.countDown();
                }
            };
            Http2ClientStream stream = test.openStream(false, sendListener);
            Http2ClientStream sibling = test.openStream();
            if (readingEntity) {
                test.offerInbound(responseFrame(stream.streamId(), responseHeaders(), false));
                assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            }
            test.awaitInboundProcessed();
            test.writer.writes.clear();

            FutureTask<Http2Exception> readerFailure = new FutureTask<>(() -> assertThrows(Http2Exception.class, () -> {
                if (readingEntity) {
                    stream.read();
                } else {
                    stream.readHeaders(WAIT_TIMEOUT.multipliedBy(6));
                }
            }));
            BlockedWrite blockedWrite = test.writer.blockNextWrite(false);
            FutureTask<Void> heldWrite = new FutureTask<>(() -> {
                sibling.writeData(BufferData.create("pending"), false);
                return null;
            });
            Thread reader = Thread.ofVirtual().start(readerFailure);
            Thread dataWriter = Thread.ofVirtual().start(heldWrite);
            try {
                // The reader must already be asleep when the error arrives, not start after it was recorded.
                awaitBlocked(reader);
                assertThat(blockedWrite.entered.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));

                Http2Exception failure = readerFailure.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(failure.code(), is(errorCode(increment)));
                assertThat(assertThrows(Http2Exception.class, () -> stream.readHeaders(WAIT_TIMEOUT)), sameInstance(failure));
                assertThat(resetAttempted.getCount(), is(1L));
                assertThat(blockedWrite.releaseWrite.getCount(), is(1L));
                assertThat(heldWrite.isDone(), is(false));
                assertThat(test.writer.writes, hasSize(0));
                assertThat(test.connection.stream(stream.streamId()), sameInstance(stream));

                blockedWrite.release();
                heldWrite.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(resetAttempted.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                awaitStreamRetired(test, stream);
                assertTrailersFailure(stream, failure);
                assertResetAndRetirement(test, stream, sibling, errorCode(increment), 2);
                test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));
                assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            } finally {
                blockedWrite.release();
                reader.interrupt();
                dataWriter.interrupt();
                reader.join(WAIT_TIMEOUT);
                dataWriter.join(WAIT_TIMEOUT);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, WindowSize.MAX_WIN_SIZE})
    void failingResetPreservesRecordedFailureForRegisteredResponse(int increment) throws Exception {
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream stream = test.openStream();
            Http2ClientStream sibling = test.openStream();
            test.offerInbound(responseFrame(stream.streamId(), responseHeaders(), false));
            test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), false));
            assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            test.awaitInboundProcessed();
            test.writer.writes.clear();

            CompletableFuture<Throwable> shutdownTrailerFailure = new CompletableFuture<>();
            test.afterConnectionClose.set(() -> {
                try {
                    // Complete shutdown's trailer task before returning to the failed WINDOW_UPDATE reset.
                    Throwable failure = stream.trailers().handle((ignored3, cause) -> cause)
                            .orTimeout(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                            .join();
                    shutdownTrailerFailure.complete(failure);
                } catch (Throwable failure) {
                    shutdownTrailerFailure.completeExceptionally(failure);
                }
            });
            FutureTask<RuntimeException> entityFailure = new FutureTask<>(
                    () -> assertThrows(RuntimeException.class, stream::read));
            FutureTask<RuntimeException> siblingEntityFailure = new FutureTask<>(
                    () -> assertThrows(RuntimeException.class, sibling::read));
            Thread entityReader = Thread.ofVirtual().start(entityFailure);
            Thread siblingReader = Thread.ofVirtual().start(siblingEntityFailure);
            BlockedWrite blockedWrite = test.writer.blockNextWrite(true);
            try {
                awaitBlocked(entityReader);
                awaitBlocked(siblingReader);
                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                assertThat(blockedWrite.entered.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));

                Http2Exception failure = assertThrows(Http2Exception.class, () -> stream.readHeaders(WAIT_TIMEOUT));
                assertThat(failure.code(), is(errorCode(increment)));
                assertThat(test.connection.stream(stream.streamId()), sameInstance(stream));
                assertThat(entityFailure.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), sameInstance(failure));
                assertThat(blockedWrite.releaseWrite.getCount(), is(1L));
                assertThat(stream.trailers().isDone(), is(false));
                blockedWrite.release();

                assertThat(shutdownTrailerFailure.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), sameInstance(failure));
                assertThat(entityFailure.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), sameInstance(failure));
                assertThat(assertThrows(Http2Exception.class, () -> stream.readHeaders(WAIT_TIMEOUT)), sameInstance(failure));
                assertTrailersFailure(stream, failure);
                Http2Exception connectionFailure = assertThrows(Http2Exception.class,
                        () -> sibling.readHeaders(WAIT_TIMEOUT));
                assertThat(connectionFailure.code(), is(Http2ErrorCode.INTERNAL));
                assertThat(siblingEntityFailure.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                           sameInstance(connectionFailure));
                ExecutionException siblingTrailers = assertThrows(ExecutionException.class,
                        () -> sibling.trailers().get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
                assertThat(siblingTrailers.getCause(), sameInstance(connectionFailure));
                assertThat(test.connection.stream(stream.streamId()), is(nullValue()));
                assertThat(test.connection.stream(sibling.streamId()), is(nullValue()));
            } finally {
                blockedWrite.release();
                entityReader.interrupt();
                siblingReader.interrupt();
                entityReader.join(WAIT_TIMEOUT);
                siblingReader.join(WAIT_TIMEOUT);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, WindowSize.MAX_WIN_SIZE})
    void connectionClosePreservesPreviouslyCompletedWindowUpdateFailure(int increment) throws Exception {
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream stream = test.openStream();
            Http2ClientStream sibling = test.openStream();
            test.offerInbound(responseFrame(stream.streamId(), responseHeaders(), false));
            assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            test.offerInbound(new Http2WindowUpdate(increment)
                                      .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
            test.awaitInboundProcessed();

            Http2Exception failure = assertThrows(Http2Exception.class, () -> stream.readHeaders(WAIT_TIMEOUT));
            assertThat(failure.code(), is(errorCode(increment)));
            assertTrailersFailure(stream, failure);
            UncheckedIOException connectionFailure = test.closeTransport();

            assertThat(assertThrows(Http2Exception.class, stream::read), sameInstance(failure));
            assertThat(assertThrows(Http2Exception.class, () -> stream.readHeaders(WAIT_TIMEOUT)), sameInstance(failure));
            assertTrailersFailure(stream, failure);
            assertThat(assertThrows(UncheckedIOException.class, () -> sibling.readHeaders(WAIT_TIMEOUT)),
                       sameInstance(connectionFailure));
            ExecutionException siblingTrailers = assertThrows(ExecutionException.class,
                    () -> sibling.trailers().get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
            assertThat(siblingTrailers.getCause(), sameInstance(connectionFailure));
        }
    }

    @ParameterizedTest
    @CsvSource({"0,false", "0,true", "2147483647,false", "2147483647,true"})
    void invalidUpdateReturnsUnreadConnectionCredit(int increment, boolean consumePrefix) throws Exception {
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream sibling = test.openStream(true);
            Http2ClientStream stream = test.openStream(true);
            long initialConnectionWindow = test.connection.flowControl().decrementInboundConnectionWindowSize(0);
            test.writer.writes.clear();
            test.offerInbound(responseFrame(stream.streamId(), responseHeaders(), false));
            test.offerInbound(responseDataFrame(stream.streamId(), "prefix", false));
            test.awaitInboundProcessed();
            assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            if (consumePrefix) {
                BufferData prefix = stream.read();
                assertThat(prefix.readString(prefix.available()), is("prefix"));
                test.awaitInboundProcessed();
                awaitWindowUpdateCredit(test, 0, 6L);
            }
            assertThat(windowUpdateCredit(test, 0), is(consumePrefix ? 6L : 0L));

            // All eight payload bytes count toward flow control, including the pad length and padding.
            BufferData tail = BufferData.create(new byte[] {3, 't', 'a', 'i', 'l', 0, 0, 0});
            test.offerInbound(new Http2FrameData(Http2FrameHeader.create(tail.available(),
                                                                        Http2FrameTypes.DATA,
                                                                        Http2Flag.DataFlags.create(Http2Flag.PADDED),
                                                                        stream.streamId()),
                                                 tail));
            test.awaitInboundProcessed();
            test.offerInbound(new Http2WindowUpdate(increment)
                                      .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
            test.awaitInboundProcessed();

            Http2Exception failure = assertThrows(Http2Exception.class, stream::read);
            assertThat(failure.code(), is(errorCode(increment)));
            assertTrailersFailure(stream, failure);
            awaitWindowUpdateCredit(test, 0, 14L);
            assertThat(test.connection.flowControl().decrementInboundConnectionWindowSize(0), is(initialConnectionWindow));
            assertThat(windowUpdateCredit(test, stream.streamId()), is(consumePrefix ? 6L : 0L));
            assertStreamResets(test, stream.streamId(), errorCode(increment), 1);

            test.offerInbound(new Http2WindowUpdate(increment)
                                      .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
            test.awaitInboundProcessed();
            assertThat(windowUpdateCredit(test, 0), is(14L));
            assertThat(test.connection.flowControl().decrementInboundConnectionWindowSize(0), is(initialConnectionWindow));
            assertStreamResets(test, stream.streamId(), errorCode(increment), 1);

            test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), false));
            test.offerInbound(responseDataFrame(sibling.streamId(), "healthy", true));
            test.awaitInboundProcessed();
            assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            BufferData siblingBody = sibling.read();
            assertThat(siblingBody.readString(siblingBody.available()), is("healthy"));
            assertThat(sibling.read().available(), is(0));
            test.awaitInboundProcessed();
            awaitWindowUpdateCredit(test, 0, 21L);
            assertThat(test.connection.flowControl().decrementInboundConnectionWindowSize(0), is(initialConnectionWindow));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, WindowSize.MAX_WIN_SIZE})
    void invalidUpdateReturnsDequeuedConnectionCreditExactlyOnce(int increment) throws Exception {
        CountDownLatch dequeued = new CountDownLatch(1);
        CountDownLatch releaseRead = new CountDownLatch(1);
        Http2FrameListener recvListener = new Http2FrameListener() {
            @Override
            public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
                if (header.type() == Http2FrameType.DATA) {
                    dequeued.countDown();
                    try {
                        assertThat(releaseRead.await(WAIT_TIMEOUT.multipliedBy(6).toMillis(), TimeUnit.MILLISECONDS), is(true));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                }
            }
        };
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream stream = test.openStream(true, Http2FrameListener.create(List.of()), recvListener);
            long initialConnectionWindow = test.connection.flowControl().decrementInboundConnectionWindowSize(0);
            test.writer.writes.clear();
            test.offerInbound(responseFrame(stream.streamId(), responseHeaders(), false));
            test.offerInbound(responseDataFrame(stream.streamId(), "dequeued", false));
            test.awaitInboundProcessed();
            assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            FutureTask<Http2Exception> readFailure = new FutureTask<>(
                    () -> assertThrows(Http2Exception.class, stream::read));
            Thread reader = Thread.ofVirtual().start(readFailure);
            try {
                assertThat(dequeued.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                test.awaitInboundProcessed();
                awaitStreamRetired(test, stream);
                awaitWindowUpdateCredit(test, 0, 8L);
                assertThat(test.connection.flowControl().decrementInboundConnectionWindowSize(0), is(initialConnectionWindow));
                assertStreamResets(test, stream.streamId(), errorCode(increment), 1);

                releaseRead.countDown();
                Http2Exception failure = readFailure.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(failure.code(), is(errorCode(increment)));
                assertTrailersFailure(stream, failure);
                test.awaitInboundProcessed();
                assertThat(windowUpdateCredit(test, 0), is(8L));
                assertThat(test.connection.flowControl().decrementInboundConnectionWindowSize(0), is(initialConnectionWindow));
                assertThat(windowUpdateCredit(test, stream.streamId()), is(0L));
            } finally {
                releaseRead.countDown();
                reader.interrupt();
                reader.join(WAIT_TIMEOUT);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, WindowSize.MAX_WIN_SIZE})
    void invalidUpdateReturnsCreditWhenDataArrivesAfterDiscard(int increment) throws Exception {
        CountDownLatch debited = new CountDownLatch(1);
        CountDownLatch releaseEnqueue = new CountDownLatch(1);
        try (TestConnection test = new TestConnection(connectionFlowControl -> {
            ConnectionFlowControl decorated = spy(connectionFlowControl);
            doAnswer(invocation -> {
                StreamFlowControl streamFlowControl = spy((StreamFlowControl) invocation.callRealMethod());
                FlowControl.Inbound inbound = streamFlowControl.inbound();
                FlowControl.Inbound gatedInbound = mock(FlowControl.Inbound.class, delegatesTo(inbound));
                doAnswer(decrementInvocation -> {
                    inbound.decrementWindowSize(decrementInvocation.getArgument(0));
                    debited.countDown();
                    assertThat(releaseEnqueue.await(WAIT_TIMEOUT.multipliedBy(6).toMillis(), TimeUnit.MILLISECONDS), is(true));
                    return null;
                }).when(gatedInbound).decrementWindowSize(anyInt());
                doReturn(gatedInbound).when(streamFlowControl).inbound();
                return streamFlowControl;
            }).when(decorated).createStreamFlowControl(anyInt(), anyInt(), anyInt());
            return decorated;
        })) {
            Http2ClientStream stream = test.openStream(true);
            Http2ClientStream sibling = test.openStream(true);
            long initialConnectionWindow = test.connection.flowControl().decrementInboundConnectionWindowSize(0);
            test.writer.writes.clear();
            test.offerInbound(responseFrame(stream.streamId(), responseHeaders(), false));
            test.awaitInboundProcessed();
            assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            FutureTask<Void> update = new FutureTask<>(() -> {
                stream.windowUpdate(new Http2WindowUpdate(increment));
                return null;
            });
            Thread updater = null;
            try {
                test.offerInbound(responseDataFrame(stream.streamId(), "racing", false));
                assertThat(debited.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertThat(test.connection.flowControl().decrementInboundConnectionWindowSize(0),
                           is(initialConnectionWindow - 6));
                updater = Thread.ofVirtual().start(update);
                update.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                Http2Exception failure = assertThrows(Http2Exception.class, stream::readHeaders);
                assertThat(failure.code(), is(errorCode(increment)));
                assertTrailersFailure(stream, failure);

                releaseEnqueue.countDown();
                test.awaitInboundProcessed();
                assertThat(assertThrows(Http2Exception.class, stream::read), sameInstance(failure));
                awaitWindowUpdateCredit(test, 0, 6L);
                assertThat(test.connection.flowControl().decrementInboundConnectionWindowSize(0), is(initialConnectionWindow));
                assertThat(windowUpdateCredit(test, stream.streamId()), is(0L));
                assertStreamResets(test, stream.streamId(), errorCode(increment), 1);

                test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), false));
                test.offerInbound(responseDataFrame(sibling.streamId(), "healthy", true));
                test.awaitInboundProcessed();
                assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                BufferData siblingBody = sibling.read();
                assertThat(siblingBody.readString(siblingBody.available()), is("healthy"));
                assertThat(sibling.read().available(), is(0));
                assertThat(sibling.streamState(), is(Http2StreamState.CLOSED));
                test.awaitInboundProcessed();
                awaitWindowUpdateCredit(test, 0, 13L);
                assertThat(test.connection.flowControl().decrementInboundConnectionWindowSize(0), is(initialConnectionWindow));
            } finally {
                releaseEnqueue.countDown();
                if (updater != null) {
                    updater.interrupt();
                    updater.join(WAIT_TIMEOUT);
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"0,HEADERS_END,false", "1,HEADERS_END,false", "2147483647,HEADERS_END,false",
                "0,HEADERS_END,true", "1,HEADERS_END,true", "2147483647,HEADERS_END,true",
                "0,DATA_END,false", "1,DATA_END,false", "2147483647,DATA_END,false",
                "0,DATA_END,true", "1,DATA_END,true", "2147483647,DATA_END,true",
                "0,ACTIVE_UPLOAD,false", "1,ACTIVE_UPLOAD,false", "2147483647,ACTIVE_UPLOAD,false",
                "0,ACTIVE_UPLOAD,true", "1,ACTIVE_UPLOAD,true", "2147483647,ACTIVE_UPLOAD,true",
                "0,FINAL_DATA_PENDING,false", "1,FINAL_DATA_PENDING,false", "2147483647,FINAL_DATA_PENDING,false",
                "0,FINAL_DATA_PENDING,true", "1,FINAL_DATA_PENDING,true", "2147483647,FINAL_DATA_PENDING,true"})
    void lateUpdatePreservesQueuedResponse(int increment,
                                          RequestMode requestMode,
                                          boolean hasTrailers) throws Exception {
        try (TestConnection test = new TestConnection()) {
            boolean requestEnded = requestMode == RequestMode.HEADERS_END || requestMode == RequestMode.DATA_END;
            boolean finalUploadPending = requestMode == RequestMode.FINAL_DATA_PENDING;
            Http2ClientStream stream = test.openStream(requestMode == RequestMode.HEADERS_END);
            if (requestMode == RequestMode.DATA_END) {
                stream.writeData(BufferData.create("sent"), true);
                assertThat(stream.streamState(), is(Http2StreamState.HALF_CLOSED_LOCAL));
            }
            long initialConnectionWindow = test.connection.flowControl().decrementInboundConnectionWindowSize(0);
            FutureTask<Http2Exception> uploadResult = new FutureTask<>(() -> {
                if (increment == 1) {
                    stream.writeData(BufferData.create("x"), finalUploadPending);
                    return null;
                }
                return assertThrows(Http2Exception.class,
                                    () -> stream.writeData(BufferData.create("x"), finalUploadPending));
            });
            Thread uploader = Thread.ofVirtual().unstarted(uploadResult);
            try {
                if (!requestEnded) {
                    if (increment == WindowSize.MAX_WIN_SIZE) {
                        test.connection.flowControl().outbound().decrementWindowSize(WindowSize.DEFAULT_WIN_SIZE);
                    } else {
                        stream.flowControl().outbound().resetStreamWindowSize(0);
                    }
                    uploader.start();
                    awaitBlocked(uploader);
                    if (finalUploadPending) {
                        assertThat(stream.streamState(), is(Http2StreamState.HALF_CLOSED_LOCAL));
                    }
                }
                test.writer.writes.clear();
                WritableHeaders<?> headers = WritableHeaders.create();
                if (hasTrailers) {
                    headers.set(HeaderNames.TRAILER, "x-trailer");
                }
                test.offerInbound(responseFrame(stream.streamId(), Http2Headers.create(headers).status(Status.OK_200), false));
                test.offerInbound(responseDataFrame(stream.streamId(), "complete response", !hasTrailers));
                if (hasTrailers) {
                    WritableHeaders<?> trailers = WritableHeaders.create();
                    trailers.set(HeaderNames.create("x-trailer"), "complete");
                    test.offerInbound(responseFrame(stream.streamId(), Http2Headers.create(trailers), true));
                }
                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                test.awaitInboundProcessed();

                if (!requestEnded) {
                    Http2Exception failure = uploadResult.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                    if (increment == 1) {
                        assertThat(failure, is(nullValue()));
                    } else {
                        assertThat(failure.code(), is(Http2ErrorCode.CANCEL));
                    }
                }
                if (!requestEnded && increment != 1) {
                    // Credit cancellation intentionally precedes asynchronous reset publication.
                    awaitStreamRetired(test, stream);
                }
                assertStreamResets(test, stream.streamId(), errorCode(increment), !requestEnded && increment != 1 ? 1 : 0);
                if (finalUploadPending) {
                    List<Http2FrameData> dataFrames = test.writer.frames().stream()
                            .filter(frame -> frame.header().type() == Http2FrameType.DATA)
                            .toList();
                    assertThat(dataFrames, hasSize(increment == 1 ? 1 : 0));
                    if (increment == 1) {
                        Http2FrameData data = dataFrames.getFirst();
                        assertThat(data.header().streamId(), is(stream.streamId()));
                        assertThat(data.header().flags(Http2FrameTypes.DATA).endOfStream(), is(true));
                        assertThat(data.data().readString(data.data().available()), is("x"));
                    }
                }
                assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                BufferData body = stream.read();
                assertThat(body.readString(body.available()), is("complete response"));
                assertThat(stream.read().available(), is(0));
                assertThat(stream.streamState(), is(requestEnded || finalUploadPending || increment != 1
                                                            ? Http2StreamState.CLOSED
                                                            : Http2StreamState.HALF_CLOSED_REMOTE));
                if (hasTrailers) {
                    Headers trailers = stream.trailers().get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                    assertThat(trailers.get(HeaderNames.create("x-trailer")).get(), is("complete"));
                }
                test.awaitInboundProcessed();
                awaitWindowUpdateCredit(test, 0, 17L);
                assertThat(test.connection.flowControl().decrementInboundConnectionWindowSize(0), is(initialConnectionWindow));
            } finally {
                if (!requestEnded) {
                    uploader.interrupt();
                    uploader.join(WAIT_TIMEOUT);
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, WindowSize.MAX_WIN_SIZE})
    void lateUpdatePreservesCompletedResponseHeaders(int increment) throws Exception {
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream stream = test.openStream(true);
            Http2ClientStream sibling = test.openStream(true);
            test.writer.writes.clear();

            test.offerInbound(responseFrame(stream.streamId(), responseHeaders(), true));
            test.offerInbound(new Http2WindowUpdate(increment)
                                      .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
            test.awaitInboundProcessed();

            assertNoResetOrGoAway(test);
            assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
            assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            assertThat(stream.read().available(), is(0));

            test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));
            assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            assertThat(sibling.read().available(), is(0));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, WindowSize.MAX_WIN_SIZE})
    void lateUpdatePreservesCompletedResponseTrailers(int increment) throws Exception {
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream stream = test.openStream(true);
            WritableHeaders<?> headers = WritableHeaders.create();
            headers.set(HeaderNames.TRAILER, "x-trailer");
            test.offerInbound(responseFrame(stream.streamId(),
                                            Http2Headers.create(headers).status(Status.OK_200),
                                            false));
            test.offerInbound(responseDataFrame(stream.streamId(), "response body", false));
            WritableHeaders<?> trailers = WritableHeaders.create();
            trailers.set(HeaderNames.create("x-trailer"), "complete");
            test.offerInbound(responseFrame(stream.streamId(), Http2Headers.create(trailers), true));
            test.awaitInboundProcessed();

            assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            BufferData receivedContent = stream.read();
            assertThat(receivedContent.readString(receivedContent.available()), is("response body"));
            assertThat(stream.read().available(), is(0));
            Headers receivedTrailers = stream.trailers().get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(receivedTrailers.get(HeaderNames.create("x-trailer")).get(), is("complete"));
            assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
            test.writer.writes.clear();

            test.offerInbound(new Http2WindowUpdate(increment)
                                      .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
            test.awaitInboundProcessed();

            assertNoResetOrGoAway(test);
            assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            assertThat(stream.read().available(), is(0));
            assertThat(stream.trailers().get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                       sameInstance(receivedTrailers));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, WindowSize.MAX_WIN_SIZE})
    void invalidUpdateStillFailsUploadAfterResponseEnds(int increment) throws Exception {
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream stream = test.openStream();
            Http2ClientStream sibling = test.openStream();
            test.offerInbound(responseFrame(stream.streamId(), responseHeaders(), true));
            assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            assertThat(stream.streamState(), is(Http2StreamState.HALF_CLOSED_REMOTE));
            assertThat(stream.read().available(), is(0));
            test.writer.writes.clear();
            test.connection.flowControl().outbound().decrementWindowSize(WindowSize.DEFAULT_WIN_SIZE);

            FutureTask<Http2Exception> writeFailure = new FutureTask<>(
                    () -> assertThrows(Http2Exception.class, () -> stream.writeData(BufferData.create("data"), false)));
            Thread dataWriter = Thread.ofVirtual().start(writeFailure);
            try {
                awaitBlocked(dataWriter);
                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));

                assertThat(writeFailure.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).code(),
                           is(Http2ErrorCode.CANCEL));
                test.awaitInboundProcessed();
                assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                assertThat(stream.read().available(), is(0));
                awaitStreamRetired(test, stream);
                assertStreamResets(test, stream.streamId(), errorCode(increment), 1);
                assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
                test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));
                assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            } finally {
                dataWriter.interrupt();
                dataWriter.join(WAIT_TIMEOUT);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 0, WindowSize.MAX_WIN_SIZE})
    void finalUploadReceivesWindowUpdateAfterResponseEnds(int increment) throws Exception {
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream stream = test.openStream();
            test.offerInbound(responseFrame(stream.streamId(), responseHeaders(), true));
            assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            assertThat(stream.streamState(), is(Http2StreamState.HALF_CLOSED_REMOTE));
            if (increment == WindowSize.MAX_WIN_SIZE) {
                test.connection.flowControl().outbound().decrementWindowSize(WindowSize.DEFAULT_WIN_SIZE);
            } else {
                stream.flowControl().outbound().resetStreamWindowSize(0);
            }
            test.writer.writes.clear();

            FutureTask<Http2Exception> writeResult = new FutureTask<>(() -> {
                if (increment == 1) {
                    stream.writeData(BufferData.create("x"), true);
                    return null;
                }
                return assertThrows(Http2Exception.class, () -> stream.writeData(BufferData.create("x"), true));
            });
            Thread dataWriter = Thread.ofVirtual().start(writeResult);
            try {
                awaitBlocked(dataWriter);
                // END_STREAM changes local state before the final DATA can obtain flow-control credit.
                assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                test.awaitInboundProcessed();

                Http2Exception writeFailure = writeResult.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                if (increment == 1) {
                    assertThat(writeFailure, is(nullValue()));
                } else {
                    assertThat(writeFailure.code(), is(Http2ErrorCode.CANCEL));
                }
                assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                assertThat(stream.read().available(), is(0));
                assertThat(stream.streamState(), is(Http2StreamState.CLOSED));

                if (increment != 1) {
                    // Upload failure no longer implies that the deferred reset has been published.
                    awaitStreamRetired(test, stream);
                }
                int dataFrames = 0;
                int resets = 0;
                for (Http2FrameData frame : test.writer.frames()) {
                    Http2FrameHeader header = frame.header();
                    assertThat(header.type(), not(Http2FrameType.GO_AWAY));
                    if (header.type() == Http2FrameType.DATA) {
                        dataFrames++;
                        assertThat(header.streamId(), is(stream.streamId()));
                        assertThat(header.flags(Http2FrameTypes.DATA).endOfStream(), is(true));
                        assertThat(frame.data().readString(frame.data().available()), is("x"));
                    } else if (header.type() == Http2FrameType.RST_STREAM) {
                        resets++;
                        assertThat(header.streamId(), is(stream.streamId()));
                        assertThat(Http2RstStream.create(frame.data()).errorCode(), is(errorCode(increment)));
                    }
                }
                assertThat(dataFrames, is(increment == 1 ? 1 : 0));
                assertThat(resets, is(increment == 1 ? 0 : 1));
            } finally {
                dataWriter.interrupt();
                dataWriter.join(WAIT_TIMEOUT);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"0,true", "0,false", "2147483647,true", "2147483647,false"})
    void finalUploadCannotPublishAfterWindowUpdateReset(int increment, boolean emptyData) throws Exception {
        AtomicReference<Thread> uploadThread = new AtomicReference<>();
        CountDownLatch outboundRequested = new CountDownLatch(1);
        CountDownLatch releaseOutbound = new CountDownLatch(1);
        try (TestConnection test = new TestConnection(connectionFlowControl -> {
            ConnectionFlowControl decorated = spy(connectionFlowControl);
            doAnswer(invocation -> {
                StreamFlowControl streamFlowControl = spy((StreamFlowControl) invocation.callRealMethod());
                FlowControl.Outbound outbound = streamFlowControl.outbound();
                FlowControl.Outbound gatedOutbound = mock(FlowControl.Outbound.class, delegatesTo(outbound));
                doAnswer(ignored4 -> {
                    if (Thread.currentThread() == uploadThread.get()) {
                        outboundRequested.countDown();
                        assertThat(releaseOutbound.await(WAIT_TIMEOUT.multipliedBy(6).toMillis(), TimeUnit.MILLISECONDS),
                                   is(true));
                    }
                    return outbound.maxFrameSize();
                }).when(gatedOutbound).maxFrameSize();
                doReturn(gatedOutbound).when(streamFlowControl).outbound();
                return streamFlowControl;
            }).when(decorated).createStreamFlowControl(anyInt(), anyInt(), anyInt());
            return decorated;
        })) {
            Http2ClientStream stream = test.openStream();
            test.offerInbound(responseFrame(stream.streamId(), responseHeaders(), true));
            assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            test.awaitInboundProcessed();
            assertThat(stream.flowControl().outbound().getRemainingWindowSize(), is(WindowSize.DEFAULT_WIN_SIZE));
            test.writer.writes.clear();

            FutureTask<Http2Exception> upload = new FutureTask<>(() -> {
                uploadThread.set(Thread.currentThread());
                try {
                    stream.writeData(emptyData ? BufferData.empty() : BufferData.create("x"), true);
                    return null;
                } catch (Http2Exception failure) {
                    return failure;
                }
            });
            Thread uploader = Thread.ofVirtual().start(upload);
            try {
                assertThat(outboundRequested.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                test.awaitInboundProcessed();
                awaitStreamRetired(test, stream);
                assertStreamResets(test, stream.streamId(), errorCode(increment), 1);

                releaseOutbound.countDown();
                Http2Exception failure = upload.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                List<Http2FrameData> dataFrames = test.writer.frames().stream()
                        .filter(frame -> frame.header().type() == Http2FrameType.DATA)
                        .toList();
                assertThat(dataFrames, hasSize(0));
                assertThat(failure, not(nullValue()));
                assertThat(failure.code(), is(Http2ErrorCode.CANCEL));
                assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                assertThat(stream.read().available(), is(0));

                Http2ClientStream sibling = test.openStream(true);
                test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));
                assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            } finally {
                releaseOutbound.countDown();
                uploader.interrupt();
                uploader.join(WAIT_TIMEOUT);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"0,HEADERS,false,false", "0,HEADERS,false,true", "0,HEADERS,true,false", "0,HEADERS,true,true",
                "2147483647,HEADERS,false,false", "2147483647,HEADERS,false,true",
                "2147483647,HEADERS,true,false", "2147483647,HEADERS,true,true",
                "0,DATA,false,false", "0,DATA,false,true", "0,DATA,true,false", "0,DATA,true,true",
                "2147483647,DATA,false,false", "2147483647,DATA,false,true",
                "2147483647,DATA,true,false", "2147483647,DATA,true,true",
                "0,EMPTY_DATA,false,false", "0,EMPTY_DATA,false,true", "0,EMPTY_DATA,true,false", "0,EMPTY_DATA,true,true",
                "2147483647,EMPTY_DATA,false,false", "2147483647,EMPTY_DATA,false,true",
                "2147483647,EMPTY_DATA,true,false", "2147483647,EMPTY_DATA,true,true"})
    void invalidUpdateDoesNotResetFinalRequestBeingPublished(int increment,
                                                            FinalRequestFrame finalFrame,
                                                            boolean alreadyCaptured,
                                                            boolean hasTrailers) throws Exception {
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream sibling = test.openStream(true);
            CountDownLatch updateDecided = new CountDownLatch(1);
            Http2FrameListener sendListener = new Http2FrameListener() {
                @Override
                public void frame(SocketContext ctx, int streamId, Http2RstStream rstStream) {
                    updateDecided.countDown();
                }
            };
            Http2ClientStream stream = finalFrame == FinalRequestFrame.HEADERS
                    ? test.connection.createStream(STREAM_CONFIG,
                                                   test.config,
                                                   sendListener,
                                                   Http2FrameListener.create(List.of()))
                    : test.openStream(false, sendListener);
            test.awaitInboundProcessed();
            test.writer.writes.clear();
            BlockedWrite blockedWrite = test.writer.blockNextWrite(false, alreadyCaptured);
            FutureTask<Void> upload = new FutureTask<>(() -> {
                writeFinalRequestFrame(stream, finalFrame);
                return null;
            });
            FutureTask<Void> update = new FutureTask<>(() -> {
                try {
                    stream.windowUpdate(new Http2WindowUpdate(increment));
                    return null;
                } finally {
                    updateDecided.countDown();
                }
            });
            Thread uploader = Thread.ofVirtual().start(upload);
            Thread updater = Thread.ofVirtual().unstarted(update);
            try {
                assertThat(blockedWrite.entered.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                // A captured frame is visible to the peer before the transport call and END callback finish.
                assertThat(test.writer.writes, hasSize(alreadyCaptured ? 1 : 0));
                assertThat(upload.isDone(), is(false));
                WritableHeaders<?> headers = WritableHeaders.create();
                if (hasTrailers) {
                    headers.set(HeaderNames.TRAILER, "x-trailer");
                }
                test.offerInbound(responseFrame(stream.streamId(), Http2Headers.create(headers).status(Status.OK_200), false));
                CountDownLatch responseHandled = test.offerInbound(responseDataFrame(stream.streamId(),
                                                                                      "complete response",
                                                                                      !hasTrailers));
                if (hasTrailers) {
                    WritableHeaders<?> trailers = WritableHeaders.create();
                    trailers.set(HeaderNames.create("x-trailer"), "complete");
                    responseHandled = test.offerInbound(responseFrame(stream.streamId(), Http2Headers.create(trailers), true));
                }
                // A PING cannot provide this barrier while the final request owns writer serialization.
                assertThat(responseHandled.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                updater.start();
                // A safe decision can await publication or return; the old implementation attempts a reset.
                awaitWaitingOrDecided(updater, updateDecided);
                assertThat(blockedWrite.releaseWrite.getCount(), is(1L));

                blockedWrite.release();
                upload.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                update.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                test.awaitInboundProcessed();
                assertNoResetOrGoAway(test);
                List<Http2FrameData> finalFrames = test.writer.frames().stream()
                        .filter(frame -> frame.header().streamId() == stream.streamId()
                                && (frame.header().type() == Http2FrameType.HEADERS
                                    || frame.header().type() == Http2FrameType.DATA))
                        .toList();
                assertThat(finalFrames, hasSize(1));
                Http2FrameHeader finalHeader = finalFrames.getFirst().header();
                assertThat(finalHeader.type(), is(finalFrame == FinalRequestFrame.HEADERS
                                                          ? Http2FrameType.HEADERS : Http2FrameType.DATA));
                assertThat(finalFrame == FinalRequestFrame.HEADERS
                                   ? finalHeader.flags(Http2FrameTypes.HEADERS).endOfStream()
                                   : finalHeader.flags(Http2FrameTypes.DATA).endOfStream(), is(true));
                assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                BufferData body = stream.read();
                assertThat(body.readString(body.available()), is("complete response"));
                assertThat(stream.read().available(), is(0));
                if (hasTrailers) {
                    Headers trailers = stream.trailers().get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                    assertThat(trailers.get(HeaderNames.create("x-trailer")).get(), is("complete"));
                }
                assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
                test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));
                assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                assertThat(sibling.read().available(), is(0));
                test.awaitInboundProcessed();
                assertNoResetOrGoAway(test);
            } finally {
                blockedWrite.release();
                uploader.interrupt();
                updater.interrupt();
                uploader.join(WAIT_TIMEOUT);
                if (updater.getState() != Thread.State.NEW) {
                    updater.join(WAIT_TIMEOUT);
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"0,DATA", "0,EMPTY_DATA", "2147483647,DATA", "2147483647,EMPTY_DATA"})
    void invalidUpdateOnFrameReaderDoesNotStallSiblingBehindFinalDataWrite(int increment,
                                                                           FinalRequestFrame finalFrame) throws Exception {
        AtomicReference<Integer> targetStreamId = new AtomicReference<>();
        CountDownLatch failureCompleted = new CountDownLatch(1);
        try (TestConnection test = new TestConnection(connectionFlowControl -> {
            ConnectionFlowControl decorated = spy(connectionFlowControl);
            doAnswer(invocation -> {
                int createdStreamId = invocation.getArgument(0);
                StreamFlowControl streamFlowControl = spy((StreamFlowControl) invocation.callRealMethod());
                doAnswer(cancellation -> {
                    cancellation.callRealMethod();
                    if (Integer.valueOf(createdStreamId).equals(targetStreamId.get())) {
                        failureCompleted.countDown();
                    }
                    return null;
                }).when(streamFlowControl).cancelOutbound(any(Http2Exception.class));
                return streamFlowControl;
            }).when(decorated).createStreamFlowControl(anyInt(), anyInt(), anyInt());
            return decorated;
        })) {
            Http2ClientStream sibling = test.openStream(true);
            Http2ClientStream stream = test.openStream();
            targetStreamId.set(stream.streamId());
            test.awaitInboundProcessed();
            test.writer.writes.clear();

            BlockedWrite blockedWrite = test.writer.blockNextWrite(false, true);
            FutureTask<Void> upload = new FutureTask<>(() -> {
                writeFinalRequestFrame(stream, finalFrame);
                return null;
            });
            Thread uploader = Thread.ofVirtual().start(upload);
            try {
                assertThat(blockedWrite.entered.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                // The frame has reached the transport, but its writer has not yet returned.
                assertThat(test.writer.frames().stream()
                                   .filter(frame -> frame.header().streamId() == stream.streamId()
                                           && frame.header().type() == Http2FrameType.DATA)
                                   .count(), is(1L));
                CountDownLatch responseHandled = offerCompletedResponseWithTrailers(test, stream);
                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));
                // This barrier fires when the connection thread starts the WINDOW_UPDATE, not after it finishes.
                assertThat(responseHandled.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));

                assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                assertThat("outbound cancellation must await the selected final DATA publication",
                           failureCompleted.getCount(), is(1L));
                assertThat(blockedWrite.releaseWrite.getCount(), is(1L));
                assertThat(upload.isDone(), is(false));
                assertNoResetOrGoAway(test);

                blockedWrite.release();
                upload.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                test.awaitInboundProcessed();
                // The PING barrier only observes inbound dispatch; the deferred failure runs separately.
                assertThat(failureCompleted.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertCompleteResponseWithTrailers(stream);
                assertThat(sibling.read().available(), is(0));
                assertNoResetOrGoAway(test);
            } finally {
                blockedWrite.release();
                uploader.interrupt();
                uploader.join(WAIT_TIMEOUT);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, WindowSize.MAX_WIN_SIZE})
    void invalidUpdateOnFrameReaderDoesNotStallSiblingBehindResetWrite(int increment) throws Exception {
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream stream = test.openStream();
            Http2ClientStream sibling = test.openStream();
            test.awaitInboundProcessed();
            test.writer.writes.clear();

            BlockedWrite blockedWrite = test.writer.blockNextWrite(false, true);
            FutureTask<Void> heldWrite = new FutureTask<>(() -> {
                sibling.writeData(BufferData.create("pending"), false);
                return null;
            });
            FutureTask<Http2Exception> failedHeaders = new FutureTask<>(
                    () -> assertThrows(Http2Exception.class, () -> stream.readHeaders(WAIT_TIMEOUT)));
            Thread headerReader = Thread.ofVirtual().start(failedHeaders);
            Thread dataWriter = Thread.ofVirtual().start(heldWrite);
            try {
                awaitBlocked(headerReader);
                assertThat(blockedWrite.entered.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));

                Http2Exception failure = failedHeaders.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(failure.code(), is(errorCode(increment)));
                assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                assertThat(blockedWrite.releaseWrite.getCount(), is(1L));
                assertThat(heldWrite.isDone(), is(false));
                assertThat(test.writer.frames().stream()
                                   .filter(frame -> frame.header().type() == Http2FrameType.RST_STREAM)
                                   .count(), is(0L));

                blockedWrite.release();
                heldWrite.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                awaitStreamRetired(test, stream);
                assertStreamResets(test, stream.streamId(), errorCode(increment), 1);
                assertThat(test.connection.stream(sibling.streamId()), sameInstance(sibling));
                assertThat(sibling.read().available(), is(0));
            } finally {
                blockedWrite.release();
                headerReader.interrupt();
                dataWriter.interrupt();
                headerReader.join(WAIT_TIMEOUT);
                dataWriter.join(WAIT_TIMEOUT);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"0,false", "2147483647,false", "0,true", "2147483647,true"})
    void invalidUpdateDropsLateFramesWhileResetWaitsForWriter(int increment, boolean lateHeaders) throws Exception {
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream stream = test.openStream();
            Http2ClientStream sibling = test.openStream();
            test.offerInbound(responseFrame(stream.streamId(), responseHeaders(), false));
            assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            test.awaitInboundProcessed();
            long initialConnectionWindow = test.connection.flowControl().decrementInboundConnectionWindowSize(0);
            test.writer.writes.clear();

            BlockedWrite blockedWrite = test.writer.blockNextWrite(false, true);
            FutureTask<Void> heldWrite = new FutureTask<>(() -> {
                sibling.writeData(BufferData.create("pending"), false);
                return null;
            });
            Thread dataWriter = Thread.ofVirtual().start(heldWrite);
            try {
                assertThat(blockedWrite.entered.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                if (lateHeaders) {
                    test.offerInbound(responseFrame(stream.streamId(), Http2Headers.create(WritableHeaders.create()), true));
                } else {
                    test.offerInbound(responseDataFrame(stream.streamId(), "late", true));
                }
                test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));

                Http2Exception failure = assertThrows(Http2Exception.class, stream::read);
                assertThat(failure.code(), is(errorCode(increment)));
                assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                assertThat(test.transportClosed.getCount(), is(1L));
                assertThat(blockedWrite.releaseWrite.getCount(), is(1L));
                assertThat(heldWrite.isDone(), is(false));

                blockedWrite.release();
                heldWrite.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                awaitStreamRetired(test, stream);
                test.awaitInboundProcessed();
                awaitWindowUpdateCredit(test, 0, lateHeaders ? 0L : 4L);
                assertThat(test.connection.flowControl().decrementInboundConnectionWindowSize(0), is(initialConnectionWindow));
                assertThat(windowUpdateCredit(test, stream.streamId()), is(0L));
                assertStreamResets(test, stream.streamId(), errorCode(increment), 1);
                assertThat(sibling.read().available(), is(0));
            } finally {
                blockedWrite.release();
                dataWriter.interrupt();
                dataWriter.join(WAIT_TIMEOUT);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resetAfterClientRetirementDoesNotLeaveAnActiveCoreReset(boolean requestComplete) throws Exception {
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream stream = test.openStream(requestComplete);
            test.awaitInboundProcessed();
            test.writer.writes.clear();

            stream.resetAndClose(Http2ErrorCode.PROTOCOL);

            assertThat(test.connection.stream(stream.streamId()), is(nullValue()));
            assertStreamResets(test, stream.streamId(), Http2ErrorCode.PROTOCOL, 1);
            assertThat(test.connection.writer().resetStream(stream.streamId(), Http2ErrorCode.CANCEL, false)
                               .toCompletableFuture().get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(false));
            assertStreamResets(test, stream.streamId(), Http2ErrorCode.PROTOCOL, 1);
        }
    }

    @Test
    void suppressedSynchronousResetDoesNotNotifyPublication() throws Exception {
        try (TestConnection test = new TestConnection()) {
            ResetListener listener = new ResetListener(test);
            Http2ClientStream stream = test.openStream(false, listener);
            stream.flowControl().outbound().resetStreamWindowSize(0);
            Http2ClientStream sibling = test.openStream();
            test.awaitInboundProcessed();
            test.writer.writes.clear();
            BlockedWrite blockedWrite = test.writer.blockNextWrite(false, true);
            FutureTask<Void> heldWrite = new FutureTask<>(() -> {
                sibling.writeData(BufferData.create("pending"), false);
                return null;
            });
            FutureTask<Void> reset = new FutureTask<>(() -> {
                stream.cancel();
                return null;
            });
            Thread dataWriter = Thread.ofVirtual().start(heldWrite);
            Thread resetWriter = Thread.ofVirtual().unstarted(reset);
            try {
                assertThat(blockedWrite.entered.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                resetWriter.start();
                Http2Exception closure = awaitOutboundFailure(stream);
                assertThat(closure.code(), is(Http2ErrorCode.STREAM_CLOSED));
                assertThat(listener.headers, hasSize(0));
                assertThat(listener.resets, hasSize(0));
                CountDownLatch peerResetHandled = test.offerInbound(new Http2RstStream(Http2ErrorCode.CANCEL)
                        .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                assertThat(peerResetHandled.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertThat(blockedWrite.releaseWrite.getCount(), is(1L));
                blockedWrite.release();
                heldWrite.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                reset.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertStreamResets(test, stream.streamId(), Http2ErrorCode.CANCEL, 0);
                assertThat(listener.headers, hasSize(0));
                assertThat(listener.resets, hasSize(0));
                test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));
                assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            } finally {
                blockedWrite.release();
                dataWriter.interrupt();
                resetWriter.interrupt();
                assertThat(dataWriter.join(WAIT_TIMEOUT), is(true));
                if (resetWriter.getState() != Thread.State.NEW) {
                    assertThat(resetWriter.join(WAIT_TIMEOUT), is(true));
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, WindowSize.MAX_WIN_SIZE})
    void deferredResetFailureDoesNotNotifyPublication(int increment) throws Exception {
        try (TestConnection test = new TestConnection()) {
            ResetListener listener = new ResetListener(test);
            Http2ClientStream stream = test.openStream(false, listener);
            test.awaitInboundProcessed();
            test.writer.writes.clear();
            BlockedWrite blockedWrite = test.writer.blockNextWrite(true, true);
            try {
                CountDownLatch invalidHandled = test.offerInbound(new Http2WindowUpdate(increment)
                        .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                // A PING barrier would need the held writer; this latch observes return from frame dispatch.
                assertThat(invalidHandled.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                awaitOutboundCancelled(stream);
                assertThat(blockedWrite.entered.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertStreamResets(test, stream.streamId(), errorCode(increment), 1);
                assertThat(listener.headers, hasSize(0));
                assertThat(listener.resets, hasSize(0));

                blockedWrite.release();
                assertThat(test.transportClosed.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                awaitStreamRetired(test, stream);
                assertStreamResets(test, stream.streamId(), errorCode(increment), 1);
                assertThat(listener.headers, hasSize(0));
                assertThat(listener.resets, hasSize(0));
                assertThat(listener.publishedResetCounts, hasSize(0));
            } finally {
                blockedWrite.release();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"0,false", "0,true", "2147483647,false", "2147483647,true"})
    void deferredResetIsCancelledWhileWriterRemainsHeld(int increment, boolean closeConnection) throws Exception {
        try (TestConnection test = new TestConnection()) {
            ResetListener listener = new ResetListener(test);
            Http2ClientStream stream = test.openStream(false, listener);
            Http2ClientStream sibling = test.openStream();
            test.awaitInboundProcessed();
            test.writer.writes.clear();

            BlockedWrite blockedWrite = test.writer.blockNextWrite(false, true);
            FutureTask<Void> heldWrite = new FutureTask<>(() -> {
                sibling.writeData(BufferData.create("pending"), false);
                return null;
            });
            FutureTask<Void> connectionClose = new FutureTask<>(() -> {
                test.closeTransport();
                return null;
            });
            Thread dataWriter = Thread.ofVirtual().start(heldWrite);
            Thread connectionCloser = Thread.ofVirtual().unstarted(connectionClose);
            try {
                assertThat(blockedWrite.entered.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                CountDownLatch invalidHandled = test.offerInbound(new Http2WindowUpdate(increment)
                        .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                // A PING barrier would need the held writer; this latch observes return from frame dispatch.
                assertThat(invalidHandled.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                awaitOutboundCancelled(stream);
                Http2Exception failure = assertThrows(Http2Exception.class, () -> stream.readHeaders(WAIT_TIMEOUT));
                assertThat(failure.code(), is(errorCode(increment)));
                assertStreamResets(test, stream.streamId(), errorCode(increment), 0);
                assertThat(listener.headers, hasSize(0));
                assertThat(listener.resets, hasSize(0));

                if (closeConnection) {
                    connectionCloser.start();
                    connectionClose.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                    assertThat(test.transportClosed.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                } else {
                    test.offerInbound(new Http2RstStream(Http2ErrorCode.CANCEL)
                                              .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                    test.offerInbound(new Http2RstStream(Http2ErrorCode.CANCEL)
                                              .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                    test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));
                    assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                }

                // Core tests verify native worker interruption/exit; client retirement must not await this writer.
                awaitStreamRetired(test, stream);
                assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
                assertThat(blockedWrite.releaseWrite.getCount(), is(1L));
                assertThat(heldWrite.isDone(), is(false));
                assertThat(listener.headers, hasSize(0));
                assertThat(listener.resets, hasSize(0));
                assertStreamResets(test, stream.streamId(), errorCode(increment), 0);
                assertThat(assertThrows(Http2Exception.class, () -> stream.readHeaders(WAIT_TIMEOUT)), sameInstance(failure));
                assertTrailersFailure(stream, failure);

                blockedWrite.release();
                heldWrite.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                if (!closeConnection) {
                    test.awaitInboundProcessed();
                    assertThat(test.connection.stream(sibling.streamId()), sameInstance(sibling));
                    assertThat(sibling.read().available(), is(0));
                    assertThat(test.transportClosed.getCount(), is(1L));
                }
                assertStreamResets(test, stream.streamId(), errorCode(increment), 0);
                assertThat(listener.headers, hasSize(0));
                assertThat(listener.resets, hasSize(0));
                assertThat(listener.publishedResetCounts, hasSize(0));
            } finally {
                blockedWrite.release();
                dataWriter.interrupt();
                connectionCloser.interrupt();
                assertThat(dataWriter.join(WAIT_TIMEOUT), is(true));
                if (connectionCloser.getState() != Thread.State.NEW) {
                    assertThat(connectionCloser.join(WAIT_TIMEOUT), is(true));
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, WindowSize.MAX_WIN_SIZE})
    void deferredResetPublishesAndNotifiesOnceAfterWriterReleased(int increment) throws Exception {
        try (TestConnection test = new TestConnection()) {
            ResetListener listener = new ResetListener(test);
            Http2ClientStream stream = test.openStream(false, listener);
            Http2ClientStream sibling = test.openStream();
            test.awaitInboundProcessed();
            test.writer.writes.clear();

            BlockedWrite blockedWrite = test.writer.blockNextWrite(false, true);
            FutureTask<Void> heldWrite = new FutureTask<>(() -> {
                sibling.writeData(BufferData.create("pending"), false);
                return null;
            });
            Thread dataWriter = Thread.ofVirtual().start(heldWrite);
            try {
                assertThat(blockedWrite.entered.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                CountDownLatch invalidHandled = test.offerInbound(new Http2WindowUpdate(increment)
                        .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                // A PING barrier would need the held writer; this latch observes return from frame dispatch.
                assertThat(invalidHandled.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                awaitOutboundCancelled(stream);

                // Repeated invalid updates must not publish or notify twice.
                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));
                assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                Http2Exception failure = assertThrows(Http2Exception.class, () -> stream.readHeaders(WAIT_TIMEOUT));
                assertThat(failure.code(), is(errorCode(increment)));
                assertThat(blockedWrite.releaseWrite.getCount(), is(1L));
                assertThat(heldWrite.isDone(), is(false));
                assertStreamResets(test, stream.streamId(), errorCode(increment), 0);
                assertThat(listener.headers, hasSize(0));
                assertThat(listener.resets, hasSize(0));

                blockedWrite.release();
                heldWrite.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(listener.notified.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                awaitStreamRetired(test, stream);
                test.awaitInboundProcessed();
                assertStreamResets(test, stream.streamId(), errorCode(increment), 1);
                assertThat(listener.headers, hasSize(1));
                assertThat(listener.headers.getFirst().streamId(), is(stream.streamId()));
                assertThat(listener.resets, hasSize(1));
                assertThat(listener.resets.getFirst().errorCode(), is(errorCode(increment)));
                assertThat("both notifications follow transport publication",
                           listener.publishedResetCounts, is(List.of(1L, 1L)));
                assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
                assertTrailersFailure(stream, failure);
                assertThat(test.connection.stream(sibling.streamId()), sameInstance(sibling));
                assertThat(sibling.read().available(), is(0));
                assertThat(test.transportClosed.getCount(), is(1L));
            } finally {
                blockedWrite.release();
                dataWriter.interrupt();
                assertThat(dataWriter.join(WAIT_TIMEOUT), is(true));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, WindowSize.MAX_WIN_SIZE})
    void peerResetAfterInvalidUpdateDoesNotDiscardCompletedResponse(int increment) throws Exception {
        try (TestConnection test = new TestConnection()) {
            CopyOnWriteArrayList<Http2RstStream> sentResets = new CopyOnWriteArrayList<>();
            Http2FrameListener sendListener = new Http2FrameListener() {
                @Override
                public void frame(SocketContext ctx, int streamId, Http2RstStream rstStream) {
                    sentResets.add(rstStream);
                }
            };
            Http2ClientStream stream = test.openStream(false, sendListener);
            Http2ClientStream sibling = test.openStream(true);
            Http2ClientStream activeWriter = test.openStream();
            test.awaitInboundProcessed();
            test.writer.writes.clear();

            BlockedWrite blockedWrite = test.writer.blockNextWrite(false, true);
            FutureTask<Void> heldWrite = new FutureTask<>(() -> {
                activeWriter.writeData(BufferData.create("pending"), false);
                return null;
            });
            Thread dataWriter = Thread.ofVirtual().start(heldWrite);
            try {
                assertThat(blockedWrite.entered.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                CountDownLatch responseHandled = offerCompletedResponseWithTrailers(test, stream);
                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                test.offerInbound(new Http2RstStream(Http2ErrorCode.CANCEL)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                // A duplicate peer reset must not schedule a second close or a local reset.
                test.offerInbound(new Http2RstStream(Http2ErrorCode.CANCEL)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));
                assertThat(responseHandled.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));

                // The sibling response proves the peer RST was processed before either reader below runs.
                assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                assertCompleteResponseWithTrailers(stream);
                assertThat(blockedWrite.releaseWrite.getCount(), is(1L));
                assertThat(heldWrite.isDone(), is(false));
                awaitStreamRetired(test, stream);
                assertStreamResets(test, stream.streamId(), errorCode(increment), 0);

                blockedWrite.release();
                heldWrite.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                // RFC 9113: receiving a peer RST closes A; do not send a second RST in response.
                assertStreamResets(test, stream.streamId(), errorCode(increment), 0);
                assertThat(sentResets, hasSize(0));
                assertThat(test.connection.stream(sibling.streamId()), sameInstance(sibling));
                assertThat(sibling.read().available(), is(0));
            } finally {
                blockedWrite.release();
                dataWriter.interrupt();
                dataWriter.join(WAIT_TIMEOUT);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, WindowSize.MAX_WIN_SIZE})
    void peerResetWhileFinalDataWriteHeldDoesNotPublishLocalReset(int increment) throws Exception {
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream stream = test.openStream();
            Http2ClientStream sibling = test.openStream(true);
            test.awaitInboundProcessed();
            test.writer.writes.clear();

            BlockedWrite blockedWrite = test.writer.blockNextWrite(false, true);
            FutureTask<Void> upload = new FutureTask<>(() -> {
                stream.writeData(BufferData.create("request body"), true);
                return null;
            });
            Thread uploader = Thread.ofVirtual().start(upload);
            try {
                assertThat(blockedWrite.entered.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                CountDownLatch responseHandled = offerCompletedResponseWithTrailers(test, stream);
                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                test.offerInbound(new Http2RstStream(Http2ErrorCode.CANCEL)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));
                assertThat(responseHandled.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));

                assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                assertCompleteResponseWithTrailers(stream);
                assertThat(blockedWrite.releaseWrite.getCount(), is(1L));
                assertThat(upload.isDone(), is(false));

                blockedWrite.release();
                upload.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                awaitStreamRetired(test, stream);
                test.awaitInboundProcessed();
                assertStreamResets(test, stream.streamId(), errorCode(increment), 0);
                assertThat(test.connection.stream(sibling.streamId()), sameInstance(sibling));
                assertThat(sibling.read().available(), is(0));
            } finally {
                blockedWrite.release();
                uploader.interrupt();
                uploader.join(WAIT_TIMEOUT);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"0,false", "0,true", "2147483647,false", "2147483647,true"})
    void peerResetPreservesQueuedResponseAndClosesProtocolState(int increment, boolean hasTrailers) throws Exception {
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream stream = test.openStream(true);
            Http2ClientStream sibling = test.openStream(true);
            Http2ClientStream activeWriter = test.openStream();
            WritableHeaders<?> headers = WritableHeaders.create();
            if (hasTrailers) {
                headers.set(HeaderNames.TRAILER, "x-trailer");
            }
            test.offerInbound(responseFrame(stream.streamId(), Http2Headers.create(headers).status(Status.OK_200), false));
            assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            test.awaitInboundProcessed();
            assertThat(stream.streamState(), is(Http2StreamState.HALF_CLOSED_LOCAL));
            test.writer.writes.clear();

            BlockedWrite blockedWrite = test.writer.blockNextWrite(false, true);
            FutureTask<Void> heldWrite = new FutureTask<>(() -> {
                activeWriter.writeData(BufferData.create("pending"), false);
                return null;
            });
            Thread dataWriter = Thread.ofVirtual().start(heldWrite);
            try {
                assertThat(blockedWrite.entered.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                CountDownLatch responseQueued = test.offerInbound(responseDataFrame(stream.streamId(),
                                                                                   "queued response",
                                                                                   !hasTrailers));
                if (hasTrailers) {
                    WritableHeaders<?> trailers = WritableHeaders.create();
                    trailers.set(HeaderNames.create("x-trailer"), "complete");
                    responseQueued = test.offerInbound(responseFrame(stream.streamId(),
                                                                     Http2Headers.create(trailers), true));
                }
                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                test.offerInbound(new Http2RstStream(Http2ErrorCode.CANCEL)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));
                assertThat(responseQueued.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));

                // The sibling proves the peer RST was handled before the queued body is consumed.
                assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
                assertThat(blockedWrite.releaseWrite.getCount(), is(1L));
                BufferData body = stream.read();
                assertThat(body.readString(body.available()), is("queued response"));
                assertThat(stream.read().available(), is(0));
                if (hasTrailers) {
                    Headers receivedTrailers = stream.trailers().get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                    assertThat(receivedTrailers.get(HeaderNames.create("x-trailer")).get(), is("complete"));
                }

                blockedWrite.release();
                heldWrite.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                awaitStreamRetired(test, stream);
                assertStreamResets(test, stream.streamId(), errorCode(increment), 0);
                assertThat(test.connection.stream(sibling.streamId()), sameInstance(sibling));
            } finally {
                blockedWrite.release();
                dataWriter.interrupt();
                dataWriter.join(WAIT_TIMEOUT);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, WindowSize.MAX_WIN_SIZE})
    void peerResetDiscardsQueuedStreamWindowUpdate(int increment) throws Exception {
        try (TestConnection test = new TestConnection()) {
            // B's request stays open, so a WINDOW_UPDATE(B) is valid after its response ends.
            Http2ClientStream sibling = test.openStream();
            Http2ClientStream activeWriter = test.openStream();
            Http2ClientStream stream = test.openStream();
            test.offerInbound(responseFrame(stream.streamId(), responseHeaders(), false));
            assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            test.awaitInboundProcessed();
            test.writer.writes.clear();

            BlockedWrite blockedWrite = test.writer.blockNextWrite(false, true);
            FutureTask<Void> heldWrite = new FutureTask<>(() -> {
                activeWriter.writeData(BufferData.create("pending"), false);
                return null;
            });
            Thread dataWriter = Thread.ofVirtual().start(heldWrite);
            try {
                assertThat(blockedWrite.entered.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                // This write returns while C owns serialization: the update was accepted into the pending queue.
                test.connection.writer().write(new Http2WindowUpdate(7)
                                                       .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                assertThat(blockedWrite.releaseWrite.getCount(), is(1L));
                assertThat(windowUpdateCredit(test, stream.streamId()), is(0L));

                CountDownLatch responseQueued = test.offerInbound(responseDataFrame(stream.streamId(), "complete", true));
                test.offerInbound(new Http2WindowUpdate(increment)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                test.offerInbound(new Http2RstStream(Http2ErrorCode.CANCEL)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));
                assertThat(responseQueued.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));

                assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                assertThat(blockedWrite.releaseWrite.getCount(), is(1L));
                BufferData body = stream.read();
                assertThat(body.readString(body.available()), is("complete"));
                assertThat(stream.read().available(), is(0));

                blockedWrite.release();
                heldWrite.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                // A captured B update proves the writer drained its earlier pending updates first.
                test.connection.writer().write(new Http2WindowUpdate(11)
                                                       .toFrameData(null, sibling.streamId(), Http2Flag.NoFlags.create()));
                awaitWindowUpdateCredit(test, sibling.streamId(), 11L);
                awaitStreamRetired(test, stream);
                assertThat(windowUpdateCredit(test, stream.streamId()), is(0L));
                assertStreamResets(test, stream.streamId(), errorCode(increment), 0);
                assertThat(test.connection.stream(sibling.streamId()), sameInstance(sibling));
                assertThat(sibling.read().available(), is(0));
            } finally {
                blockedWrite.release();
                dataWriter.interrupt();
                dataWriter.join(WAIT_TIMEOUT);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"0,HEADERS", "2147483647,HEADERS", "0,DATA", "2147483647,DATA", "0,EMPTY_DATA", "2147483647,EMPTY_DATA"})
    void invalidUpdateFinishesWhenFinalRequestPublicationFails(int increment, FinalRequestFrame finalFrame) throws Exception {
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream sibling = test.openStream(true);
            Http2ClientStream stream = finalFrame == FinalRequestFrame.HEADERS
                    ? test.connection.createStream(STREAM_CONFIG,
                                                   test.config,
                                                   Http2FrameListener.create(List.of()),
                                                   Http2FrameListener.create(List.of()))
                    : test.openStream();
            test.awaitInboundProcessed();
            test.writer.writes.clear();
            BlockedWrite blockedWrite = test.writer.blockNextWrite(true, true);
            FutureTask<UncheckedIOException> upload = new FutureTask<>(
                    () -> assertThrows(UncheckedIOException.class, () -> writeFinalRequestFrame(stream, finalFrame)));
            CountDownLatch updateFinished = new CountDownLatch(1);
            FutureTask<Void> update = new FutureTask<>(() -> {
                try {
                    stream.windowUpdate(new Http2WindowUpdate(increment));
                    return null;
                } finally {
                    updateFinished.countDown();
                }
            });
            Thread uploader = Thread.ofVirtual().start(upload);
            Thread updater = Thread.ofVirtual().unstarted(update);
            try {
                assertThat(blockedWrite.entered.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                WritableHeaders<?> headers = WritableHeaders.create();
                headers.set(HeaderNames.TRAILER, "x-trailer");
                test.offerInbound(responseFrame(stream.streamId(), Http2Headers.create(headers).status(Status.OK_200), false));
                test.offerInbound(responseDataFrame(stream.streamId(), "complete response", false));
                WritableHeaders<?> trailers = WritableHeaders.create();
                trailers.set(HeaderNames.create("x-trailer"), "complete");
                CountDownLatch responseHandled = test.offerInbound(responseFrame(stream.streamId(),
                                                                                Http2Headers.create(trailers),
                                                                                true));
                assertThat(responseHandled.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                updater.start();
                awaitWaitingOrDecided(updater, updateFinished);
                assertThat(blockedWrite.releaseWrite.getCount(), is(1L));

                blockedWrite.release();
                UncheckedIOException failure = upload.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(failure.getCause().getMessage(), is("Injected reset transport failure"));
                try {
                    update.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                } catch (ExecutionException e) {
                    // Reset publication can reach the failed writer before the stream receives connection failure.
                    assertThat(e.getCause(), instanceOf(IllegalStateException.class));
                    assertThat(e.getCause().getMessage(), is("HTTP/2 connection writer has failed"));
                    assertThat(e.getCause().getCause(), sameInstance(failure));
                }
                assertThat(test.transportClosed.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                BufferData body = stream.read();
                assertThat(body.readString(body.available()), is("complete response"));
                assertThat(stream.read().available(), is(0));
                Headers receivedTrailers = stream.trailers().get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(receivedTrailers.get(HeaderNames.create("x-trailer")).get(), is("complete"));
                assertNoResetOrGoAway(test);
                assertThrows(Http2Exception.class, () -> sibling.readHeaders(WAIT_TIMEOUT));
            } finally {
                blockedWrite.release();
                uploader.interrupt();
                updater.interrupt();
                uploader.join(WAIT_TIMEOUT);
                if (updater.getState() != Thread.State.NEW) {
                    updater.join(WAIT_TIMEOUT);
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"0,DATA", "2147483647,DATA", "0,EMPTY_DATA", "2147483647,EMPTY_DATA"})
    void invalidUpdateRetriesResetWhenFinalDataAccountingFails(int increment, FinalRequestFrame finalFrame) throws Exception {
        AtomicReference<Thread> uploadThread = new AtomicReference<>();
        CountDownLatch accountingStarted = new CountDownLatch(1);
        CountDownLatch releaseAccounting = new CountDownLatch(1);
        IllegalStateException accountingFailure = new IllegalStateException("Injected outbound accounting failure");
        try (TestConnection test = new TestConnection(connectionFlowControl -> {
            ConnectionFlowControl decorated = spy(connectionFlowControl);
            doAnswer(invocation -> {
                StreamFlowControl streamFlowControl = spy((StreamFlowControl) invocation.callRealMethod());
                FlowControl.Outbound outbound = streamFlowControl.outbound();
                FlowControl.Outbound gatedOutbound = mock(FlowControl.Outbound.class, delegatesTo(outbound));
                doAnswer(accounting -> {
                    if (Thread.currentThread() == uploadThread.get()) {
                        accountingStarted.countDown();
                        assertThat(releaseAccounting.await(WAIT_TIMEOUT.multipliedBy(6).toMillis(), TimeUnit.MILLISECONDS),
                                   is(true));
                        throw accountingFailure;
                    }
                    outbound.decrementWindowSize(accounting.getArgument(0));
                    return null;
                }).when(gatedOutbound).decrementWindowSize(anyInt());
                doReturn(gatedOutbound).when(streamFlowControl).outbound();
                return streamFlowControl;
            }).when(decorated).createStreamFlowControl(anyInt(), anyInt(), anyInt());
            return decorated;
        })) {
            Http2ClientStream sibling = test.openStream(true);
            Http2ClientStream stream = test.openStream();
            test.awaitInboundProcessed();
            test.writer.writes.clear();
            FutureTask<IllegalStateException> upload = new FutureTask<>(() -> {
                uploadThread.set(Thread.currentThread());
                return assertThrows(IllegalStateException.class, () -> writeFinalRequestFrame(stream, finalFrame));
            });
            CountDownLatch updateFinished = new CountDownLatch(1);
            FutureTask<Void> update = new FutureTask<>(() -> {
                try {
                    stream.windowUpdate(new Http2WindowUpdate(increment));
                    return null;
                } finally {
                    updateFinished.countDown();
                }
            });
            Thread uploader = Thread.ofVirtual().start(upload);
            Thread updater = Thread.ofVirtual().unstarted(update);
            try {
                assertThat(accountingStarted.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertThat(offerCompletedResponseWithTrailers(test, stream).await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                           is(true));
                updater.start();
                awaitWaitingOrDecided(updater, updateFinished);
                assertThat(update.isDone(), is(false));
                assertThat(test.writer.writes, hasSize(0));

                releaseAccounting.countDown();
                assertThat(upload.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), sameInstance(accountingFailure));
                update.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                test.awaitInboundProcessed();
                assertStreamResets(test, stream.streamId(), errorCode(increment), 1);
                assertThat(test.writer.frames().stream().filter(frame -> frame.header().type() == Http2FrameType.DATA).count(),
                           is(0L));
                assertThat(test.transportClosed.getCount(), is(1L));
                assertCompleteResponseWithTrailers(stream);
                test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));
                assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                assertThat(sibling.read().available(), is(0));
            } finally {
                releaseAccounting.countDown();
                uploader.interrupt();
                updater.interrupt();
                uploader.join(WAIT_TIMEOUT);
                if (updater.getState() != Thread.State.NEW) {
                    updater.join(WAIT_TIMEOUT);
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"HEADERS,false", "HEADERS,true", "DATA,false", "DATA,true"})
    void closingReleasesUpdateWaitingForFinalRequestPublication(FinalRequestFrame finalFrame,
                                                               boolean closeConnection) throws Exception {
        try (TestConnection test = new TestConnection()) {
            Http2ClientStream sibling = test.openStream(true);
            Http2ClientStream stream = finalFrame == FinalRequestFrame.HEADERS
                    ? test.connection.createStream(STREAM_CONFIG,
                                                   test.config,
                                                   Http2FrameListener.create(List.of()),
                                                   Http2FrameListener.create(List.of()))
                    : test.openStream();
            test.awaitInboundProcessed();
            test.writer.writes.clear();
            BlockedWrite blockedWrite = test.writer.blockNextWrite(false, true);
            FutureTask<Void> upload = new FutureTask<>(() -> {
                writeFinalRequestFrame(stream, finalFrame);
                return null;
            });
            CountDownLatch updateFinished = new CountDownLatch(1);
            FutureTask<Void> update = new FutureTask<>(() -> {
                try {
                    stream.windowUpdate(new Http2WindowUpdate(0));
                    return null;
                } finally {
                    updateFinished.countDown();
                }
            });
            Thread uploader = Thread.ofVirtual().start(upload);
            Thread updater = Thread.ofVirtual().unstarted(update);
            try {
                assertThat(blockedWrite.entered.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertThat(offerCompletedResponseWithTrailers(test, stream).await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                           is(true));
                updater.start();
                awaitWaitingOrDecided(updater, updateFinished);
                assertThat(update.isDone(), is(false));
                if (closeConnection) {
                    test.closeTransport();
                } else {
                    stream.close();
                }
                // Closing must release the update independently of the still-blocked final transport call.
                update.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(blockedWrite.releaseWrite.getCount(), is(1L));
                assertThat(upload.isDone(), is(false));
                assertNoResetOrGoAway(test);

                blockedWrite.release();
                upload.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertNoResetOrGoAway(test);
                if (closeConnection) {
                    assertThat(test.transportClosed.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                    assertCompleteResponseWithTrailers(stream);
                    UncheckedIOException connectionFailure = assertThrows(UncheckedIOException.class,
                            () -> sibling.readHeaders(WAIT_TIMEOUT));
                    assertThat(connectionFailure.getCause().getMessage(), is("Test transport closed"));
                } else {
                    test.offerInbound(responseFrame(sibling.streamId(), responseHeaders(), true));
                    assertThat(sibling.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                    assertThat(sibling.read().available(), is(0));
                    test.awaitInboundProcessed();
                    assertNoResetOrGoAway(test);
                }
            } finally {
                blockedWrite.release();
                uploader.interrupt();
                updater.interrupt();
                uploader.join(WAIT_TIMEOUT);
                if (updater.getState() != Thread.State.NEW) {
                    updater.join(WAIT_TIMEOUT);
                }
            }
        }
    }

    @Test
    void updateRacingResponseCompletionPreservesCompletedResponse() throws Exception {
        CountDownLatch incremented = new CountDownLatch(1);
        CountDownLatch releaseIncrement = new CountDownLatch(1);
        try (TestConnection test = new TestConnection(connectionFlowControl -> {
            ConnectionFlowControl decorated = spy(connectionFlowControl);
            doAnswer(invocation -> {
                StreamFlowControl streamFlowControl = spy((StreamFlowControl) invocation.callRealMethod());
                FlowControl.Outbound outbound = streamFlowControl.outbound();
                FlowControl.Outbound gatedOutbound = mock(FlowControl.Outbound.class, delegatesTo(outbound));
                doAnswer(incrementInvocation -> {
                    long result = outbound.incrementStreamWindowSize(incrementInvocation.getArgument(0));
                    incremented.countDown();
                    // Outlast the controller's coordination waits and response-body read timeout.
                    assertThat(releaseIncrement.await(WAIT_TIMEOUT.multipliedBy(6).toMillis(), TimeUnit.MILLISECONDS),
                               is(true));
                    return result;
                }).when(gatedOutbound).incrementStreamWindowSize(WindowSize.MAX_WIN_SIZE);
                doReturn(gatedOutbound).when(streamFlowControl).outbound();
                return streamFlowControl;
            }).when(decorated).createStreamFlowControl(anyInt(), anyInt(), anyInt());
            return decorated;
        })) {
            Http2ClientStream stream = test.openStream(true);
            test.offerInbound(responseFrame(stream.streamId(), responseHeaders(), false));
            test.offerInbound(responseDataFrame(stream.streamId(), "response body", true));
            test.awaitInboundProcessed();
            assertThat(stream.streamState(), is(Http2StreamState.HALF_CLOSED_LOCAL));
            test.writer.writes.clear();

            try {
                test.offerInbound(new Http2WindowUpdate(WindowSize.MAX_WIN_SIZE)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                assertThat(incremented.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                BufferData receivedContent = stream.read();
                assertThat(receivedContent.readString(receivedContent.available()), is("response body"));
                assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
                test.writer.writes.clear();
                releaseIncrement.countDown();
                test.awaitInboundProcessed();

                assertNoResetOrGoAway(test);
                assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                assertThat(stream.read().available(), is(0));
            } finally {
                releaseIncrement.countDown();
            }
        }
    }


    @Test
    void conditionalResetPreservesTypedFailureForWriterAlreadyWokenByCoreClosure() throws Exception {
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch releaseFailure = new CountDownLatch(1);
        CompletableFuture<Http2Exception> nativeClosure = new CompletableFuture<>();
        try (TestConnection test = new TestConnection(connectionFlowControl -> {
            ConnectionFlowControl decorated = spy(connectionFlowControl);
            doAnswer(invocation -> {
                StreamFlowControl owner = spy((StreamFlowControl) invocation.callRealMethod());
                FlowControl.Outbound nativeOutbound = owner.outbound();
                FlowControl.Outbound observed = mock(FlowControl.Outbound.class, delegatesTo(nativeOutbound));
                doAnswer(ignored -> {
                    waiting.countDown();
                    try {
                        nativeOutbound.blockTillUpdate();
                    } catch (Http2Exception failure) {
                        nativeClosure.complete(failure);
                        assertThat(releaseFailure.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                        throw failure;
                    }
                    return null;
                }).when(observed).blockTillUpdate();
                doReturn(observed).when(owner).outbound();
                doAnswer(cancellation -> {
                    // Let the native waiter capture generic closure before typed cancellation replaces it.
                    nativeClosure.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                    return cancellation.callRealMethod();
                }).when(owner).cancelOutbound(any(Http2Exception.class));
                return owner;
            }).when(decorated).createStreamFlowControl(anyInt(), anyInt(), anyInt());
            return decorated;
        })) {
            Http2ClientStream stream = test.openStream();
            test.offerInbound(responseFrame(stream.streamId(), responseHeaders(), true));
            assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
            test.awaitInboundProcessed();
            stream.flowControl().outbound().resetStreamWindowSize(0);
            FutureTask<Http2Exception> upload = new FutureTask<>(() -> assertThrows(Http2Exception.class,
                    () -> stream.writeData(BufferData.create("body"), true)));
            Thread uploader = Thread.ofVirtual().start(upload);
            try {
                assertThat(waiting.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                test.offerInbound(new Http2WindowUpdate(0)
                                          .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                Http2Exception generic = nativeClosure.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(generic.code(), is(Http2ErrorCode.STREAM_CLOSED));
                awaitStreamRetired(test, stream);
                Http2Exception typed = assertThrows(Http2Exception.class,
                        () -> stream.flowControl().outbound().getRemainingWindowSize());
                assertThat(typed.code(), is(Http2ErrorCode.CANCEL));
                assertThat(typed, not(sameInstance(generic)));
                releaseFailure.countDown();
                assertThat(upload.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), sameInstance(typed));
                assertThat(assertThrows(Http2Exception.class,
                        () -> stream.writeData(BufferData.create("retry"), false)), sameInstance(typed));
                assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                assertStreamResets(test, stream.streamId(), Http2ErrorCode.PROTOCOL, 1);
            } finally {
                releaseFailure.countDown();
                uploader.interrupt();
                assertThat(uploader.join(WAIT_TIMEOUT), is(true));
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"CANCEL", "STREAM_CLOSED"})
    void genuineAccountingFailureIsNotReplacedByConcurrentTypedCancellation(Http2ErrorCode code) throws Exception {
        AtomicReference<Http2ClientStream> target = new AtomicReference<>();
        Http2Exception genuine = new Http2Exception(code, "genuine accounting failure");
        try (TestConnection test = new TestConnection(connectionFlowControl -> {
            ConnectionFlowControl decorated = spy(connectionFlowControl);
            doAnswer(invocation -> {
                StreamFlowControl owner = spy((StreamFlowControl) invocation.callRealMethod());
                FlowControl.Outbound observed = mock(FlowControl.Outbound.class, delegatesTo(owner.outbound()));
                doAnswer(ignored -> {
                    target.get().cancel();
                    throw genuine;
                }).when(observed).decrementWindowSize(1);
                doReturn(observed).when(owner).outbound();
                return owner;
            }).when(decorated).createStreamFlowControl(anyInt(), anyInt(), anyInt());
            return decorated;
        })) {
            Http2ClientStream stream = test.openStream();
            target.set(stream);
            assertThat(assertThrows(Http2Exception.class,
                    () -> stream.writeData(BufferData.create("x"), true)), sameInstance(genuine));
            Http2Exception cancellation = assertThrows(Http2Exception.class,
                    () -> stream.flowControl().outbound().getRemainingWindowSize());
            assertThat(cancellation.code(), is(Http2ErrorCode.CANCEL));
            assertThat(cancellation, not(sameInstance(genuine)));
            assertThat(assertThrows(Http2Exception.class,
                    () -> stream.writeData(BufferData.create("retry"), false)), sameInstance(cancellation));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void conditionalClosureCannotEscapeTypedFailureDuringConcurrentCancellation(boolean connectionClose) throws Exception {
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch releaseSnapshot = new CountDownLatch(1);
        CountDownLatch releaseFailure = new CountDownLatch(1);
        CompletableFuture<Boolean> snapshotOpen = new CompletableFuture<>();
        CompletableFuture<Http2Exception> nativeClosure = new CompletableFuture<>();
        AtomicReference<Thread> cancellingThread = new AtomicReference<>();
        AtomicBoolean inspectSnapshot = new AtomicBoolean(true);
        try (TestConnection test = new TestConnection(connectionFlowControl -> {
            ConnectionFlowControl decorated = spy(connectionFlowControl);
            doAnswer(invocation -> {
                StreamFlowControl owner = spy((StreamFlowControl) invocation.callRealMethod());
                FlowControl.Outbound nativeOutbound = owner.outbound();
                FlowControl.Outbound observed = mock(FlowControl.Outbound.class, delegatesTo(nativeOutbound));
                doAnswer(ignored -> {
                    if (Thread.currentThread() == cancellingThread.get() && inspectSnapshot.compareAndSet(true, false)) {
                        try {
                            int remaining = nativeOutbound.getRemainingWindowSize();
                            snapshotOpen.complete(true);
                            assertThat(releaseSnapshot.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                            return remaining;
                        } catch (Http2Exception failure) {
                            snapshotOpen.complete(false);
                            throw failure;
                        }
                    }
                    return nativeOutbound.getRemainingWindowSize();
                }).when(observed).getRemainingWindowSize();
                doAnswer(ignored -> {
                    waiting.countDown();
                    try {
                        nativeOutbound.blockTillUpdate();
                    } catch (Http2Exception failure) {
                        nativeClosure.complete(failure);
                        assertThat(releaseFailure.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                        throw failure;
                    }
                    return null;
                }).when(observed).blockTillUpdate();
                doReturn(observed).when(owner).outbound();
                doAnswer(cancellation -> {
                    // Ensure an uploader owns the generic exception before any typed replacement.
                    nativeClosure.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                    return cancellation.callRealMethod();
                }).when(owner).cancelOutbound(any(Http2Exception.class));
                return owner;
            }).when(decorated).createStreamFlowControl(anyInt(), anyInt(), anyInt());
            return decorated;
        })) {
            Http2ClientStream stream = test.openStream();
            test.awaitInboundProcessed();
            stream.flowControl().outbound().resetStreamWindowSize(0);
            FutureTask<Http2Exception> upload = new FutureTask<>(() -> assertThrows(Http2Exception.class,
                    () -> stream.writeData(BufferData.create("body"), false)));
            Thread uploader = Thread.ofVirtual().start(upload);
            BlockedWrite finalWrite = test.writer.blockNextWrite(false, true);
            FutureTask<Void> finalPublication = new FutureTask<>(() -> {
                stream.writeData(BufferData.empty(), true);
                return null;
            });
            Thread finalWriter = Thread.ofVirtual().unstarted(finalPublication);
            Http2Exception connectionFailure = new Http2Exception(Http2ErrorCode.INTERNAL, "connection failed during reset");
            FutureTask<Void> cancellation = new FutureTask<>(() -> {
                cancellingThread.set(Thread.currentThread());
                if (connectionClose) {
                    stream.connectionClosed(connectionFailure);
                } else {
                    stream.rstStream(new Http2RstStream(Http2ErrorCode.CANCEL));
                }
                return null;
            });
            Thread canceller = Thread.ofVirtual().unstarted(cancellation);
            try {
                assertThat(waiting.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                finalWriter.start();
                assertThat(finalWrite.entered.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                test.offerInbound(responseFrame(stream.streamId(), responseHeaders(), true));
                CountDownLatch invalidHandled = test.offerInbound(new Http2WindowUpdate(0)
                        .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create()));
                assertThat(invalidHandled.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertThat(finalWrite.releaseWrite.getCount(), is(1L));
                canceller.start();
                snapshotOpen.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                // With the old ordering this lets the independent conditional worker close after the open snapshot.
                finalWrite.release();
                finalPublication.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                Http2Exception generic = nativeClosure.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(generic.code(), is(Http2ErrorCode.STREAM_CLOSED));
                releaseSnapshot.countDown();
                cancellation.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                Http2Exception typed = assertThrows(Http2Exception.class,
                        () -> stream.flowControl().outbound().getRemainingWindowSize());
                assertThat(typed.code(), is(Http2ErrorCode.CANCEL));
                assertThat(typed, not(sameInstance(generic)));
                releaseFailure.countDown();
                assertThat(upload.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                           sameInstance(connectionClose ? connectionFailure : typed));
                assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
                assertStreamResets(test, stream.streamId(), Http2ErrorCode.PROTOCOL, 0);
            } finally {
                finalWrite.release();
                releaseSnapshot.countDown();
                releaseFailure.countDown();
                uploader.interrupt();
                finalWriter.interrupt();
                canceller.interrupt();
                assertThat(uploader.join(WAIT_TIMEOUT), is(true));
                if (finalWriter.getState() != Thread.State.NEW) {
                    assertThat(finalWriter.join(WAIT_TIMEOUT), is(true));
                }
                if (canceller.getState() != Thread.State.NEW) {
                    assertThat(canceller.join(WAIT_TIMEOUT), is(true));
                }
            }
        }
    }

    private static Http2Exception awaitOutboundFailure(Http2ClientStream stream) throws Exception {
        FutureTask<Http2Exception> closed = new FutureTask<>(() -> assertThrows(Http2Exception.class,
                () -> stream.flowControl().outbound().blockTillUpdate()));
        Thread waiter = Thread.ofVirtual().start(closed);
        try {
            return closed.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } finally {
            waiter.interrupt();
            assertThat("native closure probe must terminate", waiter.join(WAIT_TIMEOUT), is(true));
        }
    }

    private static void awaitOutboundCancelled(Http2ClientStream stream) throws Exception {
        FutureTask<Http2Exception> cancelled = new FutureTask<>(() -> assertThrows(Http2Exception.class,
                () -> stream.flowControl().outbound().blockTillUpdate()));
        Thread waiter = Thread.ofVirtual().start(cancelled);
        try {
            Http2Exception failure = cancelled.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(failure.code(), is(Http2ErrorCode.CANCEL));
            assertThat(assertThrows(Http2Exception.class, () -> stream.flowControl().outbound().getRemainingWindowSize()),
                       sameInstance(failure));
        } finally {
            waiter.interrupt();
            assertThat("native cancellation probe must terminate", waiter.join(WAIT_TIMEOUT), is(true));
        }
    }

    private static Http2ErrorCode errorCode(int increment) {
        return increment == 0 ? Http2ErrorCode.PROTOCOL : Http2ErrorCode.FLOW_CONTROL;
    }

    private static CountDownLatch offerCompletedResponseWithTrailers(TestConnection test, Http2ClientStream stream) {
        WritableHeaders<?> headers = WritableHeaders.create();
        headers.set(HeaderNames.TRAILER, "x-trailer");
        test.offerInbound(responseFrame(stream.streamId(), Http2Headers.create(headers).status(Status.OK_200), false));
        test.offerInbound(responseDataFrame(stream.streamId(), "complete response", false));
        WritableHeaders<?> trailers = WritableHeaders.create();
        trailers.set(HeaderNames.create("x-trailer"), "complete");
        return test.offerInbound(responseFrame(stream.streamId(), Http2Headers.create(trailers), true));
    }

    private static void assertCompleteResponseWithTrailers(Http2ClientStream stream) throws Exception {
        assertThat(stream.readHeaders(WAIT_TIMEOUT).status(), is(Status.OK_200));
        BufferData body = stream.read();
        assertThat(body.readString(body.available()), is("complete response"));
        assertThat(stream.read().available(), is(0));
        Headers trailers = stream.trailers().get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        assertThat(trailers.get(HeaderNames.create("x-trailer")).get(), is("complete"));
    }

    private static void writeFinalRequestFrame(Http2ClientStream stream, FinalRequestFrame finalFrame) {
        switch (finalFrame) {
        case HEADERS -> stream.writeHeaders(Http2Headers.create(WritableHeaders.create())
                                                    .method(Method.GET)
                                                    .scheme("http")
                                                    .path("/")
                                                    .authority("localhost"), true);
        case DATA -> stream.writeData(BufferData.create("request body"), true);
        case EMPTY_DATA -> stream.writeData(BufferData.empty(), true);
        }
    }

    private static Http2Headers responseHeaders() {
        return Http2Headers.create(WritableHeaders.create()).status(Status.OK_200);
    }

    private static Http2FrameData responseFrame(int streamId, Http2Headers headers, boolean endOfStream) {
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

    private static Http2FrameData responseDataFrame(int streamId, String content, boolean endOfStream) {
        BufferData data = BufferData.create(content);
        return new Http2FrameData(Http2FrameHeader.create(data.available(),
                                                         Http2FrameTypes.DATA,
                                                         Http2Flag.DataFlags.create(endOfStream ? Http2Flag.END_OF_STREAM : 0),
                                                         streamId),
                                  data);
    }

    private static void awaitNativeCreditWait(Thread thread, FlowControl.Outbound outbound) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT_TIMEOUT.toNanos();
        do {
            Thread.State state = thread.getState();
            if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) {
                for (StackTraceElement frame : thread.getStackTrace()) {
                    if (frame.getClassName().equals(outbound.getClass().getName())
                            && frame.getMethodName().equals("blockTillUpdate")) {
                        return;
                    }
                }
            }
            TimeUnit.MILLISECONDS.sleep(1);
        } while (thread.isAlive() && System.nanoTime() < deadline);
        throw new AssertionError("Upload did not enter native flow-control credit wait: " + thread.getState());
    }

    private static void awaitBlocked(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT_TIMEOUT.toNanos();
        Thread.State observedState = thread.getState();
        while (observedState != Thread.State.WAITING
                && observedState != Thread.State.TIMED_WAITING
                && observedState != Thread.State.TERMINATED
                && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(1);
            observedState = thread.getState();
        }
        assertThat(observedState, anyOf(is(Thread.State.WAITING), is(Thread.State.TIMED_WAITING)));
    }

    private static void awaitStreamRetired(TestConnection test, Http2ClientStream stream) throws InterruptedException {
        // A PING barrier proves inbound ordering, but deferred reset publication may finish later.
        long deadline = System.nanoTime() + WAIT_TIMEOUT.toNanos();
        while (test.connection.stream(stream.streamId()) != null && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(1);
        }
        assertThat(test.connection.stream(stream.streamId()), is(nullValue()));
    }

    private static void awaitWaitingOrDecided(Thread thread, CountDownLatch decided) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT_TIMEOUT.toNanos();
        Thread.State observedState = thread.getState();
        while (decided.getCount() != 0
                && observedState != Thread.State.WAITING
                && observedState != Thread.State.TIMED_WAITING
                && observedState != Thread.State.TERMINATED
                && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(1);
            observedState = thread.getState();
        }
        assertThat(decided.getCount() == 0
                           || observedState == Thread.State.WAITING
                           || observedState == Thread.State.TIMED_WAITING, is(true));
    }

    private static void assertTrailersFailure(Http2ClientStream stream, Http2Exception failure) {
        ExecutionException exception = assertThrows(ExecutionException.class,
                () -> stream.trailers().get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
        assertThat(exception.getCause(), sameInstance(failure));
    }

    private static Http2Exception assertInboundAccessBeforeWriteReleased(Http2ClientStream stream,
                                                                          BlockedWrite blockedWrite) throws Exception {
        FutureTask<Http2Exception> headerRead = new FutureTask<>(
                () -> assertThrows(Http2Exception.class, () -> stream.readHeaders(WAIT_TIMEOUT)));
        FutureTask<Void> streamClose = new FutureTask<>(() -> {
            stream.close();
            return null;
        });
        Thread headerReader = Thread.ofVirtual().start(headerRead);
        Thread streamCloser = Thread.ofVirtual().start(streamClose);
        try {
            Http2Exception failure = headerRead.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            streamClose.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(blockedWrite.releaseWrite.getCount(), is(1L));
            return failure;
        } finally {
            // Release transport serialization before joining so the unfixed implementation also cleans up.
            blockedWrite.release();
            headerReader.interrupt();
            streamCloser.interrupt();
            headerReader.join(WAIT_TIMEOUT);
            streamCloser.join(WAIT_TIMEOUT);
        }
    }

    private static void assertNoResetOrGoAway(TestConnection test) {
        // Consuming a completed response can also replenish connection credit.
        for (Http2FrameData frame : test.writer.frames()) {
            Http2FrameHeader header = frame.header();
            assertThat(header.type(), not(Http2FrameType.RST_STREAM));
            assertThat(header.type(), not(Http2FrameType.GO_AWAY));
        }
    }

    private static long windowUpdateCredit(TestConnection test, int streamId) {
        long credit = 0;
        for (Http2FrameData frame : test.writer.frames()) {
            if (frame.header().type() == Http2FrameType.WINDOW_UPDATE && frame.header().streamId() == streamId) {
                credit += Http2WindowUpdate.create(frame.data()).windowSizeIncrement();
            }
        }
        return credit;
    }

    private static void awaitWindowUpdateCredit(TestConnection test, int streamId, long expectedCredit)
            throws InterruptedException {
        // Inbound processing and stream retirement can finish before queued credit reaches the transport.
        long deadline = System.nanoTime() + WAIT_TIMEOUT.toNanos();
        long capturedCredit = windowUpdateCredit(test, streamId);
        while (capturedCredit < expectedCredit && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(1);
            capturedCredit = windowUpdateCredit(test, streamId);
        }
        assertThat(capturedCredit, is(expectedCredit));
    }

    private static void assertStreamResets(TestConnection test,
                                          int streamId,
                                          Http2ErrorCode errorCode,
                                          int expectedResets) {
        int resets = 0;
        for (Http2FrameData frame : test.writer.frames()) {
            assertThat(frame.header().type(), not(Http2FrameType.GO_AWAY));
            if (frame.header().type() == Http2FrameType.RST_STREAM) {
                resets++;
                assertThat(frame.header().streamId(), is(streamId));
                assertThat(Http2RstStream.create(frame.data()).errorCode(), is(errorCode));
            }
        }
        assertThat(resets, is(expectedResets));
    }

    private static void assertResetAndRetirement(TestConnection test,
                                                 Http2ClientStream stream,
                                                 Http2ClientStream sibling,
                                                 Http2ErrorCode errorCode) {
        assertResetAndRetirement(test, stream, sibling, errorCode, 1);
    }

    private static void assertResetAndRetirement(TestConnection test,
                                                 Http2ClientStream stream,
                                                 Http2ClientStream sibling,
                                                 Http2ErrorCode errorCode,
                                                 int expectedWrites) {
        assertThat(test.writer.writes, hasSize(expectedWrites));
        BufferData reset = test.writer.writes.getLast().copy();
        Http2FrameHeader header = Http2FrameHeader.create(reset);
        assertThat(header.type(), is(Http2FrameType.RST_STREAM));
        assertThat(header.streamId(), is(stream.streamId()));
        assertThat(Http2RstStream.create(reset).errorCode(), is(errorCode));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
        assertThat(test.connection.stream(stream.streamId()), is(nullValue()));
        assertThat(test.connection.stream(sibling.streamId()), sameInstance(sibling));
    }

    private enum RequestMode {
        HEADERS_END,
        DATA_END,
        ACTIVE_UPLOAD,
        FINAL_DATA_PENDING
    }

    private enum FinalRequestFrame {
        HEADERS,
        DATA,
        EMPTY_DATA
    }

    private static final class ResetListener implements Http2FrameListener {
        private final List<Http2FrameHeader> headers = new CopyOnWriteArrayList<>();
        private final List<Http2RstStream> resets = new CopyOnWriteArrayList<>();
        private final List<Long> publishedResetCounts = new CopyOnWriteArrayList<>();
        private final CountDownLatch notified = new CountDownLatch(2);
        private final TestConnection test;

        private ResetListener(TestConnection test) {
            this.test = test;
        }

        @Override
        public void frameHeader(SocketContext ctx, int streamId, Http2FrameHeader header) {
            if (header.type() == Http2FrameType.RST_STREAM) {
                headers.add(header);
                recordPublishedResets(streamId);
                notified.countDown();
            }
        }

        @Override
        public void frame(SocketContext ctx, int streamId, Http2RstStream rstStream) {
            resets.add(rstStream);
            recordPublishedResets(streamId);
            notified.countDown();
        }

        private void recordPublishedResets(int streamId) {
            publishedResetCounts.add(test.writer.frames().stream()
                                             .filter(frame -> frame.header().type() == Http2FrameType.RST_STREAM
                                                     && frame.header().streamId() == streamId)
                                             .count());
        }
    }

    private static final class TestConnection implements AutoCloseable {
        private final CaptureWriter writer = new CaptureWriter();
        private final ExecutorService executor = Executors.newSingleThreadExecutor();
        private final LinkedBlockingQueue<InboundFrame> inboundFrames = new LinkedBlockingQueue<>();
        private final LinkedBlockingQueue<Long> completedPings = new LinkedBlockingQueue<>();
        private final HelidonSocket socket = mock(HelidonSocket.class);
        // Use immediate inbound updates so each restored byte can be checked on the wire.
        private final Http2ClientConfig config = Http2ClientConfig.builder()
                .protocolConfig(Http2ClientProtocolConfig.builder().maxFrameSize(WindowSize.DEFAULT_WIN_SIZE))
                .buildPrototype();
        private final CountDownLatch transportClosed = new CountDownLatch(1);
        private final AtomicReference<Runnable> afterConnectionClose = new AtomicReference<>();
        private final AtomicReference<RuntimeException> nextReadFailure = new AtomicReference<>();
        private final Http2ClientConnection connection;

        private long nextPingId;
        private InboundFrame previousInboundFrame;

        private TestConnection() throws InterruptedException {
            this(UnaryOperator.identity());
        }

        private TestConnection(UnaryOperator<ConnectionFlowControl> flowControlDecorator) throws InterruptedException {
            ClientConnection transport = mock(ClientConnection.class);
            WebClient webClient = mock(WebClient.class);
            when(webClient.executor()).thenReturn(executor);
            when(transport.reader()).thenReturn(DataReader.create(this::nextInboundFrame));
            when(transport.writer()).thenReturn(writer);
            when(transport.helidonSocket()).thenReturn(socket);
            doAnswer(ignored6 -> {
                transportClosed.countDown();
                Runnable afterClose = afterConnectionClose.getAndSet(null);
                if (afterClose != null) {
                    Thread.ofVirtual().start(afterClose);
                }
                return null;
            }).when(transport).closeResource();
            when(socket.socketId()).thenReturn("window-update-test");
            when(socket.childSocketId()).thenReturn("0");
            offerInbound(Http2Settings.create().toFrameData(null, 0, Http2Flag.SettingsFlags.create(0)));
            try {
                Http2ClientImpl client = new Http2ClientImpl(webClient, config);
                Http2ClientConnection decorated = new Http2ClientConnection(client, transport) {
                    private final ConnectionFlowControl decoratedFlowControl = flowControlDecorator.apply(super.flowControl());

                    @Override
                    ConnectionFlowControl flowControl() {
                        return decoratedFlowControl;
                    }
                };
                connection = Http2ClientConnection.create(decorated, client, false);
            } catch (RuntimeException | Error e) {
                executor.shutdownNow();
                throw e;
            }
            try {
                assertThat(writer.initialSettingsAckWritten.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                           is(true));
            } catch (InterruptedException | AssertionError e) {
                close();
                throw e;
            }
        }

        @Override
        public void close() {
            try {
                closeTransport();
            } finally {
                executor.shutdownNow();
            }
        }

        private UncheckedIOException closeTransport() {
            UncheckedIOException failure = new UncheckedIOException(new IOException("Test transport closed"));
            connection.failFrameProcessing(failure);
            assertThat(transportClosed.getCount(), is(0L));
            return failure;
        }

        private Http2ClientStream openStream() {
            return openStream(false);
        }

        private Http2ClientStream openStream(boolean endOfStream) {
            return openStream(endOfStream, Http2FrameListener.create(List.of()));
        }

        private Http2ClientStream openStream(boolean endOfStream, Http2FrameListener sendListener) {
            return openStream(endOfStream, sendListener, Http2FrameListener.create(List.of()));
        }

        private Http2ClientStream openStream(boolean endOfStream,
                                             Http2FrameListener sendListener,
                                             Http2FrameListener recvListener) {
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG,
                                                               config,
                                                               sendListener,
                                                               recvListener);
            stream.writeHeaders(Http2Headers.create(WritableHeaders.create())
                                        .method(Method.GET)
                                        .scheme("http")
                                        .path("/")
                                        .authority("localhost"), endOfStream);
            return stream;
        }

        private void awaitInboundProcessed() throws InterruptedException {
            long pingId = ++nextPingId;
            offerInbound(Http2Ping.create(BufferData.create(Long.BYTES).writeInt64(pingId)).toFrameData());
            assertThat(completedPings.poll(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                       is(pingId));
        }

        private CountDownLatch offerInbound(Http2FrameData frameData) {
            BufferData serialized = BufferData.create(frameData.header().write(), frameData.data().copy());
            byte[] bytes = new byte[serialized.available()];
            serialized.read(bytes);
            InboundFrame frame = new InboundFrame(bytes);
            inboundFrames.add(frame);
            return frame.handled;
        }

        private byte[] nextInboundFrame() {
            // Each supplied buffer is one whole frame. Asking for another means the prior PING handler
            // returned and released writer serialization, beyond merely capturing its ACK bytes.
            writer.acknowledgedPings.drainTo(completedPings);
            if (previousInboundFrame != null) {
                previousInboundFrame.handled.countDown();
            }
            try {
                previousInboundFrame = inboundFrames.take();
                RuntimeException readFailure = nextReadFailure.getAndSet(null);
                if (readFailure != null) {
                    throw readFailure;
                }
                return previousInboundFrame.bytes;
            } catch (InterruptedException ignored7) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    private static final class InboundFrame {
        private final byte[] bytes;
        private final CountDownLatch handled = new CountDownLatch(1);

        private InboundFrame(byte[] bytes) {
            this.bytes = bytes;
        }
    }

    private static final class CaptureWriter implements DataWriter {
        private final List<BufferData> writes = new CopyOnWriteArrayList<>();
        private final CountDownLatch initialSettingsAckWritten = new CountDownLatch(1);
        private final LinkedBlockingQueue<Long> acknowledgedPings = new LinkedBlockingQueue<>();
        private final AtomicReference<BlockedWrite> nextWriteBlock = new AtomicReference<>();

        @Override
        public void write(BufferData... buffers) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void write(BufferData buffer) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void writeNow(BufferData... buffers) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void writeNow(BufferData buffer) {
            BlockedWrite blockedWrite = nextWriteBlock.getAndSet(null);
            if (blockedWrite != null && !blockedWrite.afterCapture) {
                blockedWrite.awaitRelease();
            }
            BufferData captured = buffer.copy();
            boolean settingsAck = false;
            Long acknowledgedPing = null;
            if (captured.available() == Http2FrameHeader.LENGTH) {
                Http2FrameHeader header = Http2FrameHeader.create(captured);
                settingsAck = header.type() == Http2FrameType.SETTINGS && header.flags(Http2FrameTypes.SETTINGS).ack();
                captured.rewind();
            } else if (captured.available() == Http2FrameHeader.LENGTH + Long.BYTES) {
                Http2FrameHeader header = Http2FrameHeader.create(captured);
                if (header.type() == Http2FrameType.PING && header.flags(Http2FrameTypes.PING).ack()) {
                    acknowledgedPing = captured.readLong();
                }
                captured.rewind();
            }
            writes.add(captured);
            if (settingsAck) {
                initialSettingsAckWritten.countDown();
            }
            if (acknowledgedPing != null) {
                acknowledgedPings.add(acknowledgedPing);
            }
            if (blockedWrite != null && blockedWrite.afterCapture) {
                blockedWrite.awaitRelease();
            }
        }

        private BlockedWrite blockNextWrite(boolean fail) {
            return blockNextWrite(fail, false);
        }

        private BlockedWrite blockNextWrite(boolean fail, boolean afterCapture) {
            BlockedWrite blockedWrite = new BlockedWrite(fail, afterCapture);
            assertThat(nextWriteBlock.compareAndSet(null, blockedWrite), is(true));
            return blockedWrite;
        }

        private List<Http2FrameData> frames() {
            List<Http2FrameData> frames = new ArrayList<>();
            for (BufferData written : writes) {
                // Keep captured writes available for multiple independent credit and frame assertions.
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
        private final CountDownLatch releaseWrite = new CountDownLatch(1);
        private final boolean fail;
        private final boolean afterCapture;

        private BlockedWrite(boolean fail, boolean afterCapture) {
            this.fail = fail;
            this.afterCapture = afterCapture;
        }

        private void awaitRelease() {
            entered.countDown();
            try {
                assertThat(releaseWrite.await(WAIT_TIMEOUT.multipliedBy(6).toMillis(), TimeUnit.MILLISECONDS), is(true));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while holding a test transport write", e);
            }
            if (fail) {
                throw new UncheckedIOException(new IOException("Injected reset transport failure"));
            }
        }

        private void release() {
            releaseWrite.countDown();
        }
    }
}
