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

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

class Http2StreamStateTest {
    @ParameterizedTest
    @CsvSource({
            "OPEN, true, HALF_CLOSED_REMOTE",
            "OPEN, false, OPEN",
            "HALF_CLOSED_LOCAL, true, CLOSED",
            "HALF_CLOSED_LOCAL, false, HALF_CLOSED_LOCAL",
            "IDLE, true, HALF_CLOSED_REMOTE",
            "IDLE, false, OPEN"
    })
    void fragmentedHeadersApplyOriginalEndStreamAtCompletion(Http2StreamState initial,
                                                             boolean endOfStream,
                                                             Http2StreamState expected) {
        Http2StreamState state = Http2StreamState.checkAndGetState(initial, Http2FrameType.HEADERS,
                                                                  false, endOfStream, false);
        assertThat(state, is(initial));
        // CONTINUATION has no wire END_STREAM flag; the caller retains the original HEADERS value.
        for (int fragment = 0; fragment < 2; fragment++) {
            state = Http2StreamState.checkAndGetState(state, Http2FrameType.CONTINUATION,
                                                     false, endOfStream, false);
            assertThat(state, is(initial));
        }
        state = Http2StreamState.checkAndGetState(state, Http2FrameType.CONTINUATION,
                                                 false, endOfStream, true);
        assertThat(state, is(expected));
    }

    @ParameterizedTest
    @CsvSource({
            "OPEN, true, HALF_CLOSED_REMOTE",
            "OPEN, false, OPEN",
            "HALF_CLOSED_LOCAL, true, CLOSED",
            "HALF_CLOSED_LOCAL, false, HALF_CLOSED_LOCAL",
            "IDLE, true, HALF_CLOSED_REMOTE",
            "IDLE, false, OPEN"
    })
    void completeHeadersApplyEndStreamImmediately(Http2StreamState initial,
                                                   boolean endOfStream,
                                                   Http2StreamState expected) {
        assertThat(Http2StreamState.checkAndGetState(initial, Http2FrameType.HEADERS,
                                                     false, endOfStream, true), is(expected));
    }

    @ParameterizedTest
    @CsvSource({
            "CLOSED, HEADERS, false", "CLOSED, HEADERS, true",
            "CLOSED, CONTINUATION, false", "CLOSED, CONTINUATION, true",
            "HALF_CLOSED_REMOTE, HEADERS, false", "HALF_CLOSED_REMOTE, HEADERS, true",
            "HALF_CLOSED_REMOTE, CONTINUATION, false", "HALF_CLOSED_REMOTE, CONTINUATION, true"
    })
    void invalidReceiveStateStillRejectsHeaders(Http2StreamState state,
                                               Http2FrameType type,
                                               boolean endOfHeaders) {
        Http2Exception failure = assertThrows(Http2Exception.class,
                () -> Http2StreamState.checkAndGetState(state, type, false, true, endOfHeaders));
        assertThat(failure.code(), is(Http2ErrorCode.PROTOCOL));
    }

    @ParameterizedTest
    @EnumSource(value = Http2StreamState.class, names = {"OPEN", "HALF_CLOSED_LOCAL"})
    void resetClosesEvenWhileHeadersAreIncomplete(Http2StreamState initial) {
        Http2StreamState state = Http2StreamState.checkAndGetState(initial, Http2FrameType.HEADERS,
                                                                  false, false, false);
        state = Http2StreamState.checkAndGetState(state, Http2FrameType.RST_STREAM, false, false, false);
        assertThat(state, is(Http2StreamState.CLOSED));
        Http2Exception failure = assertThrows(Http2Exception.class,
                () -> Http2StreamState.checkAndGetState(Http2StreamState.CLOSED, Http2FrameType.CONTINUATION,
                                                       false, false, true));
        assertThat(failure.code(), is(Http2ErrorCode.PROTOCOL));
    }
}
