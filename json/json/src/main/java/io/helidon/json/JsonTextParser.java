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

package io.helidon.json;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Objects;

/**
 * Native text parsers share the string matcher while retaining ownership of their input cursors.
 */
abstract class JsonTextParser extends JsonParserBase {
    // The four bytes ending each JSON literal, in little-endian order.
    static final int TRUE_WORD = 't' | ('r' << 8) | ('u' << 16) | ('e' << 24);
    static final int FALSE_SUFFIX = 'a' | ('l' << 8) | ('s' << 16) | ('e' << 24);
    static final int NULL_WORD = 'n' | ('u' << 8) | ('l' << 16) | ('l' << 24);

    // Negative results from numberEnd describe the unfinished token at a stream refill.
    static final int NUMBER_START = -1;
    private static final int MINUS = -2;
    private static final int ZERO = -3;
    private static final int INTEGER = -4;
    private static final int POINT = -5;
    private static final int FRACTION = -6;
    private static final int EXPONENT_MARK = -7;
    private static final int EXPONENT_SIGN = -8;
    private static final int EXPONENT = -9;

    private static final VarHandle WORD = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT_WORD = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final long ONES = 0x0101010101010101L;
    private static final long HIGH_BITS = 0x8080808080808080L;

    private boolean expectLowSurrogate;

    static boolean isNumberStart(byte b) {
        return (b >= '0' && b <= '9') || b == '-';
    }

    static long word(byte[] input, int position) {
        return (long) WORD.get(input, position);
    }

    static int intWord(byte[] input, int position) {
        return (int) INT_WORD.get(input, position);
    }

    static long events(long word) {
        // Only the first marked byte matters. A borrow may also mark a later byte.
        return (word | (word - 0x2020202020202020L)
                | ((word ^ 0x2222222222222222L) - ONES)
                | ((word ^ 0x5c5c5c5c5c5c5c5cL) - ONES)) & HIGH_BITS;
    }

    static int nextStringEvent(byte[] input, int position, int limit) {
        position = nextPlainStringEvent(input, position, limit);
        while (position < limit) {
            byte b = input[position];
            int remaining = limit - position;
            if (b == '\\') {
                int width = validEscapeLength(input, position, remaining);
                if (width == 0) {
                    break;
                }
                position += width;
            } else if (b < 0) {
                int bytes = remaining >= Integer.BYTES ? intWord(input, position)
                        : partialUtf8Word(input, position, remaining);
                int width = validUtf8Length(bytes);
                if (width == 0) {
                    break;
                }
                position += width;
            } else if (b >= 0x20 && b != '"' && b != '\\') {
                position = nextPlainStringEvent(input, position, limit);
            } else {
                break;
            }
        }
        return position;
    }

    final void skipLiteralSlow() {
        if (currentByte() == 'n') {
            checkNull();
        } else {
            readBoolean();
        }
    }

    // Stop at a verified comma or closing bracket. A negative result leaves the first value for the regular skip.
    final int numericArrayPrefix(byte[] input, int index, int limit) {
        int comma = compactIntegerPrefix(input, index, limit);
        if (comma >= 0) {
            if (input[comma] == ']') {
                return comma;
            }
            index = comma + 1;
        }
        int sentinel = lastNumberSentinel(input, index, limit);
        while (index < sentinel) {
            byte first = input[index];
            if ((first < '0' || first > '9') && first != '-') {
                if (JsonParserArray.WHITESPACE_CHARS[first & 0xff]) {
                    index++;
                    continue;
                }
                break;
            }
            int end = delimitedNumberEnd(input, index, limit);
            if (end < 0) {
                break;
            }
            byte delimiter = input[end];
            while (JsonParserArray.WHITESPACE_CHARS[delimiter & 0xff]) {
                if (++end == limit) {
                    return comma;
                }
                delimiter = input[end];
            }
            if (delimiter == ']') {
                return end;
            }
            if (delimiter != ',') {
                break;
            }
            comma = end;
            index = end + 1;
        }
        return comma;
    }

    final int numberEnd(byte[] input, int index, int limit, int state) {
        if (state == NUMBER_START) {
            if (input[index] == '-' && ++index == limit) {
                return MINUS;
            }
            state = MINUS;
        }
        if (state == MINUS) {
            requireDigit(input[index]);
            state = input[index++] == '0' ? ZERO : INTEGER;
        }
        if (state == INTEGER || state == ZERO) {
            if (state == INTEGER) {
                index = digitsEnd(input, index, limit);
            }
            if (index == limit) {
                return state;
            }
            if (input[index] != '.') {
                return exponentOrEnd(input, index, limit);
            }
            if (++index == limit) {
                return POINT;
            }
            // Two short digit groups, their lookahead bytes, and an exponent marker and sign fit in this window.
            if (limit - index >= 14) {
                return shortFractionEnd(input, index, limit);
            }
            state = POINT;
        }
        if (state == POINT || state == FRACTION) {
            if (state == POINT) {
                requireDigit(input[index++]);
            }
            index = digitsEnd(input, index, limit);
            return index == limit ? FRACTION : exponentOrEnd(input, index, limit);
        }
        return exponentEnd(input, index, limit, state);
    }

    final void requireCompleteNumber(int state) {
        if (state != ZERO && state != INTEGER && state != FRACTION && state != EXPONENT) {
            throw createException("Expected a digit in JSON number");
        }
    }

    final boolean expectsLowSurrogate() {
        return expectLowSurrogate;
    }

    final void expectLowSurrogate(boolean value) {
        expectLowSurrogate = value;
    }

    final int readString(JsonStringMatcher matcher, byte[] input, int quote, int limit) {
        Objects.requireNonNull(matcher);
        if (input[quote] != '"') {
            throw createException("Start of a string expected", input[quote]);
        }
        // A public selector may decline a known name. Only an owned dictionary can establish a definitive miss.
        if (matcher instanceof PackedAsciiStringMatcher complete) {
            int start = quote + 1;
            long hit = complete.recognizeAfterSelection(input, start, limit);
            if (hit >= 0) {
                stringPosition(start + (int) (hit >>> Integer.SIZE));
                return (int) hit;
            }
            matcher = complete.decoded();
        }
        int position = quote + 1;
        int state = 0;
        while (limit - position >= Long.BYTES) {
            long word = (long) WORD.get(input, position);
            long events = events(word);
            if (events != 0) {
                int shift = Long.numberOfTrailingZeros(events) & -Byte.SIZE;
                int end = position + shift / Byte.SIZE;
                byte event = input[end];
                if (event == '"') {
                    stringPosition(end);
                    return state < 0 ? -1 : matcher.advance(state, word & ((1L << shift) - 1), 0, shift / Byte.SIZE);
                }
                if (event == '\\' || event < 0) {
                    return readBuffered(matcher, input, end, limit, state, word & ((1L << shift) - 1), shift);
                }
                break;
            }
            if (state >= 0) {
                state = matcher.advance(state, word, 0, Long.BYTES);
            }
            position += Long.BYTES;
        }
        stringPosition(position - 1);
        return readDecoded(matcher, state, 0, 0, 0);
    }

    final int nextProperty(JsonStringMatcher matcher, byte[] input, int position, int limit) {
        Objects.requireNonNull(matcher);
        int remaining = limit - position;
        if (remaining > 1 && input[position + 1] == '}') {
            stringPosition(position + 1);
            return END_OBJECT;
        }
        if (remaining > 2 && input[position + 1] == ',' && input[position + 2] == '"') {
            return readProperty(matcher, input, position + 2, limit);
        }
        return Parsers.nextProperty(this, matcher);
    }

    final int readProperty(JsonStringMatcher matcher, byte[] input, int quote, int limit) {
        Objects.requireNonNull(matcher);
        if (input[quote] != '"') {
            throw createException("Expected a quoted property name", input[quote]);
        }
        if (matcher instanceof AsciiStringMatcher raw) {
            int start = quote + 1;
            long hit = raw.recognize(input, start, limit);
            if (hit >= 0) {
                int end = start + (int) (hit >>> Integer.SIZE);
                if (limit - end > 2 && input[end + 1] == ':' && !JsonParserArray.WHITESPACE_CHARS[input[end + 2] & 0xff]) {
                    stringPosition(end + 2);
                } else {
                    stringPosition(end);
                    Parsers.propertyValue(this);
                }
                return (int) hit;
            }
            matcher = raw.decoded();
        }
        int ordinal = readString(matcher, input, quote, limit);
        Parsers.propertyValue(this);
        return Math.max(-1, ordinal);
    }

    abstract void stringPosition(int position);

    abstract byte readNextByte();

    abstract char processEscapedSequence();

    abstract int readUtf8CodePoint(byte first);

    abstract byte nextStringEvent();

    final void skipStringValue() {
        expectLowSurrogate = false;
        byte b = nextStringEvent();
        while (b != '"') {
            if (b == '\\') {
                processEscapedSequence();
                if (expectLowSurrogate) {
                    if (!hasNext() || readNextByte() != '\\') {
                        throw createException("Low surrogate must follow the high surrogate.");
                    }
                    processEscapedSequence();
                }
            } else if (b < 0) {
                readUtf8CodePoint(b);
            } else {
                throw createException("Unescaped control character not allowed in string", b);
            }
            b = nextStringEvent();
        }
    }

    private static int fourDigitsEnd(byte[] input, int index) {
        if (!isDigit(input[index])) {
            return index;
        }
        if (!isDigit(input[index + 1])) {
            return index + 1;
        }
        if (!isDigit(input[index + 2])) {
            return index + 2;
        }
        return isDigit(input[index + 3]) ? index + 4 : index + 3;
    }

    private static int delimitedNumberEnd(byte[] input, int index, int limit) {
        int first = input[index++];
        if (first == '-') {
            first = input[index++];
        }
        if (first != '0') {
            if (first < '1' || first > '9') {
                return -1;
            }
            index = delimitedDigitsEnd(input, index, limit);
        }
        if (input[index] == '.') {
            if (!isDigit(input[++index])) {
                return -1;
            }
            index = delimitedDigitsEnd(input, index + 1, limit);
        }
        if (input[index] == 'e' || input[index] == 'E') {
            index++;
            if (input[index] == '+' || input[index] == '-') {
                index++;
            }
            if (!isDigit(input[index++])) {
                return -1;
            }
            index = delimitedDigitsEnd(input, index, limit);
        }
        return index;
    }

    private static int delimitedDigitsEnd(byte[] input, int index, int limit) {
        int switchAt = index + Long.BYTES;
        while (isDigit(input[index])) {
            if (++index == switchAt) {
                return digitsEnd(input, index, limit);
            }
        }
        return index;
    }

    // Find a buffered non-number byte. A number starting before this position can scan to a delimiter without refilling.
    private static int lastNumberSentinel(byte[] input, int index, int limit) {
        if (!JsonParserArray.VALID_NUMBER_PARTS[input[limit - 1] & 0xff]) {
            return limit - 1;
        }
        int start = limit;
        int minimum = Math.max(index, limit - 4 * Long.BYTES);
        while (start - minimum >= Long.BYTES) {
            start -= Long.BYTES;
            long w = word(input, start);
            long low = 0x7f7f7f7f7f7f7f7fL;
            long x = w & low;
            long digits = (x + (0x80 - '0') * ONES) & ~(x + (0x7f - '9') * ONES);
            long minusOrPoint = (x + (0x80 - '-') * ONES) & ~(x + (0x7f - '.') * ONES);
            long plus = ~((x ^ ('+' * ONES)) + low);
            long exponent = ~(((x | (0x20L * ONES)) ^ ('e' * ONES)) + low);
            long stop = (~(digits | minusOrPoint | plus | exponent) | w) & HIGH_BITS;
            if (stop != 0) {
                return start + Long.BYTES - 1 - Long.numberOfLeadingZeros(stop) / Byte.SIZE;
            }
        }
        return -1;
    }

    private static int compactIntegerPrefix(byte[] input, int index, int limit) {
        int lastComma = -1;
        // Treat the first byte as the start of an element. Each carry below describes the last byte of the previous word.
        long previousComma = 0x80;
        long previousDigit = 0;
        long previousLeadingMinus = 0;
        long previousLeadingZero = 0;

        while (limit - index >= Long.BYTES) {
            long bytes = word(input, index);
            long ascii = bytes & 0x7f7f7f7f7f7f7f7fL;
            long comma = equalLanes(ascii, ',');
            if (lastComma == -1 && comma == 0 && equalLanes(ascii, ']') == 0) {
                break;
            }
            // Clearing the high bits prevents carries between bytes. The intersection marks ASCII digits with a high bit.
            long digits = (ascii + (0x80 - '0') * ONES) & ~(ascii + (0x7f - '9') * ONES) & HIGH_BITS;
            long minus = equalLanes(ascii, '-');
            long afterComma = (comma << Byte.SIZE) | previousComma;
            long afterDigit = (digits << Byte.SIZE) | previousDigit;
            long leadingMinus = minus & afterComma;
            long leadingZero = equalLanes(ascii, '0') & (afterComma | (leadingMinus << Byte.SIZE) | previousLeadingMinus);
            // A leading zero must terminate the integer. Commas follow digits and minus signs start elements.
            long invalid = digits & ((leadingZero << Byte.SIZE) | previousLeadingZero);
            invalid |= (~(digits | comma | minus) | bytes) & HIGH_BITS;
            invalid |= (comma & ~afterDigit) | (minus & ~afterComma);
            if (invalid != 0) {
                long first = Long.lowestOneBit(invalid);
                int stop = index + Long.numberOfTrailingZeros(first) / Byte.SIZE;
                if (input[stop] == ']' && (afterDigit & first) != 0) {
                    return stop;
                }
                // Hand the first unfinished value back to the ordinary parser.
                comma &= first - 1;
                return comma == 0 ? lastComma : index + Long.BYTES - 1 - Long.numberOfLeadingZeros(comma) / Byte.SIZE;
            }
            if (comma != 0) {
                lastComma = index + Long.BYTES - 1 - Long.numberOfLeadingZeros(comma) / Byte.SIZE;
            }
            previousDigit = digits >>> (Long.SIZE - Byte.SIZE);
            previousComma = comma >>> (Long.SIZE - Byte.SIZE);
            previousLeadingMinus = leadingMinus >>> (Long.SIZE - Byte.SIZE);
            previousLeadingZero = leadingZero >>> (Long.SIZE - Byte.SIZE);
            index += Long.BYTES;
        }
        return lastComma;
    }

    private static long equalLanes(long x, int c) {
        return ~((x ^ (c * ONES)) + 0x7f7f7f7f7f7f7f7fL) & HIGH_BITS;
    }

    private static int digitsEnd(byte[] input, int index, int limit) {
        // Most integer parts, fractions and exponents end in the first few bytes.
        if (limit - index >= Integer.BYTES) {
            if (!isDigit(input[index])) {
                return index;
            }
            if (!isDigit(input[index + 1])) {
                return index + 1;
            }
            if (!isDigit(input[index + 2])) {
                return index + 2;
            }
            if (!isDigit(input[index + 3])) {
                return index + 3;
            }
            index += Integer.BYTES;
        }
        while (limit - index >= Long.BYTES) {
            long digits = word(input, index);
            // Bytes before the first non-digit cannot carry or borrow across lanes.
            long nonDigits = ((digits - 0x3030303030303030L) | (digits + 0x4646464646464646L)) & HIGH_BITS;
            if (nonDigits != 0) {
                return index + Long.numberOfTrailingZeros(nonDigits) / Byte.SIZE;
            }
            index += Long.BYTES;
        }
        while (index < limit && isDigit(input[index])) {
            index++;
        }
        return index;
    }

    private static boolean isDigit(byte b) {
        return b >= '0' && b <= '9';
    }

    private static int validEscapeLength(byte[] input, int position, int remaining) {
        if (remaining < 2) {
            return 0;
        }
        return switch (input[position + 1]) {
            case '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> 2;
            case 'u' -> unicodeEscapeLength(input, position, remaining);
            default -> 0;
        };
    }

    private static int unicodeEscapeLength(byte[] input, int position, int remaining) {
        if (remaining < 6) {
            return 0;
        }
        int first = escapedCodeUnit(input, position + 2);
        if (first < 0) {
            return 0;
        }
        if (!Character.isSurrogate((char) first)) {
            return 6;
        }
        if (!Character.isHighSurrogate((char) first) || remaining < 12
                || input[position + 6] != '\\' || input[position + 7] != 'u') {
            return 0;
        }
        int second = escapedCodeUnit(input, position + 8);
        return second >= 0 && Character.isLowSurrogate((char) second) ? 12 : 0;
    }

    private static int escapedCodeUnit(byte[] input, int position) {
        return (Parsers.hexPair(input[position], input[position + 1]) << Byte.SIZE)
                | Parsers.hexPair(input[position + 2], input[position + 3]);
    }

    private static int partialUtf8Word(byte[] input, int position, int remaining) {
        // Zero padding cannot satisfy a missing UTF-8 continuation byte.
        int bytes = input[position] & 0xff;
        for (int i = 1; i < remaining; i++) {
            bytes |= (input[position + i] & 0xff) << (i * Byte.SIZE);
        }
        return bytes;
    }

    private static int nextPlainStringEvent(byte[] input, int position, int limit) {
        while (limit - position >= Long.BYTES) {
            long special = events(word(input, position));
            if (special != 0) {
                return position + Long.numberOfTrailingZeros(special) / Byte.SIZE;
            }
            position += Long.BYTES;
        }
        while (position < limit) {
            byte b = input[position];
            if (b < 0x20 || b == '"' || b == '\\') {
                break;
            }
            position++;
        }
        return position;
    }

    // The high two bits of each continuation byte must be 10. The second-byte bounds rule out
    // overlong encodings, surrogate code points and values beyond U+10FFFF. Invalid input goes to the normal decoder.
    private static int validUtf8Length(int bytes) {
        int first = bytes & 0xff;
        int second = (bytes >>> Byte.SIZE) & 0xff;
        if (first < 0xe0) {
            return first >= 0xc2 && (second & 0xc0) == 0x80 ? 2 : 0;
        }
        if (first < 0xf0) {
            return (bytes & 0x00c0c000) == 0x00808000
                    && (first != 0xe0 || second >= 0xa0) && (first != 0xed || second < 0xa0) ? 3 : 0;
        }
        return first <= 0xf4 && (bytes & 0xc0c0c000) == 0x80808000
                && (first != 0xf0 || second >= 0x90) && (first != 0xf4 || second < 0x90) ? 4 : 0;
    }

    // Each successive group of three little-endian bytes must contain a UTF-8 lead and two continuations.
    // E0 and ED have additional second-byte bounds and stay with the single-code-point decoder.
    private static long threeBytePair(long word) {
        if ((word & 0x0000c0c0f0c0c0f0L) != 0x00008080e08080e0L) {
            return -1;
        }
        int first = (int) word & 0xff;
        int second = (int) (word >>> 24) & 0xff;
        if (first == 0xe0 || first == 0xed || second == 0xe0 || second == 0xed) {
            return -1;
        }
        // Keep the two decoded UTF-16 code units 24 bits apart, as in the input word.
        return ((word & 0x0f00000fL) << 12) | (((word >>> 8) & 0x3f00003fL) << 6) | ((word >>> 16) & 0x3f00003fL);
    }

    private void requireDigit(byte b) {
        if (!isDigit(b)) {
            throw createException("Expected a digit in JSON number");
        }
    }

    private int shortFractionEnd(byte[] input, int index, int limit) {
        requireDigit(input[index++]);
        index = fourDigitsEnd(input, index);
        if (isDigit(input[index])) {
            index = digitsEnd(input, index + 1, limit);
            if (index == limit) {
                return FRACTION;
            }
            return exponentOrEnd(input, index, limit);
        }
        byte b = input[index++];
        if (b == 'e' || b == 'E') {
            if (input[index] == '+' || input[index] == '-') {
                index++;
            }
            requireDigit(input[index++]);
            index = fourDigitsEnd(input, index);
            if (isDigit(input[index])) {
                index = digitsEnd(input, index + 1, limit);
                if (index == limit) {
                    return EXPONENT;
                }
            }
            b = input[index++];
        }
        return numberDelimiter(b, index - 1);
    }

    private int exponentOrEnd(byte[] input, int index, int limit) {
        byte b = input[index];
        if (b != 'e' && b != 'E') {
            return numberDelimiter(b, index);
        }
        index++;
        return index == limit ? EXPONENT_MARK : exponentEnd(input, index, limit, EXPONENT_MARK);
    }

    private int exponentEnd(byte[] input, int index, int limit, int state) {
        if (state == EXPONENT_MARK && (input[index] == '+' || input[index] == '-')) {
            if (++index == limit) {
                return EXPONENT_SIGN;
            }
        }
        if (state != EXPONENT) {
            requireDigit(input[index++]);
        }
        index = digitsEnd(input, index, limit);
        return index == limit ? EXPONENT : numberDelimiter(input[index], index);
    }

    private int numberDelimiter(byte b, int index) {
        if (b == ',' || b == ']' || b == '}' || JsonParserArray.WHITESPACE_CHARS[b & 0xff]) {
            return index;
        }
        throw createException("Invalid character after JSON number");
    }

    private int readBuffered(JsonStringMatcher matcher, byte[] input, int position, int limit, int state, long low, int shift) {
        long high = 0;
        while (position < limit) {
            byte b = input[position];
            if (b == '"') {
                stringPosition(position);
                return state < 0 ? -1 : matcher.advance(state, low, high, shift / Byte.SIZE);
            }
            if (b == '\\') {
                if (limit - position < 6 || input[position + 1] != 'u') {
                    break;
                }
                int unit = Parsers.hexPair(input[position + 4], input[position + 5]);
                int upper = input[position + 2] == '0' && input[position + 3] == '0'
                        ? 0 : Parsers.hexPair(input[position + 2], input[position + 3]);
                // The existing decoder validates surrogate pairs, including pairs crossing a refill.
                if ((unit | upper) < 0 || (upper & 0xf8) == 0xd8) {
                    break;
                }
                low |= (long) unit << shift;
                high |= (long) upper << shift;
                shift += Byte.SIZE;
                position += 6;
            } else if (b < 0) {
                long pair = shift <= Long.SIZE - 2 * Byte.SIZE && (b & 0xf0) == 0xe0 && limit - position >= Long.BYTES
                        ? threeBytePair(word(input, position)) : -1;
                if (pair >= 0) {
                    // Append the low and high bytes of both UTF-16 units to their respective matcher words.
                    low |= ((pair & 0xff) | ((pair >>> 16) & 0xff00)) << shift;
                    high |= (((pair >>> 8) & 0xff) | ((pair >>> 24) & 0xff00)) << shift;
                    shift += 2 * Byte.SIZE;
                    position += 6;
                } else {
                    int unit;
                    if ((b & 0xe0) == 0xc0 && limit - position >= 2) {
                        stringPosition(position + 1);
                        unit = Parsers.decodeUtf8TwoByte(b, input[position + 1], this);
                        position += 2;
                    } else if ((b & 0xf0) == 0xe0 && limit - position >= 3) {
                        stringPosition(position + 2);
                        unit = Parsers.decodeUtf8ThreeByte(b, input[position + 1], input[position + 2], this);
                        position += 3;
                    } else {
                        break;
                    }
                    low |= (unit & 0xffL) << shift;
                    high |= (long) (unit >>> Byte.SIZE) << shift;
                    shift += Byte.SIZE;
                }
            } else if (b < 0x20) {
                break;
            } else if (limit - position >= Long.BYTES) {
                long word = word(input, position);
                int run = Long.numberOfTrailingZeros(events(word)) / Byte.SIZE;
                int take = Math.min(Long.BYTES - shift / Byte.SIZE, run);
                long mask = -1L >>> ((Long.BYTES - take) * Byte.SIZE);
                low |= (word & mask) << shift;
                shift += take * Byte.SIZE;
                position += take;
            } else {
                low |= (long) b << shift;
                shift += Byte.SIZE;
                position++;
            }
            if (shift == Long.SIZE) {
                if (state >= 0) {
                    state = matcher.advance(state, low, high, Long.BYTES);
                }
                low = 0;
                high = 0;
                shift = 0;
            }
        }
        stringPosition(position - 1);
        return readDecoded(matcher, state, low, high, shift);
    }

    private int readDecoded(JsonStringMatcher matcher, int state, long low, long high, int shift) {
        expectLowSurrogate = false;
        int remainingUnit = -1;
        while (true) {
            int unit;
            if (remainingUnit >= 0) {
                unit = remainingUnit;
                remainingUnit = -1;
            } else {
                if (!hasNext()) {
                    throw createException("Incomplete JSON string");
                }
                byte b = readNextByte();
                if (b == '\\') {
                    unit = processEscapedSequence();
                } else if (expectLowSurrogate) {
                    throw createException("Low surrogate must follow the high surrogate.", b);
                } else if (b == '"') {
                    return state < 0 ? -1 : matcher.advance(state, low, high, shift / Byte.SIZE);
                } else if (b < 0) {
                    unit = readUtf8CodePoint(b);
                    if (Character.isSupplementaryCodePoint(unit)) {
                        remainingUnit = Character.lowSurrogate(unit);
                        unit = Character.highSurrogate(unit);
                    }
                } else if (b < 0x20) {
                    throw createException("Unescaped control character not allowed in string", b);
                } else {
                    unit = b;
                }
            }
            if (state >= 0) {
                low |= (unit & 0xffL) << shift;
                high |= (long) (unit >>> Byte.SIZE) << shift;
                shift += Byte.SIZE;
                if (shift == Long.SIZE) {
                    state = matcher.advance(state, low, high, Long.BYTES);
                    low = 0;
                    high = 0;
                    shift = 0;
                }
            }
        }
    }
}
