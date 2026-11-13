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

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

class WindowSizeTest {

    @Test
    void connectionWindowIncrementReportsOverflowAndSaturates() {
        ConnectionFlowControl connection = ConnectionFlowControl.clientBuilder((ignored1, ignored2) -> { }).build();

        long remaining = connection.incrementOutboundConnectionWindowSize(WindowSize.MAX_WIN_SIZE);

        assertThat(remaining, is((long) WindowSize.DEFAULT_WIN_SIZE + WindowSize.MAX_WIN_SIZE));
        assertThat(connection.outbound().getRemainingWindowSize(), is(WindowSize.MAX_WIN_SIZE));
    }

    @Test
    void connectionWindowAcceptsMaximumAndReportsNextIncrementAsOverflow() {
        ConnectionFlowControl connection = ConnectionFlowControl.clientBuilder((ignored3, ignored4) -> { }).build();
        int increment = WindowSize.MAX_WIN_SIZE - WindowSize.DEFAULT_WIN_SIZE;

        long remaining = connection.incrementOutboundConnectionWindowSize(increment);

        assertThat(remaining, is((long) WindowSize.MAX_WIN_SIZE));
        assertThat(connection.outbound().getRemainingWindowSize(), is(WindowSize.MAX_WIN_SIZE));
        assertThat(connection.incrementOutboundConnectionWindowSize(1), is((long) WindowSize.MAX_WIN_SIZE + 1));
        assertThat(connection.outbound().getRemainingWindowSize(), is(WindowSize.MAX_WIN_SIZE));
    }

    @Test
    void streamWindowIncrementReportsOverflowAndSaturates() {
        ConnectionFlowControl connection = ConnectionFlowControl.clientBuilder((ignored5, ignored6) -> { }).build();
        FlowControl.Outbound stream = connection.createStreamFlowControl(1,
                                                                         WindowSize.DEFAULT_WIN_SIZE,
                                                                         WindowSize.DEFAULT_MAX_FRAME_SIZE)
                .outbound();
        connection.incrementOutboundConnectionWindowSize(WindowSize.MAX_WIN_SIZE - WindowSize.DEFAULT_WIN_SIZE);

        long remaining = stream.incrementStreamWindowSize(WindowSize.MAX_WIN_SIZE);

        assertThat(remaining, is((long) WindowSize.DEFAULT_WIN_SIZE + WindowSize.MAX_WIN_SIZE));
        assertThat(stream.getRemainingWindowSize(), is(WindowSize.MAX_WIN_SIZE));
    }

    @Test
    void streamWindowIncrementRestoresNegativeCredit() {
        ConnectionFlowControl connection = ConnectionFlowControl.clientBuilder((ignored7, ignored8) -> { }).build();
        FlowControl.Outbound stream = connection.createStreamFlowControl(1,
                                                                         WindowSize.DEFAULT_WIN_SIZE,
                                                                         WindowSize.DEFAULT_MAX_FRAME_SIZE)
                .outbound();
        stream.decrementWindowSize(20);
        stream.resetStreamWindowSize(0);

        assertThat(stream.incrementStreamWindowSize(19), is(-1L));
        assertThat(stream.getRemainingWindowSize(), is(0));
        assertThat(stream.incrementStreamWindowSize(1), is(0L));
        assertThat(stream.getRemainingWindowSize(), is(0));
        assertThat(stream.incrementStreamWindowSize(1), is(1L));
        assertThat(stream.getRemainingWindowSize(), is(1));
        assertThat(connection.outbound().getRemainingWindowSize(), is(WindowSize.DEFAULT_WIN_SIZE - 20));
    }

}
