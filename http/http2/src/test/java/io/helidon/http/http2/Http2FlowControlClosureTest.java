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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import io.helidon.http.http2.ConnectionFlowControl.Type;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(15)
class Http2FlowControlClosureTest {
    @ParameterizedTest
    @EnumSource(Type.class)
    void concurrentFirstObserversShareOneFailurePerStream(Type type) throws Exception {
        ConnectionFlowControl connection = connection(type);
        FlowControl.Outbound outbound = connection.createStreamFlowControl(1, 65535, 16384).outbound();
        FlowControl.Outbound sibling = connection.createStreamFlowControl(3, 65535, 16384).outbound();
        outbound.streamClosed();
        CountDownLatch ready = new CountDownLatch(32);
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Http2Exception>> observations = new ArrayList<>();
            try {
                for (int i = 0; i < 32; i++) {
                    boolean getter = i % 2 == 0;
                    observations.add(executor.submit(() -> {
                        ready.countDown();
                        assertThat(start.await(5, TimeUnit.SECONDS), is(true));
                        return getter ? assertThrows(Http2Exception.class, outbound::getRemainingWindowSize)
                                : assertThrows(Http2Exception.class, outbound::blockTillUpdate);
                    }));
                }
                assertThat(ready.await(5, TimeUnit.SECONDS), is(true));
                start.countDown();
                Http2Exception failure = observations.getFirst().get(5, TimeUnit.SECONDS);
                assertThat(failure.code(), is(Http2ErrorCode.CANCEL));
                assertThat(failure.getMessage(), is("Stream closed while waiting for a flow control update."));
                for (Future<Http2Exception> observation : observations) {
                    assertThat(observation.get(5, TimeUnit.SECONDS), sameInstance(failure));
                }
                assertThat(sibling.getRemainingWindowSize(), is(65535));
                sibling.streamClosed();
                Http2Exception siblingFailure = assertThrows(Http2Exception.class, sibling::getRemainingWindowSize);
                assertThat(siblingFailure, not(sameInstance(failure)));
                assertThat(assertThrows(Http2Exception.class, sibling::blockTillUpdate), sameInstance(siblingFailure));
            } finally {
                start.countDown();
                executor.shutdownNow();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Type.class)
    void publishedClosureRejectsOperationsBeforeWindowNotification(Type type) {
        ConnectionFlowControl connection = connection(type);
        FlowControlImpl.Outbound outbound = (FlowControlImpl.Outbound)
                connection.createStreamFlowControl(1, 65535, 16384).outbound();
        // The watchdog publishes terminal state before it notifies native windows and credit waiters.
        outbound.publishClosure();
        Http2Exception failure = assertThrows(Http2Exception.class, outbound::getRemainingWindowSize);
        assertThat(failure.code(), is(Http2ErrorCode.CANCEL));
        assertThat(assertThrows(Http2Exception.class, outbound::blockTillUpdate), sameInstance(failure));
        outbound.closeStreamWindow();
        outbound.connectionClosed();
        assertThat(assertThrows(Http2Exception.class, outbound::getRemainingWindowSize), sameInstance(failure));
    }

    private static ConnectionFlowControl connection(Type type) {
        return switch (type) {
        case CLIENT -> ConnectionFlowControl.clientBuilder((_, _) -> { }).build();
        case SERVER -> ConnectionFlowControl.serverBuilder((_, _) -> { }).build();
        };
    }
}
