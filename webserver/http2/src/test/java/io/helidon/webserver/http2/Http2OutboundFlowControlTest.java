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
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import io.helidon.http.http2.ConnectionFlowControl;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.http2.StreamFlowControl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

class Http2OutboundFlowControlTest {
    private static final int STREAM_ID = 1;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closureWakesWritersWithOneSharedFailure(boolean connectionClose) throws Exception {
        Fixture fixture = new Fixture();
        fixture.flow.outbound().resetStreamWindowSize(0);
        List<FutureTask<Http2Exception>> results = new ArrayList<>();
        List<Thread> threads = new ArrayList<>();
        try {
            for (int i = 0; i < 6; i++) {
                Http2OutboundFlowControl.WriteState writer = fixture.outbound.startWrite(STREAM_ID);
                FutureTask<Http2Exception> result = new FutureTask<>(() -> {
                    try {
                        Http2Exception nativeFailure = assertThrows(Http2Exception.class,
                                                                   fixture.flow.outbound()::blockTillUpdate);
                        return writer.translateFailure(nativeFailure);
                    } finally {
                        fixture.outbound.writeFinished(writer);
                    }
                });
                results.add(result);
                threads.add(Thread.ofVirtual().start(result));
            }
            for (Thread thread : threads) {
                awaitCreditWait(thread);
            }
            fixture.close(connectionClose);
            Http2Exception first = results.getFirst().get(5, TimeUnit.SECONDS);
            assertThat(first.code(), is(Http2ErrorCode.STREAM_CLOSED));
            assertThat(first.getMessage(), is(connectionClose ? "Connection is closed." : "Stream is closed."));
            for (FutureTask<Http2Exception> result : results) {
                assertThat(result.get(5, TimeUnit.SECONDS), sameInstance(first));
            }
        } finally {
            fixture.outbound.close();
            for (Thread thread : threads) {
                assertThat(thread.join(Duration.ofSeconds(5)), is(true));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void connectionClosureTakesPrecedenceOverStreamClosure(boolean observeStreamFailure) {
        Fixture fixture = new Fixture();
        Http2OutboundFlowControl.WriteState writer = fixture.outbound.startWrite(STREAM_ID);
        fixture.outbound.streamFinished(STREAM_ID);
        Http2Exception nativeFailure = fixture.nativeFailure();
        Http2Exception streamFailure = observeStreamFailure ? writer.translateFailure(nativeFailure) : null;
        fixture.outbound.close();
        Http2Exception connectionFailure = writer.translateFailure(nativeFailure);
        assertThat(connectionFailure.code(), is(Http2ErrorCode.STREAM_CLOSED));
        assertThat(connectionFailure.getMessage(), is("Connection is closed."));
        if (observeStreamFailure) {
            assertThat(streamFailure.getMessage(), is("Stream is closed."));
            assertThat(connectionFailure, not(sameInstance(streamFailure)));
        }
        fixture.outbound.close();
        fixture.outbound.streamFinished(STREAM_ID);
        assertThat(writer.translateFailure(nativeFailure), sameInstance(connectionFailure));
        fixture.outbound.writeFinished(writer);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void genuineFailureIsNotTranslatedByMatchingCode(boolean connectionClose) {
        Fixture fixture = new Fixture();
        Http2OutboundFlowControl.WriteState writer = fixture.outbound.startWrite(STREAM_ID);
        Http2Exception genuineFailure = new Http2Exception(Http2ErrorCode.CANCEL, "genuine transport failure");
        assertThat(writer.translateFailure(genuineFailure), sameInstance(genuineFailure));
        fixture.close(connectionClose);
        assertThat(writer.translateFailure(genuineFailure), sameInstance(genuineFailure));
        assertThat(writer.translateFailure(fixture.nativeFailure()).getMessage(),
                   is(connectionClose ? "Connection is closed." : "Stream is closed."));
        fixture.outbound.writeFinished(writer);
        fixture.outbound.close();
    }

    @Test
    void newWriteRejectionAndRetirementKeepTheirExistingMessages() {
        Fixture fixture = new Fixture();
        Http2OutboundFlowControl.WriteState writer = fixture.outbound.startWrite(STREAM_ID);
        fixture.outbound.streamFinished(STREAM_ID);
        assertThat(assertThrows(Http2Exception.class, () -> fixture.outbound.startWrite(STREAM_ID)).getMessage(),
                   is("Flow-control state is closed for stream 1"));
        fixture.outbound.writeFinished(writer);
        fixture.outbound.writeFinished(writer);
        assertThat(assertThrows(Http2Exception.class, () -> fixture.outbound.startWrite(STREAM_ID)).getMessage(),
                   is("Flow-control state is closed for stream 1"));
        fixture.outbound.close();
    }

    private static void awaitCreditWait(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.isAlive() && System.nanoTime() < deadline) {
            boolean nativeWait = false;
            boolean condition = false;
            for (StackTraceElement frame : thread.getStackTrace()) {
                nativeWait |= frame.getClassName().equals("io.helidon.http.http2.WindowSizeImpl$Outbound")
                        && frame.getMethodName().equals("blockTillUpdate");
                condition |= frame.getClassName().contains("AbstractQueuedSynchronizer$ConditionObject")
                        && frame.getMethodName().equals("awaitNanos");
            }
            if (thread.getState() == Thread.State.TIMED_WAITING && nativeWait && condition) {
                return;
            }
            Thread.sleep(1);
        }
        throw new AssertionError("Writer did not enter native credit wait: " + thread.getState());
    }

    private static final class Fixture {
        private final Http2OutboundFlowControl outbound = new Http2OutboundFlowControl();
        private final ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((_, _) -> { })
                .blockTimeout(Duration.ofDays(1))
                .build();
        private final StreamFlowControl flow = connection.createStreamFlowControl(STREAM_ID, 65535, 16384);

        private Fixture() {
            outbound.registerStream(STREAM_ID, flow);
        }

        private void close(boolean connectionClose) {
            if (connectionClose) {
                outbound.close();
            } else {
                outbound.streamFinished(STREAM_ID);
            }
        }

        private Http2Exception nativeFailure() {
            return assertThrows(Http2Exception.class, flow.outbound()::getRemainingWindowSize);
        }
    }
}
