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

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2GoAway;
import io.helidon.webserver.CloseConnectionException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

class Http2ConnectionChecksTest {
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 10})
    void serverResetLimitAllowsNAndClosesOnNextReset(int limit) {
        Fixture fixture = new Fixture(limit);
        for (int i = 0; i < limit; i++) {
            fixture.checks.madeYouResetCheck();
        }
        fixture.assertClosures(0);

        assertThrows(CloseConnectionException.class, fixture.checks::madeYouResetCheck);

        fixture.assertClosures(1);
    }

    @Test
    void disabledResetChecksDoNotCloseConnection() {
        Fixture fixture = new Fixture(-1);
        for (int i = 0; i < 1000; i++) {
            fixture.checks.madeYouResetCheck();
            fixture.checks.rapidResetCheck(true);
        }
        fixture.assertClosures(0);
    }

    @Test
    void serverResetsDoNotConsumeRemoteRapidResetAllowance() {
        Fixture fixture = new Fixture(2);
        fixture.checks.madeYouResetCheck();
        fixture.checks.madeYouResetCheck();
        fixture.checks.rapidResetCheck(false);
        fixture.checks.rapidResetCheck(true);
        fixture.checks.rapidResetCheck(true);
        fixture.assertClosures(0);

        assertThrows(CloseConnectionException.class, () -> fixture.checks.rapidResetCheck(true));

        fixture.assertClosures(1);
    }

    @Test
    @Timeout(60)
    void concurrentServerResetsRespectConnectionLifetimeLimit() throws Exception {
        int workers = 32;
        int checksPerWorker = 10_000;
        int limit = 100_000;
        Fixture fixture = new Fixture(limit);
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch release = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(workers);
        List<Future<Integer>> results = new ArrayList<>();
        try {
            for (int worker = 0; worker < workers; worker++) {
                results.add(executor.submit(() -> {
                    ready.countDown();
                    assertThat(release.await(10, TimeUnit.SECONDS), is(true));
                    int accepted = 0;
                    for (int i = 0; i < checksPerWorker; i++) {
                        try {
                            fixture.checks.madeYouResetCheck();
                            accepted++;
                        } catch (CloseConnectionException expected) {
                            // Every rejected check must also finish the connection and publish GOAWAY.
                        }
                    }
                    return accepted;
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS), is(true));
            release.countDown();
            int accepted = 0;
            for (Future<Integer> result : results) {
                accepted += result.get(30, TimeUnit.SECONDS);
            }

            assertThat(accepted, is(limit));
            fixture.assertClosures(workers * checksPerWorker - limit);
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS), is(true));
        }
    }

    private static final class Fixture {
        private final AtomicInteger finishes = new AtomicInteger();
        private final AtomicInteger goAways = new AtomicInteger();
        private final Http2ConnectionChecks checks;

        private Fixture(int limit) {
            Http2Connection connection = mock(Http2Connection.class, withSettings().stubOnly());
            doAnswer(invocation -> {
                finishes.incrementAndGet();
                return null;
            }).when(connection).finish();
            doAnswer(invocation -> {
                Http2FrameData frame = invocation.getArgument(0);
                assertThat(frame.header().type(), is(Http2FrameType.GO_AWAY));
                assertThat(Http2GoAway.create(frame.data()).errorCode(), is(Http2ErrorCode.ENHANCE_YOUR_CALM));
                goAways.incrementAndGet();
                return null;
            }).when(connection).writeConnectionFrame(any(Http2FrameData.class));
            checks = new Http2ConnectionChecks(Http2Config.builder()
                    .maxRapidResets(limit)
                    .rapidResetCheckPeriod(Duration.ofHours(1))
                    .build(), connection);
        }

        private void assertClosures(int expected) {
            assertThat(finishes.get(), is(expected));
            assertThat(goAways.get(), is(expected));
        }
    }
}
