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

package io.helidon.json.smile;

import java.util.function.IntSupplier;

import io.helidon.common.buffers.Bytes;
import io.helidon.json.JsonParser;

/**
 * Encoded payload lengths and validation for Smile binary values.
 */
final class SmileBinary {
    private static final long BYTE_HIGH_BITS = 0x8080808080808080L;

    private SmileBinary() {
    }

    static int readLength(JsonParser parser, IntSupplier nextByte) {
        long prefix = 0;
        while (true) {
            int b = nextByte.getAsInt() & 0xFF;
            if ((b & 0x80) != 0) {
                if ((b & 0x40) != 0) {
                    throw parser.createException("Invalid Smile VInt final byte: 0x" + Integer.toHexString(b));
                }
                return (int) ((prefix << 6) | (b & 0x3F));
            }
            prefix = (prefix << 7) | b;
            // Even the shortest completion needs six more bits from the terminal byte.
            if (prefix > (Integer.MAX_VALUE >>> 6)) {
                throw parser.createException("Invalid binary value length");
            }
        }
    }

    static long encodedLength(int rawLength) {
        return (rawLength * 8L + 6) / 7;
    }

    static void validate7BitPayload(JsonParser parser, byte[] buffer, int start, int length) {
        int end = start + length;
        while (end - start >= Long.BYTES && (Bytes.toWord(buffer, start) & BYTE_HIGH_BITS) == 0) {
            start += Long.BYTES;
        }
        for (int i = start; i < end; i++) {
            if (buffer[i] < 0) {
                throw parser.createException("Invalid 7-bit binary payload", buffer[i]);
            }
        }
    }
}
