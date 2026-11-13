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

package io.helidon.http.http2;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.http.http2.ConnectionFlowControl.Type;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(20)
class Http2TargetedWakeupTest {
    @ParameterizedTest
    @EnumSource(Type.class)
    void cancellationDoesNotSignalSiblingConnectionWaits(Type type) throws Exception {
        ConnectionFlowControl connection = switch (type) {
        case CLIENT -> ConnectionFlowControl.clientBuilder((streamId, update) -> { })
                .blockTimeout(Duration.ofSeconds(40)).build();
        case SERVER -> ConnectionFlowControl.serverBuilder((streamId, update) -> { })
                .blockTimeout(Duration.ofSeconds(40)).build();
        };
        connection.outbound().resetWindowSize(0);
        WaitProbe cancelled = new WaitProbe(type, 1, connection);
        List<WaitProbe> siblings = List.of(new WaitProbe(type, 3, connection), new WaitProbe(type, 5, connection));
        List<Thread> threads = new ArrayList<>();
        List<FutureTask<Boolean>> siblingResults = new ArrayList<>();
        Http2Exception cancellation = new Http2Exception(Http2ErrorCode.CANCEL, "Cancel only stream 1");
        FutureTask<Http2Exception> cancelledResult = new FutureTask<>(() -> assertThrows(Http2Exception.class,
                () -> connection.blockTillOutboundUpdate(System.nanoTime(), cancelled)));
        try {
            startWaiting(connection, cancelled, cancelledResult, threads);
            for (WaitProbe sibling : siblings) {
                FutureTask<Boolean> result = new FutureTask<>(() -> {
                    Http2Exception interrupted = assertThrows(Http2Exception.class,
                            () -> connection.blockTillOutboundUpdate(System.nanoTime(), sibling));
                    assertThat(interrupted.code(), is(Http2ErrorCode.FLOW_CONTROL));
                    return Thread.currentThread().isInterrupted();
                });
                siblingResults.add(result);
                startWaiting(connection, sibling, result, threads);
            }

            cancelled.cancel(cancellation);
            assertThat(cancelledResult.get(5, TimeUnit.SECONDS), sameInstance(cancellation));

            // No credit is granted. Interrupt and await every sibling's completion before examining its wait-loop checks.
            // An unsignalled ReentrantLock condition throws on interrupt without another loop iteration. A signal
            // already transferred to the lock queue wins that race: awaitNanos returns (restoring interruption),
            // and the native loop rechecks failure even if the sibling had not run when cancellation completed.
            for (int index = 1; index < threads.size(); index++) {
                threads.get(index).interrupt();
            }
            for (FutureTask<Boolean> result : siblingResults) {
                assertThat(result.get(5, TimeUnit.SECONDS), is(true));
            }
            for (WaitProbe sibling : siblings) {
                assertThat("cancellation must not transfer an unrelated condition waiter",
                           sibling.checks.get(), is(1));
            }
            assertThat(connection.outbound().getRemainingWindowSize(), is(0));
        } finally {
            threads.forEach(Thread::interrupt);
            for (Thread thread : threads) {
                thread.join(TimeUnit.SECONDS.toMillis(5));
                assertThat("native waiter must terminate", thread.isAlive(), is(false));
            }
        }
    }

    private static void startWaiting(ConnectionFlowControl connection, WaitProbe probe,
                                     FutureTask<?> task, List<Thread> threads) throws InterruptedException {
        Thread thread = Thread.ofPlatform().unstarted(task);
        threads.add(thread);
        thread.start();
        assertThat(probe.entered.await(5, TimeUnit.SECONDS), is(true));
        // checkFailure runs under the native connection update lock. Reacquiring it through a zero-to-zero reset
        // proves registration has released that lock into awaitNanos; zero credit prevents any update signal.
        connection.outbound().resetWindowSize(0);
    }

    private static final class WaitProbe extends FlowControlImpl.Outbound {
        private final AtomicInteger checks = new AtomicInteger();
        private final CountDownLatch entered = new CountDownLatch(1);

        private WaitProbe(Type type, int streamId, ConnectionFlowControl connection) {
            super(type, streamId, connection);
        }

        @Override
        void checkFailure() {
            checks.incrementAndGet();
            entered.countDown();
            super.checkFailure();
        }
    }
}
