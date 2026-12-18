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

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.http.http2.ConnectionFlowControl;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2StreamWriter;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.http.HttpRouting;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.helidon.webserver.http2.Http2ServerStream.ResetReason.APPLICATION_RESPONSE;
import static io.helidon.webserver.http2.Http2ServerStream.ResetReason.DEFENSIVE;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

class Http2LocallyResetStreamsTest {
    @Test
    void matchingAckBeforeLocalCompletionRetainsHistory() {
        Http2LocallyResetStreams tracker = trackerWithStream(1);
        long ping = tracker.registerPing(1);
        assertThat(ping, is(not(0L)));

        assertThat(tracker.acknowledge(ping), is(1));
        tracker.remoteComplete(1);
        assertThat(tracker.contains(1), is(true));
        tracker.localComplete(1);
        assertThat(tracker.contains(1), is(false));
        assertThat(tracker.acknowledge(ping), is(0));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void remoteCompletionBeforeAckInvalidatesTokenAfterLocalCompletion(boolean remoteReset) {
        Http2LocallyResetStreams tracker = trackerWithStream(1);
        long ping = tracker.registerPing(1);
        assertThat(ping, is(not(0L)));

        if (remoteReset) {
            assertThat(tracker.remoteReset(1), is(true));
        } else {
            tracker.remoteComplete(1);
        }
        assertThat(tracker.contains(1), is(true));
        tracker.localComplete(1);
        assertThat(tracker.contains(1), is(false));
        assertThat(tracker.acknowledge(ping), is(0));
    }

    @Test
    void wrongAndStaleAckDoNotRetireAnotherStream() {
        Http2LocallyResetStreams tracker = trackerWithStream(1);
        tracker.add(3, resetState(), DEFENSIVE);
        long firstPing = tracker.registerPing(1);
        long secondPing = tracker.registerPing(3);
        assertThat(firstPing, is(not(0L)));
        assertThat(secondPing, is(not(0L)));
        assertThat(secondPing, is(not(firstPing)));
        tracker.localComplete(1);
        tracker.localComplete(3);

        assertThat(tracker.acknowledge(0), is(0));
        assertThat(tracker.contains(1), is(true));
        assertThat(tracker.contains(3), is(true));
        assertThat(tracker.acknowledge(firstPing), is(1));
        tracker.remoteComplete(1);
        assertThat(tracker.acknowledge(firstPing), is(0));
        assertThat(tracker.contains(1), is(false));
        assertThat(tracker.contains(3), is(true));
        assertThat(tracker.acknowledge(secondPing), is(3));
        tracker.remoteComplete(3);
        assertThat(tracker.contains(3), is(false));
    }

    @Test
    void completedApplicationResponsesRotateLateFrameHistory() {
        var streams = new Http2LocallyResetStreams(2);

        for (int streamId : new int[] {1, 3, 5, 7}) {
            streams.add(streamId, new Http2ServerStream.LocallyResetStreamState(8, 8), APPLICATION_RESPONSE);
            streams.localComplete(streamId);
            assertDoesNotThrow(streams::checkOverflow);
        }

        assertThat(streams.contains(1), is(false));
        assertThat(streams.contains(3), is(false));
        assertThat(streams.contains(5), is(true));
        assertThat(streams.contains(7), is(true));
    }

    @Test
    void applicationHistoryRotationRetainsOutstandingDefensiveResets() {
        var streams = new Http2LocallyResetStreams(2);
        streams.add(1, new Http2ServerStream.LocallyResetStreamState(8, 8), DEFENSIVE);
        streams.localComplete(1);

        for (int streamId : new int[] {3, 5, 7}) {
            streams.add(streamId, new Http2ServerStream.LocallyResetStreamState(8, 8), APPLICATION_RESPONSE);
            streams.localComplete(streamId);
            assertThat("A defensive reset remains outstanding until the peer completes it", streams.contains(1), is(true));
            assertDoesNotThrow(streams::checkOverflow);
        }

        streams.add(9, new Http2ServerStream.LocallyResetStreamState(8, 8), DEFENSIVE);
        streams.localComplete(9);
        assertDoesNotThrow(streams::checkOverflow);
        streams.add(11, new Http2ServerStream.LocallyResetStreamState(8, 8), DEFENSIVE);

        Http2Exception failure = assertThrows(Http2Exception.class, streams::checkOverflow);
        assertThat(failure.code(), is(Http2ErrorCode.ENHANCE_YOUR_CALM));
        assertThat(streams.contains(1), is(true));
        assertThat(streams.contains(9), is(true));
    }

    @Test
    void retainedApplicationHistoryPreservesLateDataBudget() {
        var streams = new Http2LocallyResetStreams(2);
        streams.add(1, new Http2ServerStream.LocallyResetStreamState(8, 8), APPLICATION_RESPONSE);
        assertThat(streams.discardData(1, 4), is(true));

        streams.localComplete(1);

        assertThat(streams.contains(1), is(true));
        assertThat(streams.discardData(1, 4), is(true));
        assertThat(streams.discardData(1, 1), is(false));
        assertDoesNotThrow(streams::checkOverflow);
    }

    @Test
    void retainedApplicationHistoryPreservesLateHeaderBudget() {
        var streams = new Http2LocallyResetStreams(2);
        streams.add(1, new Http2ServerStream.LocallyResetStreamState(8, 8), APPLICATION_RESPONSE);
        assertThat(streams.discardState(1).discardHeaders(4), is(true));

        streams.localComplete(1);

        assertThat(streams.discardState(1).discardHeaders(4), is(true));
        assertThat(streams.discardState(1).discardHeaders(1), is(false));
    }

    @Test
    void applicationStopWithPeerCompletionBeforeLocalCompletionNeedsNoLateFrameBudget() {
        var streams = new Http2LocallyResetStreams(1);
        streams.add(1, new Http2ServerStream.LocallyResetStreamState(8, 8), APPLICATION_RESPONSE);
        streams.remoteComplete(1);
        assertThat(streams.contains(1), is(true));
        streams.localComplete(1);
        assertThat(streams.contains(1), is(false));
        assertThat(streams.remoteReset(1), is(true));
    }

    @Test
    void retainedApplicationHistoryRecognizesLatePeerReset() {
        var streams = new Http2LocallyResetStreams(2);
        streams.add(1, new Http2ServerStream.LocallyResetStreamState(8, 8), APPLICATION_RESPONSE);
        streams.localComplete(1);

        assertThat(streams.remoteReset(1), is(true));
        assertThat(streams.remoteReset(1), is(true));
        assertThat(streams.remoteReset(3), is(false));
        assertDoesNotThrow(streams::checkOverflow);
    }

    @Test
    void peerCompletionReleasesDefensiveResetCapacity() {
        var streams = new Http2LocallyResetStreams(1);
        streams.add(1, new Http2ServerStream.LocallyResetStreamState(8, 8), DEFENSIVE);
        streams.localComplete(1);
        assertThat(streams.contains(1), is(true));

        streams.remoteComplete(1);
        streams.add(3, new Http2ServerStream.LocallyResetStreamState(8, 8), DEFENSIVE);

        assertThat(streams.contains(1), is(false));
        assertThat(streams.contains(3), is(true));
        assertDoesNotThrow(streams::checkOverflow);
    }

    @Test
    void acknowledgedUploadStopReleasesRecentHistory() {
        var tracker = new Http2LocallyResetStreams(1);
        tracker.add(1, resetState(), APPLICATION_RESPONSE);
        long ping = tracker.registerPing(1);
        tracker.localComplete(1);

        assertThat(tracker.acknowledge(ping), is(1));
        tracker.remoteComplete(1);

        assertThat(tracker.contains(1), is(false));
        assertThat(tracker.acknowledge(ping), is(0));
        assertThat(tracker.remoteReset(1), is(true));
    }

    @Test
    void uploadStopHistoryEvictionInvalidatesItsPing() {
        var tracker = new Http2LocallyResetStreams(1);
        tracker.add(1, resetState(), APPLICATION_RESPONSE);
        long firstPing = tracker.registerPing(1);
        tracker.localComplete(1);
        tracker.add(3, resetState(), APPLICATION_RESPONSE);
        long secondPing = tracker.registerPing(3);
        tracker.localComplete(3);

        assertThat(tracker.contains(1), is(false));
        assertThat(tracker.acknowledge(firstPing), is(0));
        assertThat(tracker.contains(3), is(true));
        assertThat(tracker.acknowledge(secondPing), is(3));
        tracker.remoteComplete(3);
        assertThat(tracker.contains(3), is(false));
        assertDoesNotThrow(tracker::checkOverflow);
    }

    private static Http2LocallyResetStreams trackerWithStream(int streamId) {
        Http2LocallyResetStreams tracker = new Http2LocallyResetStreams(64);
        tracker.add(streamId, resetState(), DEFENSIVE);
        return tracker;
    }

    private static Http2ServerStream.LocallyResetStreamState resetState() {
        AtomicReference<Http2ServerStream.LocallyResetStreamState> state = new AtomicReference<>();
        Http2ServerStream.LocallyResetStreamTracker capture = mock(Http2ServerStream.LocallyResetStreamTracker.class);
        doAnswer(invocation -> {
            state.set(invocation.getArgument(1));
            return null;
        }).when(capture).add(anyInt(), any(Http2ServerStream.LocallyResetStreamState.class),
                            any(Http2ServerStream.ResetReason.class));
        Http2Config config = Http2Config.builder().build();
        Http2ServerStream stream = new Http2ServerStream(mock(ConnectionContext.class),
                                                          new Http2ConnectionStreams(),
                                                          new Http2StreamAdmissionGate(),
                                                          capture,
                                                          HttpRouting.empty(),
                                                          config,
                                                          List.of(),
                                                          1,
                                                          Http2Settings.create(),
                                                          Http2Settings.create(),
                                                          mock(Http2StreamWriter.class),
                                                          ConnectionFlowControl.serverBuilder((_, _) -> { }).build(),
                                                          new InboundDataBudget(4, 65536),
                                                          mock(Http2ConnectionChecks.class));
        stream.resetProtocolError(0, false);
        assertThat(state.get(), is(notNullValue()));
        return state.get();
    }
}
