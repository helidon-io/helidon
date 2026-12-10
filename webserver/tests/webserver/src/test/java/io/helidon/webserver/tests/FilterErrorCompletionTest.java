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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.http.BadRequestException;
import io.helidon.http.DirectHandler;
import io.helidon.http.ForbiddenException;
import io.helidon.http.HttpException;
import io.helidon.http.NotFoundException;
import io.helidon.http.Status;
import io.helidon.webclient.http1.Http1Client;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.DirectHandlers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

class FilterErrorCompletionTest {
    @Test
    void genericHandlerCanHandleAReplacementFailureType() {
        var calls = new AtomicInteger();
        var server = WebServer.builder().port(-1).routing(routing -> routing
                .error(HttpException.class, (_, response, failure) -> {
                    calls.incrementAndGet();
                    if (failure instanceof ForbiddenException) {
                        throw new NotFoundException("Synthetic generic handler replacement");
                    }
                    response.status(Status.NOT_FOUND_404).send("generic replacement");
                }).get("/", (_, _) -> {
                    throw new ForbiddenException("Synthetic original failure");
                }))
                .build().start();
        try {
            try (var response = Http1Client.builder().baseUri("http://localhost:" + server.port()).build().get().request()) {
                assertThat(response.status(), is(Status.NOT_FOUND_404));
                assertThat(response.entity().as(String.class), is("generic replacement"));
            }
            assertThat(calls.get(), is(2));
        } finally {
            server.stop();
        }
    }

    @Test
    void replacementHandlerCycleDoesNotRepeatHandlers() throws Exception {
        var first = new AtomicInteger();
        var second = new AtomicInteger();
        var server = WebServer.builder().port(-1).routing(routing -> routing
                .error(ForbiddenException.class, (_, _, _) -> {
                    first.incrementAndGet();
                    throw new NotFoundException("Synthetic first replacement");
                }).error(NotFoundException.class, (_, _, _) -> {
                    second.incrementAndGet();
                    throw new ForbiddenException("Synthetic cyclic replacement");
                }).get("/", (_, _) -> {
                    throw new ForbiddenException("Synthetic original failure");
                }))
                .build().start();
        try {
            try (var response = Http1Client.builder().baseUri("http://localhost:" + server.port()).build().get().request()) {
                assertThat(response.status(), is(Status.FORBIDDEN_403));
                response.entity().consume();
            }
            assertThat(first.get(), is(1));
            assertThat(second.get(), is(1));
        } finally {
            server.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replacementHttpExceptionCompletesBeforeEnclosingFilterReturns(boolean replacementHandler) throws Exception {
        var observedStatus = new AtomicInteger();
        var observedBytes = new AtomicInteger();
        var finished = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var server = WebServer.builder().port(-1).routing(routing -> {
            routing.error(ForbiddenException.class, (_, _, _) -> {
                calls.incrementAndGet();
                throw new NotFoundException("Synthetic replacement exception");
            });
            if (replacementHandler) {
                routing.error(NotFoundException.class, (_, response, _) -> response.status(404).send("replacement"));
            }
            routing.addFilter((chain, _, response) -> {
                try {
                    chain.proceed();
                } finally {
                    observedStatus.set(response.status().code());
                    observedBytes.set((int) response.bytesWritten());
                    finished.countDown();
                }
            }).addFilter((_, _, _) -> {
                throw new ForbiddenException("Synthetic original rejection");
            });
        }).build().start();
        try {
            try (var response = Http1Client.builder().baseUri("http://127.0.0.1:" + server.port()).build().get().request()) {
                assertThat(response.status(), is(Status.NOT_FOUND_404));
                if (replacementHandler) {
                    assertThat(response.entity().as(String.class), is("replacement"));
                } else {
                    response.entity().consume();
                }
            }
            assertThat(finished.await(5, TimeUnit.SECONDS), is(true));
            assertThat(observedStatus.get(), is(404));
            assertThat(observedBytes.get() > 0, is(true));
            assertThat(calls.get(), is(1));
        } finally {
            server.stop();
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false, false", "false, true, false", "true, false, false", "true, true, false",
                "false, false, true", "false, true, true", "true, false, true", "true, true, true"})
    void badRequestCompletesBeforeEnclosingFiltersReturn(boolean customHandler, boolean fromRoute, boolean includeEntity) throws Exception {
        var invocations = new AtomicInteger();
        var directInvocations = new AtomicInteger();
        var observedStatus = new AtomicInteger();
        var observedBytes = new AtomicInteger();
        var finished = new CountDownLatch(1);
        var failure = new BadRequestException("Synthetic bad request");
        var fallback = DirectHandler.defaultHandler();
        var server = WebServer.builder()
                .host("127.0.0.1")
                .errorHandling(it -> it.includeEntity(includeEntity))
                .directHandlers(DirectHandlers.builder()
                        .addHandler(DirectHandler.EventType.BAD_REQUEST, (request, type, status, headers, message) -> {
                            directInvocations.incrementAndGet();
                            return fallback.handle(request, type, status, headers, message);
                        }).build())
                .routing(routing -> {
                    if (customHandler) {
                        routing.error(BadRequestException.class, (_, _, _) -> invocations.incrementAndGet());
                    }
                    routing.addFilter((chain, _, response) -> {
                        try {
                            chain.proceed();
                        } finally {
                            observedStatus.set(response.status().code());
                            observedBytes.set((int) response.bytesWritten());
                            finished.countDown();
                        }
                    });
                    for (int i = 0; i < 3; i++) {
                        routing.addFilter((chain, _, _) -> chain.proceed());
                    }
                    routing.addFilter((chain, _, _) -> {
                        if (fromRoute) {
                            chain.proceed();
                        } else {
                            throw failure;
                        }
                    }).get("/", (_, _) -> { throw failure; });
                }).build().start();
        try {
            var client = Http1Client.builder().baseUri("http://127.0.0.1:" + server.port()).build();
            try (var response = client.get().request()) {
                assertThat(response.status(), is(Status.BAD_REQUEST_400));
                assertThat(response.entity().hasEntity(), is(includeEntity));
                if (includeEntity) {
                    assertThat(response.entity().as(String.class), is(failure.getMessage()));
                } else {
                    assertThat(response.headers().contentLength().orElseThrow(), is(0L));
                    response.entity().consume();
                }
            }
            assertThat("The observer completed", finished.await(5, TimeUnit.SECONDS), is(true));
            assertThat("The routing handler runs once", invocations.get(), is(customHandler ? 1 : 0));
            assertThat("The direct handler runs once", directInvocations.get(), is(1));
            assertThat("The observer sees the default 400", observedStatus.get(), is(400));
            assertThat("The error response was written before unwinding", observedBytes.get() > 0, is(true));
        } finally {
            server.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void bufferedFilterResponseAfterProceedStillCompletes(boolean recover) throws Exception {
        var completed = new AtomicBoolean();
        var observed = new AtomicBoolean();
        var downstreamCalled = new AtomicBoolean();
        var finished = new CountDownLatch(1);
        var server = WebServer.builder().host("127.0.0.1")
                .routing(routing -> routing.addFilter((chain, _, response) -> {
                    response.whenSent(() -> completed.set(true));
                    try {
                        chain.proceed();
                    } finally {
                        observed.set(completed.get());
                        finished.countDown();
                    }
                }).addFilter((chain, _, response) -> {
                    if (recover) {
                        try {
                            chain.proceed();
                        } catch (CloseConnectionException _) {
                            // The downstream filter failed before touching the transport; preserve this recovery path.
                        }
                    }
                    try (var output = response.outputStream()) {
                        output.write('a');
                        if (!recover) {
                            // A pending entity makes proceed() return early without running or committing downstream work.
                            chain.proceed();
                        }
                        output.write('b');
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }).addFilter((_, _, _) -> {
                    downstreamCalled.set(true);
                    throw new CloseConnectionException("Synthetic filter failure before any transport write");
                })).build().start();
        try {
            var client = Http1Client.builder().baseUri("http://127.0.0.1:" + server.port()).build();
            try (var response = client.get().request()) {
                assertThat(response.status(), is(Status.OK_200));
                assertThat(response.entity().as(String.class), is("ab"));
            }
            assertThat("The observer completed", finished.await(5, TimeUnit.SECONDS), is(true));
            assertThat("The response completes before enclosing filters return", observed.get(), is(true));
            assertThat("A pending entity prevents downstream processing", downstreamCalled.get(), is(recover));
        } finally {
            server.stop();
        }
    }

    @Test
    void successfulStreamingFilterCommitsBeforeEnclosingFiltersReturn() throws Exception {
        var completed = new AtomicBoolean();
        var observed = new AtomicBoolean();
        var finished = new CountDownLatch(1);
        var server = WebServer.builder().host("127.0.0.1")
                .routing(routing -> routing.addFilter((chain, _, response) -> {
                    response.whenSent(() -> completed.set(true));
                    try {
                        chain.proceed();
                    } finally {
                        observed.set(completed.get());
                        finished.countDown();
                    }
                }).addFilter((_, _, response) -> {
                    try (var output = response.outputStream()) {
                        output.write('a');
                        output.flush();
                        output.write('b');
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                })).build().start();
        try {
            var client = Http1Client.builder().baseUri("http://127.0.0.1:" + server.port()).build();
            try (var response = client.get().request()) {
                assertThat(response.status(), is(Status.OK_200));
                assertThat(response.entity().as(String.class), is("ab"));
            }
            assertThat("The observer completed", finished.await(5, TimeUnit.SECONDS), is(true));
            assertThat("The terminal chunk precedes the enclosing filter's finally", observed.get(), is(true));
        } finally {
            server.stop();
        }
    }

}
