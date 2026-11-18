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
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2StreamWriter;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.http.HttpRouting;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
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
        tracker.add(3, resetState());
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

    private static Http2LocallyResetStreams trackerWithStream(int streamId) {
        Http2LocallyResetStreams tracker = new Http2LocallyResetStreams(64);
        tracker.add(streamId, resetState());
        return tracker;
    }

    private static Http2ServerStream.LocallyResetStreamState resetState() {
        AtomicReference<Http2ServerStream.LocallyResetStreamState> state = new AtomicReference<>();
        Http2ServerStream.LocallyResetStreamTracker capture = mock(Http2ServerStream.LocallyResetStreamTracker.class);
        doAnswer(invocation -> {
            state.set(invocation.getArgument(1));
            return null;
        }).when(capture).add(anyInt(), any(Http2ServerStream.LocallyResetStreamState.class));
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
