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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.concurrency.limits.Limit;
import io.helidon.common.concurrency.limits.LimitAlgorithm;
import io.helidon.http.BadRequestException;
import io.helidon.http.DirectHandler;
import io.helidon.http.HttpException;
import io.helidon.http.HttpPrologue;
import io.helidon.http.HttpTransportObserver.ConnectionObservation;
import io.helidon.http.HttpTransportObserver.Direction;
import io.helidon.http.HttpTransportObserver.Initiator;
import io.helidon.http.HttpTransportObserver.StreamOutcome;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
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
import io.helidon.http.media.MediaContext;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ListenerConfig;
import io.helidon.webserver.ListenerContext;
import io.helidon.webserver.Router;
import io.helidon.webserver.http.DirectHandlers;
import io.helidon.webserver.http.HttpRouting;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Http2RoutingRejectionTest {
    @ParameterizedTest
    @CsvSource({"false, false, false", "true, true, false", "false, true, true", "true, false, true"})
    void badRequestCompletesAndCancelsAnUnfinishedUpload(boolean customHandler, boolean fromRoute, boolean remoteEnded)
            throws Exception {
        checkFailure(customHandler, fromRoute, remoteEnded, "BAD_REQUEST", Http2ErrorCode.NO_ERROR);
    }

    @ParameterizedTest
    @ValueSource(strings = {"IO", "DIRECT_HANDLER"})
    void terminalRoutingFailureDoesNotDrainAnUnfinishedUpload(String kind) throws Exception {
        checkFailure(false, false, false, kind,
                     kind.equals("IO") ? Http2ErrorCode.INTERNAL : Http2ErrorCode.STREAM_CLOSED);
    }

    @ParameterizedTest
    @CsvSource({"PROTOCOL, false, PROTOCOL", "PROTOCOL, true, PROTOCOL",
                "FLOW_CONTROL, false, FLOW_CONTROL", "FLOW_CONTROL, true, FLOW_CONTROL",
                "CLOSE, false, STREAM_CLOSED", "CLOSE, true, STREAM_CLOSED"})
    void terminalRoutingFailurePreservesResetCode(String kind, boolean fromRoute, Http2ErrorCode expectedCode)
            throws Exception {
        checkFailure(false, fromRoute, false, kind, expectedCode);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void uploadCancellationWaitsForQueuedTerminalResponse(boolean remoteEnded) throws Exception {
        checkFailure(false, false, remoteEnded, "QUEUED_BAD_REQUEST", Http2ErrorCode.NO_ERROR);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void peerEndBeforeQueuedRejectionPublicationClosesObservation(boolean dataEnd) throws Exception {
        checkFailure(false, false, false, dataEnd ? "QUEUED_DATA_END" : "QUEUED_HEADERS_END", Http2ErrorCode.NO_ERROR);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ordinaryHttpBadRequestPreservesTheCompletedResponse(boolean fromRoute) throws Exception {
        checkFailure(false, fromRoute, false, "HTTP_BAD_REQUEST", Http2ErrorCode.NO_ERROR);
    }

    private void checkFailure(boolean customHandler, boolean fromRoute, boolean remoteEnded, String kind,
                              Http2ErrorCode expectedCode) throws Exception {
        var handlerCalls = new AtomicInteger();
        var responseHeaders = new AtomicReference<Http2Headers>();
        var resets = new AtomicInteger();
        var resetCode = new AtomicReference<Http2ErrorCode>();
        var sent = new CountDownLatch(1);
        boolean queued = kind.startsWith("QUEUED_");
        boolean peerEnds = kind.equals("QUEUED_DATA_END") || kind.equals("QUEUED_HEADERS_END");
        boolean rejected = kind.equals("BAD_REQUEST") || kind.equals("HTTP_BAD_REQUEST") || queued;
        var terminalResponse = new AtomicReference<Runnable>();
        Http2StreamWriter writer = queued ? mock(Http2ConnectionWriter.class) : mock(Http2StreamWriter.class);
        doAnswer(call -> {
            responseHeaders.set(call.getArgument(0));
            sent.countDown();
            return 0;
        }).when(writer).writeHeaders(any(), anyInt(), any(), any());
        if (queued) {
            doAnswer(call -> {
                responseHeaders.set(call.getArgument(0));
                terminalResponse.set(call.getArgument(4));
                sent.countDown();
                return 0;
            }).when((Http2ConnectionWriter) writer).writeHeaders(any(), anyInt(), any(),
                    any(FlowControl.Outbound.class), any(Runnable.class));
            doAnswer(call -> {
                responseHeaders.set(call.getArgument(0));
                terminalResponse.set(call.getArgument(5));
                sent.countDown();
                return 0;
            }).when((Http2ConnectionWriter) writer).writeHeaders(any(), anyInt(), any(), any(Http2FrameData.class),
                    any(FlowControl.Outbound.class), any(Runnable.class));
        }
        doAnswer(call -> {
            Http2FrameData frame = call.getArgument(0);
            assertThat(frame.header().type(), is(Http2FrameTypes.RST_STREAM.type()));
            resetCode.set(Http2RstStream.create(frame.data()).errorCode());
            resets.incrementAndGet();
            return null;
        }).when(writer).write(any());
        var listener = mock(ListenerContext.class, RETURNS_DEEP_STUBS);
        when(listener.config()).thenReturn(ListenerConfig.create());
        var directCalls = new AtomicInteger();
        when(listener.directHandlers()).thenReturn(kind.equals("DIRECT_HANDLER")
                ? DirectHandlers.builder().addHandler(DirectHandler.EventType.BAD_REQUEST, (_, _, _, _, _) -> {
                    directCalls.incrementAndGet();
                    throw new BadRequestException("Synthetic failing direct handler");
                }).build() : DirectHandlers.create());
        when(listener.mediaContext()).thenReturn(MediaContext.create());
        var context = mock(ConnectionContext.class);
        when(context.listenerContext()).thenReturn(listener);
        when(context.router()).thenReturn(Router.empty());
        when(context.sniContext()).thenReturn(Optional.empty());
        RuntimeException failure = switch (kind) {
        case "IO" -> new UncheckedIOException(new IOException("Synthetic terminal I/O"));
        case "HTTP_BAD_REQUEST" -> new HttpException("Synthetic routing HTTP bad request", Status.BAD_REQUEST_400);
        case "CLOSE" -> new CloseConnectionException("Synthetic terminal routing failure");
        case "PROTOCOL", "FLOW_CONTROL" -> new CloseConnectionException("Synthetic HTTP/2 routing failure",
                new Http2Exception(Http2ErrorCode.valueOf(kind), "Synthetic HTTP/2 failure"));
        default -> new BadRequestException("Synthetic detail that must remain private by default");
        };
        var routing = HttpRouting.builder();
        if (customHandler) {
            routing.error(BadRequestException.class, (_, _, _) -> handlerCalls.incrementAndGet());
        }
        routing.addFilter((chain, request, _) -> {
                    if (kind.equals("DIRECT_HANDLER")) {
                        request.reset();
                    }
                    chain.proceed();
                })
                .addFilter((chain, _, _) -> {
                    if (fromRoute) {
                        chain.proceed();
                    } else {
                        throw failure;
                    }
                }).get("/", (_, _) -> { throw failure; });
        var config = Http2Config.create();
        var flowControl = ConnectionFlowControl.serverBuilder((_, _) -> { })
                .initialWindowSize(config.initialWindowSize()).maxFrameSize(config.maxFrameSize()).build();
        var streams = new Http2ConnectionStreams();
        var stream = new Http2ServerStream(context, streams, new Http2StreamAdmissionGate(),
                mock(Http2ServerStream.LocallyResetStreamTracker.class), routing.build(), config, List.of(), 1,
                Http2Settings.builder().build(), Http2Settings.builder().build(), writer, flowControl,
                new InboundDataBudget(4, 8192), new Http2ConnectionChecks(config, mock(Http2Connection.class)));
        var limit = mock(Limit.class);
        when(limit.tryAcquireOutcome(true)).thenReturn(LimitAlgorithm.Outcome.immediateAcceptance(
                "test", "test", mock(LimitAlgorithm.Token.class)));
        stream.requestLimit(limit);
        var observation = mock(ConnectionObservation.class);
        var completions = new AtomicInteger();
        var outcome = new AtomicReference<StreamOutcome>();
        when(observation.streamOpened(Direction.BIDIRECTIONAL, Initiator.REMOTE)).thenReturn(result -> {
            outcome.set(result);
            completions.incrementAndGet();
        });
        stream.observe(new Http2TransportObservation(observation), remoteEnded);
        streams.put(new Http2Connection.StreamContext(1, config.initialWindowSize(), stream));
        stream.prologue(HttpPrologue.create("HTTP/2", "HTTP", "2", Method.GET, "/", true));
        var headers = Http2Headers.create(WritableHeaders.create()
                .add(Http2Headers.METHOD_NAME, "GET").add(Http2Headers.PATH_NAME, "/")
                .add(Http2Headers.SCHEME_NAME, "http").add(Http2Headers.AUTHORITY_NAME, "localhost"));
        stream.headers(headers, remoteEnded);
        Thread runner = Thread.ofVirtual().unstarted(stream);
        try {
            runner.start();
            if (rejected) {
                assertThat("The rejection is sent without waiting for request DATA", sent.await(5, TimeUnit.SECONDS), is(true));
            }
            assertThat("The runner stops without a client END_STREAM", runner.join(Duration.ofSeconds(5)), is(true));
            if (rejected) {
                assertThat(responseHeaders.get().status(), is(Status.BAD_REQUEST_400));
                assertThat(responseHeaders.get().httpHeaders().contentLength().orElseThrow(), is(0L));
            } else {
                assertThat(responseHeaders.get(), nullValue());
                assertThat(directCalls.get(), is(kind.equals("DIRECT_HANDLER") ? 1 : 0));
            }
            if (queued) {
                assertThat("An upload reset must follow the final response write", resets.get(), is(0));
                assertThat(stream.streamState(), not(is(Http2StreamState.CLOSED)));
                assertThat(terminalResponse.get(), notNullValue());
                if (peerEnds) {
                    if (kind.equals("QUEUED_DATA_END")) {
                        stream.data(Http2FrameHeader.create(0, Http2FrameTypes.DATA,
                                Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM), 1), BufferData.empty(), true);
                    } else {
                        stream.closeFromRemote();
                    }
                    assertThat(completions.get(), is(0));
                }
                terminalResponse.get().run();
                if (peerEnds) {
                    assertThat(completions.get(), is(1));
                    assertThat(outcome.get(), is(StreamOutcome.COMPLETED));
                }
            }
            assertThat(resets.get(), is(remoteEnded || peerEnds ? 0 : 1));
            assertThat(resetCode.get(), is(remoteEnded || peerEnds ? null : expectedCode));
            if (!remoteEnded && !peerEnds) {
                // DATA already in flight after cancellation must be discarded without reopening the stream.
                stream.data(Http2FrameHeader.create(1, Http2FrameTypes.DATA, Http2Flag.DataFlags.create(0), 1),
                            BufferData.create(new byte[1]), false);
                assertThat(resets.get(), is(1));
            }
            assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
            streams.doMaintenance();
            assertThat(streams.get(1), nullValue());
            assertThat(handlerCalls.get(), is(customHandler ? 1 : 0));
        } finally {
            runner.interrupt();
            assertThat("No rejected stream runner leaks", runner.join(Duration.ofSeconds(5)), is(true));
        }
    }
}
