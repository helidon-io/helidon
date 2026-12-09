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
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.common.concurrency.limits.Limit;
import io.helidon.common.concurrency.limits.LimitAlgorithm;
import io.helidon.http.HttpException;
import io.helidon.http.Status;
import io.helidon.webclient.http1.Http1Client;
import io.helidon.webserver.WebServer;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

class LimitsRejectionTest {
    @Test
    void successfulResponseReleasesSuccessfulToken() throws Exception {
        checkOutcome(false, 200);
    }

    @Test
    void explicitOverloadResponseDropsToken() throws Exception {
        checkOutcome(false, 503);
    }

    @Test
    void handledFilterOverloadDropsToken() throws Exception {
        checkOutcome(true, 503);
    }

    @Test
    void handledServerFailureDropsToken() throws Exception {
        checkOutcome(true, 500);
    }

    @Test
    void clientErrorDoesNotIncreaseLimit() throws Exception {
        checkOutcome(false, 400);
    }

    @Test
    void notFoundIsIgnoredConsistentlyWithTransportLimits() throws Exception {
        checkOutcome(false, 404);
        checkOutcome(true, 404);
    }

    private void checkOutcome(boolean throwFromFilter, int status) throws InterruptedException {
        var limit = new RecordingLimit();
        var server = WebServer.builder().host("127.0.0.1").featuresDiscoverServices(false)
                .addFeature(LimitsFeature.builder().concurrencyLimit(limit).build())
                .routing(routing -> routing.addFilter((chain, _, _) -> {
                    if (throwFromFilter) {
                        throw new HttpException("Synthetic rejection", Status.create(status));
                    }
                    chain.proceed();
                }).get("/", (_, response) -> response.status(Status.create(status)).send()))
                .build().start();
        try {
            var client = Http1Client.builder().baseUri("http://127.0.0.1:" + server.port()).build();
            try (var response = client.get().request()) {
                assertThat(response.status().code(), is(status));
                response.entity().consume();
            }
            assertThat("The limiter finalized the request", limit.finished.await(5, TimeUnit.SECONDS), is(true));
            assertThat(limit.successes.get(), is(status == 200 ? 1 : 0));
            assertThat(limit.dropped.get(), is(status >= 400 && status != 404 ? 1 : 0));
            assertThat(limit.ignored.get(), is(status == 404 ? 1 : 0));
        } finally {
            server.stop();
        }
    }

    private static class RecordingLimit implements Limit {
        private final CountDownLatch finished = new CountDownLatch(1);
        private final AtomicInteger successes = new AtomicInteger();
        private final AtomicInteger dropped = new AtomicInteger();
        private final AtomicInteger ignored = new AtomicInteger();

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
        public LimitAlgorithm.Outcome tryAcquireOutcome(boolean wait) {
            return LimitAlgorithm.Outcome.immediateAcceptance(name(), type(), new LimitAlgorithm.Token() {
                @Override
                public void success() {
                    successes.incrementAndGet();
                    finished.countDown();
                }

                @Override
                public void dropped() {
                    dropped.incrementAndGet();
                    finished.countDown();
                }

                @Override
                public void ignore() {
                    ignored.incrementAndGet();
                    finished.countDown();
                }
            });
        }
    }
}
