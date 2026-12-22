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

package io.helidon.common.socket;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

class TlsRecordInputStreamTest {
    @Test
    void idlePolicyAppliesOnlyAtRecordBoundaries() throws IOException {
        byte[] ciphertext = {22, 3, 3, 0, 2, 10, 11,
                             23, 3, 3, 0, 1, 42,
                             23, 3, 3, 0, 0};
        try (var channel = SocketChannel.open()) {
            channel.socket().setSoTimeout(500);
            var observed = new ArrayList<Integer>();
            var input = recordingInput(ciphertext, channel, observed);
            var stream = new TlsRecordInputStream(input, new SocketReadTimeout(channel, Duration.ofMillis(500)));
            var received = new byte[ciphertext.length];
            stream.idleRead(true);
            assertThat(stream.read(received, 0, 2), is(2));
            assertThat(stream.read(received, 2, 3), is(3));
            assertThat(stream.read(received, 5, 2), is(2));
            // One underlying read contains a complete record and the beginning of the next one.
            assertThat(stream.read(received, 7, 8), is(8));
            assertThat(stream.read(received, 15, 3), is(3));
            assertThat(stream.read(), is(-1));
            assertThat("native timeout at each encrypted read", observed, is(List.of(0, 500, 500, 0, 500, 0)));
            assertThat(received, is(ciphertext));
            assertThat("native timeout after idle read", channel.socket().getSoTimeout(), is(500));
        }
    }

    @Test
    void initialCompatibleHelloPreservesFollowingRecordBoundary() throws IOException {
        byte[] ciphertext = {(byte) 0x80, 2, 1, 2, 23, 3, 3, 0, 1, 42};
        try (var channel = SocketChannel.open()) {
            channel.socket().setSoTimeout(500);
            var observed = new ArrayList<Integer>();
            var input = recordingInput(ciphertext, channel, observed);
            var stream = new TlsRecordInputStream(input, new SocketReadTimeout(channel, Duration.ofMillis(500)));
            assertThat(stream.read(), is(128));
            byte[] hello = new byte[3];
            assertThat(stream.read(hello), is(3));
            stream.idleRead(true);
            byte[] record = new byte[6];
            assertThat(stream.read(record), is(6));
            assertThat(record, is(new byte[] {23, 3, 3, 0, 1, 42}));
            assertThat(observed, is(List.of(500, 500, 0)));
        }
    }

    private static InputStream recordingInput(byte[] ciphertext, SocketChannel channel, List<Integer> observed) {
        return new FilterInputStream(new ByteArrayInputStream(ciphertext)) {
            @Override
            public int read(byte[] bytes, int offset, int length) throws IOException {
                observed.add(channel.socket().getSoTimeout());
                return super.read(bytes, offset, length);
            }
        };
    }
}
