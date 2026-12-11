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
import io.helidon.http.HttpException;
import io.helidon.http.Status;
import io.helidon.webclient.http1.Http1Client;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.HttpRouting;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

class LimitsFilterErrorTest {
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
        private final CountDownLatch completed = new CountDownLatch(1);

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
            completed.countDown();
        }

        @Override
        public void success() {
            successful.incrementAndGet();
            completed.countDown();
        }
    }
}
