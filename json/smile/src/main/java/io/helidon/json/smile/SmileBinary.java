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

import io.helidon.common.buffers.Bytes;
import io.helidon.json.JsonParser;

/**
 * Encoded payload lengths and validation for Smile binary values.
 */
final class SmileBinary {
    private static final long BYTE_HIGH_BITS = 0x8080808080808080L;

    private SmileBinary() {
    }

    static long encodedLength(JsonParser parser, long rawLength, boolean raw) {
        if (rawLength < 0 || rawLength > Integer.MAX_VALUE) {
            throw parser.createException("Invalid binary value length");
        }
        return raw ? rawLength : (rawLength * 8 + 6) / 7;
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
