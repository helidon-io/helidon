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

import java.math.BigDecimal;
import java.math.BigInteger;

import io.helidon.json.JsonParserBase;

import static io.helidon.json.JsonParserSupport.toBigInteger;

/**
 * Common decoding and integer conversion for Smile floating-point tokens.
 */
final class SmileNumbers {
    private SmileNumbers() {
    }

    // Smile 1.0.7 uses four bits from the first byte, followed by four seven-bit groups.
    static float decodeFloat(byte[] bytes, int offset) {
        int bits = ((bytes[offset] & 0x0f) << 28) | decode28(bytes, offset + 1);
        return Float.intBitsToFloat(bits);
    }

    // The first two bytes supply eight bits, followed by two blocks of four seven-bit groups.
    static double decodeDouble(byte[] bytes, int offset) {
        long high = ((bytes[offset] & 1) << 7) | (bytes[offset + 1] & 0x7f);
        long bits = (high << 56) | ((long) decode28(bytes, offset + 2) << 28) | decode28(bytes, offset + 6);
        return Double.longBitsToDouble(bits);
    }

    static BigInteger floatingPointToBigInteger(JsonParserBase parser, double value) {
        double magnitude = Math.abs(value);
        // Below 2^53 every integer is representable. The canonical decimal cannot cross an integer boundary.
        if (magnitude < 0x1.0p53) {
            long integer = (long) value;
            // Double.toString switches to scientific notation at 10^7. Only whole multiples of ten
            // can then have negative scale and need to count against the decimal expansion budget.
            if (magnitude < 1e7 || value != integer || integer % 10 != 0) {
                return BigInteger.valueOf(integer);
            }
        }
        if (!Double.isFinite(value)) {
            throw parser.createException("Cannot convert a non-finite value to BigInteger");
        }
        return toBigInteger(parser, BigDecimal.valueOf(value));
    }

    private static int decode28(byte[] bytes, int offset) {
        return ((bytes[offset] & 0x7f) << 21)
                | ((bytes[offset + 1] & 0x7f) << 14)
                | ((bytes[offset + 2] & 0x7f) << 7)
                | (bytes[offset + 3] & 0x7f);
    }
}
