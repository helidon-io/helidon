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
import io.helidon.json.JsonKey;
import io.helidon.json.JsonParser;
import io.helidon.json.JsonString;
import io.helidon.json.JsonStringMatcher;

/**
 * String matching shared by the two Smile parsers.
 */
final class SmileStringMatcher {
    private SmileStringMatcher() {
    }

    static boolean matchesShortReference(int token, JsonString[] keys, int keyCount, JsonKey expected) {
        int index = token - SmileConstants.KEY_SHARED_SHORT_MIN;
        return index >= 0 && index <= SmileConstants.KEY_SHARED_SHORT_MAX_INDEX
                && index < keyCount && expected.value().equals(keys[index].value());
    }

    static int shortAsciiLength(int token, boolean key) {
        int first = key ? SmileConstants.KEY_SHORT_ASCII_MIN : SmileConstants.VALUE_TINY_ASCII_MIN;
        int last = key ? SmileConstants.KEY_SHORT_ASCII_MAX : SmileConstants.VALUE_SHORT_ASCII_MAX;
        return token >= first && token <= last ? token - first + 1 : 0;
    }

    static int matchAscii(JsonParser parser, JsonStringMatcher matcher, byte[] input, int start, int length) {
        int end = start + length;
        int state = 0;
        while (end - start >= Long.BYTES) {
            long word = Bytes.toWord(input, start);
            long highBits = word & 0x8080808080808080L;
            if (highBits != 0) {
                int offset = Long.numberOfTrailingZeros(highBits) / Byte.SIZE;
                throw parser.createException("Invalid non-ASCII byte in Smile ASCII string", input[start + offset]);
            }
            if (state >= 0) {
                state = matcher.advance(state, word, 0, Long.BYTES);
            }
            start += Long.BYTES;
        }
        long tail = 0;
        for (int i = start; i < end; i++) {
            byte b = input[i];
            if (b < 0) {
                throw parser.createException("Invalid non-ASCII byte in Smile ASCII string", b);
            }
            tail |= (long) b << ((i - start) * Byte.SIZE);
        }
        return state < 0 ? -1 : matcher.advance(state, tail, 0, end - start);
    }
}
