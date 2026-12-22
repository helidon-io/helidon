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

package io.helidon.webclient.http2;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Records bytes delivered by the decoded transport input, including reads through a service decorator.
 */
final class EntityReadTrackingStream extends FilterInputStream {
    private long bytesRead;

    /**
     * Wrap the decoded response input before it is exposed to services.
     *
     * @param input decoded response input
     */
    EntityReadTrackingStream(InputStream input) {
        super(input);
    }

    /**
     * Number of bytes returned by successful reads.
     *
     * @return bytes read
     */
    long bytesRead() {
        return bytesRead;
    }

    // Expose EOF to a service decorator and return the original input to its owner for cleanup.
    InputStream detach() {
        InputStream original = in;
        in = InputStream.nullInputStream();
        return original;
    }

    @Override
    public int read() throws IOException {
        int value = super.read();
        if (value >= 0) {
            bytesRead++;
        }
        return value;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        int count = super.read(buffer, offset, length);
        if (count > 0) {
            bytesRead += count;
        }
        return count;
    }
}
