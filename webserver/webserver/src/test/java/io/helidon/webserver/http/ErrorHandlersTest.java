/*
 * Copyright (c) 2022, 2026 Oracle and/or its affiliates.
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

package io.helidon.webserver.http;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

import io.helidon.common.testing.junit5.InMemoryLoggingHandler;
import io.helidon.common.uri.UriFragment;
import io.helidon.common.uri.UriPath;
import io.helidon.common.uri.UriQuery;
import io.helidon.http.DirectHandler;
import io.helidon.http.ForbiddenException;
import io.helidon.http.HeaderValues;
import io.helidon.http.HttpException;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Method;
import io.helidon.http.NotFoundException;
import io.helidon.http.RequestException;
import io.helidon.http.ServerResponseHeaders;
import io.helidon.http.Status;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.media.ReadableEntityBase;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ErrorHandling;
import io.helidon.webserver.ListenerConfig;
import io.helidon.webserver.ListenerContext;

import org.hamcrest.Matcher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import static io.helidon.common.testing.junit5.OptionalMatcher.optionalEmpty;
import static io.helidon.common.testing.junit5.OptionalMatcher.optionalValue;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ErrorHandlersTest {
    static Stream<TestData> testData() {
        return Stream.of(
                new TestData(ErrorHandlers.create(Map.of()),
                             optionalEmpty(),
                             optionalEmpty(),
                             optionalEmpty(),
                             optionalEmpty(),
                             optionalEmpty(),
                             optionalEmpty()),
                new TestData(ErrorHandlers.create(Map.of(Throwable.class, new TestHandler<>("Throwable"))),
                             optionalValue(instanceOf(TestHandler.class)),
                             optionalValue(instanceOf(TestHandler.class)),
                             optionalValue(instanceOf(TestHandler.class)),
                             optionalValue(instanceOf(TestHandler.class)),
                             optionalValue(instanceOf(TestHandler.class)),
                             optionalValue(instanceOf(TestHandler.class))),
                new TestData(ErrorHandlers.create(Map.of(Exception.class, new TestHandler<>("Exception"))),
                             optionalEmpty(),
                             optionalValue(instanceOf(TestHandler.class)),
                             optionalValue(instanceOf(TestHandler.class)),
                             optionalValue(instanceOf(TestHandler.class)),
                             optionalValue(instanceOf(TestHandler.class)),
                             optionalValue(instanceOf(TestHandler.class))),
                new TestData(ErrorHandlers.create(Map.of(RuntimeException.class, new TestHandler<>("RuntimeException"))),
                             optionalEmpty(),
                             optionalEmpty(),
                             optionalValue(instanceOf(TestHandler.class)),
                             optionalValue(instanceOf(TestHandler.class)),
                             optionalValue(instanceOf(TestHandler.class)),
                             optionalEmpty()),
                new TestData(ErrorHandlers.create(Map.of(TopRuntimeException.class, new TestHandler<>("TopRuntimeException"))),
                             optionalEmpty(),
                             optionalEmpty(),
                             optionalEmpty(),
                             optionalValue(instanceOf(TestHandler.class)),
                             optionalValue(instanceOf(TestHandler.class)),
                             optionalEmpty()),
                new TestData(ErrorHandlers.create(Map.of(ChildRuntimeException.class,
                                                         new TestHandler<>("ChildRuntimeException"))),
                             optionalEmpty(),
                             optionalEmpty(),
                             optionalEmpty(),
                             optionalEmpty(),
                             optionalValue(instanceOf(TestHandler.class)),
                             optionalEmpty())
        );
    }

    @ParameterizedTest
    @MethodSource("testData")
    void testHandlerFound(TestData testData) {
        ErrorHandlers handlers = testData.handlers();

        assertAll(
                () -> assertThat(handlers.errorHandler(Throwable.class), testData.tMatcher()),
                () -> assertThat(handlers.errorHandler(Exception.class), testData.eMatcher()),
                () -> assertThat(handlers.errorHandler(RuntimeException.class), testData.rtMatcher()),
                () -> assertThat(handlers.errorHandler(TopRuntimeException.class), testData.trtMatcher()),
                () -> assertThat(handlers.errorHandler(ChildRuntimeException.class), testData.crtMatcher()),
                () -> assertThat(handlers.errorHandler(OtherException.class), testData.oMatcher())
        );
    }

    @Test
    void testHandler() {
        ErrorHandlers handlers = ErrorHandlers.create(Map.of(TopRuntimeException.class,
                                                             (req, res, t) -> res.send(t.getMessage())));

        testHandler(handlers, new TopRuntimeException(), "Top");
        testHandler(handlers, new ChildRuntimeException(), "Child");
        testNoHandler(handlers, new OtherException(), "Other", true);
        testNoHandler(handlers, new OtherException(), "Internal Server Error", false);
    }

    @Test
    void testNoHandlerWithIncludedEntity() {
        ErrorHandlers handlers = ErrorHandlers.create(Map.of());

        testNoHandler(handlers, new OtherException(), "Other", true);
    }

    @Test
    void testCustomDirectHandlerEntityReturnedWithDefaultErrorHandling() {
        ErrorHandlers handlers = ErrorHandlers.create(Map.of());
        ConnectionContext ctx = mock(ConnectionContext.class);
        RoutingRequest req = mock(RoutingRequest.class);
        RoutingResponse res = mock(RoutingResponse.class);
        ListenerContext listenerContext = mock(ListenerContext.class);

        when(res.resetEntity()).thenReturn(true);
        when(res.headers()).thenReturn(ServerResponseHeaders.create());
        when(req.prologue()).thenReturn(HttpPrologue.create("http/1.0",
                                                            "http",
                                                            "1.0",
                                                            Method.GET,
                                                            UriPath.create("/"),
                                                            UriQuery.empty(),
                                                            UriFragment.empty()));
        when(req.content()).thenReturn(ReadableEntityBase.empty());
        when(ctx.listenerContext()).thenReturn(listenerContext);
        when(listenerContext.contentEncodingContext()).thenReturn(mock(ContentEncodingContext.class));
        when(listenerContext.config()).thenReturn(ListenerConfig.builder()
                                                  .errorHandling(ErrorHandling.builder()
                                                                         .includeEntity(false)
                                                                         .build())
                                                  .build());
        when(listenerContext.directHandlers()).thenReturn(DirectHandlers.builder()
                                                           .addHandler(DirectHandler.EventType.INTERNAL_ERROR,
                                                                       (request, eventType, status, headers, message) ->
                                                                               DirectHandler.TransportResponse.builder()
                                                                                       .status(status)
                                                                                       .entity("Custom error response")
                                                                                       .build())
                                                           .build());

        handlers.runWithErrorHandling(ctx, req, res, () -> {
            throw new OtherException();
        });

        verify(res, never()).automaticContentEncoding(false);
        var status = ArgumentCaptor.forClass(Status.class);
        verify(res).status(status.capture());
        assertThat(status.getValue(), is(Status.INTERNAL_SERVER_ERROR_500));

        var sent = ArgumentCaptor.forClass(byte[].class);
        verify(res).send(sent.capture());
        assertThat(new String(sent.getValue(), StandardCharsets.UTF_8), is("Custom error response"));
    }

    @Test
    void replacementHttpExceptionSelectsResponseStatusAndHeaders() {
        testReplacementHttpException(new ForbiddenException("Forbidden"), new NotFoundException("Hidden resource"));
    }

    @Test
    void replacementHttpExceptionOfSameClassSelectsResponseStatusAndHeaders() {
        testReplacementHttpException(new HttpException("Forbidden", Status.FORBIDDEN_403),
                                     new HttpException("Hidden resource", Status.NOT_FOUND_404));
    }

    @Test
    void failedErrorResponseCommitPropagatesWithoutAnotherReset() {
        var ctx = mock(ConnectionContext.class);
        var listener = mock(ListenerContext.class);
        when(ctx.listenerContext()).thenReturn(listener);
        when(listener.contentEncodingContext()).thenReturn(mock(ContentEncodingContext.class));
        var req = mock(RoutingRequest.class);
        when(req.prologue()).thenReturn(HttpPrologue.create("HTTP/1.1", "HTTP", "1.1", Method.GET, "/", true));
        var res = mock(RoutingResponse.class);
        when(res.resetEntity()).thenReturn(true, false);
        var failure = new CloseConnectionException("Commit failed", new IOException("Connection closed"));
        doThrow(failure).when(res).commit();
        ErrorHandler<ForbiddenException> handler = (_, response, _) -> response.send("Rejected");
        var handlers = ErrorHandlers.create(Map.of(ForbiddenException.class, handler));

        var thrown = assertThrows(CloseConnectionException.class, () -> handlers.runWithErrorHandling(ctx, req, res, () -> {
            throw new ForbiddenException("Forbidden");
        }));

        assertAll(() -> assertThat(thrown, sameInstance(failure)),
                  () -> verify(req).lastException(failure),
                  () -> verify(res).resetEntity());
    }

    @Test
    public void testCloseConnectionExceptionContainsCause() {
        ConnectionContext ctx = mock(ConnectionContext.class);
        when(ctx.listenerContext()).thenReturn(mock(ListenerContext.class));
        RoutingRequest req = mock(RoutingRequest.class);
        RoutingResponse res = mock(RoutingResponse.class);
        when(res.resetEntity()).thenReturn(false);
        ErrorHandlers handlers = ErrorHandlers.create(Map.of(OtherException.class,
                (request, response, t) -> res.send(t.getMessage())));
        try {
            handlers.runWithErrorHandling(ctx, req, res, () -> {
                throw new OtherException();
            });
            fail("It is expected a CloseConnectionException");
        } catch (CloseConnectionException e) {
            assertThat(e.getCause(), instanceOf(OtherException.class));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @ResourceLock("webserver-error-loggers")
    void sentInternalErrorRequestDetailsAreTraceOnly(boolean traceEnabled) {
        Logger logger = Logger.getLogger(ErrorHandlers.class.getName());
        Level previousLevel = logger.getLevel();
        try (var logs = InMemoryLoggingHandler.create(logger)) {
            logger.setLevel(traceEnabled ? Level.FINER : Level.WARNING);
            logs.setLevel(Level.ALL);
            ConnectionContext ctx = mock(ConnectionContext.class, CALLS_REAL_METHODS);
            ListenerContext listener = mock(ListenerContext.class);
            when(ctx.listenerContext()).thenReturn(listener);
            RoutingRequest request = mock(RoutingRequest.class);
            when(request.prologue()).thenReturn(HttpPrologue.create("HTTP/1.1",
                                                                   "HTTP",
                                                                   "1.1",
                                                                   Method.GET,
                                                                   UriPath.create("/sent-details"),
                                                                   UriQuery.empty(),
                                                                   UriFragment.empty()));
            RoutingResponse response = mock(RoutingResponse.class);
            RequestException failure = RequestException.builder()
                    .status(Status.INTERNAL_SERVER_ERROR_500)
                    .message("request failed")
                    .build();

            assertThrows(CloseConnectionException.class, () -> ErrorHandlers.create(Map.of())
                    .runWithErrorHandling(ctx, request, response, () -> {
                        throw failure;
                    }));

            verify(listener).logError(System.getLogger(ErrorHandlers.class.getName()), System.Logger.Level.WARNING,
                                      "Request failed, cannot send error response, as response already sent", failure);
            assertThat(logs.logRecords(), hasSize(traceEnabled ? 1 : 0));
            if (traceEnabled) {
                var record = logs.logRecords().getFirst();
                assertThat(record.getLevel(), is(Level.FINER));
                assertThat(record.getMessage(), containsString("GET /sent-details HTTP/1.1"));
                assertThat(record.getThrown(), sameInstance(failure));
            } else {
                verify(request, never()).prologue();
            }
        } finally {
            logger.setLevel(previousLevel);
        }
    }

    private void testReplacementHttpException(HttpException original, HttpException replacement) {
        var ctx = mock(ConnectionContext.class);
        var listener = mock(ListenerContext.class);
        when(ctx.listenerContext()).thenReturn(listener);
        when(listener.config()).thenReturn(ListenerConfig.builder()
                                                   .errorHandling(ErrorHandling.builder().includeEntity(true).build())
                                                   .build());
        when(listener.contentEncodingContext()).thenReturn(mock(ContentEncodingContext.class));
        when(listener.directHandlers()).thenReturn(DirectHandlers.create());
        var req = mock(RoutingRequest.class);
        when(req.prologue()).thenReturn(HttpPrologue.create("HTTP/1.1", "HTTP", "1.1", Method.GET, "/", true));
        when(req.content()).thenReturn(ReadableEntityBase.empty());
        var res = mock(RoutingResponse.class);
        when(res.resetEntity()).thenReturn(true);
        when(res.headers()).thenReturn(ServerResponseHeaders.create());
        replacement.header(HeaderValues.create("X-Mapped-Error", "hidden"));
        ErrorHandler<HttpException> handler = (_, _, _) -> {
            throw replacement;
        };
        var handlers = ErrorHandlers.create(Map.of(HttpException.class, handler));

        handlers.runWithErrorHandling(ctx, req, res, () -> {
            throw original;
        });

        verify(res).status(Status.NOT_FOUND_404);
        verify(res).header(HeaderValues.create("X-Mapped-Error", "hidden"));
        verify(res).send("Hidden resource".getBytes(StandardCharsets.UTF_8));
    }

    private void testNoHandler(ErrorHandlers handlers, Exception e, String message, boolean includeEntity) {
        ConnectionContext ctx = mock(ConnectionContext.class);
        RoutingRequest req = mock(RoutingRequest.class);
        RoutingResponse res = mock(RoutingResponse.class);
        when(res.resetEntity()).thenReturn(true);
        when(res.headers()).thenReturn(ServerResponseHeaders.create());
        when(req.prologue()).thenReturn(HttpPrologue.create("http/1.0",
                                                            "http",
                                                            "1.0",
                                                            Method.GET,
                                                            UriPath.create("/"),
                                                            UriQuery.empty(),
                                                            UriFragment.empty()));
        when(req.content()).thenReturn(ReadableEntityBase.empty());
        ListenerContext listenerContext = mock(ListenerContext.class);
        when(ctx.listenerContext()).thenReturn(listenerContext);
        when(listenerContext.contentEncodingContext()).thenReturn(mock(ContentEncodingContext.class));
        when(listenerContext.config()).thenReturn(ListenerConfig.builder()
                                                  .errorHandling(ErrorHandling.builder()
                                                                         .includeEntity(includeEntity)
                                                                         .build())
                                                  .build());
        when(listenerContext.directHandlers()).thenReturn(DirectHandlers.builder().build());

        handlers.runWithErrorHandling(ctx, req, res, () -> {
            throw e;
        });

        var status = ArgumentCaptor.forClass(Status.class);
        verify(res).status(status.capture());
        assertThat(status.getValue(), is(Status.INTERNAL_SERVER_ERROR_500));

        var sent = ArgumentCaptor.forClass(byte[].class);
        verify(res).send(sent.capture());
        assertThat(new String(sent.getValue(), StandardCharsets.UTF_8), is(message));
    }

    private void testHandler(ErrorHandlers handlers, Exception e, String message) {
        ConnectionContext ctx = mock(ConnectionContext.class);
        RoutingRequest req = mock(RoutingRequest.class);
        when(req.prologue()).thenReturn(HttpPrologue.create("HTTP/1.1", "HTTP", "1.1", Method.GET, "/", true));
        when(req.discardEntity()).thenReturn(true);
        RoutingResponse res = mock(RoutingResponse.class);
        ListenerContext listenerContext = mock(ListenerContext.class);
        when(res.isSent()).thenReturn(true);
        when(res.resetEntity()).thenReturn(true);
        when(ctx.listenerContext()).thenReturn(listenerContext);
        when(listenerContext.contentEncodingContext()).thenReturn(mock(ContentEncodingContext.class));

        handlers.runWithErrorHandling(ctx, req, res, () -> {
            throw e;
        });

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(res).send(captor.capture());
        assertThat(captor.getValue(), is(message));
    }

    private static class TopRuntimeException extends RuntimeException {
        private TopRuntimeException() {
            this("Top");
        }

        public TopRuntimeException(String message) {
            super(message);
        }
    }

    private static class ChildRuntimeException extends TopRuntimeException {
        private ChildRuntimeException() {
            super("Child");
        }
    }

    private static class OtherException extends Exception {
        public OtherException() {
            super("Other");
        }
    }

    private record TestData(ErrorHandlers handlers,
                            Matcher<Optional<ErrorHandler<Throwable>>> tMatcher,
                            Matcher<Optional<ErrorHandler<Exception>>> eMatcher,
                            Matcher<Optional<ErrorHandler<RuntimeException>>> rtMatcher,
                            Matcher<Optional<ErrorHandler<TopRuntimeException>>> trtMatcher,
                            Matcher<Optional<ErrorHandler<ChildRuntimeException>>> crtMatcher,
                            Matcher<Optional<ErrorHandler<OtherException>>> oMatcher) {
    }

    private static class TestHandler<T extends Throwable> implements ErrorHandler<T> {
        private final String message;

        TestHandler(String message) {
            this.message = message;
        }

        @Override
        public void handle(ServerRequest req, ServerResponse res, T throwable) {
        }

        @Override
        public String toString() {
            return message;
        }
    }
}
