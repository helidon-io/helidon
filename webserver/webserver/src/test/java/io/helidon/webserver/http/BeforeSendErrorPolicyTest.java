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

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.http.BadRequestException;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Method;
import io.helidon.http.NotFoundException;
import io.helidon.http.ServerResponseHeaders;
import io.helidon.http.Status;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ListenerConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class BeforeSendErrorPolicyTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void composedPoliciesObserveFallbackAndResetOnce(boolean policyFirst) {
        var response = response();
        var policy = new Policy();
        var ordinaryCalls = new AtomicInteger();
        if (policyFirst) {
            response.beforeSend(policy);
            response.beforeSend(ordinaryCalls::incrementAndGet);
        } else {
            response.beforeSend(ordinaryCalls::incrementAndGet);
            response.beforeSend(policy);
        }
        response.beforeSend(ordinaryCalls::incrementAndGet);
        var failure = new NotFoundException("Synthetic unhandled endpoint");
        response.unhandledError(failure);
        response.beforeSend();
        assertThat(policy.failure, sameInstance(failure));
        assertThat(policy.notifications, is(1));
        assertThat(policy.runs, is(1));
        assertThat(ordinaryCalls.get(), is(2));

        assertThat(response.resetEntity(), is(true));
        assertThat(policy.failure, nullValue());
        assertThat(policy.resets, is(1));
        response.beforeSend(ordinaryCalls::incrementAndGet);
        response.unhandledError(failure);
        response.beforeSend();
        assertThat(policy.notifications, is(2));
        assertThat(policy.runs, is(2));
        assertThat(ordinaryCalls.get(), is(5));
    }

    @Test
    void failedEntityResetDoesNotClearTheActivePolicy() {
        var response = response();
        var policy = new Policy();
        response.beforeSend(policy);
        var failure = new NotFoundException("Synthetic unhandled endpoint");
        response.unhandledError(failure);
        doReturn(false).when(response).resetStream();
        assertThat(response.resetEntity(), is(false));
        assertThat(policy.resets, is(0));
        assertThat(policy.failure, sameInstance(failure));
    }

    @Test
    void failedPolicyResetIsTerminal() {
        var response = response();
        var policy = mock(ServerResponseBase.ErrorAwareBeforeSend.class);
        doThrow(new BadRequestException("Synthetic policy reset failure")).when(policy).resetError();
        response.beforeSend(policy);
        assertThrows(CloseConnectionException.class, response::resetEntity);
        verify(policy, times(1)).resetError();
    }

    @Test
    void failedFallbackNotificationIsTerminalAndIsNotRedispatched() {
        var response = response();
        var policy = mock(ServerResponseBase.ErrorAwareBeforeSend.class);
        doThrow(new BadRequestException("Synthetic policy notification failure")).when(policy).unhandledError(any());
        response.beforeSend(policy);
        var context = mock(ConnectionContext.class, RETURNS_DEEP_STUBS);
        var request = mock(RoutingRequest.class, RETURNS_DEEP_STUBS);
        when(request.prologue()).thenReturn(HttpPrologue.create("HTTP/1.1", "HTTP", "1.1", Method.GET, "/", true));
        when(request.content().consumed()).thenReturn(true);
        assertThrows(CloseConnectionException.class, () -> ErrorHandlers.create(Map.of())
                .runWithErrorHandling(context, request, response, () -> {
                    throw new NotFoundException("missing");
                }));
        verify(policy, times(1)).unhandledError(any());
    }

    private static ServerResponseBase<?> response() {
        var context = mock(ConnectionContext.class, RETURNS_DEEP_STUBS);
        when(context.listenerContext().config()).thenReturn(ListenerConfig.create());
        var response = mock(ServerResponseBase.class, withSettings()
                .useConstructor(context, mock(ServerRequest.class, RETURNS_DEEP_STUBS))
                .defaultAnswer(CALLS_REAL_METHODS));
        when(response.headers()).thenReturn(ServerResponseHeaders.create());
        doReturn(true).when(response).resetStream();
        response.status(Status.OK_200);
        return response;
    }

    private static final class Policy implements ServerResponseBase.ErrorAwareBeforeSend {
        private Throwable failure;
        private int notifications;
        private int resets;
        private int runs;

        @Override
        public void run() {
            runs++;
        }

        @Override
        public void unhandledError(Throwable failure) {
            this.failure = failure;
            notifications++;
        }

        @Override
        public void resetError() {
            failure = null;
            resets++;
        }
    }
}
