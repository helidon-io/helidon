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

package io.helidon.webserver.http;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.http.BadRequestException;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Method;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ListenerContext;
import io.helidon.webserver.http.RoutingResponse.HandlerOutcome;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FiltersTest {
    @Test
    void routeWithoutFiltersNotifiesTransportAfterCommit() {
        var response = mock(RoutingResponse.class);
        when(response.hasEntity()).thenReturn(true);
        var filters = Filters.create(ErrorHandlers.create(Map.of()), List.of());

        filters.filter(mock(ConnectionContext.class), request(), response, () -> null);

        var order = inOrder(response);
        order.verify(response).commit();
        order.verify(response).handlerReturned(HandlerOutcome.RESPONSE_HANDLED);
    }

    @ParameterizedTest
    @CsvSource({"true, RESPONSE_HANDLED", "false, FILTER_ERROR_HANDLED"})
    void errorOriginDeterminesOutcomeBeforeEnclosingFiltersResume(boolean fromRoute, HandlerOutcome outcome) {
        var context = mock(ConnectionContext.class);
        var listener = mock(ListenerContext.class);
        when(context.listenerContext()).thenReturn(listener);
        when(listener.contentEncodingContext()).thenReturn(mock(ContentEncodingContext.class));
        var response = mock(RoutingResponse.class);
        when(response.resetEntity()).thenReturn(true);
        when(response.isSent()).thenReturn(true);
        var failure = new BadRequestException("Bad request");
        ErrorHandler<BadRequestException> handler = (_, res, _) -> res.send();
        Runnable resumed = mock(Runnable.class);
        Filter enclosing = (chain, _, _) -> {
            chain.proceed();
            resumed.run();
        };
        var filters = Filters.create(ErrorHandlers.create(Map.of(BadRequestException.class, handler)),
                                     fromRoute ? List.of(enclosing) : List.of(enclosing, throwingFilter(failure)));

        filters.filter(context, request(), response, () -> {
            throw failure;
        });

        var order = inOrder(response, resumed);
        order.verify(response).send();
        order.verify(response).commit();
        order.verify(response).handlerReturned(outcome);
        order.verify(resumed).run();
        verify(response).handlerReturned(any());
    }

    @Test
    void terminalFailurePropagatesThroughEnclosingFilters() {
        var failure = new CloseConnectionException("Terminal connection failure");
        var handlersInvoked = new AtomicInteger();
        ErrorHandler<Throwable> handler = (_, _, _) -> handlersInvoked.incrementAndGet();
        var filtersCompleted = new AtomicInteger();
        Filter enclosing = (chain, _, _) -> {
            try {
                chain.proceed();
            } finally {
                filtersCompleted.incrementAndGet();
            }
        };
        var filters = Filters.create(ErrorHandlers.create(Map.of(Throwable.class, handler)),
                                     List.of(enclosing, enclosing, throwingFilter(failure)));

        var thrown = assertThrows(CloseConnectionException.class,
                                  () -> filters.filter(mock(ConnectionContext.class), request(), mock(RoutingResponse.class),
                                                       () -> null));
        assertThat(thrown, sameInstance(failure));
        assertThat(filtersCompleted.get(), is(2));
        assertThat(handlersInvoked.get(), is(0));
    }

    @ParameterizedTest(name = "fromRoute={0}, rethrow={1}")
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void declinedBadRequestHandlerRunsOnceBeforeTransportFallback(boolean fromRoute, boolean rethrow) {
        var failure = new BadRequestException("Bad request");
        var invocations = new AtomicInteger();
        ErrorHandler<BadRequestException> handler = (_, _, _) -> {
            invocations.incrementAndGet();
            if (rethrow) {
                throw failure;
            }
        };
        Filter enclosing = (chain, _, _) -> chain.proceed();
        var filters = Filters.create(ErrorHandlers.create(Map.of(BadRequestException.class, handler)),
                                     fromRoute ? List.of(enclosing, enclosing)
                                             : List.of(enclosing, enclosing, throwingFilter(failure)));
        var context = mock(ConnectionContext.class);
        var listener = mock(ListenerContext.class);
        when(context.listenerContext()).thenReturn(listener);
        when(listener.contentEncodingContext()).thenReturn(mock(ContentEncodingContext.class));
        var response = mock(RoutingResponse.class);
        when(response.resetEntity()).thenReturn(true);

        var thrown = assertThrows(BadRequestException.class, () -> filters.filter(context, request(), response, () -> {
            assertThat("Only the route-origin case reaches routing", fromRoute, is(true));
            throw failure;
        }));
        assertThat(thrown, sameInstance(failure));
        assertThat("The handler is not redispatched by enclosing filters", invocations.get(), is(1));
        verify(response, never()).handlerReturned(any());
    }

    private static Filter throwingFilter(RuntimeException failure) {
        return (_, _, _) -> {
            throw failure;
        };
    }

    private static RoutingRequest request() {
        var request = mock(RoutingRequest.class);
        when(request.prologue()).thenReturn(HttpPrologue.create("HTTP/1.1", "HTTP", "1.1", Method.GET, "/", true));
        return request;
    }
}
