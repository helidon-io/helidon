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

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.concurrency.limits.FixedLimit;
import io.helidon.common.concurrency.limits.Limit;
import io.helidon.common.concurrency.limits.LimitAlgorithm;
import io.helidon.common.socket.SocketContext;
import io.helidon.common.uri.UriAuthority;
import io.helidon.http.DirectHandler;
import io.helidon.http.ForbiddenException;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.HttpPrologue;
import io.helidon.http.HttpTransportObserver.ConnectionObservation;
import io.helidon.http.HttpTransportObserver.Direction;
import io.helidon.http.HttpTransportObserver.Initiator;
import io.helidon.http.HttpTransportObserver.StreamOutcome;
import io.helidon.http.Method;
import io.helidon.http.NotFoundException;
import io.helidon.http.RequestException;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.http2.ConnectionFlowControl;
import io.helidon.http.http2.FlowControl;
import io.helidon.http.http2.Http2ConnectionWriter;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.http.http2.Http2StreamWriter;
import io.helidon.http.http2.Http2WindowUpdate;
import io.helidon.http.media.MediaContext;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ErrorHandling;
import io.helidon.webserver.ListenerConfig;
import io.helidon.webserver.ListenerContext;
import io.helidon.webserver.Router;
import io.helidon.webserver.ServerConnectionException;
import io.helidon.webserver.SniContext;
import io.helidon.webserver.SniMatchType;
import io.helidon.webserver.http.DirectHandlers;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http2.spi.Http2SubProtocolSelector;
import io.helidon.webserver.http2.spi.SubProtocolResult;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.hasItems;
import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class Http2ServerStreamSniTest {
    private static final int STREAM_ID = 1;
    private static final Http2ServerStream.LocallyResetStreamTracker NO_OP_RESET_TRACKER = new NoOpResetTracker();
    private static final HttpPrologue PROLOGUE = HttpPrologue.create(Http2Connection.FULL_PROTOCOL,
                                                                     Http2Connection.PROTOCOL,
                                                                     Http2Connection.PROTOCOL_VERSION,
                                                                     Method.GET,
                                                                     "/",
                                                                     true);
    private static final HttpPrologue HEAD_PROLOGUE = HttpPrologue.create(Http2Connection.FULL_PROTOCOL,
                                                                          Http2Connection.PROTOCOL,
                                                                          Http2Connection.PROTOCOL_VERSION,
                                                                          Method.HEAD,
                                                                          "/",
                                                                          true);

    @ParameterizedTest(name = "response={0}, requestComplete={1}, explicitRead={2}, asynchronousWrite={3}")
    @CsvSource({"REGULAR, false, false, false", "MAPPED_ERROR, false, false, false",
                "FILTER_CLOSE, false, false, false", "HANDLER_CLOSE, false, false, false",
                "REGULAR, true, false, false", "MAPPED_ERROR, true, false, false",
                "REGULAR, false, true, false", "REGULAR, true, true, false", "MAPPED_ERROR, false, false, true",
                "DIRECT_ERROR, false, false, false", "DIRECT_ERROR, true, false, false"})
    void routingStopsRejectedUploadsAndPreservesOrdinaryCleanup(ResponseMode responseMode,
                                                                boolean requestComplete,
                                                                boolean explicitRead,
                                                                boolean asynchronousWrite) throws InterruptedException {
        var reads = new AtomicInteger();
        var receivedBody = new AtomicReference<byte[]>();
        var status = new AtomicInteger();
        var sent = new AtomicBoolean();
        var resumed = new AtomicBoolean();
        var failure = new AtomicReference<Throwable>();
        var handlerInvoked = new AtomicBoolean();
        var requestEnded = new AtomicBoolean(requestComplete);
        var pendingStream = new AtomicReference<Http2ServerStream>();
        var closeFailure = new CloseConnectionException("Application closed the stream");
        var routing = HttpRouting.builder()
                .addFilter((chain, _, response) -> {
                    try {
                        chain.proceed();
                    } catch (Throwable thrown) {
                        failure.set(thrown);
                        throw thrown;
                    }
                    status.set(response.status().code());
                    sent.set(response.isSent());
                    resumed.set(true);
                })
                .addFilter((chain, request, _) -> {
                    if (!request.headers().contains(HeaderNames.CONTENT_LENGTH)) {
                        chain.proceed();
                        return;
                    }
                    request.streamFilter(input -> new FilterInputStream(input) {
                        @Override
                        public int read() throws IOException {
                            reads.incrementAndGet();
                            completeRequestInput(pendingStream.get(), requestEnded);
                            return super.read();
                        }

                        @Override
                        public int read(byte[] bytes, int offset, int length) throws IOException {
                            reads.incrementAndGet();
                            completeRequestInput(pendingStream.get(), requestEnded);
                            return super.read(bytes, offset, length);
                        }
                    });
                    switch (responseMode) {
                    case FILTER_CLOSE -> throw closeFailure;
                    case MAPPED_ERROR, HANDLER_CLOSE -> throw new ForbiddenException("Rejected request");
                    case REGULAR, DIRECT_ERROR -> chain.proceed();
                    }
                })
                .error(ForbiddenException.class, (_, _, _) -> {
                    handlerInvoked.set(true);
                    if (responseMode == ResponseMode.HANDLER_CLOSE) {
                        throw closeFailure;
                    }
                    throw new NotFoundException("Mapped response")
                            .header(HeaderValues.create("X-Mapped-Error", "hidden"));
                })
                .get("/", (request, response) -> {
                    if (responseMode == ResponseMode.DIRECT_ERROR) {
                        response.status(Status.NOT_FOUND_404);
                    }
                    response.send();
                    if (explicitRead) {
                        try (var input = request.content().inputStream()) {
                            receivedBody.set(input.readAllBytes());
                        }
                    }
                })
                .build();
        var fixture = new MappedErrorFixture(routing);
        when(fixture.context.listenerContext().config()).thenReturn(ListenerConfig.builder().maxPayloadSize(8).build());
        fixture.writer.completeTerminalWrites = !asynchronousWrite;
        var stream = fixture.stream(STREAM_ID);
        pendingStream.set(stream);
        stream.prologue(PROLOGUE);
        stream.headers(headersWithAuthority("api.example.com", "2"), false);
        byte[] initialData = requestComplete ? new byte[] {1, 2} : new byte[] {1};
        int dataLength = initialData.length;
        stream.flowControl().inbound().decrementWindowSize(dataLength);
        stream.data(Http2FrameHeader.create(dataLength, Http2FrameTypes.DATA,
                                             Http2Flag.DataFlags.create(requestComplete ? Http2Flag.END_OF_STREAM : 0),
                                             STREAM_ID),
                    BufferData.create(initialData), requestComplete);

        var runnerFailure = new AtomicReference<Throwable>();
        var runner = Thread.ofVirtual().start(() -> {
            try {
                stream.run();
            } catch (Throwable thrown) {
                runnerFailure.set(thrown);
            }
        });
        try {
            assertThat("Routing finishes", runner.join(Duration.ofSeconds(5)), is(true));
            if (asynchronousWrite) {
                assertThat(fixture.writer.hasPendingTerminalCallback(), is(true));
                assertThat("The request stays unread before terminal response publication", reads.get(), is(0));
                assertThat("Reset waits for the terminal response write", fixture.writer.rstStreamCount, is(0));
                assertThat("Unread input stays retained before terminal response publication",
                           fixture.budget.availableFrames(), is(15));
                fixture.writer.completeTerminalWrite();
            }
        } finally {
            try {
                completeRequestInput(stream, requestEnded);
            } finally {
                runner.interrupt();
                assertThat("The stream runner terminates", runner.join(Duration.ofSeconds(5)), is(true));
            }
        }
        fixture.streams.doMaintenance();

        assertThat("The stream runner succeeds", runnerFailure.get(), is(nullValue()));
        boolean terminal = responseMode == ResponseMode.FILTER_CLOSE || responseMode == ResponseMode.HANDLER_CLOSE;
        if (terminal) {
            assertThat("The original close request reaches the enclosing filter", failure.get(), sameInstance(closeFailure));
            assertThat(resumed.get(), is(false));
            assertThat(fixture.writer.headers, is(nullValue()));
        } else {
            if (failure.get() != null) {
                throw new AssertionError("The enclosing filter must resume normally", failure.get());
            }
            Status expectedStatus = responseMode == ResponseMode.MAPPED_ERROR || responseMode == ResponseMode.DIRECT_ERROR
                    ? Status.NOT_FOUND_404 : Status.OK_200;
            assertThat("The enclosing filter resumes normally", resumed.get(), is(true));
            assertThat(status.get(), is(expectedStatus.code()));
            assertThat(sent.get(), is(true));
            assertThat(fixture.writer.headers.status(), is(expectedStatus));
            if (responseMode == ResponseMode.MAPPED_ERROR) {
                assertThat(fixture.writer.headers.httpHeaders().first(HeaderNames.create("X-Mapped-Error")).orElseThrow(),
                           is("hidden"));
            }
        }
        assertThat(handlerInvoked.get(), is(responseMode == ResponseMode.MAPPED_ERROR || responseMode == ResponseMode.HANDLER_CLOSE));
        if (explicitRead) {
            assertThat("The handler receives the complete body after sending its response",
                       receivedBody.get(), is(new byte[] {1, 2}));
        } else if (!requestComplete && (responseMode == ResponseMode.REGULAR || responseMode == ResponseMode.DIRECT_ERROR)) {
            assertThat("Ordinary responses retain transport consumption", reads.get() > 0, is(true));
        } else {
            assertThat("Filter rejection does not consume request input", reads.get(), is(0));
        }
        List<Http2ErrorCode> expectedResets = terminal ? List.of(Http2ErrorCode.STREAM_CLOSED)
                : requestComplete || explicitRead || responseMode == ResponseMode.REGULAR
                        || responseMode == ResponseMode.DIRECT_ERROR ? List.of() : List.of(Http2ErrorCode.NO_ERROR);
        assertThat(fixture.writer.rstStreamCodes, is(expectedResets));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
        if (!expectedResets.isEmpty()) {
            assertThat(fixture.streams.get(STREAM_ID), is(nullValue()));
        }
        assertThat(fixture.budget.availableFrames(), is(16));
        assertThat(fixture.budget.availableBytes(), is(65536L));

        fixture.writer.completeTerminalWrites = true;
        var next = fixture.stream(3);
        next.prologue(PROLOGUE);
        next.headers(headersWithAuthority("api.example.com"), true);
        next.run();

        assertThat("The same connection serves another stream", fixture.writer.headers.status(),
                   is(responseMode == ResponseMode.DIRECT_ERROR ? Status.NOT_FOUND_404 : Status.OK_200));
        assertThat("The completed next request needs no reset", fixture.writer.rstStreamCount, is(expectedResets.size()));
    }

    @ParameterizedTest
    @CsvSource({"ROUTE, HANDLER_RETURN", "FILTER, HANDLER_RETURN", "FILTER_ERROR, HANDLER_RETURN",
                "ROUTE, EMPTY_DATA", "ROUTE, DATA", "ROUTE, RESPONSE_END", "FILTER_ERROR, RESPONSE_END"})
    void closedStreamReleasesDataBeforeEnclosingFilterReturns(ResponseSource source, LastEvent last) throws Exception {
        var resumed = new CountDownLatch(1);
        var release = new CompletableFuture<Void>();
        var routing = HttpRouting.builder()
                .addFilter((chain, _, _) -> {
                    chain.proceed();
                    resumed.countDown();
                    release.join();
                })
                .addFilter((chain, _, response) -> {
                    switch (source) {
                    case FILTER_ERROR -> throw new ForbiddenException("Rejected request");
                    case FILTER -> response.send();
                    case ROUTE -> chain.proceed();
                    }
                })
                .get("/", (_, response) -> response.send())
                .build();
        var fixture = new MappedErrorFixture(routing, new RecordingConnectionWriter(), new InboundDataBudget(1, 1));
        fixture.writer.completeTerminalWrites = last != LastEvent.RESPONSE_END;
        var first = fixture.stream(STREAM_ID);
        first.prologue(PROLOGUE);
        first.headers(headersWithAuthority("api.example.com", "1"), false);
        if (last != LastEvent.DATA) {
            queueOneByte(first, last != LastEvent.EMPTY_DATA);
        }
        var runner = new FutureTask<Void>(first, null);
        Thread.ofVirtual().start(runner);
        try {
            assertThat("The enclosing filter resumed", resumed.await(5, TimeUnit.SECONDS), is(true));
            if (last == LastEvent.DATA) {
                queueOneByte(first, true);
            } else if (last != LastEvent.HANDLER_RETURN) {
                assertThat("Input remains queued until both sides close", fixture.budget.availableBytes(), is(0L));
                if (last == LastEvent.EMPTY_DATA) {
                    first.closeFromRemote();
                } else {
                    fixture.writer.completeTerminalWrite();
                }
            }
            assertThat(first.streamState(), is(Http2StreamState.CLOSED));
            var next = fixture.stream(3);
            next.prologue(PROLOGUE);
            next.headers(headersWithAuthority("api.example.com", "1"), false);
            queueOneByte(next, true);
            assertThat("The next upload fits the shared queue", fixture.writer.rstStreamCodes, is(List.of()));
            assertThat(next.streamState(), is(Http2StreamState.HALF_CLOSED_REMOTE));
            next.abortConnection();
        } finally {
            release.complete(null);
            runner.get(5, TimeUnit.SECONDS);
        }
        assertThat(fixture.budget.availableFrames(), is(1));
        assertThat(fixture.budget.availableBytes(), is(1L));
    }

    private enum ResponseSource {
        ROUTE, FILTER, FILTER_ERROR
    }

    private enum LastEvent {
        HANDLER_RETURN, EMPTY_DATA, DATA, RESPONSE_END
    }

    private static void queueOneByte(Http2ServerStream stream, boolean endStream) {
        stream.flowControl().inbound().decrementWindowSize(1);
        stream.data(Http2FrameHeader.create(1, Http2FrameTypes.DATA,
                                            Http2Flag.DataFlags.create(endStream ? Http2Flag.END_OF_STREAM : 0),
                                            stream.streamId()),
                    BufferData.create(new byte[] {1}), endStream);
    }

    private enum ResponseMode {
        REGULAR,
        DIRECT_ERROR,
        MAPPED_ERROR,
        FILTER_CLOSE,
        HANDLER_CLOSE
    }

    private static void completeRequestInput(Http2ServerStream stream, AtomicBoolean requestEnded) {
        if (requestEnded.compareAndSet(false, true)) {
            stream.flowControl().inbound().decrementWindowSize(1);
            stream.data(Http2FrameHeader.create(1, Http2FrameTypes.DATA,
                                                 Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM), STREAM_ID),
                        BufferData.create(new byte[] {2}), true);
        }
    }

    @Test
    void mappedResponseRetainsDataWriteFailureWhenResetAlsoFails() throws InterruptedException {
        var writeFailure = new UncheckedIOException(new IOException("Terminal response write failed"));
        var resetFailure = new IllegalStateException("Writer failed before reset");
        var writer = new RecordingConnectionWriter(writeFailure);
        writer.beforeResetWrite = () -> {
            throw resetFailure;
        };
        var routing = HttpRouting.builder()
                .addFilter((_, _, _) -> {
                    throw new ForbiddenException("Rejected request");
                })
                .error(ForbiddenException.class, (_, _, _) -> {
                    throw new NotFoundException("Mapped response");
                })
                .build();
        var fixture = new MappedErrorFixture(routing, writer);
        when(fixture.context.listenerContext().config()).thenReturn(ListenerConfig.builder()
                .errorHandling(ErrorHandling.builder().includeEntity(true).build())
                .build());
        var stream = fixture.stream(STREAM_ID);
        stream.prologue(PROLOGUE);
        stream.headers(headersWithAuthority("api.example.com", "1"), false);

        var failure = new AtomicReference<Throwable>();
        var runner = Thread.ofVirtual().start(() -> {
            try {
                stream.run();
            } catch (Throwable thrown) {
                failure.set(thrown);
            }
        });
        try {
            assertThat("The failed response terminates", runner.join(Duration.ofSeconds(5)), is(true));
        } finally {
            stream.abortConnection();
            runner.interrupt();
            assertThat("The failed stream runner terminates", runner.join(Duration.ofSeconds(5)), is(true));
        }
        assertThat(failure.get(), instanceOf(ServerConnectionException.class));
        assertThat("The original DATA write failure propagates", failure.get().getCause(), sameInstance(writeFailure));
        assertThat("The reset failure is retained", List.of(failure.get().getSuppressed()), hasItems(resetFailure));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void normalAndDefensiveNoErrorResetsKeepSeparateAccounting(boolean transportRejection) {
        var fixture = new MappedErrorFixture(rejectingFilterRouting());
        var stream = fixture.stream(STREAM_ID);
        stream.prologue(PROLOGUE);
        stream.headers(transportRejection ? headersWithoutAuthority("1") : headersWithAuthority("api.example.com", "1"),
                       false);

        stream.run();

        assertThat(fixture.writer.headers.status(), is(transportRejection ? Status.BAD_REQUEST_400 : Status.NOT_FOUND_404));
        assertThat(fixture.writer.rstStreamCodes, is(List.of(Http2ErrorCode.NO_ERROR)));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
        verify(fixture.checks, times(transportRejection ? 1 : 0)).madeYouResetCheck();
    }

    @Test
    void listenerRejectionStopsUploadWithoutChargingDefensiveResetQuota() {
        var fixture = new MappedErrorFixture(HttpRouting.empty());
        when(fixture.context.listenerContext().mediaContext()).thenReturn(MediaContext.create());
        var outcomes = new ArrayList<StreamOutcome>();
        var observation = mock(ConnectionObservation.class);
        when(observation.streamOpened(Direction.BIDIRECTIONAL, Initiator.REMOTE)).thenReturn(outcomes::add);
        var limit = mock(Limit.class);
        when(limit.tryAcquireOutcome(true)).thenReturn(LimitAlgorithm.Outcome.immediateRejection("listener", "test"));
        var stream = fixture.stream(STREAM_ID);
        stream.requestLimit(limit);
        stream.observe(new Http2TransportObservation(observation), false);
        stream.prologue(PROLOGUE);
        stream.headers(headersWithAuthority("api.example.com", "1"), false);

        stream.run();

        assertThat(fixture.writer.headers.status(), is(Status.SERVICE_UNAVAILABLE_503));
        assertThat(fixture.writer.rstStreamCodes, is(List.of(Http2ErrorCode.NO_ERROR)));
        assertThat(outcomes, is(List.of(StreamOutcome.REJECTED)));
        verify(fixture.checks, never()).madeYouResetCheck();
    }

    @ParameterizedTest(name = "{0}, stream IDs {1} and {2}")
    @CsvSource({"ZERO_WINDOW_INCREMENT, 1, 3", "ZERO_WINDOW_INCREMENT, 1000001, 1010001",
                "WINDOW_OVERFLOW, 1, 3", "WINDOW_OVERFLOW, 1000001, 1010001",
                "EXCESS_BODY, 1000001, 1010001"})
    void defensiveResetsOnActiveStreamsRequestGoAway(StreamViolation violation, int firstId, int secondId) {
        var fixture = new MappedErrorFixture(HttpRouting.empty());
        var connection = mock(Http2Connection.class);
        var checks = new Http2ConnectionChecks(Http2Config.builder().maxRapidResets(1).build(), connection);

        rejectActiveStream(fixture, checks, firstId, violation);
        verifyNoInteractions(connection);
        assertThrows(CloseConnectionException.class, () -> rejectActiveStream(fixture, checks, secondId, violation));

        var expected = violation == StreamViolation.WINDOW_OVERFLOW
                ? Http2ErrorCode.FLOW_CONTROL : Http2ErrorCode.PROTOCOL;
        assertThat(fixture.writer.rstStreamCodes, is(List.of(expected, expected)));
        verify(connection).writeGoAwayAndFinish(Http2ErrorCode.ENHANCE_YOUR_CALM, "MadeYouReset attack detected!");
    }

    private enum StreamViolation {
        ZERO_WINDOW_INCREMENT, WINDOW_OVERFLOW, EXCESS_BODY
    }

    private static void rejectActiveStream(MappedErrorFixture fixture, Http2ConnectionChecks checks,
                                           int streamId, StreamViolation violation) {
        var stream = fixture.stream(streamId, checks);
        stream.prologue(PROLOGUE);
        stream.headers(headersWithAuthority("api.example.com", "1"), false);
        fixture.streams.activate(streamId);
        assertThat(fixture.streams.isActive(streamId), is(true));
        var active = fixture.streams.get(streamId).stream();
        assertThat(active, sameInstance(stream));
        switch (violation) {
        case ZERO_WINDOW_INCREMENT -> active.windowUpdate(new Http2WindowUpdate(0));
        case WINDOW_OVERFLOW -> active.windowUpdate(new Http2WindowUpdate(Integer.MAX_VALUE));
        case EXCESS_BODY -> {
            active.flowControl().inbound().decrementWindowSize(2);
            active.data(Http2FrameHeader.create(2, Http2FrameTypes.DATA, Http2Flag.DataFlags.create(0), streamId),
                        BufferData.create(new byte[2]), false);
        }
        }
    }

    @Test
    void uploadStopsDuringTrailerClassification() {
        var fixture = new MappedErrorFixture(rejectingFilterRouting());
        var stream = spy(fixture.stream(STREAM_ID));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithAuthority("api.example.com"), false);
        doAnswer(invocation -> {
            boolean discard = (boolean) invocation.callRealMethod();
            // Complete the filter rejection just after the reader samples the discard flag.
            stream.run();
            return discard;
        }).doCallRealMethod().when(stream).discardsInboundAfterReset();

        assertThat(stream.headerDisposition(), is(Http2ServerStream.HeaderDisposition.TRAILERS));
        assertThat(fixture.writer.rstStreamCodes, is(List.of(Http2ErrorCode.NO_ERROR)));
        assertThat(fixture.resetTracker.contains(STREAM_ID), is(true));
        assertThat(stream.headerDisposition(), is(Http2ServerStream.HeaderDisposition.DISCARD));
        stream.closeFromRemote();
        assertThat(fixture.resetTracker.contains(STREAM_ID), is(false));
    }

    @Test
    void peerResetStillRejectsHeaders() {
        var fixture = new MappedErrorFixture(HttpRouting.empty());
        var stream = fixture.stream(STREAM_ID);
        stream.headers(headersWithAuthority("api.example.com"), false);
        stream.rstStream(new Http2RstStream(Http2ErrorCode.CANCEL));

        Http2Exception failure = assertThrows(Http2Exception.class, stream::headerDisposition);
        assertThat(failure.code(), is(Http2ErrorCode.STREAM_CLOSED));
    }

    @Test
    void successiveCompletedResponsesReuseTheConnectionResetTracker() {
        var fixture = new MappedErrorFixture(rejectingFilterRouting());
        for (int streamId : new int[] {1, 3, 5}) {
            var stream = fixture.stream(streamId);
            stream.prologue(PROLOGUE);
            stream.headers(headersWithAuthority("api.example.com", "1"), false);
            stream.run();
            fixture.resetTracker.checkOverflow();
        }
        assertThat(fixture.writer.rstStreamCodes, is(List.of(Http2ErrorCode.NO_ERROR,
                                                             Http2ErrorCode.NO_ERROR,
                                                             Http2ErrorCode.NO_ERROR)));
        assertThat(fixture.resetTracker.contains(1), is(false));
        assertThat(fixture.resetTracker.contains(5), is(true));
    }

    @ParameterizedTest(name = "defensive={0}, resetFails={1}, outcome={2}")
    @CsvSource({"false, false, COMPLETED", "false, true, ERROR",
                "true, false, REJECTED", "true, true, REJECTED"})
    void responseObservationWaitsForUnreadInputReset(boolean defensive,
                                                     boolean resetFails,
                                                     StreamOutcome expectedOutcome) {
        var fixture = new MappedErrorFixture(rejectingFilterRouting());
        var outcomes = new ArrayList<StreamOutcome>();
        var observation = mock(ConnectionObservation.class);
        when(observation.streamOpened(Direction.BIDIRECTIONAL, Initiator.REMOTE)).thenReturn(outcomes::add);
        var resetAttempts = new AtomicInteger();
        fixture.writer.beforeResetWrite = () -> {
            resetAttempts.incrementAndGet();
            assertThat("Application completion waits for cleanup and defensive rejection stays settled",
                       outcomes, is(defensive ? List.of(StreamOutcome.REJECTED) : List.of()));
            if (resetFails) {
                throw new UncheckedIOException(new IOException("Cleanup reset write failed"));
            }
        };
        var stream = fixture.stream(STREAM_ID);
        stream.observe(new Http2TransportObservation(observation), false);
        stream.prologue(PROLOGUE);
        stream.headers(defensive ? headersWithoutAuthority("1") : headersWithAuthority("api.example.com", "1"), false);

        if (defensive && resetFails) {
            assertThrows(ServerConnectionException.class, stream::run);
        } else {
            stream.run();
        }
        if (!resetFails) {
            assertThat(fixture.writer.rstStreamCodes, is(List.of(Http2ErrorCode.NO_ERROR)));
        }

        assertThat(resetAttempts.get(), is(1));
        assertThat(outcomes, is(List.of(expectedOutcome)));
        stream.run();
        assertThat("Late cleanup cannot complete the observation twice", outcomes, is(List.of(expectedOutcome)));
    }

    private static HttpRouting rejectingFilterRouting() {
        return HttpRouting.builder()
                .addFilter((_, _, _) -> {
                    throw new NotFoundException("Rejected by filter");
                })
                .build();
    }

    @Test
    void missingAuthorityClosesStream() {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        Http2ServerStream stream = stream(streams, writer);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithoutAuthority(), false);

        stream.run();
        streams.doMaintenance();

        assertThat(writer.status, is(Status.BAD_REQUEST_400));
        assertThat(writer.rstStreamCount, is(1));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
        assertThat(streams.get(STREAM_ID), is(nullValue()));
        assertDoesNotThrow(stream::checkDataReceivable);
    }

    @Test
    void rejectedStreamUsesDirectHandlerResponse() {
        byte[] entity = "custom handler entity".getBytes(StandardCharsets.UTF_8);
        DirectHandlers directHandlers = DirectHandlers.builder()
                .addHandler(DirectHandler.EventType.BAD_REQUEST,
                            (_, _, _, _, _) -> DirectHandler.TransportResponse.builder()
                                    .status(Status.NOT_ACCEPTABLE_406)
                                    .entity(entity)
                                    .header(HeaderNames.CONTENT_LENGTH, "99")
                                    .build())
                .build();
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        Http2ServerStream stream = stream(streams, writer);
        when(stream.connectionContext().listenerContext().directHandlers()).thenReturn(directHandlers);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithoutAuthority(), false);

        stream.run();

        assertAll(
                () -> assertThat(writer.headers.status(), is(Status.NOT_ACCEPTABLE_406)),
                () -> assertThat(writer.headers.httpHeaders().contentLength().orElseThrow(), is((long) entity.length)),
                () -> assertThat(writer.dataFrame.header().length(), is(entity.length)),
                () -> assertThat(new String(writer.dataFrame.data().readBytes(), StandardCharsets.UTF_8),
                                 is("custom handler entity"))
        );
    }

    @Test
    void rejectedHeadStreamPreservesContentLengthWithoutEntity() {
        DirectHandlers directHandlers = DirectHandlers.builder()
                .addHandler(DirectHandler.EventType.BAD_REQUEST,
                            (_, _, _, _, _) -> DirectHandler.TransportResponse.builder()
                                    .status(Status.BAD_REQUEST_400)
                                    .header(HeaderNames.CONTENT_LENGTH, "23")
                                    .build())
                .build();
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        Http2ServerStream stream = stream(streams, writer);
        when(stream.connectionContext().listenerContext().directHandlers()).thenReturn(directHandlers);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(HEAD_PROLOGUE);
        stream.headers(headersWithoutAuthority(), false);

        stream.run();

        assertAll(
                () -> assertThat(writer.headers.status(), is(Status.BAD_REQUEST_400)),
                () -> assertThat(writer.headers.httpHeaders().contentLength().orElseThrow(), is(23L)),
                () -> assertThat(writer.headerFlags.endOfStream(), is(true)),
                () -> assertThat(writer.dataFrame, is(nullValue()))
        );
    }

    @Test
    void rejectedHeadStreamSuppressesEntity() {
        byte[] entity = "entity".getBytes(StandardCharsets.UTF_8);
        DirectHandlers directHandlers = DirectHandlers.builder()
                .addHandler(DirectHandler.EventType.BAD_REQUEST,
                            (_, _, _, _, _) -> DirectHandler.TransportResponse.builder()
                                    .status(Status.BAD_REQUEST_400)
                                    .entity(entity)
                                    .header(HeaderNames.CONTENT_LENGTH, "23")
                                    .build())
                .build();
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        Http2ServerStream stream = stream(streams, writer);
        when(stream.connectionContext().listenerContext().directHandlers()).thenReturn(directHandlers);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(HEAD_PROLOGUE);
        stream.headers(headersWithoutAuthority(), false);

        stream.run();

        assertAll(
                () -> assertThat(writer.headers.status(), is(Status.BAD_REQUEST_400)),
                () -> assertThat(writer.headers.httpHeaders().contentLength().orElseThrow(), is((long) entity.length)),
                () -> assertThat(writer.headerFlags.endOfStream(), is(true)),
                () -> assertThat(writer.dataFrame, is(nullValue()))
        );
    }

    @Test
    void rejectedHeadStreamWithoutExceptionRequestPreservesContentLength() {
        assertRejectedUnsupportedEncodingHead(false);
    }

    @Test
    void rejectedHeadStreamWithoutExceptionRequestSuppressesEntity() {
        assertRejectedUnsupportedEncodingHead(true);
    }

    private static void assertRejectedUnsupportedEncodingHead(boolean withEntity) {
        byte[] entity = "entity".getBytes(StandardCharsets.UTF_8);
        DirectHandlers directHandlers = DirectHandlers.builder()
                .addHandler(DirectHandler.EventType.OTHER,
                            (_, _, _, _, _) -> {
                                var builder = DirectHandler.TransportResponse.builder()
                                        .status(Status.UNSUPPORTED_MEDIA_TYPE_415)
                                        .header(HeaderNames.CONTENT_LENGTH, "23");
                                if (withEntity) {
                                    builder.entity(entity);
                                }
                                return builder.build();
                            })
                .build();
        ContentEncodingContext contentEncodingContext = mock(ContentEncodingContext.class);
        when(contentEncodingContext.contentDecodingEnabled()).thenReturn(true);
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        Http2ServerStream stream = stream(streams, writer);
        ListenerContext listenerContext = stream.connectionContext().listenerContext();
        when(listenerContext.directHandlers()).thenReturn(directHandlers);
        when(listenerContext.contentEncodingContext()).thenReturn(contentEncodingContext);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(HEAD_PROLOGUE);
        stream.headers(unsupportedEncodingHeadHeaders(), true);

        stream.run();

        long expectedContentLength = withEntity ? entity.length : 23L;
        assertAll(
                () -> assertThat(writer.headers.status(), is(Status.UNSUPPORTED_MEDIA_TYPE_415)),
                () -> assertThat(writer.headers.httpHeaders().contentLength().orElseThrow(),
                                 is(expectedContentLength)),
                () -> assertThat(writer.headerFlags.endOfStream(), is(true)),
                () -> assertThat(writer.dataFrame, is(nullValue()))
        );
    }

    @Test
    void rejectedStreamRejectsEarlyHintsWithEntity() {
        assertRejectedStreamRejectsInformationalStatus(Status.create(103), true);
    }

    @Test
    void rejectedStreamRejectsEarlyHintsWithoutEntity() {
        assertRejectedStreamRejectsInformationalStatus(Status.create(103), false);
    }

    @Test
    void rejectedStreamRejectsSwitchingProtocols() {
        assertRejectedStreamRejectsInformationalStatus(Status.SWITCHING_PROTOCOLS_101, true);
    }

    private static void assertRejectedStreamRejectsInformationalStatus(Status status, boolean withEntity) {
        DirectHandlers directHandlers = DirectHandlers.builder()
                .addHandler(DirectHandler.EventType.BAD_REQUEST,
                            (_, _, _, _, _) -> {
                                var builder = DirectHandler.TransportResponse.builder()
                                        .status(status)
                                        .header(HeaderNames.CONTENT_LENGTH, "7")
                                        .header(HeaderValues.TRANSFER_ENCODING_CHUNKED)
                                        .header(HeaderNames.TRAILER, "test-trailer");
                                if (withEntity) {
                                    builder.entity("ignored");
                                }
                                return builder.build();
                            })
                .build();
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        Http2ServerStream stream = stream(streams, writer);
        when(stream.connectionContext().listenerContext().directHandlers()).thenReturn(directHandlers);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithoutAuthority(), false);

        stream.run();

        assertAll(
                () -> assertThat(writer.headers.status(), is(Status.INTERNAL_SERVER_ERROR_500)),
                () -> assertThat(writer.headers.httpHeaders().contentLength().orElseThrow(), is(0L)),
                () -> assertThat(writer.headers.httpHeaders().contains(HeaderNames.TRANSFER_ENCODING), is(false)),
                () -> assertThat(writer.headers.httpHeaders().contains(HeaderNames.TRAILER), is(false)),
                () -> assertThat(writer.headerFlags.endOfStream(), is(true)),
                () -> assertThat(writer.dataFrame, is(nullValue()))
        );
    }

    @Test
    void rejectedStreamSuppressesNoContentEntityAndFraming() {
        RecordingStreamWriter writer = rejectedStreamWithNoEntityStatus(Status.NO_CONTENT_204);

        assertThat(writer.headers.httpHeaders().contains(HeaderNames.CONTENT_LENGTH), is(false));
    }

    @Test
    void rejectedStreamSuppressesResetContentEntityAndFraming() {
        RecordingStreamWriter writer = rejectedStreamWithNoEntityStatus(Status.RESET_CONTENT_205);

        assertThat(writer.headers.httpHeaders().contentLength().orElseThrow(), is(0L));
    }

    @Test
    void rejectedStreamSuppressesNotModifiedEntityAndFraming() {
        RecordingStreamWriter writer = rejectedStreamWithNoEntityStatus(Status.NOT_MODIFIED_304);

        assertThat(writer.headers.httpHeaders().contentLength().orElseThrow(), is(7L));
    }

    private static RecordingStreamWriter rejectedStreamWithNoEntityStatus(Status status) {
        DirectHandlers directHandlers = DirectHandlers.builder()
                .addHandler(DirectHandler.EventType.BAD_REQUEST,
                            (_, _, _, _, _) -> DirectHandler.TransportResponse.builder()
                                    .status(status)
                                    .entity("ignored")
                                    .header(HeaderNames.CONTENT_LENGTH, "7")
                                    .header(HeaderValues.TRANSFER_ENCODING_CHUNKED)
                                    .header(HeaderNames.TRAILER, "test-trailer")
                                    .build())
                .build();
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        Http2ServerStream stream = stream(streams, writer);
        when(stream.connectionContext().listenerContext().directHandlers()).thenReturn(directHandlers);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithoutAuthority(), false);

        stream.run();

        assertAll(
                () -> assertThat(writer.headers.status(), is(status)),
                () -> assertThat(writer.headers.httpHeaders().contains(HeaderNames.TRANSFER_ENCODING), is(false)),
                () -> assertThat(writer.headers.httpHeaders().contains(HeaderNames.TRAILER), is(false)),
                () -> assertThat(writer.headerFlags.endOfStream(), is(true)),
                () -> assertThat(writer.dataFrame, is(nullValue()))
        );
        return writer;
    }

    @Test
    void rejectedContentLengthZeroStreamResetsOpenRemoteSide() {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        RecordingResetTracker resetTracker = new RecordingResetTracker();
        Http2ServerStream stream = stream(streams, writer, new ArrayList<>(), sniContext(), resetTracker);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithoutAuthority("0"), false);

        stream.run();

        assertThat(writer.rstStreamCount, is(1));
        assertThat(resetTracker.adds, is(1));
        assertThat(resetTracker.localCompletes, is(1));
        assertThat(resetTracker.remoteCompletes, is(0));
        assertDoesNotThrow(stream::checkDataReceivable);
        assertDoesNotThrow(stream::closeFromRemote);
        assertThat(resetTracker.remoteCompletes, is(1));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
    }

    @Test
    void resetStartingAfterStaleSnapshotStillCompletesRemoteSide() {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        RecordingResetTracker resetTracker = new RecordingResetTracker();
        Http2ServerStream stream = stream(streams, writer, new ArrayList<>(), sniContext(), resetTracker);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithoutAuthority("2"), false);

        stream.flowControl().inbound().decrementWindowSize(1);
        assertDoesNotThrow(() -> stream.enqueueDataAfterPrecheck(
                Http2FrameHeader.create(1,
                                        Http2FrameTypes.DATA,
                                        Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                        STREAM_ID),
                BufferData.create(new byte[1]),
                true,
                stream::run));

        assertThat(resetTracker.adds, is(1));
        assertThat(resetTracker.streamState.discardedData(), is(1L));
        assertThat(resetTracker.remoteCompletes, is(1));
    }

    @Test
    void endStreamOfferCompletesBeforeRacingLocalReset() throws Exception {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        RecordingResetTracker resetTracker = new RecordingResetTracker();
        Http2ServerStream stream = stream(streams, writer, new ArrayList<>(), sniContext(), resetTracker);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithoutAuthority("1"), false);
        stream.flowControl().inbound().decrementWindowSize(1);
        CountDownLatch resetStarted = new CountDownLatch(1);
        AtomicReference<CompletableFuture<Void>> resetTask = new AtomicReference<>();

        stream.enqueueDataAfterPrecheck(Http2FrameHeader.create(1,
                                                                Http2FrameTypes.DATA,
                                                                Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                                                STREAM_ID),
                                            BufferData.create(new byte[1]),
                                            true,
                                            () -> { },
                                            () -> {
                                                resetTask.set(CompletableFuture.runAsync(() -> {
                                                    resetStarted.countDown();
                                                    stream.run();
                                                }));
                                                try {
                                                    assertThat(resetStarted.await(5, TimeUnit.SECONDS), is(true));
                                                } catch (InterruptedException e) {
                                                    Thread.currentThread().interrupt();
                                                    throw new IllegalStateException(e);
                                                }
                                            });
        resetTask.get().get(5, TimeUnit.SECONDS);

        assertThat(writer.rstStreamCount, is(0));
        assertThat(resetTracker.adds, is(0));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
    }

    @Test
    void localResetClosesStreamWindowUpdateProducer() {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        List<WindowUpdate> windowUpdates = new ArrayList<>();
        Http2ServerStream stream = stream(streams, writer, windowUpdates);
        stream.headers(headersWithAuthority("api.example.com"), false);
        stream.flowControl().inbound().decrementWindowSize(1);

        stream.windowUpdate(new Http2WindowUpdate(0));
        stream.data(Http2FrameHeader.create(1,
                                            Http2FrameTypes.DATA,
                                            Http2Flag.DataFlags.create(0),
                                            STREAM_ID),
                    BufferData.empty(),
                    false);

        assertThat(writer.rstStreamCodes, is(List.of(Http2ErrorCode.PROTOCOL)));
        assertThat(windowUpdates, is(List.of(new WindowUpdate(0, 1))));
    }

    @Test
    void rejectedStreamRestoresQueuedDataConnectionFlowControl() {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        List<WindowUpdate> windowUpdates = new ArrayList<>();
        Http2ServerStream stream = stream(streams, writer, windowUpdates);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        byte[] entity = "hello".getBytes();
        stream.prologue(PROLOGUE);
        stream.headers(headersWithoutAuthority(String.valueOf(entity.length)), false);
        stream.flowControl().inbound().decrementWindowSize(entity.length);
        stream.data(Http2FrameHeader.create(entity.length,
                                            Http2FrameTypes.DATA,
                                            Http2Flag.DataFlags.create(0),
                                            STREAM_ID),
                    BufferData.create(entity),
                    false);

        stream.run();

        assertThat(windowUpdates, is(List.of(new WindowUpdate(0, entity.length))));
    }

    @Test
    void rejectedStreamRestoresRacingDataConnectionFlowControl() {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        List<WindowUpdate> windowUpdates = new ArrayList<>();
        List<Integer> locallyResetStreams = new ArrayList<>();
        AtomicReference<Boolean> activeWhenResetRegistered = new AtomicReference<>();
        Http2ServerStream stream = stream(streams,
                                          writer,
                                          windowUpdates,
                                          sniContext(),
                                          List.of(),
                                          new InboundDataBudget(1024, 16384),
                                          streamId -> {
                                              activeWhenResetRegistered.set(streams.isActive(streamId));
                                              locallyResetStreams.add(streamId);
                                          });
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        streams.activate(STREAM_ID);
        byte[] entity = "hello".getBytes();
        stream.prologue(PROLOGUE);
        stream.headers(headersWithoutAuthority(String.valueOf(entity.length)), false);
        stream.checkDataReceivable();
        stream.flowControl().inbound().decrementWindowSize(entity.length);

        stream.run();

        stream.data(Http2FrameHeader.create(entity.length,
                                            Http2FrameTypes.DATA,
                                            Http2Flag.DataFlags.create(0),
                                            STREAM_ID),
                    BufferData.create(entity),
                    false);

        assertThat(windowUpdates, is(List.of(new WindowUpdate(0, entity.length))));
        assertThat(locallyResetStreams, is(List.of(STREAM_ID)));
        assertThat(activeWhenResetRegistered.get(), is(true));
        assertThat(streams.isActive(STREAM_ID), is(false));
    }

    @Test
    void blockedRejectedStreamRestoresRacingDataConnectionFlowControl() {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingConnectionWriter writer = new RecordingConnectionWriter();
        List<WindowUpdate> windowUpdates = new ArrayList<>();
        Http2ServerStream stream = stream(streams, writer, windowUpdates);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        byte[] entity = "hello".getBytes();
        stream.prologue(PROLOGUE);
        stream.headers(headersWithoutAuthority(String.valueOf(entity.length)), false);
        stream.checkDataReceivable();
        stream.flowControl().inbound().decrementWindowSize(entity.length);

        stream.run();

        assertThat(writer.hasPendingTerminalCallback(), is(true));
        assertDoesNotThrow(stream::checkDataReceivable);
        stream.data(Http2FrameHeader.create(entity.length,
                                            Http2FrameTypes.DATA,
                                            Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                            STREAM_ID),
                    BufferData.create(entity),
                    true);

        assertThat(windowUpdates, is(List.of(new WindowUpdate(0, entity.length))));

        writer.completeTerminalWrite();
        assertThat(writer.rstStreamCount, is(0));
    }

    @Test
    void rejectedStreamDeactivatesAfterResetWrite() {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingConnectionWriter writer = new RecordingConnectionWriter();
        writer.beforeResetWrite = () -> assertThat(streams.isActive(STREAM_ID), is(true));
        Http2ServerStream stream = stream(streams, writer);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        streams.activate(STREAM_ID);
        stream.prologue(PROLOGUE);
        stream.headers(headersWithoutAuthority("1"), false);

        stream.run();

        assertThat(writer.hasPendingTerminalCallback(), is(true));
        assertThat(streams.isActive(STREAM_ID), is(true));

        writer.completeTerminalWrite();

        assertThat(streams.isActive(STREAM_ID), is(false));
    }

    @Test
    void failedRejectedResponseResetsBeforeDeactivation() {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        Http2Exception writeFailure = new Http2Exception(Http2ErrorCode.CANCEL, "test stream failure");
        RecordingConnectionWriter writer = new RecordingConnectionWriter(writeFailure);
        writer.beforeResetWrite = () -> assertThat(streams.isActive(STREAM_ID), is(true));
        Http2ServerStream stream = stream(streams, writer);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        streams.activate(STREAM_ID);
        stream.prologue(PROLOGUE);
        stream.headers(headersWithoutAuthority("1"), false);
        stream.data(Http2FrameHeader.create(1,
                                            Http2FrameTypes.DATA,
                                            Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                            STREAM_ID),
                    BufferData.create(new byte[] {1}),
                    true);

        Http2Exception thrown = assertThrows(Http2Exception.class, stream::run);

        assertThat(thrown, sameInstance(writeFailure));
        assertThat(writer.rstStreamCount, is(1));
        assertThat(writer.rstStreamCodes, is(List.of(Http2ErrorCode.CANCEL)));
        assertThat(streams.isActive(STREAM_ID), is(false));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void incompleteRejectedResponseRetainsErrorReset(boolean error) {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        Throwable writeFailure = error ? new AssertionError("test response write failure")
                : new IllegalStateException("test response write failure");
        RecordingConnectionWriter writer = new RecordingConnectionWriter(writeFailure);
        Http2ServerStream stream = stream(streams, writer);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        streams.activate(STREAM_ID);
        stream.prologue(PROLOGUE);
        stream.headers(headersWithoutAuthority("1"), false);

        Throwable thrown = assertThrows(writeFailure.getClass(), stream::run);

        assertThat(thrown, sameInstance(writeFailure));
        assertThat(writer.rstStreamCodes, is(List.of(Http2ErrorCode.CANCEL)));
        assertThat(streams.isActive(STREAM_ID), is(false));
    }

    @Test
    void subProtocolResetTracksDataRacingWithWrite() {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingConnectionWriter writer = new RecordingConnectionWriter();
        RecordingResetTracker resetTracker = new RecordingResetTracker();
        List<WindowUpdate> windowUpdates = new ArrayList<>();
        Http2ServerStream stream = stream(streams,
                                          writer,
                                          windowUpdates,
                                          sniContext(),
                                          resetTracker);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        streams.activate(STREAM_ID);
        stream.headers(Http2Headers.create(WritableHeaders.create()), false);
        writer.beforeResetWrite = () -> {
            assertThat(stream.discardsInboundAfterReset(), is(true));
            stream.flowControl().inbound().decrementWindowSize(1);
            stream.data(Http2FrameHeader.create(1,
                                                Http2FrameTypes.DATA,
                                                Http2Flag.DataFlags.create(0),
                                                STREAM_ID),
                        BufferData.create(new byte[] {1}),
                        false);
        };

        stream.write(new Http2RstStream(Http2ErrorCode.CANCEL)
                             .toFrameData(null, STREAM_ID, Http2Flag.NoFlags.create()));

        assertThat(resetTracker.adds, is(1));
        assertThat(resetTracker.localCompletes, is(1));
        assertThat(resetTracker.streamState.discardedData(), is(1L));
        assertThat(windowUpdates, is(List.of(new WindowUpdate(0, 1))));
        assertThat(streams.isActive(STREAM_ID), is(false));
    }

    @Test
    void subProtocolResetWritesOnlyOnce() {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingConnectionWriter writer = new RecordingConnectionWriter();
        RecordingResetTracker resetTracker = new RecordingResetTracker();
        Http2ServerStream stream = stream(streams,
                                          writer,
                                          new ArrayList<>(),
                                          sniContext(),
                                          resetTracker);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        streams.activate(STREAM_ID);
        stream.headers(Http2Headers.create(WritableHeaders.create()), false);
        Http2FrameData reset = new Http2RstStream(Http2ErrorCode.CANCEL)
                .toFrameData(null, STREAM_ID, Http2Flag.NoFlags.create());

        stream.write(reset);
        stream.write(reset);

        assertThat(writer.rstStreamCount, is(1));
        assertThat(resetTracker.adds, is(1));
        assertThat(resetTracker.localCompletes, is(1));
    }

    @Test
    void subProtocolResetDoesNotWriteAfterPeerReset() {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingConnectionWriter writer = new RecordingConnectionWriter();
        RecordingResetTracker resetTracker = new RecordingResetTracker();
        Http2ServerStream stream = stream(streams,
                                          writer,
                                          new ArrayList<>(),
                                          sniContext(),
                                          resetTracker);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        streams.activate(STREAM_ID);
        stream.headers(Http2Headers.create(WritableHeaders.create()), false);
        stream.rstStream(new Http2RstStream(Http2ErrorCode.CANCEL));

        stream.write(new Http2RstStream(Http2ErrorCode.CANCEL)
                             .toFrameData(null, STREAM_ID, Http2Flag.NoFlags.create()));

        assertThat(writer.rstStreamCount, is(0));
        assertThat(resetTracker.adds, is(0));
        assertThat(resetTracker.localCompletes, is(0));
    }

    @Test
    void rejectedStreamCompletionRestoresConnectionFlowControlForPrecheckedData() {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingConnectionWriter writer = new RecordingConnectionWriter();
        List<WindowUpdate> windowUpdates = new ArrayList<>();
        Http2ServerStream stream = stream(streams, writer, windowUpdates);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithoutAuthority("1"), false);

        try {
            stream.run();
            assertThat(writer.hasPendingTerminalCallback(), is(true));
            stream.flowControl().inbound().decrementWindowSize(1);
            stream.enqueueDataAfterPrecheck(Http2FrameHeader.create(1,
                                                                    Http2FrameTypes.DATA,
                                                                    Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                                                    STREAM_ID),
                                                BufferData.create(new byte[1]),
                                                true);
            writer.completeTerminalWrite();

            assertThat(windowUpdates, is(List.of(new WindowUpdate(0, 1))));
            assertThat(writer.rstStreamCount, is(0));
        } finally {
            if (writer.hasPendingTerminalCallback()) {
                writer.completeTerminalWrite();
            }
        }
    }

    @Test
    void blockedRejectedStreamAllowsAdvertisedWindowBeforeReset() {
        int initialWindowSize = 128 * 1024;
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingConnectionWriter writer = new RecordingConnectionWriter();
        RecordingResetTracker resetTracker = new RecordingResetTracker();
        Http2ServerStream stream = stream(streams,
                                          writer,
                                          new ArrayList<>(),
                                          sniContext(),
                                          resetTracker,
                                          List.of(),
                                          initialWindowSize);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithoutAuthority(String.valueOf(initialWindowSize)), false);

        stream.run();

        try {
            assertThat(writer.hasPendingTerminalCallback(), is(true));
            for (int i = 0; i < 80; i++) {
                assertDoesNotThrow(() -> writeRacingData(stream, 1024));
            }
            writer.completeTerminalWrite();

            assertThat(resetTracker.streamState.discardedData(), is(80L * 1024));
            assertThat(resetTracker.streamState.discardData(48 * 1024), is(true));
            assertThat(resetTracker.streamState.discardData(1), is(false));
        } finally {
            if (writer.hasPendingTerminalCallback()) {
                writer.completeTerminalWrite();
            }
        }
    }

    @Test
    void blockedRejectedStreamBoundsRacingDataByAdvertisedWindow() {
        int initialWindowSize = 128 * 1024;
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingConnectionWriter writer = new RecordingConnectionWriter();
        Http2ServerStream stream = stream(streams,
                                          writer,
                                          new ArrayList<>(),
                                          sniContext(),
                                          NO_OP_RESET_TRACKER,
                                          List.of(),
                                          initialWindowSize);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithoutAuthority(String.valueOf(initialWindowSize + 1024)), false);

        stream.run();

        try {
            assertThat(writer.hasPendingTerminalCallback(), is(true));
            for (int i = 0; i < initialWindowSize / 1024; i++) {
                assertDoesNotThrow(() -> writeRacingData(stream, 1024));
            }

            Http2Exception exception = assertThrows(Http2Exception.class, () -> writeRacingData(stream, 1024));
            assertThat(exception.code(), is(Http2ErrorCode.ENHANCE_YOUR_CALM));
        } finally {
            if (writer.hasPendingTerminalCallback()) {
                writer.completeTerminalWrite();
            }
        }
    }

    @Test
    void peerResetBeforeRejectedStreamCompletionSuppressesServerReset() {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingConnectionWriter writer = new RecordingConnectionWriter();
        Http2ServerStream stream = stream(streams, writer);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithoutAuthority("1"), false);

        stream.run();

        assertThat(writer.hasPendingTerminalCallback(), is(true));
        boolean rapidReset = stream.rstStream(new Http2RstStream(Http2ErrorCode.CANCEL));
        assertThat(rapidReset, is(true));
        writer.completeTerminalWrite();

        assertThat(writer.rstStreamCount, is(0));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
    }

    @Test
    void rejectedStreamCompletionCannotUndercountPeerReset() throws Exception {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingConnectionWriter writer = new RecordingConnectionWriter(true);
        Http2SubProtocolSelector.SubProtocolHandler handler = new Http2SubProtocolSelector.SubProtocolHandler() {
            @Override
            public void init() {
                throw RequestException.builder()
                        .status(Status.BAD_REQUEST_400)
                        .message("Rejected request")
                        .build();
            }

            @Override
            public Http2StreamState streamState() {
                return Http2StreamState.OPEN;
            }

            @Override
            public void rstStream(Http2RstStream rstStream) {
                writer.terminalCallbackMayRun.countDown();
                try {
                    if (!writer.terminalCallbackCompleted.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for terminal callback completion");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while waiting for terminal callback completion", e);
                }
            }

            @Override
            public void windowUpdate(Http2WindowUpdate update) {
            }

            @Override
            public void data(Http2FrameHeader header, BufferData data) {
            }
        };
        Http2SubProtocolSelector selector = (_, _, _, _, _, _, _, _, _, _) -> new SubProtocolResult(true, handler);
        Http2ServerStream stream = stream(streams,
                                          writer,
                                          new ArrayList<>(),
                                          sniContext(),
                                          NO_OP_RESET_TRACKER,
                                          List.of(selector));
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        WritableHeaders<?> headers = WritableHeaders.create();
        headers.add(Http2Headers.METHOD_NAME, Method.GET.text());
        headers.add(Http2Headers.PATH_NAME, "/");
        headers.add(Http2Headers.SCHEME_NAME, "https");
        headers.add(Http2Headers.AUTHORITY_NAME, "api.example.com");
        headers.add(HeaderNames.CONTENT_LENGTH, "1");
        stream.headers(Http2Headers.create(headers), false);

        CompletableFuture<Void> streamTask = CompletableFuture.runAsync(stream);
        try {
            assertThat(writer.terminalCallbackReady.await(5, TimeUnit.SECONDS), is(true));
            boolean rapidReset = stream.rstStream(new Http2RstStream(Http2ErrorCode.CANCEL));
            assertThat(rapidReset, is(true));
            streamTask.get(5, TimeUnit.SECONDS);
        } finally {
            writer.terminalCallbackMayRun.countDown();
        }

        assertThat(writer.rstStreamCount, is(0));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
    }

    @Test
    void rejectedStreamAllowsRacingDataAfterConnectionPrecheck() {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        List<WindowUpdate> windowUpdates = new ArrayList<>();
        Http2ServerStream stream = stream(streams, writer, windowUpdates);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        byte[] entity = "hello".getBytes();
        stream.prologue(PROLOGUE);
        stream.headers(headersWithoutAuthority(String.valueOf(entity.length)), false);

        stream.run();

        assertDoesNotThrow(stream::checkDataReceivable);
        stream.flowControl().inbound().decrementWindowSize(entity.length);
        stream.data(Http2FrameHeader.create(entity.length,
                                            Http2FrameTypes.DATA,
                                            Http2Flag.DataFlags.create(0),
                                            STREAM_ID),
                    BufferData.create(entity),
                    false);

        assertThat(windowUpdates, is(List.of(new WindowUpdate(0, entity.length))));
    }

    @Test
    void invalidAuthoritySyntaxResetsStreamWithProtocolError() {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        RecordingResetTracker resetTracker = new RecordingResetTracker();
        Http2ServerStream stream = stream(streams, writer, new ArrayList<>(), parsingSniContext(), resetTracker);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithAuthority("bad authority"), true);

        stream.run();
        streams.doMaintenance();

        assertThat(writer.status, is(nullValue()));
        assertThat(writer.rstStreamCodes, hasItems(Http2ErrorCode.PROTOCOL));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
        assertThat(streams.get(STREAM_ID), is(nullValue()));
        assertThat(resetTracker.adds, is(1));
        assertThat(resetTracker.localCompletes, is(1));
        assertThat(resetTracker.remoteCompletes, is(1));
    }

    @Test
    void exceptionalHandlerExitReleasesQueuedData() {
        assertExceptionalHandlerExitReleasesQueuedData(new IllegalStateException("handler failed"),
                                                       false,
                                                       List.of(STREAM_ID));
    }

    @Test
    void nonSocketUncheckedIoHandlerExitResetsStream() {
        assertExceptionalHandlerExitReleasesQueuedData(
                new UncheckedIOException(new IOException("handler failed")),
                false,
                List.of(STREAM_ID));
    }

    @Test
    void exceptionalHandlerExitAfterRemoteEndDoesNotRetainStream() {
        assertExceptionalHandlerExitReleasesQueuedData(new IllegalStateException("handler failed"),
                                                       true,
                                                       List.of());
    }

    @Test
    void queueOverflowOnRemoteEndDoesNotRetainStream() {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        List<Integer> locallyResetStreams = new ArrayList<>();
        var budget = new InboundDataBudget(256, 1024);
        Http2ServerStream stream = stream(streams,
                                          writer,
                                          new ArrayList<>(),
                                          sniContext(),
                                          List.of(),
                                          budget,
                                          locallyResetStreams::add);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithAuthority("api.example.com"), false);
        Http2FrameHeader dataHeader = Http2FrameHeader.create(1,
                                                               Http2FrameTypes.DATA,
                                                               Http2Flag.DataFlags.create(0),
                                                               STREAM_ID);
        for (int i = 0; i < 256; i++) {
            stream.flowControl().inbound().decrementWindowSize(1);
            stream.data(dataHeader, BufferData.create(new byte[1]), false);
        }
        Http2FrameHeader endHeader = Http2FrameHeader.create(1,
                                                              Http2FrameTypes.DATA,
                                                              Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM),
                                                              STREAM_ID);
        stream.flowControl().inbound().decrementWindowSize(1);
        stream.data(endHeader, BufferData.create(new byte[1]), true);

        assertThat(locallyResetStreams, is(List.of()));
        assertThat(writer.rstStreamCodes, is(List.of(Http2ErrorCode.ENHANCE_YOUR_CALM)));
        assertThat(budget.availableFrames(), is(256));
        assertThat(budget.availableBytes(), is(1024L));
    }

    @Test
    void queueOverflowCancelsBlockedSubprotocol() throws InterruptedException {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        CountDownLatch initialized = new CountDownLatch(1);
        CountDownLatch dataEntered = new CountDownLatch(1);
        CountDownLatch dataRelease = new CountDownLatch(1);
        CountDownLatch workerExited = new CountDownLatch(1);
        Http2SubProtocolSelector.SubProtocolHandler handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        doAnswer(_ -> {
            initialized.countDown();
            return null;
        }).when(handler).init();
        doAnswer(_ -> {
            dataEntered.countDown();
            if (!dataRelease.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for subprotocol cancellation");
            }
            return null;
        }).when(handler).data(any(Http2FrameHeader.class), any(BufferData.class));
        doAnswer(_ -> {
            dataRelease.countDown();
            return null;
        }).when(handler).rstStream(any(Http2RstStream.class));
        when(handler.streamState()).thenReturn(Http2StreamState.OPEN);
        Http2SubProtocolSelector selector = (_, _, _, _, _, _, _, _, _, _) -> new SubProtocolResult(true, handler);
        var budget = new InboundDataBudget(1, 1);
        Http2ServerStream stream = stream(streams,
                                          writer,
                                          new ArrayList<>(),
                                          sniContext(),
                                          List.of(selector),
                                          budget,
                                          _ -> { });
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithAuthority("api.example.com"), false);
        Thread worker = Thread.ofVirtual().start(() -> {
            try {
                stream.run();
            } finally {
                workerExited.countDown();
            }
        });
        assertThat("subprotocol initialized", initialized.await(5, TimeUnit.SECONDS), is(true));

        Http2FrameHeader dataHeader = Http2FrameHeader.create(1,
                                                               Http2FrameTypes.DATA,
                                                               Http2Flag.DataFlags.create(0),
                                                               STREAM_ID);
        stream.flowControl().inbound().decrementWindowSize(1);
        stream.data(dataHeader, BufferData.create(new byte[1]), false);
        assertThat("subprotocol DATA entered", dataEntered.await(5, TimeUnit.SECONDS), is(true));
        stream.flowControl().inbound().decrementWindowSize(1);
        stream.data(dataHeader, BufferData.create(new byte[1]), false);

        assertThat("worker exited", workerExited.await(5, TimeUnit.SECONDS), is(true));
        worker.join();
        verify(handler, times(1)).rstStream(any(Http2RstStream.class));
        assertThat(writer.rstStreamCodes, is(List.of(Http2ErrorCode.ENHANCE_YOUR_CALM)));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
        assertThat(budget.availableFrames(), is(1));
        assertThat(budget.availableBytes(), is(1L));
    }

    @Test
    void invalidContentLengthCancelsWaitingSubprotocol() throws InterruptedException {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        CountDownLatch initialized = new CountDownLatch(1);
        CountDownLatch resetReceived = new CountDownLatch(1);
        CountDownLatch workerExited = new CountDownLatch(1);
        Http2SubProtocolSelector.SubProtocolHandler handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        doAnswer(_ -> {
            initialized.countDown();
            return null;
        }).when(handler).init();
        doAnswer(_ -> {
            resetReceived.countDown();
            return null;
        }).when(handler).rstStream(any(Http2RstStream.class));
        when(handler.streamState()).thenReturn(Http2StreamState.OPEN);
        Http2SubProtocolSelector selector = (_, _, _, _, _, _, _, _, _, _) -> new SubProtocolResult(true, handler);
        Http2ServerStream stream = stream(streams,
                                          writer,
                                          new ArrayList<>(),
                                          sniContext(),
                                          List.of(selector),
                                          new InboundDataBudget(1, 8192),
                                          _ -> { });
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithAuthority("api.example.com", "1"), false);
        Thread worker = Thread.ofVirtual().start(() -> {
            try {
                stream.run();
            } finally {
                workerExited.countDown();
            }
        });
        assertThat("subprotocol initialized", initialized.await(5, TimeUnit.SECONDS), is(true));

        stream.flowControl().inbound().decrementWindowSize(2);
        stream.data(Http2FrameHeader.create(2,
                                            Http2FrameTypes.DATA,
                                            Http2Flag.DataFlags.create(0),
                                            STREAM_ID),
                    BufferData.create(new byte[2]),
                    false);

        assertThat("subprotocol reset received", resetReceived.await(5, TimeUnit.SECONDS), is(true));
        assertThat("worker exited", workerExited.await(5, TimeUnit.SECONDS), is(true));
        worker.join();
        verify(handler, times(1)).rstStream(any(Http2RstStream.class));
        assertThat(writer.rstStreamCodes, is(List.of(Http2ErrorCode.PROTOCOL)));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
    }

    @Test
    void peerResetBeforeHandlerFailureSuppressesServerReset() throws InterruptedException {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        CountDownLatch initEntered = new CountDownLatch(1);
        CountDownLatch initRelease = new CountDownLatch(1);
        CountDownLatch workerExited = new CountDownLatch(1);
        Http2SubProtocolSelector.SubProtocolHandler handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        doAnswer(_ -> {
            initEntered.countDown();
            if (!initRelease.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for peer reset");
            }
            throw new ServerConnectionException("Handler failed after peer reset",
                                                new Http2Exception(Http2ErrorCode.STREAM_CLOSED, "Stream closed"));
        }).when(handler).init();
        doAnswer(_ -> {
            initRelease.countDown();
            return null;
        }).when(handler).rstStream(any(Http2RstStream.class));
        when(handler.streamState()).thenReturn(Http2StreamState.OPEN);
        Http2SubProtocolSelector selector = (_, _, _, _, _, _, _, _, _, _) -> new SubProtocolResult(true, handler);
        Http2ServerStream stream = stream(streams,
                                          writer,
                                          new ArrayList<>(),
                                          sniContext(),
                                          List.of(selector),
                                          new InboundDataBudget(1, 1),
                                          _ -> { });
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithAuthority("api.example.com"), false);
        Thread worker = Thread.ofVirtual().start(() -> {
            try {
                stream.run();
            } finally {
                workerExited.countDown();
            }
        });
        assertThat("subprotocol init entered", initEntered.await(5, TimeUnit.SECONDS), is(true));

        stream.rstStream(new Http2RstStream(Http2ErrorCode.CANCEL));

        assertThat("worker exited", workerExited.await(5, TimeUnit.SECONDS), is(true));
        worker.join();
        verify(handler, times(1)).rstStream(any(Http2RstStream.class));
        assertThat(writer.rstStreamCodes, is(List.of()));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
    }

    @Test
    void concurrentLocalFailuresSendSingleReset() throws InterruptedException {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        CountDownLatch initEntered = new CountDownLatch(1);
        CountDownLatch initRelease = new CountDownLatch(1);
        CountDownLatch workerExited = new CountDownLatch(1);
        Http2SubProtocolSelector.SubProtocolHandler handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        doAnswer(_ -> {
            initEntered.countDown();
            if (!initRelease.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for local reset");
            }
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Concurrent local failure");
        }).when(handler).init();
        doAnswer(_ -> {
            initRelease.countDown();
            return null;
        }).when(handler).rstStream(any(Http2RstStream.class));
        when(handler.streamState()).thenReturn(Http2StreamState.OPEN);
        Http2SubProtocolSelector selector = (_, _, _, _, _, _, _, _, _, _) -> new SubProtocolResult(true, handler);
        var budget = new InboundDataBudget(1, 1);
        Http2ServerStream stream = stream(streams,
                                          writer,
                                          new ArrayList<>(),
                                          sniContext(),
                                          List.of(selector),
                                          budget,
                                          _ -> { });
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithAuthority("api.example.com"), false);
        Thread worker = Thread.ofVirtual().start(() -> {
            try {
                stream.run();
            } finally {
                workerExited.countDown();
            }
        });
        assertThat("subprotocol init entered", initEntered.await(5, TimeUnit.SECONDS), is(true));

        Http2FrameHeader dataHeader = Http2FrameHeader.create(1,
                                                               Http2FrameTypes.DATA,
                                                               Http2Flag.DataFlags.create(0),
                                                               STREAM_ID);
        stream.flowControl().inbound().decrementWindowSize(1);
        stream.data(dataHeader, BufferData.create(new byte[1]), false);
        stream.flowControl().inbound().decrementWindowSize(1);
        stream.data(dataHeader, BufferData.create(new byte[1]), false);

        assertThat("worker exited", workerExited.await(5, TimeUnit.SECONDS), is(true));
        worker.join();
        assertThat(writer.rstStreamCodes, is(List.of(Http2ErrorCode.ENHANCE_YOUR_CALM)));
        verify(handler, times(1)).rstStream(any(Http2RstStream.class));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
        assertThat(budget.availableFrames(), is(1));
        assertThat(budget.availableBytes(), is(1L));
    }

    @Test
    void connectionAbortPreventsQueuedHandlerFromStarting() {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        Http2SubProtocolSelector.SubProtocolHandler handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        Http2SubProtocolSelector selector = (ctx,
                                             prologue,
                                             headers,
                                             streamWriter,
                                             streamId,
                                             serverSettings,
                                             clientSettings,
                                             streamFlowControl,
                                             currentStreamState,
                                             router) -> new SubProtocolResult(true, handler);
        Http2ServerStream stream = stream(streams,
                                          new RecordingStreamWriter(),
                                          new ArrayList<>(),
                                          sniContext(),
                                          List.of(selector),
                                          new InboundDataBudget(1, 8192),
                                          _ -> { });
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithAuthority("api.example.com"), false);

        stream.abortConnection();
        stream.run();

        verify(handler, never()).init();
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
    }

    @Test
    void resetDuringCloseListenerRegistrationPreventsHandlerInitialization() throws InterruptedException {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        CountDownLatch registrationEntered = new CountDownLatch(1);
        CountDownLatch registrationRelease = new CountDownLatch(1);
        Http2SubProtocolSelector.SubProtocolHandler handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        doAnswer(_ -> {
            registrationEntered.countDown();
            registrationRelease.await();
            return null;
        }).when(handler).onStreamClosed(any(Runnable.class));
        Http2SubProtocolSelector selector = (ctx,
                                             prologue,
                                             headers,
                                             streamWriter,
                                             streamId,
                                             serverSettings,
                                             clientSettings,
                                             streamFlowControl,
                                             currentStreamState,
                                             router) -> new SubProtocolResult(true, handler);
        Http2ServerStream stream = stream(streams,
                                          new RecordingStreamWriter(),
                                          new ArrayList<>(),
                                          sniContext(),
                                          List.of(selector),
                                          new InboundDataBudget(1, 8192),
                                          _ -> { });
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithAuthority("api.example.com"), false);
        Thread worker = Thread.ofVirtual().start(stream);

        assertThat("close-listener registration entered", registrationEntered.await(5, TimeUnit.SECONDS), is(true));
        try {
            stream.rstStream(new Http2RstStream(Http2ErrorCode.CANCEL));
        } finally {
            registrationRelease.countDown();
        }

        worker.join();
        verify(handler, never()).init();
        verify(handler).rstStream(any(Http2RstStream.class));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
    }

    @Test
    void connectionAbortClosesNonInterruptibleInitialization() throws InterruptedException {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        CountDownLatch initEntered = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch workerExited = new CountDownLatch(1);
        CountDownLatch initRelease = new CountDownLatch(1);
        AtomicReference<Thread> closeThread = new AtomicReference<>();
        Http2SubProtocolSelector.SubProtocolHandler handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        doAnswer(_ -> {
            initEntered.countDown();
            boolean wasInterrupted = false;
            while (initRelease.getCount() != 0) {
                try {
                    initRelease.await();
                } catch (InterruptedException _) {
                    wasInterrupted = true;
                    interrupted.countDown();
                }
            }
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
            return null;
        }).when(handler).init();
        doAnswer(_ -> {
            closeThread.set(Thread.currentThread());
            try {
                interrupted.await(5, TimeUnit.SECONDS);
            } finally {
                initRelease.countDown();
            }
            return null;
        }).when(handler).close();
        Http2SubProtocolSelector selector = (ctx,
                                             prologue,
                                             headers,
                                             streamWriter,
                                             streamId,
                                             serverSettings,
                                             clientSettings,
                                             streamFlowControl,
                                             currentStreamState,
                                             router) -> new SubProtocolResult(true, handler);
        Http2ServerStream stream = stream(streams,
                                          new RecordingStreamWriter(),
                                          new ArrayList<>(),
                                          sniContext(),
                                          List.of(selector),
                                          new InboundDataBudget(1, 8192),
                                          _ -> { });
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithAuthority("api.example.com"), false);
        Thread worker = Thread.ofVirtual().start(() -> {
            try {
                stream.run();
            } finally {
                workerExited.countDown();
            }
        });
        try {
            assertThat("handler entered", initEntered.await(5, TimeUnit.SECONDS), is(true));

            stream.abortConnection();

            assertThat("handler interrupted", interrupted.await(5, TimeUnit.SECONDS), is(true));
            assertThat("worker exited", workerExited.await(5, TimeUnit.SECONDS), is(true));
            worker.join();
            verify(handler).close();
            verify(handler, never()).rstStream(any(Http2RstStream.class));
            assertThat("close delivered by connection thread", closeThread.get(), sameInstance(Thread.currentThread()));
            assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
        } finally {
            initRelease.countDown();
            worker.interrupt();
            worker.join(5_000);
        }
    }

    @Test
    void connectionAbortDuringSubprotocolSelectionCancelsBeforeInit() throws InterruptedException {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        CountDownLatch selectorEntered = new CountDownLatch(1);
        CountDownLatch selectorRelease = new CountDownLatch(1);
        CountDownLatch selectorInterrupted = new CountDownLatch(1);
        CountDownLatch workerExited = new CountDownLatch(1);
        Http2SubProtocolSelector.SubProtocolHandler handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        Http2SubProtocolSelector selector = (ctx,
                                             prologue,
                                             headers,
                                             streamWriter,
                                             streamId,
                                             serverSettings,
                                             clientSettings,
                                             streamFlowControl,
                                             currentStreamState,
                                             router) -> {
            selectorEntered.countDown();
            try {
                selectorRelease.await();
            } catch (InterruptedException e) {
                selectorInterrupted.countDown();
                Thread.currentThread().interrupt();
            }
            return new SubProtocolResult(true, handler);
        };
        Http2ServerStream stream = stream(streams,
                                          new RecordingStreamWriter(),
                                          new ArrayList<>(),
                                          sniContext(),
                                          List.of(selector),
                                          new InboundDataBudget(1, 8192),
                                          _ -> { });
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithAuthority("api.example.com"), false);
        Thread worker = Thread.ofVirtual().start(() -> {
            try {
                stream.run();
            } finally {
                workerExited.countDown();
            }
        });
        assertThat("selector entered", selectorEntered.await(5, TimeUnit.SECONDS), is(true));

        stream.abortConnection();

        assertThat("selector interrupted", selectorInterrupted.await(5, TimeUnit.SECONDS), is(true));
        selectorRelease.countDown();
        assertThat("worker exited", workerExited.await(5, TimeUnit.SECONDS), is(true));
        worker.join();
        verify(handler).rstStream(any(Http2RstStream.class));
        verify(handler, never()).init();
    }

    @Test
    void peerResetThenConnectionAbortCancelsInitializedSubprotocolOnce() throws InterruptedException {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        CountDownLatch initialized = new CountDownLatch(1);
        CountDownLatch workerExited = new CountDownLatch(1);
        Http2SubProtocolSelector.SubProtocolHandler handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        doAnswer(_ -> {
            initialized.countDown();
            return null;
        }).when(handler).init();
        when(handler.streamState()).thenReturn(Http2StreamState.OPEN);
        Http2SubProtocolSelector selector = (ctx,
                                             prologue,
                                             headers,
                                             streamWriter,
                                             streamId,
                                             serverSettings,
                                             clientSettings,
                                             streamFlowControl,
                                             currentStreamState,
                                             router) -> new SubProtocolResult(true, handler);
        Http2ServerStream stream = stream(streams,
                                          new RecordingStreamWriter(),
                                          new ArrayList<>(),
                                          sniContext(),
                                          List.of(selector),
                                          new InboundDataBudget(1, 8192),
                                          _ -> { });
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithAuthority("api.example.com"), false);
        Thread worker = Thread.ofVirtual().start(() -> {
            try {
                stream.run();
            } catch (ServerConnectionException _) {
                // Expected when connection teardown interrupts the DATA waiter.
            } finally {
                workerExited.countDown();
            }
        });
        assertThat("subprotocol initialized", initialized.await(5, TimeUnit.SECONDS), is(true));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (worker.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat("worker waits for DATA", worker.getState(), is(Thread.State.WAITING));

        stream.rstStream(new Http2RstStream(Http2ErrorCode.CANCEL));
        stream.abortConnection();

        assertThat("worker exited", workerExited.await(5, TimeUnit.SECONDS), is(true));
        worker.join();
        verify(handler, times(1)).rstStream(any(Http2RstStream.class));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
    }

    @Test
    void asynchronousSubprotocolCloseOwnsTerminalState() throws InterruptedException {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        CountDownLatch initialized = new CountDownLatch(1);
        CountDownLatch workerExited = new CountDownLatch(1);
        AtomicReference<Runnable> closeListener = new AtomicReference<>();
        Http2SubProtocolSelector.SubProtocolHandler handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        doAnswer(invocation -> {
            closeListener.set(invocation.getArgument(0));
            return null;
        }).when(handler).onStreamClosed(any(Runnable.class));
        doAnswer(_ -> {
            initialized.countDown();
            return null;
        }).when(handler).init();
        when(handler.streamState()).thenReturn(Http2StreamState.OPEN);
        Http2SubProtocolSelector selector = (ctx,
                                             prologue,
                                             headers,
                                             streamWriter,
                                             streamId,
                                             serverSettings,
                                             clientSettings,
                                             streamFlowControl,
                                             currentStreamState,
                                             router) -> new SubProtocolResult(true, handler);
        Http2ServerStream stream = stream(streams,
                                          new RecordingStreamWriter(),
                                          new ArrayList<>(),
                                          sniContext(),
                                          List.of(selector),
                                          new InboundDataBudget(1, 8192),
                                          _ -> { });
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        stream.prologue(PROLOGUE);
        stream.headers(headersWithAuthority("api.example.com"), false);
        Thread worker = Thread.ofVirtual().start(() -> {
            try {
                stream.run();
            } finally {
                workerExited.countDown();
            }
        });
        assertThat("subprotocol initialized", initialized.await(5, TimeUnit.SECONDS), is(true));

        closeListener.get().run();
        stream.abortConnection();

        assertThat("worker exited", workerExited.await(5, TimeUnit.SECONDS), is(true));
        worker.join();
        verify(handler, never()).rstStream(any(Http2RstStream.class));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
    }

    private void assertExceptionalHandlerExitReleasesQueuedData(RuntimeException failure,
                                                                boolean endOfStream,
                                                                List<Integer> expectedLocallyResetStreams) {
        Http2ConnectionStreams streams = new Http2ConnectionStreams();
        RecordingStreamWriter writer = new RecordingStreamWriter();
        List<WindowUpdate> windowUpdates = new ArrayList<>();
        List<Integer> locallyResetStreams = new ArrayList<>();
        var budget = new InboundDataBudget(1, 8192);
        Http2SubProtocolSelector.SubProtocolHandler handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
        doThrow(failure).when(handler).init();
        Http2SubProtocolSelector selector = (ctx,
                                             prologue,
                                             headers,
                                             streamWriter,
                                             streamId,
                                             serverSettings,
                                             clientSettings,
                                             streamFlowControl,
                                             currentStreamState,
                                             router) -> new SubProtocolResult(true, handler);
        Http2ServerStream stream = stream(streams,
                                          writer,
                                          windowUpdates,
                                          sniContext(),
                                          List.of(selector),
                                          budget,
                                          locallyResetStreams::add);
        streams.put(new Http2Connection.StreamContext(STREAM_ID, 8192, stream));
        byte[] entity = "hello".getBytes();
        stream.prologue(PROLOGUE);
        stream.headers(headersWithAuthority("api.example.com"), false);
        stream.flowControl().inbound().decrementWindowSize(entity.length);
        stream.data(Http2FrameHeader.create(entity.length,
                                            Http2FrameTypes.DATA,
                                            Http2Flag.DataFlags.create(endOfStream ? Http2Flag.END_OF_STREAM : 0),
                                            STREAM_ID),
                    BufferData.create(entity),
                    endOfStream);

        assertThat(assertThrows(RuntimeException.class, stream::run), sameInstance(failure));
        streams.doMaintenance();

        assertThat(budget.availableFrames(), is(1));
        assertThat(budget.availableBytes(), is(8192L));
        assertThat(windowUpdates, is(List.of(new WindowUpdate(0, entity.length))));
        assertThat(locallyResetStreams, is(expectedLocallyResetStreams));
        assertThat(writer.rstStreamCodes, is(List.of(Http2ErrorCode.INTERNAL)));
        assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
        assertThat(streams.get(STREAM_ID), is(nullValue()));
    }

    private static Http2ServerStream stream(Http2ConnectionStreams streams, Http2StreamWriter writer) {
        return stream(streams, writer, new ArrayList<>());
    }

    private static Http2ServerStream stream(Http2ConnectionStreams streams,
                                            Http2StreamWriter writer,
                                            SniContext sniContext) {
        return stream(streams, writer, new ArrayList<>(), sniContext);
    }

    private static Http2ServerStream stream(Http2ConnectionStreams streams,
                                            Http2StreamWriter writer,
                                            List<WindowUpdate> windowUpdates) {
        return stream(streams, writer, windowUpdates, sniContext());
    }

    private static Http2ServerStream stream(Http2ConnectionStreams streams,
                                            Http2StreamWriter writer,
                                            List<WindowUpdate> windowUpdates,
                                            SniContext sniContext) {
        return stream(streams, writer, windowUpdates, sniContext, NO_OP_RESET_TRACKER);
    }

    private static Http2ServerStream stream(Http2ConnectionStreams streams,
                                            Http2StreamWriter writer,
                                            List<WindowUpdate> windowUpdates,
                                            SniContext sniContext,
                                            Http2ServerStream.LocallyResetStreamTracker resetTracker) {
        return stream(streams, writer, windowUpdates, sniContext, resetTracker, List.of());
    }

    private static Http2ServerStream stream(Http2ConnectionStreams streams,
                                            Http2StreamWriter writer,
                                            List<WindowUpdate> windowUpdates,
                                            SniContext sniContext,
                                            Http2ServerStream.LocallyResetStreamTracker resetTracker,
                                            List<Http2SubProtocolSelector> subProtocolSelectors) {
        return stream(streams,
                      writer,
                      windowUpdates,
                      sniContext,
                      resetTracker,
                      subProtocolSelectors,
                      8192);
    }

    private static Http2ServerStream stream(Http2ConnectionStreams streams,
                                            Http2StreamWriter writer,
                                            List<WindowUpdate> windowUpdates,
                                            SniContext sniContext,
                                            Http2ServerStream.LocallyResetStreamTracker resetTracker,
                                            List<Http2SubProtocolSelector> subProtocolSelectors,
                                            int initialWindowSize) {
        return stream(streams,
                      writer,
                      windowUpdates,
                      sniContext,
                      resetTracker,
                      subProtocolSelectors,
                      new InboundDataBudget(1024, 2L * initialWindowSize),
                      initialWindowSize);
    }

    private static Http2ServerStream stream(Http2ConnectionStreams streams,
                                            Http2StreamWriter writer,
                                            List<WindowUpdate> windowUpdates,
                                            SniContext sniContext,
                                            List<Http2SubProtocolSelector> subProtocols,
                                            InboundDataBudget budget,
                                            IntConsumer locallyResetStreams) {
        return stream(streams,
                      writer,
                      windowUpdates,
                      sniContext,
                      new ConsumerResetTracker(locallyResetStreams),
                      subProtocols,
                      budget,
                      8192);
    }

    private static Http2ServerStream stream(Http2ConnectionStreams streams,
                                            Http2StreamWriter writer,
                                            List<WindowUpdate> windowUpdates,
                                            SniContext sniContext,
                                            Http2ServerStream.LocallyResetStreamTracker resetTracker,
                                            List<Http2SubProtocolSelector> subProtocols,
                                            InboundDataBudget budget,
                                            int initialWindowSize) {
        Http2Config config = Http2Config.builder()
                .initialWindowSize(initialWindowSize)
                .maxFrameSize(16384)
                .build();
        ConnectionFlowControl flowControl = ConnectionFlowControl.serverBuilder((streamId, windowUpdate) ->
                        windowUpdates.add(new WindowUpdate(streamId, windowUpdate.windowSizeIncrement())))
                .initialWindowSize(config.initialWindowSize())
                .maxFrameSize(config.maxFrameSize())
                .build();
        return new Http2ServerStream(connectionContext(sniContext),
                                     streams,
                                     new Http2StreamAdmissionGate(),
                                     resetTracker,
                                     HttpRouting.empty(),
                                     config,
                                     subProtocols,
                                     STREAM_ID,
                                     Http2Settings.builder().build(),
                                     Http2Settings.builder().build(),
                                     writer,
                                     flowControl,
                                     budget,
                                     new Http2ConnectionChecks(config, mock(Http2Connection.class)));
    }

    private static ConnectionContext connectionContext() {
        return connectionContext(sniContext());
    }

    private static ConnectionContext connectionContext(SniContext sniContext) {
        ListenerContext listenerContext = Http2TestFixtures.listenerContext();
        when(listenerContext.directHandlers()).thenReturn(DirectHandlers.create());

        ConnectionContext ctx = mock(ConnectionContext.class);
        when(ctx.router()).thenReturn(Router.empty());
        when(ctx.listenerContext()).thenReturn(listenerContext);
        when(ctx.sniContext()).thenReturn(Optional.of(sniContext));
        return ctx;
    }

    private static SniContext sniContext() {
        return new SniContext() {
            @Override
            public Optional<String> presentedHost() {
                return Optional.of("api.example.com");
            }

            @Override
            public Optional<String> matchedHost() {
                return Optional.of("api.example.com");
            }

            @Override
            public SniMatchType matchType() {
                return SniMatchType.EXACT;
            }

            @Override
            public AuthorityCheck checkAuthority(UriAuthority authority) {
                return AuthorityCheck.ALLOWED;
            }
        };
    }

    private static SniContext parsingSniContext() {
        return new SniContext() {
            @Override
            public Optional<String> presentedHost() {
                return Optional.of("api.example.com");
            }

            @Override
            public Optional<String> matchedHost() {
                return Optional.of("api.example.com");
            }

            @Override
            public SniMatchType matchType() {
                return SniMatchType.EXACT;
            }

            @Override
            public AuthorityCheck checkAuthority(UriAuthority authority) {
                authority.host();
                return AuthorityCheck.ALLOWED;
            }
        };
    }

    private static Http2Headers headersWithoutAuthority() {
        return headersWithoutAuthority("1");
    }

    private static Http2Headers headersWithoutAuthority(String contentLength) {
        WritableHeaders<?> headers = WritableHeaders.create();
        headers.add(Http2Headers.METHOD_NAME, Method.GET.text());
        headers.add(Http2Headers.PATH_NAME, "/");
        headers.add(Http2Headers.SCHEME_NAME, "https");
        headers.add(HeaderNames.CONTENT_LENGTH, contentLength);
        return Http2Headers.create(headers);
    }

    private static Http2Headers headersWithAuthority(String authority) {
        return headersWithAuthority(authority, null);
    }

    private static Http2Headers headersWithAuthority(String authority, String contentLength) {
        WritableHeaders<?> headers = WritableHeaders.create();
        headers.add(Http2Headers.METHOD_NAME, Method.GET.text());
        headers.add(Http2Headers.PATH_NAME, "/");
        headers.add(Http2Headers.SCHEME_NAME, "https");
        headers.add(Http2Headers.AUTHORITY_NAME, authority);
        if (contentLength != null) {
            headers.add(HeaderNames.CONTENT_LENGTH, contentLength);
        }
        return Http2Headers.create(headers);
    }

    private static Http2Headers unsupportedEncodingHeadHeaders() {
        WritableHeaders<?> headers = WritableHeaders.create();
        headers.add(Http2Headers.METHOD_NAME, Method.HEAD.text());
        headers.add(Http2Headers.PATH_NAME, "/");
        headers.add(Http2Headers.SCHEME_NAME, "https");
        headers.add(Http2Headers.AUTHORITY_NAME, "api.example.com");
        headers.add(HeaderNames.CONTENT_ENCODING, "unsupported");
        return Http2Headers.create(headers);
    }

    private static void writeRacingData(Http2ServerStream stream, int length) {
        byte[] entity = new byte[length];
        stream.checkDataReceivable();
        stream.flowControl().inbound().decrementWindowSize(entity.length);
        stream.data(Http2FrameHeader.create(entity.length,
                                            Http2FrameTypes.DATA,
                                            Http2Flag.DataFlags.create(0),
                                            STREAM_ID),
                    BufferData.create(entity),
                    false);
    }

    private record WindowUpdate(int streamId, int increment) {
    }

    private static final class NoOpResetTracker implements Http2ServerStream.LocallyResetStreamTracker {
        @Override
        public void add(int streamId,
                        Http2ServerStream.LocallyResetStreamState streamState,
                        Http2ServerStream.ResetReason reason) {
        }

        @Override
        public void localComplete(int streamId) {
        }

        @Override
        public void remoteComplete(int streamId) {
        }
    }

    private static final class RecordingResetTracker implements Http2ServerStream.LocallyResetStreamTracker {
        private int adds;
        private int localCompletes;
        private int remoteCompletes;
        private Http2ServerStream.LocallyResetStreamState streamState;

        @Override
        public void add(int streamId,
                        Http2ServerStream.LocallyResetStreamState streamState,
                        Http2ServerStream.ResetReason reason) {
            adds++;
            this.streamState = streamState;
        }

        @Override
        public void localComplete(int streamId) {
            localCompletes++;
        }

        @Override
        public void remoteComplete(int streamId) {
            remoteCompletes++;
        }
    }

    private static final class ConsumerResetTracker implements Http2ServerStream.LocallyResetStreamTracker {
        private final IntConsumer consumer;

        private ConsumerResetTracker(IntConsumer consumer) {
            this.consumer = consumer;
        }

        @Override
        public void add(int streamId,
                        Http2ServerStream.LocallyResetStreamState streamState,
                        Http2ServerStream.ResetReason reason) {
            consumer.accept(streamId);
        }

        @Override
        public void localComplete(int streamId) {
        }

        @Override
        public void remoteComplete(int streamId) {
        }
    }

    private static final class MappedErrorFixture {
        private final Http2Config config = Http2Config.create();
        private final ConnectionContext context = connectionContext();
        private final Http2ConnectionStreams streams = new Http2ConnectionStreams();
        private final Http2StreamAdmissionGate gate = new Http2StreamAdmissionGate();
        private final InboundDataBudget budget;
        private final Http2LocallyResetStreams resetTracker = new Http2LocallyResetStreams(2);
        private final Http2ConnectionChecks checks = mock(Http2ConnectionChecks.class);
        private final RecordingConnectionWriter writer;
        private final ConnectionFlowControl flowControl;
        private final HttpRouting routing;

        private MappedErrorFixture(HttpRouting routing) {
            this(routing, new RecordingConnectionWriter());
        }

        private MappedErrorFixture(HttpRouting routing, RecordingConnectionWriter writer) {
            this(routing, writer, new InboundDataBudget(16, 65536));
        }

        private MappedErrorFixture(HttpRouting routing, RecordingConnectionWriter writer, InboundDataBudget budget) {
            this.routing = routing;
            this.writer = writer;
            this.budget = budget;
            writer.completeTerminalWrites = true;
            when(context.listenerContext().contentEncodingContext()).thenReturn(ContentEncodingContext.create());
            flowControl = ConnectionFlowControl.serverBuilder((_, _) -> { })
                    .initialWindowSize(config.initialWindowSize())
                    .maxFrameSize(config.maxFrameSize())
                    .build();
        }

        private Http2ServerStream stream(int streamId) {
            return stream(streamId, checks);
        }

        private Http2ServerStream stream(int streamId, Http2ConnectionChecks connectionChecks) {
            var stream = new Http2ServerStream(context, streams, gate, resetTracker, routing, config, List.of(),
                                               streamId, Http2Settings.builder().build(), Http2Settings.builder().build(),
                                               writer, flowControl, budget,
                                               connectionChecks);
            streams.put(new Http2Connection.StreamContext(streamId, config.initialWindowSize(), stream));
            stream.requestLimit(FixedLimit.create());
            return stream;
        }
    }

    private static final class RecordingStreamWriter implements Http2StreamWriter {
        private Status status;
        private Http2Headers headers;
        private Http2Flag.HeaderFlags headerFlags;
        private Http2FrameData dataFrame;
        private int rstStreamCount;
        private final List<Http2ErrorCode> rstStreamCodes = new ArrayList<>();

        @Override
        public void write(Http2FrameData frame) {
            if (frame.header().type() == Http2FrameTypes.RST_STREAM.type()) {
                rstStreamCount++;
                rstStreamCodes.add(Http2RstStream.create(frame.data()).errorCode());
            }
        }

        @Override
        public void writeData(Http2FrameData frame, FlowControl.Outbound flowControl) {
        }

        @Override
        public int writeHeaders(Http2Headers headers,
                                int streamId,
                                Http2Flag.HeaderFlags flags,
                                FlowControl.Outbound flowControl) {
            this.status = headers.status();
            this.headers = headers;
            this.headerFlags = flags;
            this.dataFrame = null;
            return 0;
        }

        @Override
        public int writeHeaders(Http2Headers headers,
                                int streamId,
                                Http2Flag.HeaderFlags flags,
                                Http2FrameData dataFrame,
                                FlowControl.Outbound flowControl) {
            this.status = headers.status();
            this.headers = headers;
            this.headerFlags = flags;
            this.dataFrame = dataFrame;
            return 0;
        }
    }

    private static final class RecordingConnectionWriter extends Http2ConnectionWriter {
        private final boolean blockTerminalCallback;
        private final Throwable terminalWriteFailure;
        private final CountDownLatch terminalCallbackReady = new CountDownLatch(1);
        private final CountDownLatch terminalCallbackMayRun = new CountDownLatch(1);
        private final CountDownLatch terminalCallbackCompleted = new CountDownLatch(1);
        private final List<Http2ErrorCode> rstStreamCodes = new ArrayList<>();
        private Runnable beforeResetWrite = () -> { };
        private Runnable terminalCallback;
        private int rstStreamCount;
        private boolean completeTerminalWrites;
        private Http2Headers headers;

        private RecordingConnectionWriter() {
            this(false, null);
        }

        private RecordingConnectionWriter(boolean blockTerminalCallback) {
            this(blockTerminalCallback, null);
        }

        private RecordingConnectionWriter(Throwable terminalWriteFailure) {
            this(false, terminalWriteFailure);
        }

        private RecordingConnectionWriter(boolean blockTerminalCallback, Throwable terminalWriteFailure) {
            super(mock(SocketContext.class), mock(DataWriter.class), List.of());
            this.blockTerminalCallback = blockTerminalCallback;
            this.terminalWriteFailure = terminalWriteFailure;
        }

        @Override
        public void write(Http2FrameData frame) {
            if (frame.header().type() == Http2FrameTypes.RST_STREAM.type()) {
                beforeResetWrite.run();
                rstStreamCount++;
                rstStreamCodes.add(Http2RstStream.create(frame.data()).errorCode());
            }
        }

        @Override
        public void writeData(Http2FrameData frame, FlowControl.Outbound flowControl) {
        }

        @Override
        public int writeData(Http2FrameData frame,
                             FlowControl.Outbound flowControl,
                             Runnable onEndStreamFrameWritten) {
            failTerminalWrite();
            captureTerminalCallback(onEndStreamFrameWritten);
            return 0;
        }

        @Override
        public int writeHeaders(Http2Headers headers,
                                int streamId,
                                Http2Flag.HeaderFlags flags,
                                FlowControl.Outbound flowControl) {
            this.headers = headers;
            return 0;
        }

        @Override
        public int writeHeaders(Http2Headers headers,
                                int streamId,
                                Http2Flag.HeaderFlags flags,
                                FlowControl.Outbound flowControl,
                                Runnable onEndStreamFrameWritten) {
            this.headers = headers;
            if (flags.endOfStream()) {
                failTerminalWrite();
                captureTerminalCallback(onEndStreamFrameWritten);
            }
            return 0;
        }

        @Override
        public int writeHeaders(Http2Headers headers,
                                int streamId,
                                Http2Flag.HeaderFlags flags,
                                Http2FrameData dataFrame,
                                FlowControl.Outbound flowControl) {
            this.headers = headers;
            return 0;
        }

        @Override
        public int writeHeaders(Http2Headers headers,
                                int streamId,
                                Http2Flag.HeaderFlags flags,
                                Http2FrameData dataFrame,
                                FlowControl.Outbound flowControl,
                                Runnable onEndStreamFrameWritten) {
            this.headers = headers;
            failTerminalWrite();
            captureTerminalCallback(onEndStreamFrameWritten);
            return 0;
        }

        private void failTerminalWrite() {
            if (terminalWriteFailure instanceof RuntimeException failure) {
                throw failure;
            }
            if (terminalWriteFailure instanceof Error failure) {
                throw failure;
            }
        }

        private void captureTerminalCallback(Runnable callback) {
            terminalCallback = callback;
            if (completeTerminalWrites) {
                completeTerminalWrite();
                return;
            }
            if (!blockTerminalCallback) {
                return;
            }
            terminalCallbackReady.countDown();
            try {
                if (!terminalCallbackMayRun.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to run terminal callback");
                }
                completeTerminalWrite();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting to run terminal callback", e);
            } finally {
                terminalCallbackCompleted.countDown();
            }
        }

        private void completeTerminalWrite() {
            assertThat(terminalCallback, is(org.hamcrest.Matchers.notNullValue()));
            terminalCallback.run();
            terminalCallback = null;
        }

        private boolean hasPendingTerminalCallback() {
            return terminalCallback != null;
        }
    }
}
