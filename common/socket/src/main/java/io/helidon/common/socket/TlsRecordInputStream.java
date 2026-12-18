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

import java.io.IOException;
import java.io.InputStream;

/**
 * Tracks record boundaries in the encrypted input passed to JSSE. Only the length is needed;
 * the TLS provider consumes and validates the original bytes.
 */
final class TlsRecordInputStream extends InputStream {
    private final InputStream input;
    private final SocketReadTimeout timeout;
    private final byte[] header = new byte[5];
    private final byte[] singleByte = new byte[1];

    private boolean firstRecord = true;
    private int headerSize = header.length;
    private int headerBytes;
    private int bodyRemaining;
    private volatile Thread idleReader;

    TlsRecordInputStream(InputStream input, SocketReadTimeout timeout) {
        this.input = input;
        this.timeout = timeout;
    }

    void idleRead(boolean idle) {
        idleReader = idle ? Thread.currentThread() : null;
    }

    @Override
    public int read() throws IOException {
        return read(singleByte, 0, 1) == 1 ? Byte.toUnsignedInt(singleByte[0]) : -1;
    }

    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
        int count;
        if (headerBytes == 0 && bodyRemaining == 0 && Thread.currentThread() == idleReader) {
            count = timeout.readNextMessage(input, bytes, offset, length);
        } else {
            count = input.read(bytes, offset, length);
        }
        recordBytes(bytes, offset, count);
        return count;
    }

    @Override
    public int available() throws IOException {
        return input.available();
    }

    @Override
    public void close() throws IOException {
        input.close();
    }

    private void recordBytes(byte[] bytes, int offset, int count) {
        while (count > 0) {
            int used;
            if (bodyRemaining > 0) {
                used = Math.min(count, bodyRemaining);
                bodyRemaining -= used;
            } else {
                if (firstRecord && headerBytes == 0 && bytes[offset] < 0) {
                    // JSSE also accepts a two-byte SSLv2-compatible ClientHello record header.
                    headerSize = 2;
                }
                used = Math.min(count, headerSize - headerBytes);
                System.arraycopy(bytes, offset, header, headerBytes, used);
                headerBytes += used;
                if (headerBytes == headerSize) {
                    bodyRemaining = headerSize == 2
                            ? ((header[0] & 0x7f) << 8) | Byte.toUnsignedInt(header[1])
                            : (Byte.toUnsignedInt(header[3]) << 8) | Byte.toUnsignedInt(header[4]);
                    firstRecord = false;
                    headerBytes = 0;
                    headerSize = header.length;
                }
            }
            offset += used;
            count -= used;
        }
    }
}
