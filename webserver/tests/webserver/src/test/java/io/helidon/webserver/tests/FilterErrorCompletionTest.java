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

package io.helidon.webserver.tests;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.http.BadRequestException;
import io.helidon.http.ForbiddenException;
import io.helidon.http.HeaderValues;
import io.helidon.http.Status;
import io.helidon.webclient.http1.Http1Client;
import io.helidon.webserver.WebServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

class FilterErrorCompletionTest {
    @Test
    void mappedBadRequestPreservesResponseHeader() {
        var header = HeaderValues.create("X-Mapped-Error", "bad-request");
        var server = WebServer.builder().port(-1).routing(routing -> {
            routing.error(ForbiddenException.class, (_, _, _) -> {
                throw new BadRequestException("Mapped by handler").header(header);
            });
            routing.get("/", (_, _) -> {
                throw new ForbiddenException("Forbidden");
            });
        }).build().start();
        try {
            var client = Http1Client.builder().baseUri("http://localhost:" + server.port()).build();
            try (var response = client.get().request()) {
                assertThat(response.status(), is(Status.BAD_REQUEST_400));
                assertThat(response.headers().values(header.headerName()), is(List.of("bad-request")));
                response.entity().consume();
            }
        } finally {
            server.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void enclosingFilterObservesCompletedErrorResponse(boolean registeredHandler) throws InterruptedException {
        var observedStatus = new AtomicInteger();
        var observedSent = new AtomicBoolean();
        var proceedReturned = new AtomicBoolean();
        var handlerInvocations = new AtomicInteger();
        var observationFinished = new CountDownLatch(1);
        Status expectedStatus = registeredHandler ? Status.I_AM_A_TEAPOT_418 : Status.FORBIDDEN_403;
        var server = WebServer.builder().port(-1).routing(routing -> {
            if (registeredHandler) {
                routing.error(ForbiddenException.class, (_, response, _) -> {
                    handlerInvocations.incrementAndGet();
                    response.status(expectedStatus);
                    try (var output = response.outputStream()) {
                        output.write("mapped response".getBytes(StandardCharsets.UTF_8));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
            }
            routing.addFilter((chain, _, response) -> {
                try {
                    chain.proceed();
                    proceedReturned.set(true);
                } finally {
                    observedStatus.set(response.status().code());
                    observedSent.set(response.isSent());
                    observationFinished.countDown();
                }
            }).addFilter((_, _, _) -> {
                throw new ForbiddenException("Rejected by filter");
            });
        }).build().start();
        try {
            var client = Http1Client.builder().baseUri("http://localhost:" + server.port()).build();
            try (var response = client.get().request()) {
                assertThat("The client receives the error status", response.status(), is(expectedStatus));
                if (registeredHandler) {
                    assertThat(response.entity().as(String.class), is("mapped response"));
                } else {
                    response.entity().consume();
                }
            }
            assertThat("The enclosing filter finished", observationFinished.await(5, TimeUnit.SECONDS), is(true));
            assertThat("The handled exception allows proceed() to return normally", proceedReturned.get(), is(true));
            assertThat("The enclosing filter sees the final error status", observedStatus.get(), is(expectedStatus.code()));
            assertThat("The error response is sent before the enclosing filter resumes", observedSent.get(), is(true));
            assertThat("The registered error handler runs once", handlerInvocations.get(), is(registeredHandler ? 1 : 0));
        } finally {
            server.stop();
        }
    }
}
