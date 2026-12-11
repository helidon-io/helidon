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

package io.helidon.webserver.concurrency.limits;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.common.concurrency.limits.Limit;
import io.helidon.common.testing.http.junit5.SocketHttpClient;
import io.helidon.http.ForbiddenException;
import io.helidon.http.HttpException;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.webclient.http1.Http1Client;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.HttpRouting;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

class LimitsFilterErrorTest {
    @Test
    void rejectedUploadCompletesTokenBeforeCleanupAndKeepsConnectionReusable() throws Exception {
        var limit = new RecordingLimit(2);
        var cleanupStarted = new CountDownLatch(1);
        var successfulBeforeCleanup = new AtomicInteger(-1);
        var sentBeforeCleanup = new AtomicBoolean();
        var statusBeforeCleanup = new AtomicInteger();
        var routing = HttpRouting.builder();
        new LimitsRoutingFeature(LimitsFeatureConfig.builder().concurrencyLimit(limit).buildPrototype(), 0).setup(routing);
        routing.addFilter((chain, request, response) -> {
            if (request.prologue().method() == Method.POST) {
                request.streamFilter(stream -> {
                    successfulBeforeCleanup.set(limit.successful.get());
                    sentBeforeCleanup.set(response.isSent());
                    statusBeforeCleanup.set(response.status().code());
                    cleanupStarted.countDown();
                    return stream;
                });
                throw new ForbiddenException("Rejected upload");
            }
            chain.proceed();
        });
        routing.get("/reuse", (_, response) -> response.send("reused"));
        var server = WebServer.builder().port(-1).routing(routing).build().start();
        try (var client = SocketHttpClient.create(server.port())) {
            String rejection = client.sendAndReceive(Method.POST, "/reject", "complete upload body");
            assertThat(SocketHttpClient.statusFromResponse(rejection), is(Status.FORBIDDEN_403));
            assertThat("Ordinary request cleanup starts", cleanupStarted.await(5, TimeUnit.SECONDS), is(true));
            assertThat("The token succeeds once before unread-body cleanup", successfulBeforeCleanup.get(), is(1));
            assertThat("The response was committed before cleanup", sentBeforeCleanup.get(), is(true));
            assertThat("The final status is selected before cleanup", statusBeforeCleanup.get(), is(403));

            String reused = client.sendAndReceive(Method.GET, "/reuse", null);
            assertThat(SocketHttpClient.statusFromResponse(reused), is(Status.OK_200));
            assertThat(SocketHttpClient.entityFromResponse(reused, true), is("reused"));
            assertThat("Both request tokens complete", limit.completed.await(5, TimeUnit.SECONDS), is(true));
            assertThat(limit.successful.get(), is(2));
            assertThat(limit.dropped.get(), is(0));
            assertThat(limit.ignored.get(), is(0));
        } finally {
            server.stop();
        }
    }

    @Test
    void handledDownstreamRejectionCompletesAcceptedTokenSuccessfully() throws Exception {
        var limit = new RecordingLimit();
        var routing = HttpRouting.builder();
        new LimitsRoutingFeature(LimitsFeatureConfig.builder().concurrencyLimit(limit).buildPrototype(), 0).setup(routing);
        routing.addFilter((_, _, _) -> {
            throw new HttpException("Rejected", Status.SERVICE_UNAVAILABLE_503);
        });
        var server = WebServer.builder().port(-1).routing(routing).build().start();
        try {
            var client = Http1Client.builder().baseUri("http://localhost:" + server.port()).build();
            try (var response = client.get().request()) {
                assertThat(response.status(), is(Status.SERVICE_UNAVAILABLE_503));
                response.entity().consume();
            }
            assertThat("The token is completed", limit.completed.await(5, TimeUnit.SECONDS), is(true));
            assertThat(limit.dropped.get(), is(0));
            assertThat(limit.successful.get(), is(1));
        } finally {
            server.stop();
        }
    }

    private static final class RecordingLimit implements Limit, Limit.Token {
        private final AtomicInteger dropped = new AtomicInteger();
        private final AtomicInteger successful = new AtomicInteger();
        private final AtomicInteger ignored = new AtomicInteger();
        private final CountDownLatch completed;

        private RecordingLimit() {
            this(1);
        }

        private RecordingLimit(int completions) {
            completed = new CountDownLatch(completions);
        }

        @Override
        public Limit copy() {
            return this;
        }

        @Override
        public String name() {
            return "recording";
        }

        @Override
        public String type() {
            return "recording";
        }

        @Override
        public Outcome tryAcquireOutcome(boolean wait) {
            return Outcome.immediateAcceptance(name(), type(), this);
        }

        @Override
        public void dropped() {
            dropped.incrementAndGet();
            completed.countDown();
        }

        @Override
        public void ignore() {
            ignored.incrementAndGet();
            completed.countDown();
        }

        @Override
        public void success() {
            successful.incrementAndGet();
            completed.countDown();
        }
    }
}
