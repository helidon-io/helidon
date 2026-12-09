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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import io.helidon.http.BadRequestException;
import io.helidon.http.DirectHandler;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Method;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FiltersTest {
    @Test
    void recoverableFilterFailureIsHandledBeforeTheEnclosingFilterReturns() {
        var sent = new AtomicBoolean();
        var observedSent = new AtomicBoolean();
        var response = mock(RoutingResponse.class);
        when(response.resetEntity()).thenReturn(true);
        when(response.isSent()).thenAnswer(_ -> sent.get());
        var context = mock(ConnectionContext.class, RETURNS_DEEP_STUBS);
        var request = mock(RoutingRequest.class, RETURNS_DEEP_STUBS);
        when(request.prologue()).thenReturn(HttpPrologue.create("HTTP/1.1", "HTTP", "1.1", Method.GET, "/", true));
        var handlers = ErrorHandlers.create(Map.of(IllegalStateException.class, (_, _, _) -> sent.set(true)));
        var filters = Filters.create(handlers, List.of((chain, _, _) -> {
            try {
                chain.proceed();
            } finally {
                observedSent.set(sent.get());
            }
        }, (_, _, _) -> {
            throw new IllegalStateException("Synthetic filter failure");
        }));
        filters.filter(context, request, response, () -> null);
        assertThat("The recoverable failure produced a response", sent.get(), is(true));
        assertThat("Enclosing filters observe the completed error response", observedSent.get(), is(true));
    }

    @Test
    void terminalFilterFailureStillReachesTheEnclosingFilter() {
        var observed = new AtomicBoolean();
        var response = mock(RoutingResponse.class);
        var context = mock(ConnectionContext.class, RETURNS_DEEP_STUBS);
        var request = mock(RoutingRequest.class, RETURNS_DEEP_STUBS);
        when(request.prologue()).thenReturn(HttpPrologue.create("HTTP/1.1", "HTTP", "1.1", Method.GET, "/", true));
        var failure = new CloseConnectionException("Synthetic closed connection");
        var filters = Filters.create(ErrorHandlers.create(Map.of()), List.of((chain, _, _) -> {
            try {
                chain.proceed();
            } catch (CloseConnectionException e) {
                observed.set(true);
                throw e;
            }
        }, (_, _, _) -> {
            throw failure;
        }));
        assertThat(assertThrows(CloseConnectionException.class,
                () -> filters.filter(context, request, response, () -> null)), sameInstance(failure));
        assertThat(observed.get(), is(true));
    }
    @Test
    void rawIoFailureRemainsTerminalAcrossEveryFilterBoundary() {
        var response = mock(RoutingResponse.class);
        when(response.resetEntity()).thenReturn(true);
        var context = mock(ConnectionContext.class, RETURNS_DEEP_STUBS);
        var request = mock(RoutingRequest.class, RETURNS_DEEP_STUBS);
        when(request.prologue()).thenReturn(HttpPrologue.create("HTTP/1.1", "HTTP", "1.1", Method.GET, "/", true));
        var handlersInvoked = new AtomicInteger();
        var failure = new UncheckedIOException(new IOException("Synthetic transport failure"));
        var observed = new AtomicBoolean();
        var filters = Filters.create(ErrorHandlers.create(Map.of(UncheckedIOException.class,
                (_, _, _) -> handlersInvoked.incrementAndGet())), List.of((chain, _, _) -> {
                    try {
                        chain.proceed();
                    } catch (UncheckedIOException e) {
                        observed.set(e == failure);
                        throw e;
                    }
                }, (_, _, _) -> { throw failure; }));
        assertThat(assertThrows(UncheckedIOException.class,
                () -> filters.filter(context, request, response, () -> null)), sameInstance(failure));
        assertThat(observed.get(), is(true));
        assertThat(handlersInvoked.get(), is(0));
    }

    @Test
    void failingDirectHandlerIsNotRedispatchedByEnclosingFilters() {
        var response = mock(RoutingResponse.class);
        when(response.resetEntity()).thenReturn(true);
        var context = mock(ConnectionContext.class, RETURNS_DEEP_STUBS);
        var request = mock(RoutingRequest.class, RETURNS_DEEP_STUBS);
        when(request.prologue()).thenReturn(HttpPrologue.create("HTTP/1.1", "HTTP", "1.1", Method.GET, "/", true));
        var invocations = new AtomicInteger();
        var failure = new BadRequestException("Synthetic direct-handler failure");
        when(context.listenerContext().directHandlers()).thenReturn(DirectHandlers.builder()
                .addHandler(DirectHandler.EventType.BAD_REQUEST, (_, _, _, _, _) -> {
                    invocations.incrementAndGet();
                    throw failure;
                }).build());
        var filters = Filters.create(ErrorHandlers.create(Map.of()), List.of(
                (chain, _, _) -> chain.proceed(), (chain, _, _) -> chain.proceed(),
                (_, _, _) -> { throw new BadRequestException("Synthetic routing failure"); }));
        assertThrows(CloseConnectionException.class, () -> filters.filter(context, request, response, () -> null));
        assertThat(invocations.get(), is(1));
    }

}
