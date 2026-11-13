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

import io.helidon.http.http2.ConnectionFlowControl;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.http2.StreamFlowControl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

class Http2ClosureExceptionTest {
    @ParameterizedTest
    @ValueSource(strings = {"Response is complete.", "Stream is closed.", "Connection is closed."})
    void nativeCancellationPreservesCauseWithoutClosureStack(String message) {
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((streamId, update) -> { }).build();
        StreamFlowControl stream = connection.createStreamFlowControl(1, 65535, 16384);
        Http2ClosureException closure = new Http2ClosureException(message);

        stream.cancelOutbound(closure);

        assertThat(assertThrows(Http2Exception.class, stream.outbound()::getRemainingWindowSize), sameInstance(closure));
        assertThat(assertThrows(Http2Exception.class, stream.outbound()::blockTillUpdate), sameInstance(closure));
        assertThat(closure.code(), is(Http2ErrorCode.STREAM_CLOSED));
        assertThat(closure.getMessage(), is(message));
        assertThat(closure.getStackTrace().length, is(0));
        assertThat(closure.fillInStackTrace(), sameInstance(closure));
        assertThat(closure.getStackTrace().length, is(0));
    }

    @Test
    void freshClosureSignalsKeepSuppressionAndReplacementIndependent() {
        ConnectionFlowControl connection = ConnectionFlowControl.serverBuilder((streamId, update) -> { }).build();
        StreamFlowControl first = connection.createStreamFlowControl(1, 65535, 16384);
        StreamFlowControl sibling = connection.createStreamFlowControl(3, 65535, 16384);
        Http2ClosureException responseComplete = new Http2ClosureException("Response is complete.");
        Http2ClosureException streamClosed = new Http2ClosureException("Stream is closed.");
        IllegalStateException suppressed = new IllegalStateException("diagnostic");
        responseComplete.addSuppressed(suppressed);

        first.cancelOutbound(responseComplete);
        assertThat(assertThrows(Http2Exception.class, first.outbound()::getRemainingWindowSize),
                   sameInstance(responseComplete));
        assertThat(sibling.outbound().getRemainingWindowSize(), is(65535));
        first.cancelOutbound(streamClosed);
        assertThat(assertThrows(Http2Exception.class, first.outbound()::getRemainingWindowSize), sameInstance(streamClosed));
        assertThat(streamClosed, not(sameInstance(responseComplete)));
        assertThat(responseComplete.getSuppressed(), is(new Throwable[] {suppressed}));
        assertThat(streamClosed.getSuppressed().length, is(0));

        Http2Exception protocolFailure = new Http2Exception(Http2ErrorCode.PROTOCOL, "real protocol failure");
        first.cancelOutbound(protocolFailure);
        assertThat(assertThrows(Http2Exception.class, first.outbound()::blockTillUpdate), sameInstance(protocolFailure));
        assertThat(protocolFailure.getStackTrace().length, greaterThan(0));
        assertThat(streamClosed.getSuppressed().length, is(0));
    }

    @Test
    void ordinaryStreamErrorsStillCaptureTheirStack() {
        Http2Exception failure = new Http2Exception(Http2ErrorCode.STREAM_CLOSED, "unexpected closed stream");
        assertThat(failure.getStackTrace().length, greaterThan(0));
    }
}
