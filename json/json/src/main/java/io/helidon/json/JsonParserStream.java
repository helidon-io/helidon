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

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Objects;

import io.helidon.common.buffers.BufferData;

import static io.helidon.json.JsonParserArray.BYTE_SIZE_BORDER;
import static io.helidon.json.JsonParserArray.DOT_MARK;
import static io.helidon.json.JsonParserArray.FNV_OFFSET_BASIS;
import static io.helidon.json.JsonParserArray.FNV_PRIME;
import static io.helidon.json.JsonParserArray.INT_SIZE_BORDER;
import static io.helidon.json.JsonParserArray.LONG_SIZE_BORDER;
import static io.helidon.json.JsonParserArray.POW10_DOUBLE_CACHE;
import static io.helidon.json.JsonParserArray.POW10_DOUBLE_CACHE_SIZE;
import static io.helidon.json.JsonParserArray.SHORT_SIZE_BORDER;
import static io.helidon.json.JsonParserArray.VALID_NUMBER_PARTS;
import static io.helidon.json.JsonParserArray.WHITESPACE_CHARS;
import static io.helidon.json.JsonParserArray.WHOLE_NUMBER_PARTS;

/*
This class is having mostly the same method implementations as ArrayJsonParser does.
I will need to think carefully about how to do the abstraction right, but for the first version,
I have decided to leave it like this and with a duplicit code.
 */
final class JsonParserStream extends JsonTextParser {

    static final int DEFAULT_BUFFER_SIZE = 512;

    private final InputStream inputStream;
    private final int maxReplayBytes;

    private boolean finished;
    private boolean bufferingJsonValue;
    private int jsonValueStart;

    private int stringBufferLength = 64;
    private char[] stringBuffer = new char[stringBufferLength];

    private byte[] buffer;
    private int currentIndex = 0;
    private int bufferLength;

    private int mark = -1;
    private boolean replayMarked = false;

    JsonParserStream(InputStream inputStream, int bufferSize, int maxReplayBytes) {
        this.inputStream = inputStream;
        this.maxReplayBytes = maxReplayBytes;
        currentIndex = 0;
        buffer = new byte[bufferSize];
        try {
            int read = inputStream.read(buffer);
            bufferLength = (read == -1 ? 0 : read);
            finished = (read == -1);
        } catch (IOException e) {
            throw new UncheckedIOException("Error occurred while reading JSON to the buffer", e);
        }
        if (bufferLength == 0) {
            throw new JsonDecodingException("Empty JSON input provided");
        }
    }

    @Override
    public byte currentByte() {
        return buffer[currentIndex];
    }

    @Override
    public int readString(JsonStringMatcher matcher) {
        if (matcher instanceof AsciiStringMatcher ascii && buffer[currentIndex] == '"') {
            int start = currentIndex + 1;
            long hit = ascii.recognize(buffer, start, bufferLength);
            if (hit >= 0) {
                currentIndex = start + (int) (hit >>> Integer.SIZE);
                return (int) hit;
            }
            matcher = ascii.decoded();
        }
        return readString(matcher, buffer, currentIndex, bufferLength);
    }

    @Override
    public boolean tryReadProperty(JsonKey key) {
        int value = Objects.requireNonNull(key).firstPropertyValue(buffer, currentIndex, bufferLength);
        if (value < 0) {
            return false;
        }
        currentIndex = value;
        return true;
    }

    @Override
    public boolean tryNextProperty(JsonKey key) {
        int value = Objects.requireNonNull(key).nextPropertyValue(buffer, currentIndex + 1, bufferLength);
        if (value < 0) {
            return false;
        }
        currentIndex = value;
        return true;
    }

    @Override
    public int readProperty(JsonStringMatcher matcher) {
        return readProperty(matcher, buffer, currentIndex, bufferLength);
    }

    @Override
    public int nextProperty(JsonStringMatcher matcher) {
        return nextProperty(matcher, buffer, currentIndex, bufferLength);
    }

    @Override
    void stringPosition(int position) {
        currentIndex = position;
    }

    @Override
    byte nextStringEvent() {
        do {
            int position = nextStringEvent(buffer, currentIndex + 1, bufferLength);
            if (position < bufferLength) {
                currentIndex = position;
                return buffer[position];
            }
            currentIndex = bufferLength - 1;
        } while (hasNext());
        throw createException("Unexpected end of string. Incomplete JSON or incorrect use of the skip method");
    }

    @Override
    int readUtf8CodePoint(byte currentByte) {
        int value = currentByte & 0xFF;
        if ((value & 0xE0) == 0xC0) {
            ensure(1);
            return Parsers.decodeUtf8TwoByte(currentByte, readNextByte(), this);
        }
        if ((value & 0xF0) == 0xE0) {
            ensure(2);
            byte second = buffer[++currentIndex];
            byte third = buffer[++currentIndex];
            return Parsers.decodeUtf8ThreeByte(currentByte, second, third, this);
        }
        if ((value & 0xF8) == 0xF0) {
            ensure(3);
            byte second = buffer[++currentIndex];
            byte third = buffer[++currentIndex];
            byte fourth = buffer[++currentIndex];
            return Parsers.decodeUtf8FourByte(currentByte, second, third, fourth, this);
        }
        throw createException("Invalid UTF-8 byte", currentByte);
    }

    @Override
    public boolean hasNext() {
        if (!finished && currentIndex + 1 >= bufferLength) {
            fetchData();
        }
        return currentIndex + 1 < bufferLength;
    }

    @Override
    byte readNextByte() {
        if (currentIndex + 1 >= bufferLength) {
            if (finished) {
                throw createException("Incomplete JSON data");
            }
            readMoreData();
            if (currentIndex + 1 >= bufferLength) {
                throw createException("Incomplete JSON data");
            }
        }
        return buffer[++currentIndex];
    }

    void ensure(int amount) {
        if (currentIndex >= bufferLength - amount) {
            try {
                // 1. Compact: shift unneeded prefix out so the required bytes can fit.
                int preserveFrom;
                if (replayMarked && mark >= 0 && mark <= currentIndex) {
                    preserveFrom = bufferingJsonValue ? Math.min(mark, jsonValueStart) : mark;
                } else if (bufferingJsonValue) {
                    preserveFrom = jsonValueStart;
                } else {
                    preserveFrom = currentIndex;
                }

                int shift = preserveFrom;
                int kept = bufferLength - preserveFrom;

                if (shift > 0 && kept > 0) {
                    System.arraycopy(buffer, preserveFrom, buffer, 0, kept);
                }
                bufferLength = kept;
                currentIndex -= shift;
                if (bufferingJsonValue) {
                    jsonValueStart -= shift;
                }
                if (mark >= 0) {
                    mark = Math.max(0, mark - shift);
                }

                // 2. Grow the backing array if it still cannot hold currentIndex + amount + 1 bytes.
                long required = (long) currentIndex + amount + 1;
                if (required > buffer.length) {
                    growBuffer(kept, required);
                }

                // 3. Read from the stream until we have enough bytes or EOF.
                while (bufferLength < required) {
                    int lastRead = inputStream.read(buffer, bufferLength, buffer.length - bufferLength);
                    if (lastRead == -1) {
                        finished = true;
                        throw createException("Unexpected end of the JSON stream found");
                    }
                    bufferLength += lastRead;
                }
            } catch (IOException e) {
                throw new JsonException("Failed to read more JSON data from stream", e);
            }
        }
    }

    void fetchData() {
        if (finished) {
            throw createException("There are no more data to fetch. Incomplete JSON");
        }
        readMoreData();
    }

    @Override
    public char readChar() {
        if (currentByte() != '\"') {
            throw createException("Start of a string expected", currentByte());
        }
        expectLowSurrogate(false);
        ensure(1);
        byte b = this.buffer[++currentIndex];
        if (b == '"') {
            throw createException("Expected a single character");
        }
        char c;
        if (b == '\\') {
            c = processEscapedSequence();
        } else if (b >= 0) {
            if (b < 0x20) {
                throw createException("Unescaped control character not allowed in string", b);
            }
            c = (char) b;
        } else {
            c = decodeUtf8ToChar(b);
        }
        if (expectsLowSurrogate()) {
            throw createException("Low surrogate must follow the high surrogate.");
        }
        ensure(1);
        if (buffer[++currentIndex] != '"') {
            throw createException("End of a string expected", currentByte());
        }
        return c;
    }

    @Override
    public boolean readBoolean() {
        byte b = currentByte();
        if (b == 't') {
            ensure(3);
            if (buffer[++currentIndex] == 'r'
                    && buffer[++currentIndex] == 'u'
                    && buffer[++currentIndex] == 'e') {
                return true;
            }
            throw createException("Expected value true");
        } else if (b == 'f') {
            ensure(4);
            if (buffer[++currentIndex] == 'a'
                    && buffer[++currentIndex] == 'l'
                    && buffer[++currentIndex] == 's'
                    && buffer[++currentIndex] == 'e') {
                return false;
            }
            throw createException("Expected value false");
        }
        throw createException("Expected boolean value", b);
    }

    @Override
    public byte readByte() {
        if (currentByte() == '-') {
            readNextByte();
            return (byte) -parseByte(true);
        } else {
            return parseByte(false);
        }
    }

    @Override
    public short readShort() {
        if (currentByte() == '-') {
            readNextByte();
            return (short) -parseShort(true);
        } else {
            return parseShort(false);
        }
    }

    @Override
    public int readInt() {
        if (currentByte() == '-') {
            readNextByte();
            return -parseInt(true);
        } else {
            return parseInt(false);
        }
    }

    @Override
    public long readLong() {
        if (currentByte() == '-') {
            readNextByte();
            return -parseLong(true);
        } else {
            return parseLong(false);
        }
    }

    @Override
    public float readFloat() {
        return (float) readDouble();
    }

    @Override
    public boolean checkNull() {
        if (currentByte() == 'n') {
            ensure(3);
            if (buffer[++currentIndex] == 'u'
                    && buffer[++currentIndex] == 'l'
                    && buffer[++currentIndex] == 'l') {
                return true;
            }
            throw createException("Unexpected value in JSON");
        }
        return false;
    }

    @Override
    public JsonException createException(String message) {
        return new JsonDecodingException(exceptionMessage(message));
    }

    @Override
    public JsonException createException(String message, Exception e) {
        return new JsonDecodingException(exceptionMessage(message), e);
    }

    private String exceptionMessage(String message) {
        int start = Math.max(currentIndex - 10, 0);
        int length = Math.min(currentIndex + 10, bufferLength - start);
        int dataIndex = currentIndex - start;
        BufferData bufferData = BufferData.create(buffer, start, length);

        return message + "\n"
                + "Error at JSON index: " + currentIndex + "\n"
                + "Data index: " + dataIndex + "\n"
                + "Data: \n"
                + bufferData.debugDataHex(false);
    }

    @Override
    public void mark() {
        if (replayMarked) {
            throw new IllegalStateException("Parser has already been marked for replaying. "
                                                    + "Cant do it twice without consuming the mark with either "
                                                    + "clearMark or resetToMark methods.");
        }
        replayMarked = true;
        mark = currentIndex;
    }

    @Override
    public void clearMark() {
        replayMarked = false;
        mark = -1;
    }

    @Override
    public void resetToMark() {
        if (replayMarked) {
            replayMarked = false;
            finished = false;
            currentIndex = mark;
            bufferingJsonValue = false;
            jsonValueStart = 0;
        } else {
            throw new IllegalStateException("Parser tried to reset to the marked place, but no mark was found");
        }
    }

    @Override
    public void skip() {
        switch (currentByte()) {
        case '"':
            skipStringValue();
            break;
        case '{':
            skipObject();
            break;
        case '[':
            skipArray();
            break;
        case '-':
        case '0':
        case '1':
        case '2':
        case '3':
        case '4':
        case '5':
        case '6':
        case '7':
        case '8':
        case '9':
            skipNumberValue();
            break;
        case 't':
            skipLiteral(3, TRUE_WORD);
            break;
        case 'f':
            skipLiteral(4, FALSE_SUFFIX);
            break;
        case 'n':
            skipLiteral(3, NULL_WORD);
            break;
        default:
            throw createException("Invalid JSON value to skip", currentByte());
        }
    }

    @Override
    char processEscapedSequence() {
        if (!hasNext()) {
            throw createException("Error while processing an escaped string sequence. Incomplete JSON");
        }
        byte b = buffer[++currentIndex];
        if (expectsLowSurrogate() && b != 'u') {
            throw createException("Low surrogate must follow the high surrogate.", b);
        }
        switch (b) {
        case '\\':
        case '"':
        case '/':
            return (char) b;
        case 'b':
            return '\b';
        case 't':
            return '\t';
        case 'n':
            return '\n';
        case 'f':
            return '\f';
        case 'r':
            return '\r';
        case 'u':
            ensure(4); // Need 4 hex digits
            char tmp = (char) (
                    (Parsers.translateHex(buffer[++currentIndex], this) << 12)
                            + (Parsers.translateHex(buffer[++currentIndex], this) << 8)
                            + (Parsers.translateHex(buffer[++currentIndex], this) << 4)
                            + Parsers.translateHex(buffer[++currentIndex], this));
            // Handle JSON's UTF-16 surrogate pair encoding (\\uXXXX\\uYYYY for code points > U+FFFF)
            if (Character.isHighSurrogate(tmp)) {
                // High surrogate: must be followed by a low surrogate
                if (expectsLowSurrogate()) {
                    throw createException("A high surrogate must always be followed by a low surrogate");
                } else {
                    expectLowSurrogate(true); // Expect low surrogate next
                }
            } else if (Character.isLowSurrogate(tmp)) {
                // Low surrogate: must follow a high surrogate
                if (expectsLowSurrogate()) {
                    expectLowSurrogate(false); // Pair complete
                } else {
                    throw createException("A low surrogate must always follow a high surrogate");
                }
            } else if (expectsLowSurrogate()) {
                // Expected low surrogate but got neither high nor low
                throw createException("Low surrogate was expected to follow the high surrogate, "
                                              + "but found " + Parsers.toPrintableForm(tmp));
            }
            return tmp;
        default:
            throw createException("Invalid escaped value", b);
        }
    }

    /**
     * Decodes a UTF-8 encoded byte sequence into one or more UTF-16 characters (using surrogates for Unicode code points above
     * U+FFFF).
     * This method handles variable-length UTF-8 sequences (2, 3, or 4 bytes) as defined by RFC 3629.
     *
     * UTF-8 encoding uses variable byte sequences to represent Unicode code points:
     * - 2-byte sequences (110xxxxx 10yyyyyy): represent code points U+0080 to U+07FF
     * - 3-byte sequences (1110xxxx 10yyyyyy 10zzzzzz): represent code points U+0800 to U+FFFF
     * - 4-byte sequences (11110www 10xxxxxx 10yyyyyy 10zzzzzz): represent code points U+10000 to U+10FFFF
     *
     * For code points above U+FFFF, this method converts them to UTF-16 surrogate pairs since Java's char type
     * can only represent values up to U+FFFF. The conversion follows the standard UTF-16 encoding scheme:
     * - Subtract 0x10000 from the code point to get a 20-bit value
     * - High surrogate = (value >> 10) + 0xD800 (takes the upper 10 bits)
     * - Low surrogate = (value & 0x3FF) + 0xDC00 (takes the lower 10 bits)
     *
     * @param position the current position in the string buffer to write the decoded characters
     * @param currentByte the first byte of the UTF-8 sequence (must have high bit set, indicating multibyte sequence)
     * @return the new position in the string buffer after writing the decoded characters
     * @throws JsonException if the UTF-8 sequence is invalid, incomplete, or represents an out-of-range code point
     */
    int decodeUtf8(int position, byte currentByte) {
        int codePoint = readUtf8CodePoint(currentByte);
        if (codePoint >= 0x10000) {
            codePoint -= 0x10000;
            stringBuffer[position++] = (char) ((codePoint >> 10) + 0xD800);
            if (position == stringBufferLength) {
                increaseStringBuffer();
            }
            stringBuffer[position++] = (char) ((codePoint & 0x3FF) + 0xDC00);
        } else {
            stringBuffer[position++] = (char) codePoint;
        }
        return position;
    }

    void increaseStringBuffer() {
        increaseStringBuffer(stringBufferLength * 2);
    }

    @Override
    @SuppressWarnings("checkstyle:MethodLength") // unrolled on purpose for the hot ASCII-key path
    public int readStringAsHash() {
        if (buffer[currentIndex] != '"') {
            throw createException("Hash calculation is intended only for String values");
        }
        int index = currentIndex + 1;
        int fnv1aHash = FNV_OFFSET_BASIS;
        // JSON object keys are typically short ASCII names, so handle the first 16 bytes without loop overhead.
        if (index + 15 < bufferLength) {
            byte b = buffer[index];
            if (b == '"') {
                currentIndex = index;
                return fnv1aHash;
            }
            if (b == '\\' || b < 0) {
                return continueStringAsHash(index, fnv1aHash);
            }
            fnv1aHash = updateFnv1aHash(fnv1aHash, b & 0xFF);

            b = buffer[index + 1];
            if (b == '"') {
                currentIndex = index + 1;
                return fnv1aHash;
            }
            if (b == '\\' || b < 0) {
                return continueStringAsHash(index + 1, fnv1aHash);
            }
            fnv1aHash = updateFnv1aHash(fnv1aHash, b & 0xFF);

            b = buffer[index + 2];
            if (b == '"') {
                currentIndex = index + 2;
                return fnv1aHash;
            }
            if (b == '\\' || b < 0) {
                return continueStringAsHash(index + 2, fnv1aHash);
            }
            fnv1aHash = updateFnv1aHash(fnv1aHash, b & 0xFF);

            b = buffer[index + 3];
            if (b == '"') {
                currentIndex = index + 3;
                return fnv1aHash;
            }
            if (b == '\\' || b < 0) {
                return continueStringAsHash(index + 3, fnv1aHash);
            }
            fnv1aHash = updateFnv1aHash(fnv1aHash, b & 0xFF);

            b = buffer[index + 4];
            if (b == '"') {
                currentIndex = index + 4;
                return fnv1aHash;
            }
            if (b == '\\' || b < 0) {
                return continueStringAsHash(index + 4, fnv1aHash);
            }
            fnv1aHash = updateFnv1aHash(fnv1aHash, b & 0xFF);

            b = buffer[index + 5];
            if (b == '"') {
                currentIndex = index + 5;
                return fnv1aHash;
            }
            if (b == '\\' || b < 0) {
                return continueStringAsHash(index + 5, fnv1aHash);
            }
            fnv1aHash = updateFnv1aHash(fnv1aHash, b & 0xFF);

            b = buffer[index + 6];
            if (b == '"') {
                currentIndex = index + 6;
                return fnv1aHash;
            }
            if (b == '\\' || b < 0) {
                return continueStringAsHash(index + 6, fnv1aHash);
            }
            fnv1aHash = updateFnv1aHash(fnv1aHash, b & 0xFF);

            b = buffer[index + 7];
            if (b == '"') {
                currentIndex = index + 7;
                return fnv1aHash;
            }
            if (b == '\\' || b < 0) {
                return continueStringAsHash(index + 7, fnv1aHash);
            }
            fnv1aHash = updateFnv1aHash(fnv1aHash, b & 0xFF);

            b = buffer[index + 8];
            if (b == '"') {
                currentIndex = index + 8;
                return fnv1aHash;
            }
            if (b == '\\' || b < 0) {
                return continueStringAsHash(index + 8, fnv1aHash);
            }
            fnv1aHash = updateFnv1aHash(fnv1aHash, b & 0xFF);

            b = buffer[index + 9];
            if (b == '"') {
                currentIndex = index + 9;
                return fnv1aHash;
            }
            if (b == '\\' || b < 0) {
                return continueStringAsHash(index + 9, fnv1aHash);
            }
            fnv1aHash = updateFnv1aHash(fnv1aHash, b & 0xFF);

            b = buffer[index + 10];
            if (b == '"') {
                currentIndex = index + 10;
                return fnv1aHash;
            }
            if (b == '\\' || b < 0) {
                return continueStringAsHash(index + 10, fnv1aHash);
            }
            fnv1aHash = updateFnv1aHash(fnv1aHash, b & 0xFF);

            b = buffer[index + 11];
            if (b == '"') {
                currentIndex = index + 11;
                return fnv1aHash;
            }
            if (b == '\\' || b < 0) {
                return continueStringAsHash(index + 11, fnv1aHash);
            }
            fnv1aHash = updateFnv1aHash(fnv1aHash, b & 0xFF);

            b = buffer[index + 12];
            if (b == '"') {
                currentIndex = index + 12;
                return fnv1aHash;
            }
            if (b == '\\' || b < 0) {
                return continueStringAsHash(index + 12, fnv1aHash);
            }
            fnv1aHash = updateFnv1aHash(fnv1aHash, b & 0xFF);

            b = buffer[index + 13];
            if (b == '"') {
                currentIndex = index + 13;
                return fnv1aHash;
            }
            if (b == '\\' || b < 0) {
                return continueStringAsHash(index + 13, fnv1aHash);
            }
            fnv1aHash = updateFnv1aHash(fnv1aHash, b & 0xFF);

            b = buffer[index + 14];
            if (b == '"') {
                currentIndex = index + 14;
                return fnv1aHash;
            }
            if (b == '\\' || b < 0) {
                return continueStringAsHash(index + 14, fnv1aHash);
            }
            fnv1aHash = updateFnv1aHash(fnv1aHash, b & 0xFF);

            b = buffer[index + 15];
            if (b == '"') {
                currentIndex = index + 15;
                return fnv1aHash;
            }
            if (b == '\\' || b < 0) {
                return continueStringAsHash(index + 15, fnv1aHash);
            }
            fnv1aHash = updateFnv1aHash(fnv1aHash, b & 0xFF);
            index += 16;
        }
        return continueStringAsHash(index, fnv1aHash);
    }

    private int continueStringAsHash(int index, int fnv1aHash) {
        while (true) {
            while (index < bufferLength) {
                byte b = buffer[index];
                if (b == '"') {
                    currentIndex = index;
                    return fnv1aHash;
                }
                if (b == '\\') {
                    currentIndex = index;
                    return readEscapedStringAsHash(fnv1aHash);
                }
                if (b >= 0) {
                    fnv1aHash = updateFnv1aHash(fnv1aHash, b & 0xFF);
                    index++;
                } else {
                    currentIndex = index;
                    fnv1aHash = hashUtf8Bytes(fnv1aHash, b);
                    index = currentIndex + 1;
                }
            }
            if (finished) {
                throw createException("Unexpected end of string value. Probably incomplete JSON");
            }
            // The hash already covers everything before the last buffered byte, so refill from there
            // to avoid re-reading and re-hashing the previously scanned string chunk.
            currentIndex = bufferLength - 1;
            fetchData();
            index = currentIndex + 1;
        }
    }

    private int readEscapedStringAsHash(int fnv1aHash) {
        char highSurrogate = 0;
        while (true) {
            for (; currentIndex < bufferLength; currentIndex++) {
                byte b = buffer[currentIndex];
                if (b == '\\') {
                    char escaped = readEscapedCodeUnit();
                    if (Character.isHighSurrogate(escaped)) {
                        if (highSurrogate != 0) {
                            throw createException("A high surrogate must always be followed by a low surrogate");
                        }
                        highSurrogate = escaped;
                    } else if (Character.isLowSurrogate(escaped)) {
                        if (highSurrogate == 0) {
                            throw createException("A low surrogate must always follow a high surrogate");
                        }
                        fnv1aHash = hashUtf8CodePoint(fnv1aHash, Character.toCodePoint(highSurrogate, escaped));
                        highSurrogate = 0;
                    } else {
                        if (highSurrogate != 0) {
                            throw createException("Low surrogate was expected to follow the high surrogate, "
                                                          + "but found " + Parsers.toPrintableForm(escaped));
                        }
                        fnv1aHash = hashUtf8CodePoint(fnv1aHash, escaped);
                    }
                } else if (highSurrogate != 0) {
                    throw createException("Low surrogate must follow the high surrogate.", b);
                } else if (b == '"') {
                    return fnv1aHash;
                } else if (b >= 0) {
                    fnv1aHash = updateFnv1aHash(fnv1aHash, b & 0xFF);
                } else {
                    fnv1aHash = hashUtf8Bytes(fnv1aHash, b);
                }
            }
            if (finished) {
                throw createException("End of the string expected. Incomplete JSON");
            }
            int previousIndex = currentIndex;
            readMoreData();
            if (currentIndex < previousIndex) {
                currentIndex++;
            }
        }
    }

    private char readEscapedCodeUnit() {
        if (!hasNext()) {
            throw createException("Error while processing an escaped string sequence. Incomplete JSON");
        }
        byte b = buffer[++currentIndex];
        return switch (b) {
            case '\\', '"', '/' -> (char) b;
            case 'b' -> '\b';
            case 't' -> '\t';
            case 'n' -> '\n';
            case 'f' -> '\f';
            case 'r' -> '\r';
            case 'u' -> {
                ensure(4);
                yield (char) (
                        (Parsers.translateHex(buffer[++currentIndex], this) << 12)
                                + (Parsers.translateHex(buffer[++currentIndex], this) << 8)
                                + (Parsers.translateHex(buffer[++currentIndex], this) << 4)
                                + Parsers.translateHex(buffer[++currentIndex], this));
            }
            default -> throw createException("Invalid escaped value", b);
        };
    }

    private int hashUtf8Bytes(int fnv1aHash, byte currentByte) {
        fnv1aHash = updateFnv1aHash(fnv1aHash, currentByte & 0xFF);
        if ((currentByte & 0xE0) == 0xC0) {
            ensure(1);
            byte second = readNextByte();
            Parsers.decodeUtf8TwoByte(currentByte, second, this);
            fnv1aHash = updateFnv1aHash(fnv1aHash, second & 0xFF);
            return fnv1aHash;
        }
        if ((currentByte & 0xF0) == 0xE0) {
            ensure(2);
            byte second = buffer[++currentIndex];
            byte third = buffer[++currentIndex];
            Parsers.decodeUtf8ThreeByte(currentByte, second, third, this);
            fnv1aHash = updateFnv1aHash(fnv1aHash, second & 0xFF);
            fnv1aHash = updateFnv1aHash(fnv1aHash, third & 0xFF);
            return fnv1aHash;
        }
        if ((currentByte & 0xF8) == 0xF0) {
            ensure(3);
            byte b2 = buffer[++currentIndex];
            byte b3 = buffer[++currentIndex];
            byte b4 = buffer[++currentIndex];
            Parsers.decodeUtf8FourByte(currentByte, b2, b3, b4, this);
            fnv1aHash = updateFnv1aHash(fnv1aHash, b2 & 0xFF);
            fnv1aHash = updateFnv1aHash(fnv1aHash, b3 & 0xFF);
            fnv1aHash = updateFnv1aHash(fnv1aHash, b4 & 0xFF);
            return fnv1aHash;
        }
        throw createException("Invalid UTF-8 byte", currentByte);
    }

    private static int hashUtf8CodePoint(int fnv1aHash, int codePoint) {
        if (codePoint <= 0x7F) {
            return updateFnv1aHash(fnv1aHash, codePoint);
        }
        if (codePoint <= 0x7FF) {
            fnv1aHash = updateFnv1aHash(fnv1aHash, 0xC0 | (codePoint >> 6));
            return updateFnv1aHash(fnv1aHash, 0x80 | (codePoint & 0x3F));
        }
        if (codePoint <= 0xFFFF) {
            fnv1aHash = updateFnv1aHash(fnv1aHash, 0xE0 | (codePoint >> 12));
            fnv1aHash = updateFnv1aHash(fnv1aHash, 0x80 | ((codePoint >> 6) & 0x3F));
            return updateFnv1aHash(fnv1aHash, 0x80 | (codePoint & 0x3F));
        }
        fnv1aHash = updateFnv1aHash(fnv1aHash, 0xF0 | (codePoint >> 18));
        fnv1aHash = updateFnv1aHash(fnv1aHash, 0x80 | ((codePoint >> 12) & 0x3F));
        fnv1aHash = updateFnv1aHash(fnv1aHash, 0x80 | ((codePoint >> 6) & 0x3F));
        return updateFnv1aHash(fnv1aHash, 0x80 | (codePoint & 0x3F));
    }

    private static int updateFnv1aHash(int fnv1aHash, int unsignedByte) {
        fnv1aHash ^= unsignedByte;
        fnv1aHash *= FNV_PRIME;
        return fnv1aHash;
    }

    @Override
    public JsonNumber readJsonNumber() {
        bufferingJsonValue = true;
        jsonValueStart = currentIndex;
        boolean hasExponent = skipJsonNumber();
        int length = currentIndex - jsonValueStart;
        if (currentIndex < bufferLength) {
            length++;
        }
        byte[] numberBytes = new byte[length];
        System.arraycopy(buffer, jsonValueStart, numberBytes, 0, length);
        bufferingJsonValue = false;
        return JsonNumber.create(numberBytes, 0, length, this, hasExponent);
    }

    void skipNumber() {
        byte b;
        int index;
        while (true) {
            for (index = this.currentIndex; index < this.bufferLength; index++) {
                b = this.buffer[index];
                //we do not need to validate whether this is a valid number since we are not processing it.
                //simply skip until you find any non-numeric bound character
                if (!VALID_NUMBER_PARTS[b]) {
                    this.currentIndex = index - 1;
                    return;
                }
            }
            if (!finished) {
                currentIndex = index;
                readMoreData();
            } else {
                this.currentIndex = index - 1;
                break;
            }
        }
    }

    @Override
    public JsonString readJsonString() {
        if (currentByte() != '"') {
            throw createException("Reading JsonString values is allowed only for a string JSON values", currentByte());
        }
        bufferingJsonValue = true;
        jsonValueStart = currentIndex + 1;
        skipString();
        int length = currentIndex - jsonValueStart;
        byte[] stringBytes = new byte[length];
        System.arraycopy(buffer, jsonValueStart, stringBytes, 0, length);
        bufferingJsonValue = false;
        return JsonString.create(stringBytes, 0, length);
    }

    private void skipString() {
        boolean isEscaped = false;
        byte b;
        ensure(1);
        currentIndex++;
        while (true) {
            int index;
            for (index = this.currentIndex; index < this.bufferLength; index++) {
                b = this.buffer[index];
                if (b == '\\') {
                    isEscaped = !isEscaped;
                } else if (b == '"' && !isEscaped) {
                    this.currentIndex = index;
                    return;
                } else {
                    isEscaped = false;
                }
            }
            currentIndex = index;
            if (finished) {
                throw createException("Unexpected end of string. Incomplete JSON or incorrect use of the skip method");
            }
            int previousIndex = currentIndex;
            readMoreData();
            if (currentIndex < previousIndex) {
                currentIndex++;
            }
        }
    }

    @Override
    @SuppressWarnings("checkstyle:MethodLength")
    public double readDouble() {
        if (currentByte() == '"') {
            return readQuotedSpecialDouble();
        }

        bufferingJsonValue = true;
        jsonValueStart = currentIndex;

        // Check for sign
        boolean negative = false;
        byte b = buffer[currentIndex];
        if (b == '-') {
            negative = true;
            currentIndex++;
        }
        if (currentIndex >= bufferLength) {
            fetchDoubleData();
            if (currentIndex >= bufferLength) {
                throw createException("Empty number");
            }
        }
        // Check for special values (NaN, Infinity)
        b = buffer[currentIndex];
        if (b == 'N') {
            if (expectedNext('a') && expectedNext('N')) {
                bufferingJsonValue = false;
                return Double.NaN;
            }
            throw createException("Invalid double number");
        } else if (b == 'I' || b == 'i') {
            if (expectedNext('n')
                    && expectedNext('f')
                    && expectedNext('i')
                    && expectedNext('n')
                    && expectedNext('i')
                    && expectedNext('t')
                    && expectedNext('y')) {
                bufferingJsonValue = false;
                return negative ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
            }
            throw createException("Invalid double number");
        } else if (b < '0' || b > '9') {
            throw createException("Invalid double number");
        }

        // Parse mantissa
        long mantissa = 0;
        int digitsBeforeDecimal = 0;
        int significantDigits = 0;
        int leadingZerosAfterDecimal = 0;
        boolean hasDecimal = false;
        boolean foundNonZero = false;
        boolean delegateToJava = false;
        boolean hasFractionDigits = false;

        // Parse all digits
        while (currentIndex < bufferLength) {
            b = buffer[currentIndex];
            int digit = WHOLE_NUMBER_PARTS[b & 0xFF];
            if (digit > -1) {
                if (hasDecimal) {
                    hasFractionDigits = true;
                    // After decimal point
                    if (!foundNonZero && digit == 0) {
                        leadingZerosAfterDecimal++;
                    } else {
                        foundNonZero = true;
                        if (significantDigits < 17) {
                            mantissa = mantissa * 10 + digit;
                            significantDigits++;
                        } else {
                            delegateToJava = true;
                            break;
                        }
                    }
                } else {
                    // Before decimal point
                    if (digit != 0 || foundNonZero) {
                        foundNonZero = true;
                        digitsBeforeDecimal++;
                        if (significantDigits < 17) {
                            mantissa = mantissa * 10 + digit;
                            significantDigits++;
                        } else {
                            delegateToJava = true;
                            break;
                        }
                    }
                }
                currentIndex++;
                if (currentIndex == bufferLength) {
                    fetchDoubleData();
                }
            } else if (b == '.') {
                if (hasDecimal) {
                    throw createException("Multiple decimal separators detected");
                }
                hasDecimal = true;
                currentIndex++;
                if (currentIndex == bufferLength) {
                    fetchDoubleData();
                }
            } else {
                currentIndex--;
                break;
            }
        }
        if (delegateToJava) {
            skipNumber();
            bufferingJsonValue = false;
            return Double.parseDouble(new String(buffer,
                                                jsonValueStart,
                                                currentIndex - jsonValueStart + 1,
                                                StandardCharsets.UTF_8));
        } else if (hasDecimal && !hasFractionDigits) {
            throw createException("Parsed Number is not having any fraction digits after the separator");
        }

        // Calculate the base decimal exponent
        int decimalExponent = 0;
        boolean exponentTooLarge = false;
        if (digitsBeforeDecimal > 0) {
            // 123.456 -> mantissa=123456, digitsBeforeDecimal=3, significantDigits=6 -> Base exponent -3
            decimalExponent = digitsBeforeDecimal - significantDigits;
        } else if (hasDecimal && foundNonZero) {
            // 0.00123 -> mantissa=123, leadingZerosAfterDecimal=2, significantDigits=3 -> Base exponent -5
            decimalExponent = -(leadingZerosAfterDecimal + significantDigits);
        }

        if (currentIndex + 1 < bufferLength) {
            // Parse explicit exponent
            int explicitExp = 0;
            b = buffer[++currentIndex];
            if (b == 'e' || b == 'E') {
                boolean expNegative = false;
                if (hasNext()) {
                    b = buffer[++currentIndex];
                    if (b == '-') {
                        expNegative = true;
                        currentIndex++;
                    } else if (b == '+') {
                        currentIndex++;
                    }
                } else {
                    throw createException("Missing exponent value");
                }
                if (currentIndex == bufferLength) {
                    fetchDoubleData();
                }

                int digit = -1;
                boolean foundExponentValue = false;
                while ((currentIndex < bufferLength) && (digit = WHOLE_NUMBER_PARTS[buffer[currentIndex] & 0xFF]) > -1) {
                    if (!exponentTooLarge) {
                        explicitExp = explicitExp * 10 + digit;
                        exponentTooLarge = explicitExp > 1000;
                    }
                    currentIndex++;
                    if (currentIndex == bufferLength && !finished) {
                        fetchDoubleData();
                    }
                    foundExponentValue = true;
                }
                if (!foundExponentValue) {
                    throw createException("Exponent did not have a value specified");
                }
                if (digit < 0) {
                    b = buffer[currentIndex];
                    if (b == 'e' || b == 'E' || b == '.') {
                        throw createException("Duplicit exponent or decimal point detected");
                    }
                }
                currentIndex--;
                decimalExponent += expNegative ? -explicitExp : explicitExp;
            } else {
                //Other character than "e" detected
                currentIndex--;
            }
        } else {
            //Probably a single value detected
            currentIndex--;
        }

        // Handle zero
        if (mantissa == 0) {
            bufferingJsonValue = false;
            return negative ? -0.0 : 0.0;
        }

        if (exponentTooLarge
                || decimalExponent >= POW10_DOUBLE_CACHE_SIZE
                || decimalExponent <= -POW10_DOUBLE_CACHE_SIZE) {
            skipNumber();
            bufferingJsonValue = false;
            // Delegate to Java for exact result
            try {
                return Double.parseDouble(new String(buffer,
                                                     jsonValueStart,
                                                     currentIndex - jsonValueStart + 1,
                                                     StandardCharsets.UTF_8));
            } catch (NumberFormatException ex) {
                throw createException("Invalid number", ex);
            }
        }

        // FAST PATH: Handle common cases ourselves
        double result = mantissa;

        // Apply exponent using lookup table
        if (decimalExponent > 0) {
            result *= POW10_DOUBLE_CACHE[decimalExponent];
        } else if (decimalExponent < 0) {
            result /= POW10_DOUBLE_CACHE[-decimalExponent];
        }

        bufferingJsonValue = false;
        return negative ? -result : result;
    }

    private double readQuotedSpecialDouble() {
        ensure(4);
        int valueIndex = currentIndex + 1;
        byte b = buffer[valueIndex];
        if (b == 'N') {
            if (buffer[valueIndex + 1] == 'a'
                    && buffer[valueIndex + 2] == 'N'
                    && buffer[valueIndex + 3] == '"') {
                currentIndex = valueIndex + 3;
                return Double.NaN;
            }
            throw createException("Invalid double number");
        }
        if (b == '-') {
            ensure(10);
            if (matchesInfinity(valueIndex + 1) && buffer[valueIndex + 9] == '"') {
                currentIndex = valueIndex + 9;
                return Double.NEGATIVE_INFINITY;
            }
            throw createException("Invalid double number");
        }
        ensure(9);
        if (matchesInfinity(valueIndex) && buffer[valueIndex + 8] == '"') {
            currentIndex = valueIndex + 8;
            return Double.POSITIVE_INFINITY;
        }
        throw createException("Invalid double number");
    }

    private boolean matchesInfinity(int index) {
        byte b = buffer[index];
        return (b == 'I' || b == 'i')
                && buffer[index + 1] == 'n'
                && buffer[index + 2] == 'f'
                && buffer[index + 3] == 'i'
                && buffer[index + 4] == 'n'
                && buffer[index + 5] == 'i'
                && buffer[index + 6] == 't'
                && buffer[index + 7] == 'y';
    }

    @Override
    public BigInteger readBigInteger() {
        boolean inString = false;
        int start = currentIndex;
        if (buffer[start] == '"') {
            ensure(1);
            start = ++currentIndex;
            inString = true;
        }
        bufferingJsonValue = true;
        jsonValueStart = start;
        skipNumber();
        int length = currentIndex - jsonValueStart;
        if (currentIndex < bufferLength) {
            length++;
        }
        try {
            BigInteger bigInteger = new BigInteger(new String(buffer, jsonValueStart, length, StandardCharsets.US_ASCII));
            bufferingJsonValue = false;
            if (inString) {
                ensure(1);
                if (buffer[++currentIndex] != '"') {
                    throw createException("Expected the end of the string", buffer[currentIndex]);
                }
            }
            return bigInteger;
        } catch (NumberFormatException ex) {
            throw createException("Invalid number", ex);
        }
    }

    @Override
    public BigDecimal readBigDecimal() {
        boolean inString = false;
        if (buffer[currentIndex] == '"') {
            ensure(1);
            currentIndex++;
            inString = true;
        }
        char[] chars = readNumberAsCharArray();
        char first = chars[0];
        char last = chars[chars.length - 1];
        if (first == '.') {
            throw createException("Invalid number: leading decimal point");
        } else if (last == '.') {
            throw createException("Invalid number: trailing decimal point");
        } else if (first == '+') {
            throw createException("Invalid number: leading plus sign");
        } else if (first == '-' && chars.length > 1) {
            char second = chars[1];
            if (second == '.') {
                throw createException("Invalid number: leading minus sign followed by decimal point");
            }
        }
        try {
            BigDecimal bigDecimal = new BigDecimal(chars);
            if (inString) {
                ensure(1);
                if (buffer[++currentIndex] != '"') {
                    throw createException("Expected the end of the string", buffer[currentIndex]);
                }
            }
            return bigDecimal;
        } catch (NumberFormatException ex) {
            throw createException("Invalid number", ex);
        }
    }

    @Override
    public byte[] readBinary() {
        if (currentByte() != '\"') {
            throw createException("Binary data should be in a Base64 format and enclosed with double quotes", currentByte());
        }
        bufferingJsonValue = true;
        jsonValueStart = currentIndex + 1;
        skipString();
        bufferingJsonValue = false;
        int length = currentIndex - jsonValueStart;
        byte[] bytes = new byte[length];
        System.arraycopy(buffer, jsonValueStart, bytes, 0, length);
        try {
            return Base64.getDecoder().decode(bytes);
        } catch (IllegalArgumentException e) {
            throw createException("Invalid Base64 value", e);
        }
    }

    @Override
    public String readString() {
        if (checkNull()) {
            return null;
        } else if (currentByte() != '"') {
            throw createException("Expected start of string", currentByte());
        }
        expectLowSurrogate(false);
        int index = ++currentIndex;
        int readableBytes = bufferLength - currentIndex;
        int firstRun = Math.min(stringBufferLength, readableBytes);
        byte b;
        int stringBuffIndex = 0;
        for (; stringBuffIndex < firstRun; stringBuffIndex++) {
            b = this.buffer[index++];
            if (b == '"') {
                currentIndex = --index;
                return new String(stringBuffer, 0, stringBuffIndex);
            } else if ((b ^ '\\') < 1) { //Either \ or UTF-8 byte detected
                //Either escaped sequence or multibyte detected
                currentIndex = --index;
                break;
            } else if (b >= 0 && b < 0x20) {
                currentIndex = index - 1;
                throw createException("Unescaped control character not allowed in string", b);
            }
            stringBuffer[stringBuffIndex] = (char) b;
        }

        if (stringBuffIndex == firstRun) {
            currentIndex = index;
        }

        if (stringBuffIndex == stringBufferLength) {
            increaseStringBuffer();
        }

        if (currentIndex == this.bufferLength) {
            if (finished) {
                throw createException("End of the string expected. Incomplete JSON");
            }
            int previousIndex = currentIndex;
            readMoreData();
            if (currentIndex < previousIndex) {
                currentIndex++;
            }
        }

        while (true) {
            for (; currentIndex < bufferLength; currentIndex++) {
                b = buffer[currentIndex];
                if (b == '\\') {
                    stringBuffer[stringBuffIndex++] = processEscapedSequence();
                } else if (expectsLowSurrogate()) {
                    throw createException("Low surrogate must follow the high surrogate.", b);
                } else if (b == '"') {
                    return new String(stringBuffer, 0, stringBuffIndex);
                } else if (b >= 0) {
                    if (b < 0x20) {
                        throw createException("Unescaped control character not allowed in string", b);
                    }
                    stringBuffer[stringBuffIndex++] = (char) b;
                } else {
                    // Decode UTF-8 multibyte sequence starting with this byte
                    stringBuffIndex = decodeUtf8(stringBuffIndex, b);
                }
                if (stringBuffIndex == stringBufferLength) {
                    increaseStringBuffer();
                }
            }
            if (finished) {
                throw createException("End of the string expected. Incomplete JSON");
            }
            int previousIndex = currentIndex;
            readMoreData();
            if (currentIndex < previousIndex) {
                currentIndex++;
            }
        }
    }

    @Override
    public byte nextToken() {
        int index = currentIndex + 1;
        while (true) {
            for (; index < bufferLength; index++) {
                byte b = buffer[index];
                if (!WHITESPACE_CHARS[b & 0xFF]) {
                    currentIndex = index;
                    return b;
                }
            }
            if (finished) {
                throw createException("Incomplete JSON data");
            }
            currentIndex = bufferLength - 1;
            readMoreData();
            index = currentIndex + 1;
        }
    }

    private boolean skipJsonNumber() {
        boolean hasExponent = false;
        int index;
        while (true) {
            for (index = currentIndex; index < bufferLength; index++) {
                byte b = buffer[index];
                if (!VALID_NUMBER_PARTS[b]) {
                    currentIndex = index - 1;
                    return hasExponent;
                }
                // Only exponent markers among valid number parts sort above '9'.
                if (b > '9') {
                    hasExponent = true;
                }
            }
            if (!finished) {
                currentIndex = index;
                readMoreData();
            } else {
                currentIndex = index - 1;
                return hasExponent;
            }
        }
    }

    private char[] readNumberAsCharArray() {
        int readableBytes = bufferLength - currentIndex;
        int firstRun = Math.min(stringBufferLength, readableBytes);
        stringBuffer[0] = (char) currentByte();
        int stringBuffIndex = 1;
        byte b;
        for (; stringBuffIndex < firstRun; stringBuffIndex++) {
            b = this.buffer[++currentIndex];
            if (!VALID_NUMBER_PARTS[b]) {
                currentIndex--;
                char[] chars = new char[stringBuffIndex];
                System.arraycopy(stringBuffer, 0, chars, 0, stringBuffIndex);
                return chars;
            }
            stringBuffer[stringBuffIndex] = (char) b;
        }
        if (stringBuffIndex == stringBufferLength) {
            increaseStringBuffer();
        }

        while (hasNext()) {
            b = readNextByte();
            if (!VALID_NUMBER_PARTS[b]) {
                currentIndex--;
                char[] chars = new char[stringBuffIndex];
                System.arraycopy(stringBuffer, 0, chars, 0, stringBuffIndex);
                return chars;
            }
            stringBuffer[stringBuffIndex++] = (char) b;
            if (stringBuffIndex == stringBufferLength) {
                increaseStringBuffer();
            }
        }
        char[] chars = new char[stringBuffIndex];
        System.arraycopy(stringBuffer, 0, chars, 0, stringBuffIndex);
        return chars;
    }

    private void increaseStringBuffer(int size) {
        stringBufferLength = size;
        char[] newBuf = new char[stringBufferLength];
        System.arraycopy(stringBuffer, 0, newBuf, 0, stringBuffer.length);
        stringBuffer = newBuf;
    }

    /**
     * Decodes a UTF-8 encoded byte sequence into a single char, rejecting code points that require UTF-16 surrogates.
     * This method handles the same UTF-8 sequences as decodeUtf8(), but is designed for contexts where only single chars
     * are acceptable (e.g., readChar() method). If a 4-byte UTF-8 sequence would produce a code point above U+FFFF
     * that requires surrogate pairs, it throws an exception instead of converting.
     *
     * The decoding process follows the same UTF-8 rules as decodeUtf8(), extracting payload bits from continuation bytes
     * (which always start with 10xxxxxx) and assembling them with the leading byte. However, unlike decodeUtf8(),
     * this method ensures the final code point can be represented as a single Java char (U+0000 to U+FFFF).
     *
     * @param currentByte the first byte of the UTF-8 sequence (must have high bit set, indicating multibyte sequence)
     * @return the decoded char value if the code point fits in a single char
     * @throws JsonException if the UTF-8 sequence is invalid, incomplete, or represents a code point that would require
     * surrogates
     */
    private char decodeUtf8ToChar(byte currentByte) {
        int codePoint = readUtf8CodePoint(currentByte);
        if (codePoint >= 0x10000) {
            throw createException("UTF-16 high and low surrogates cannot be represented as a single char");
        }
        return (char) codePoint;
    }

    private byte parseByte(boolean negative) {
        int digit1 = WHOLE_NUMBER_PARTS[currentByte() & 0xFF];
        if (digit1 < 0) {
            throw createException("Expected number", currentByte());
        }
        if (currentIndex + 4 < bufferLength) {
            int digit2 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
            if (digit2 < 0) {
                skipRemaining(digit2);
                return (byte) digit1;
            }
            int digit3 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
            int possibleResult = digit1 * 10 + digit2;
            if (digit3 < 0) {
                skipRemaining(digit3);
                return (byte) possibleResult;
            }
            int digit4 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
            if (digit4 < 0) {
                skipRemaining(digit4);
                if (negative) {
                    if (-possibleResult > -BYTE_SIZE_BORDER || (-possibleResult == -BYTE_SIZE_BORDER && digit3 <= 8)) {
                        return (byte) (possibleResult * 10 + digit3);
                    }
                } else if (possibleResult < BYTE_SIZE_BORDER || (possibleResult == BYTE_SIZE_BORDER && digit3 <= 7)) {
                    return (byte) (possibleResult * 10 + digit3);
                }
            }
            throw createException("The number is too big for a byte value");
        }
        boolean hasNext = hasNext();
        int digit2 = hasNext ? WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF] : -1;
        if (digit2 < 0) {
            if (hasNext) {
                skipRemaining(digit2);
            }
            return (byte) digit1;
        }
        hasNext = hasNext();
        int digit3 = hasNext ? WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF] : -1;
        int possibleResult = digit1 * 10 + digit2;
        if (digit3 < 0) {
            if (hasNext) {
                skipRemaining(digit3);
            }
            return (byte) possibleResult;
        }
        hasNext = hasNext();
        int digit4 = hasNext ? WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF] : -1;
        if (digit4 < 0) {
            if (hasNext) {
                skipRemaining(digit4);
            }
            if (negative) {
                if (-possibleResult > -BYTE_SIZE_BORDER || (-possibleResult == -BYTE_SIZE_BORDER && digit3 <= 8)) {
                    return (byte) (possibleResult * 10 + digit3);
                }
            } else if (possibleResult < BYTE_SIZE_BORDER || (possibleResult == BYTE_SIZE_BORDER && digit3 <= 7)) {
                return (byte) (possibleResult * 10 + digit3);
            }
        }
        throw createException("The number is too big for a byte value");
    }

    private short parseShort(boolean negative) {
        int digit1 = WHOLE_NUMBER_PARTS[currentByte() & 0xFF];
        if (digit1 < 0) {
            throw createException("Expected number", currentByte());
        }
        if (currentIndex + 6 < bufferLength) {
            int digit2 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
            if (digit2 < 0) {
                skipRemaining(digit2);
                return (short) digit1;
            }
            int digit3 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
            if (digit3 < 0) {
                skipRemaining(digit3);
                return (short) (digit1 * 10 + digit2);
            }
            int digit4 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
            if (digit4 < 0) {
                skipRemaining(digit4);
                return (short) (digit1 * 100 + digit2 * 10 + digit3);
            }
            int digit5 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
            short possibleResult = (short) (digit1 * 1000 + digit2 * 100 + digit3 * 10 + digit4);
            if (digit5 < 0) {
                skipRemaining(digit5);
                return possibleResult;
            }
            int digit6 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
            if (digit6 < 0) {
                skipRemaining(digit6);
                if (negative) {
                    if (-possibleResult > -SHORT_SIZE_BORDER || (-possibleResult == -SHORT_SIZE_BORDER && digit5 <= 8)) {
                        return (short) (possibleResult * 10 + digit5);
                    }
                } else if (possibleResult < SHORT_SIZE_BORDER || (possibleResult == SHORT_SIZE_BORDER && digit5 <= 7)) {
                    return (short) (possibleResult * 10 + digit5);
                }
            }
            throw createException("The number is too big for a short value");
        }
        boolean hasNext = hasNext();
        int digit2 = hasNext ? WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF] : -1;
        if (digit2 < 0) {
            if (hasNext) {
                skipRemaining(digit2);
            }
            return (short) digit1;
        }
        hasNext = hasNext();
        int digit3 = hasNext ? WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF] : -1;
        if (digit3 < 0) {
            if (hasNext) {
                skipRemaining(digit3);
            }
            return (short) (digit1 * 10 + digit2);
        }
        hasNext = hasNext();
        int digit4 = hasNext ? WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF] : -1;
        if (digit4 < 0) {
            if (hasNext) {
                skipRemaining(digit4);
            }
            return (short) (digit1 * 100 + digit2 * 10 + digit3);
        }
        hasNext = hasNext();
        int digit5 = hasNext ? WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF] : -1;
        short possibleResult = (short) (digit1 * 1000 + digit2 * 100 + digit3 * 10 + digit4);
        if (digit5 < 0) {
            if (hasNext) {
                skipRemaining(digit5);
            }
            return possibleResult;
        }
        hasNext = hasNext();
        int digit6 = hasNext ? WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF] : -1;
        if (digit6 < 0) {
            if (hasNext) {
                skipRemaining(digit6);
            }
            if (negative) {
                if (-possibleResult > -SHORT_SIZE_BORDER || (-possibleResult == -SHORT_SIZE_BORDER && digit5 <= 8)) {
                    return (short) (possibleResult * 10 + digit5);
                }
            } else if (possibleResult < SHORT_SIZE_BORDER || (possibleResult == SHORT_SIZE_BORDER && digit5 <= 7)) {
                return (short) (possibleResult * 10 + digit5);
            }
        }
        throw createException("The number is too big for a short value");
    }

    private int parseInt(boolean negative) {
        if (currentIndex + 11 < bufferLength) {
            return parseIntFast(negative);
        }
        int digit1 = WHOLE_NUMBER_PARTS[currentByte()];
        if (digit1 < 0) {
            throw createException("Expected number", currentByte());
        }
        boolean hasNext = hasNext();
        int digit2 = hasNext ? WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF] : -1;
        if (digit2 < 0) {
            if (hasNext) {
                skipRemaining(digit2);
            }
            return digit1;
        }
        hasNext = hasNext();
        int digit3 = hasNext ? WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF] : -1;
        if (digit3 < 0) {
            if (hasNext) {
                skipRemaining(digit3);
            }
            return digit1 * 10 + digit2;
        }
        hasNext = hasNext();
        int digit4 = hasNext ? WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF] : -1;
        if (digit4 < 0) {
            if (hasNext) {
                skipRemaining(digit4);
            }
            return digit1 * 100
                    + digit2 * 10
                    + digit3;
        }
        hasNext = hasNext();
        int digit5 = hasNext ? WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF] : -1;
        if (digit5 < 0) {
            if (hasNext) {
                skipRemaining(digit5);
            }
            return digit1 * 1000
                    + digit2 * 100
                    + digit3 * 10
                    + digit4;
        }
        hasNext = hasNext();
        int digit6 = hasNext ? WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF] : -1;
        if (digit6 < 0) {
            if (hasNext) {
                skipRemaining(digit6);
            }
            return digit1 * 10000
                    + digit2 * 1000
                    + digit3 * 100
                    + digit4 * 10
                    + digit5;
        }
        hasNext = hasNext();
        int digit7 = hasNext ? WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF] : -1;
        if (digit7 < 0) {
            if (hasNext) {
                skipRemaining(digit7);
            }
            return digit1 * 100000
                    + digit2 * 10000
                    + digit3 * 1000
                    + digit4 * 100
                    + digit5 * 10
                    + digit6;
        }
        hasNext = hasNext();
        int digit8 = hasNext ? WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF] : -1;
        if (digit8 < 0) {
            if (hasNext) {
                skipRemaining(digit8);
            }
            return digit1 * 1000000
                    + digit2 * 100000
                    + digit3 * 10000
                    + digit4 * 1000
                    + digit5 * 100
                    + digit6 * 10
                    + digit7;
        }
        hasNext = hasNext();
        int digit9 = hasNext ? WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF] : -1;
        if (digit9 < 0) {
            if (hasNext) {
                skipRemaining(digit9);
            }
            return digit1 * 10000000
                    + digit2 * 1000000
                    + digit3 * 100000
                    + digit4 * 10000
                    + digit5 * 1000
                    + digit6 * 100
                    + digit7 * 10
                    + digit8;
        }
        hasNext = hasNext();
        int digit10 = hasNext ? WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF] : -1;
        int possibleResult = digit1 * 100000000
                + digit2 * 10000000
                + digit3 * 1000000
                + digit4 * 100000
                + digit5 * 10000
                + digit6 * 1000
                + digit7 * 100
                + digit8 * 10
                + digit9;
        if (digit10 < 0) {
            if (hasNext) {
                skipRemaining(digit10);
            }
            return possibleResult;
        }
        hasNext = hasNext();
        int digit11 = hasNext ? WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF] : -1;
        if (digit11 < 0) {
            if (hasNext) {
                skipRemaining(digit11);
            }
            // Check for overflow before adding the last digit
            // INT_SIZE_BORDER = Integer.MAX_VALUE / 10 = 214748364
            // For positive: possibleResult < 214748364 or (== and digit10 <= 7) since 2147483647 is max
            // For negative: -possibleResult > -214748364 or (== and digit10 <= 8) since -2147483648 is min
            if (negative) {
                if (-possibleResult > -INT_SIZE_BORDER || (-possibleResult == -INT_SIZE_BORDER && digit10 <= 8)) {
                    return possibleResult * 10 + digit10;
                }
            } else if (possibleResult < INT_SIZE_BORDER || (possibleResult == INT_SIZE_BORDER && digit10 <= 7)) {
                return possibleResult * 10 + digit10;
            }
        }
        throw createException("The number is too big for an int value");
    }

    private int parseIntFast(boolean negative) {
        int digit1 = WHOLE_NUMBER_PARTS[currentByte() & 0xFF];
        if (digit1 < 0) {
            throw createException("Expected number", currentByte());
        }
        int digit2 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit2 < 0) {
            skipRemaining(digit2);
            return digit1;
        }
        int digit3 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit3 < 0) {
            skipRemaining(digit3);
            return digit1 * 10 + digit2;
        }
        int digit4 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit4 < 0) {
            skipRemaining(digit4);
            return digit1 * 100
                    + digit2 * 10
                    + digit3;
        }
        int digit5 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit5 < 0) {
            skipRemaining(digit5);
            return digit1 * 1000
                    + digit2 * 100
                    + digit3 * 10
                    + digit4;
        }
        int digit6 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit6 < 0) {
            skipRemaining(digit6);
            return digit1 * 10000
                    + digit2 * 1000
                    + digit3 * 100
                    + digit4 * 10
                    + digit5;
        }
        int digit7 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit7 < 0) {
            skipRemaining(digit7);
            return digit1 * 100000
                    + digit2 * 10000
                    + digit3 * 1000
                    + digit4 * 100
                    + digit5 * 10
                    + digit6;
        }
        int digit8 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit8 < 0) {
            skipRemaining(digit8);
            return digit1 * 1000000
                    + digit2 * 100000
                    + digit3 * 10000
                    + digit4 * 1000
                    + digit5 * 100
                    + digit6 * 10
                    + digit7;
        }
        int digit9 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit9 < 0) {
            skipRemaining(digit9);
            return digit1 * 10000000
                    + digit2 * 1000000
                    + digit3 * 100000
                    + digit4 * 10000
                    + digit5 * 1000
                    + digit6 * 100
                    + digit7 * 10
                    + digit8;
        }
        int digit10 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        int possibleResult = digit1 * 100000000
                + digit2 * 10000000
                + digit3 * 1000000
                + digit4 * 100000
                + digit5 * 10000
                + digit6 * 1000
                + digit7 * 100
                + digit8 * 10
                + digit9;
        if (digit10 < 0) {
            skipRemaining(digit10);
            return possibleResult;
        }
        int digit11 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit11 < 0) {
            skipRemaining(digit11);
            if (negative) {
                if (-possibleResult > -INT_SIZE_BORDER || (-possibleResult == -INT_SIZE_BORDER && digit10 <= 8)) {
                    return possibleResult * 10 + digit10;
                }
            } else if (possibleResult < INT_SIZE_BORDER || (possibleResult == INT_SIZE_BORDER && digit10 <= 7)) {
                return possibleResult * 10 + digit10;
            }
        }
        throw createException("The number is too big for an int value");
    }

    @SuppressWarnings("checkstyle:MethodLength")
    private long parseLong(boolean negative) {
        if (currentIndex + 19 < bufferLength) {
            return parseLongFast(negative);
        }
        boolean hasNext = hasNext();
        int digit1 = WHOLE_NUMBER_PARTS[currentByte()];
        if (digit1 < 0) {
            throw createException("Expected number", currentByte());
        }
        int digit2 = hasNext ? WHOLE_NUMBER_PARTS[readNextByte() & 0xFF] : -1;
        if (digit2 < 0) {
            if (hasNext) {
                skipRemaining(digit2);
            }
            return digit1;
        }
        hasNext = hasNext();
        int digit3 = hasNext ? WHOLE_NUMBER_PARTS[readNextByte() & 0xFF] : -1;
        if (digit3 < 0) {
            if (hasNext) {
                skipRemaining(digit3);
            }
            return digit1 * 10L + digit2;
        }
        hasNext = hasNext();
        int digit4 = hasNext ? WHOLE_NUMBER_PARTS[readNextByte() & 0xFF] : -1;
        if (digit4 < 0) {
            if (hasNext) {
                skipRemaining(digit4);
            }
            return digit1 * 100L + digit2 * 10L + digit3;
        }
        hasNext = hasNext();
        int digit5 = hasNext ? WHOLE_NUMBER_PARTS[readNextByte() & 0xFF] : -1;
        if (digit5 < 0) {
            if (hasNext) {
                skipRemaining(digit5);
            }
            return digit1 * 1000L + digit2 * 100L + digit3 * 10L + digit4;
        }
        hasNext = hasNext();
        int digit6 = hasNext ? WHOLE_NUMBER_PARTS[readNextByte() & 0xFF] : -1;
        if (digit6 < 0) {
            if (hasNext) {
                skipRemaining(digit6);
            }
            return digit1 * 10000L + digit2 * 1000L + digit3 * 100L + digit4 * 10L + digit5;
        }
        hasNext = hasNext();
        int digit7 = hasNext ? WHOLE_NUMBER_PARTS[readNextByte() & 0xFF] : -1;
        if (digit7 < 0) {
            if (hasNext) {
                skipRemaining(digit7);
            }
            return digit1 * 100000L + digit2 * 10000L + digit3 * 1000L + digit4 * 100L + digit5 * 10L + digit6;
        }
        hasNext = hasNext();
        int digit8 = hasNext ? WHOLE_NUMBER_PARTS[readNextByte() & 0xFF] : -1;
        if (digit8 < 0) {
            if (hasNext) {
                skipRemaining(digit8);
            }
            return digit1 * 1000000L + digit2 * 100000L + digit3 * 10000L + digit4 * 1000L + digit5 * 100L + digit6 * 10L + digit7;
        }
        hasNext = hasNext();
        int digit9 = hasNext ? WHOLE_NUMBER_PARTS[readNextByte() & 0xFF] : -1;
        if (digit9 < 0) {
            if (hasNext) {
                skipRemaining(digit9);
            }
            return digit1 * 10000000L + digit2 * 1000000L + digit3 * 100000L + digit4 * 10000L + digit5 * 1000L + digit6 * 100L
                    + digit7 * 10L + digit8;
        }
        hasNext = hasNext();
        int digit10 = hasNext ? WHOLE_NUMBER_PARTS[readNextByte() & 0xFF] : -1;
        if (digit10 < 0) {
            if (hasNext) {
                skipRemaining(digit10);
            }
            return digit1 * 100000000L
                    + digit2 * 10000000L
                    + digit3 * 1000000L
                    + digit4 * 100000L
                    + digit5 * 10000L
                    + digit6 * 1000L
                    + digit7 * 100L
                    + digit8 * 10L
                    + digit9;
        }
        hasNext = hasNext();
        int digit11 = hasNext ? WHOLE_NUMBER_PARTS[readNextByte() & 0xFF] : -1;
        if (digit11 < 0) {
            if (hasNext) {
                skipRemaining(digit11);
            }
            return digit1 * 1000000000L
                    + digit2 * 100000000L
                    + digit3 * 10000000L
                    + digit4 * 1000000L
                    + digit5 * 100000L
                    + digit6 * 10000L
                    + digit7 * 1000L
                    + digit8 * 100L
                    + digit9 * 10L
                    + digit10;
        }
        hasNext = hasNext();
        int digit12 = hasNext ? WHOLE_NUMBER_PARTS[readNextByte() & 0xFF] : -1;
        if (digit12 < 0) {
            if (hasNext) {
                skipRemaining(digit12);
            }
            return digit1 * 10000000000L
                    + digit2 * 1000000000L
                    + digit3 * 100000000L
                    + digit4 * 10000000L
                    + digit5 * 1000000L
                    + digit6 * 100000L
                    + digit7 * 10000L
                    + digit8 * 1000L
                    + digit9 * 100L
                    + digit10 * 10L
                    + digit11;
        }
        hasNext = hasNext();
        int digit13 = hasNext ? WHOLE_NUMBER_PARTS[readNextByte() & 0xFF] : -1;
        if (digit13 < 0) {
            if (hasNext) {
                skipRemaining(digit13);
            }
            return digit1 * 100000000000L
                    + digit2 * 10000000000L
                    + digit3 * 1000000000L
                    + digit4 * 100000000L
                    + digit5 * 10000000L
                    + digit6 * 1000000L
                    + digit7 * 100000L
                    + digit8 * 10000L
                    + digit9 * 1000L
                    + digit10 * 100L
                    + digit11 * 10L
                    + digit12;
        }
        hasNext = hasNext();
        int digit14 = hasNext ? WHOLE_NUMBER_PARTS[readNextByte() & 0xFF] : -1;
        if (digit14 < 0) {
            if (hasNext) {
                skipRemaining(digit14);
            }
            return digit1 * 1000000000000L
                    + digit2 * 100000000000L
                    + digit3 * 10000000000L
                    + digit4 * 1000000000L
                    + digit5 * 100000000L
                    + digit6 * 10000000L
                    + digit7 * 1000000L
                    + digit8 * 100000L
                    + digit9 * 10000L
                    + digit10 * 1000L
                    + digit11 * 100L
                    + digit12 * 10L
                    + digit13;
        }
        hasNext = hasNext();
        int digit15 = hasNext ? WHOLE_NUMBER_PARTS[readNextByte() & 0xFF] : -1;
        if (digit15 < 0) {
            if (hasNext) {
                skipRemaining(digit15);
            }
            return digit1 * 10000000000000L
                    + digit2 * 1000000000000L
                    + digit3 * 100000000000L
                    + digit4 * 10000000000L
                    + digit5 * 1000000000L
                    + digit6 * 100000000L
                    + digit7 * 10000000L
                    + digit8 * 1000000L
                    + digit9 * 100000L
                    + digit10 * 10000L
                    + digit11 * 1000L
                    + digit12 * 100L
                    + digit13 * 10L
                    + digit14;
        }
        hasNext = hasNext();
        int digit16 = hasNext ? WHOLE_NUMBER_PARTS[readNextByte() & 0xFF] : -1;
        if (digit16 < 0) {
            if (hasNext) {
                skipRemaining(digit16);
            }
            return digit1 * 100000000000000L
                    + digit2 * 10000000000000L
                    + digit3 * 1000000000000L
                    + digit4 * 100000000000L
                    + digit5 * 10000000000L
                    + digit6 * 1000000000L
                    + digit7 * 100000000L
                    + digit8 * 10000000L
                    + digit9 * 1000000L
                    + digit10 * 100000L
                    + digit11 * 10000L
                    + digit12 * 1000L
                    + digit13 * 100L
                    + digit14 * 10L
                    + digit15;
        }
        hasNext = hasNext();
        int digit17 = hasNext ? WHOLE_NUMBER_PARTS[readNextByte() & 0xFF] : -1;
        if (digit17 < 0) {
            if (hasNext) {
                skipRemaining(digit17);
            }
            return digit1 * 1000000000000000L
                    + digit2 * 100000000000000L
                    + digit3 * 10000000000000L
                    + digit4 * 1000000000000L
                    + digit5 * 100000000000L
                    + digit6 * 10000000000L
                    + digit7 * 1000000000L
                    + digit8 * 100000000L
                    + digit9 * 10000000L
                    + digit10 * 1000000L
                    + digit11 * 100000L
                    + digit12 * 10000L
                    + digit13 * 1000L
                    + digit14 * 100L
                    + digit15 * 10L
                    + digit16;
        }
        hasNext = hasNext();
        int digit18 = hasNext ? WHOLE_NUMBER_PARTS[readNextByte() & 0xFF] : -1;
        if (digit18 < 0) {
            if (hasNext) {
                skipRemaining(digit18);
            }
            return digit1 * 10000000000000000L
                    + digit2 * 1000000000000000L
                    + digit3 * 100000000000000L
                    + digit4 * 10000000000000L
                    + digit5 * 1000000000000L
                    + digit6 * 100000000000L
                    + digit7 * 10000000000L
                    + digit8 * 1000000000L
                    + digit9 * 100000000L
                    + digit10 * 10000000L
                    + digit11 * 1000000L
                    + digit12 * 100000L
                    + digit13 * 10000L
                    + digit14 * 1000L
                    + digit15 * 100L
                    + digit16 * 10L
                    + digit17;
        }
        hasNext = hasNext();
        int digit19 = hasNext ? WHOLE_NUMBER_PARTS[readNextByte() & 0xFF] : -1;
        long possibleResult = digit1 * 100000000000000000L
                + digit2 * 10000000000000000L
                + digit3 * 1000000000000000L
                + digit4 * 100000000000000L
                + digit5 * 10000000000000L
                + digit6 * 1000000000000L
                + digit7 * 100000000000L
                + digit8 * 10000000000L
                + digit9 * 1000000000L
                + digit10 * 100000000L
                + digit11 * 10000000L
                + digit12 * 1000000L
                + digit13 * 100000L
                + digit14 * 10000L
                + digit15 * 1000L
                + digit16 * 100L
                + digit17 * 10L
                + digit18;
        if (digit19 < 0) {
            if (hasNext) {
                skipRemaining(digit19);
            }
            return possibleResult;
        }
        hasNext = hasNext();
        int digit20 = hasNext ? WHOLE_NUMBER_PARTS[readNextByte() & 0xFF] : -1;
        if (digit20 < 0) {
            if (hasNext) {
                skipRemaining(digit20);
            }
            if (negative) {
                if (-possibleResult > -LONG_SIZE_BORDER || (-possibleResult == -LONG_SIZE_BORDER && digit19 <= 8)) {
                    return possibleResult * 10 + digit19;
                }
            } else if (possibleResult < LONG_SIZE_BORDER || (possibleResult == LONG_SIZE_BORDER && digit19 <= 7)) {
                return possibleResult * 10 + digit19;
            }
        }
        throw createException("The number is too big for a long value");
    }

    @SuppressWarnings("checkstyle:MethodLength")
    private long parseLongFast(boolean negative) {
        int digit1 = WHOLE_NUMBER_PARTS[currentByte()];
        if (digit1 < 0) {
            throw createException("Expected number", currentByte());
        }
        int digit2 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit2 < 0) {
            skipRemaining(digit2);
            return digit1;
        }
        int digit3 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit3 < 0) {
            skipRemaining(digit3);
            return digit1 * 10L + digit2;
        }
        int digit4 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit4 < 0) {
            skipRemaining(digit4);
            return digit1 * 100L + digit2 * 10L + digit3;
        }
        int digit5 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit5 < 0) {
            skipRemaining(digit5);
            return digit1 * 1000L + digit2 * 100L + digit3 * 10L + digit4;
        }
        int digit6 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit6 < 0) {
            skipRemaining(digit6);
            return digit1 * 10000L + digit2 * 1000L + digit3 * 100L + digit4 * 10L + digit5;
        }
        int digit7 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit7 < 0) {
            skipRemaining(digit7);
            return digit1 * 100000L + digit2 * 10000L + digit3 * 1000L + digit4 * 100L + digit5 * 10L + digit6;
        }
        int digit8 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit8 < 0) {
            skipRemaining(digit8);
            return digit1 * 1000000L + digit2 * 100000L + digit3 * 10000L + digit4 * 1000L + digit5 * 100L + digit6 * 10L + digit7;
        }
        int digit9 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit9 < 0) {
            skipRemaining(digit9);
            return digit1 * 10000000L + digit2 * 1000000L + digit3 * 100000L + digit4 * 10000L + digit5 * 1000L + digit6 * 100L
                    + digit7 * 10L + digit8;
        }
        int digit10 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit10 < 0) {
            skipRemaining(digit10);
            return digit1 * 100000000L
                    + digit2 * 10000000L
                    + digit3 * 1000000L
                    + digit4 * 100000L
                    + digit5 * 10000L
                    + digit6 * 1000L
                    + digit7 * 100L
                    + digit8 * 10L
                    + digit9;
        }
        int digit11 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit11 < 0) {
            skipRemaining(digit11);
            return digit1 * 1000000000L
                    + digit2 * 100000000L
                    + digit3 * 10000000L
                    + digit4 * 1000000L
                    + digit5 * 100000L
                    + digit6 * 10000L
                    + digit7 * 1000L
                    + digit8 * 100L
                    + digit9 * 10L
                    + digit10;
        }
        int digit12 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit12 < 0) {
            skipRemaining(digit12);
            return digit1 * 10000000000L
                    + digit2 * 1000000000L
                    + digit3 * 100000000L
                    + digit4 * 10000000L
                    + digit5 * 1000000L
                    + digit6 * 100000L
                    + digit7 * 10000L
                    + digit8 * 1000L
                    + digit9 * 100L
                    + digit10 * 10L
                    + digit11;
        }
        int digit13 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit13 < 0) {
            skipRemaining(digit13);
            return digit1 * 100000000000L
                    + digit2 * 10000000000L
                    + digit3 * 1000000000L
                    + digit4 * 100000000L
                    + digit5 * 10000000L
                    + digit6 * 1000000L
                    + digit7 * 100000L
                    + digit8 * 10000L
                    + digit9 * 1000L
                    + digit10 * 100L
                    + digit11 * 10L
                    + digit12;
        }
        int digit14 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit14 < 0) {
            skipRemaining(digit14);
            return digit1 * 1000000000000L
                    + digit2 * 100000000000L
                    + digit3 * 10000000000L
                    + digit4 * 1000000000L
                    + digit5 * 100000000L
                    + digit6 * 10000000L
                    + digit7 * 1000000L
                    + digit8 * 100000L
                    + digit9 * 10000L
                    + digit10 * 1000L
                    + digit11 * 100L
                    + digit12 * 10L
                    + digit13;
        }
        int digit15 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit15 < 0) {
            skipRemaining(digit15);
            return digit1 * 10000000000000L
                    + digit2 * 1000000000000L
                    + digit3 * 100000000000L
                    + digit4 * 10000000000L
                    + digit5 * 1000000000L
                    + digit6 * 100000000L
                    + digit7 * 10000000L
                    + digit8 * 1000000L
                    + digit9 * 100000L
                    + digit10 * 10000L
                    + digit11 * 1000L
                    + digit12 * 100L
                    + digit13 * 10L
                    + digit14;
        }
        int digit16 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit16 < 0) {
            skipRemaining(digit16);
            return digit1 * 100000000000000L
                    + digit2 * 10000000000000L
                    + digit3 * 1000000000000L
                    + digit4 * 100000000000L
                    + digit5 * 10000000000L
                    + digit6 * 1000000000L
                    + digit7 * 100000000L
                    + digit8 * 10000000L
                    + digit9 * 1000000L
                    + digit10 * 100000L
                    + digit11 * 10000L
                    + digit12 * 1000L
                    + digit13 * 100L
                    + digit14 * 10L
                    + digit15;
        }
        int digit17 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit17 < 0) {
            skipRemaining(digit17);
            return digit1 * 1000000000000000L
                    + digit2 * 100000000000000L
                    + digit3 * 10000000000000L
                    + digit4 * 1000000000000L
                    + digit5 * 100000000000L
                    + digit6 * 10000000000L
                    + digit7 * 1000000000L
                    + digit8 * 100000000L
                    + digit9 * 10000000L
                    + digit10 * 1000000L
                    + digit11 * 100000L
                    + digit12 * 10000L
                    + digit13 * 1000L
                    + digit14 * 100L
                    + digit15 * 10L
                    + digit16;
        }
        int digit18 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit18 < 0) {
            skipRemaining(digit18);
            return digit1 * 10000000000000000L
                    + digit2 * 1000000000000000L
                    + digit3 * 100000000000000L
                    + digit4 * 10000000000000L
                    + digit5 * 1000000000000L
                    + digit6 * 100000000000L
                    + digit7 * 10000000000L
                    + digit8 * 1000000000L
                    + digit9 * 100000000L
                    + digit10 * 10000000L
                    + digit11 * 1000000L
                    + digit12 * 100000L
                    + digit13 * 10000L
                    + digit14 * 1000L
                    + digit15 * 100L
                    + digit16 * 10L
                    + digit17;
        }
        int digit19 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        long possibleResult = digit1 * 100000000000000000L
                + digit2 * 10000000000000000L
                + digit3 * 1000000000000000L
                + digit4 * 100000000000000L
                + digit5 * 10000000000000L
                + digit6 * 1000000000000L
                + digit7 * 100000000000L
                + digit8 * 10000000000L
                + digit9 * 1000000000L
                + digit10 * 100000000L
                + digit11 * 10000000L
                + digit12 * 1000000L
                + digit13 * 100000L
                + digit14 * 10000L
                + digit15 * 1000L
                + digit16 * 100L
                + digit17 * 10L
                + digit18;
        if (digit19 < 0) {
            skipRemaining(digit19);
            return possibleResult;
        }
        int digit20 = WHOLE_NUMBER_PARTS[buffer[++currentIndex] & 0xFF];
        if (digit20 < 0) {
            skipRemaining(digit20);
            if (negative) {
                if (-possibleResult > -LONG_SIZE_BORDER || (-possibleResult == -LONG_SIZE_BORDER && digit19 <= 8)) {
                    return possibleResult * 10 + digit19;
                }
            } else if (possibleResult < LONG_SIZE_BORDER || (possibleResult == LONG_SIZE_BORDER && digit19 <= 7)) {
                return possibleResult * 10 + digit19;
            }
        }
        throw createException("The number is too big for a long value");
    }

    private void skipRemaining(int mark) {
        if (mark == DOT_MARK) {
            skipNumber();
        } else {
            currentIndex--;
        }
    }

    private void skipLiteral(int lastOffset, int expectedWord) {
        if (bufferLength - currentIndex > lastOffset) {
            int end = currentIndex + lastOffset;
            if (intWord(buffer, end - (Integer.BYTES - 1)) == expectedWord) {
                currentIndex = end;
                return;
            }
        }
        skipLiteralSlow();
    }

    private void skipNumberValue() {
        int state = NUMBER_START;
        int start = currentIndex;
        while (true) {
            state = numberEnd(buffer, start, bufferLength, state);
            if (state >= 0) {
                currentIndex = state - 1;
                return;
            }
            currentIndex = bufferLength - 1;
            if (!hasNext()) {
                requireCompleteNumber(state);
                return;
            }
            start = currentIndex + 1;
        }
    }

    private void skipObject() {
        enterStructure();
        try {
            byte token = nextToken();
            if (token == '}') {
                return;
            }
            while (true) {
                if (token != '"') {
                    throw createException("Key name start expected", token);
                }
                skipStringValue();
                if (bufferLength - currentIndex > 2 && buffer[currentIndex + 1] == ':'
                        && isNumberStart(buffer[currentIndex + 2])) {
                    currentIndex += 2;
                    skipNumberValue();
                } else {
                    token = nextToken();
                    if (token != ':') {
                        throw createException("Colon expected after the key", token);
                    }
                    nextToken();
                    skip();
                }
                token = nextToken();
                if (token == '}') {
                    return;
                }
                if (token != ',') {
                    throw createException("Comma or the end of the object expected", token);
                }
                token = nextToken();
            }
        } finally {
            exitStructure();
        }
    }

    private boolean skipNumericPrefix(int end) {
        while (true) {
            currentIndex = end;
            if (buffer[end] == ']') {
                return true;
            }
            byte next = nextToken();
            if (next != '-' && (next < '0' || next > '9')) {
                return false;
            }
            if (bufferLength - currentIndex >= Long.BYTES) {
                end = numericArrayPrefix(buffer, currentIndex, bufferLength);
                if (end < 0) {
                    return false;
                }
            } else {
                skipNumberValue();
                byte delimiter = nextToken();
                if (delimiter == ']') {
                    return true;
                }
                if (delimiter != ',') {
                    throw createException("Comma or the end of the array expected", delimiter);
                }
                end = currentIndex;
            }
        }
    }

    private void skipArray() {
        enterStructure();
        try {
            byte b = nextToken();
            if (b == ']') {
                return;
            }
            if ((b >= '0' && b <= '9') || b == '-') {
                int end = numericArrayPrefix(buffer, currentIndex, bufferLength);
                if (end >= 0 && skipNumericPrefix(end)) {
                    return;
                }
            }
            skip();
            b = nextToken();
            while (b == ',') {
                nextToken();
                skip();
                b = nextToken();
            }

            if (b != ']') {
                throw createException("Comma or the end of the array expected", b);
            }
        } finally {
            exitStructure();
        }
    }

    private void growBuffer(int kept, long required) {
        int maximum = replayMarked ? maxReplayBytes : Integer.MAX_VALUE;
        if (required > maximum) {
            if (maximum < Integer.MAX_VALUE) {
                throw createException("Marked stream buffer exceeds max-replay-size of " + maximum + " bytes");
            }
            throw createException("Stream input buffer exceeds the maximum array length");
        }
        int capacity = (int) Math.min(maximum, Math.max(required, (long) buffer.length * 2));
        byte[] grown = new byte[capacity];
        System.arraycopy(buffer, 0, grown, 0, kept);
        buffer = grown;
    }

    private boolean expectedNext(char c) {
        return hasNext() && buffer[++currentIndex] == c;
    }

    /**
     * Reads more data from the input stream into the buffer, handling buffering for JSON values that span multiple reads.
     * There are two modes: bufferingJsonValue (for {@link io.helidon.json.JsonValue} related types)
     * and non-buffering (for structural parsing).
     */
    private void readMoreData() {
        try {
            if (bufferingJsonValue || replayMarked) {
                // When buffering a JSON value or replayability was marked (e.g., string or number),
                // we need to preserve the value across reads
                jsonNumberBuffering();
            } else if (currentIndex == bufferLength) {
                // For structural parsing, keep one byte of look-ahead to detect value boundaries
                // Preserve the byte before currentIndex to allow backtracking
                buffer[0] = buffer[currentIndex - 1];
                int lastRead = inputStream.read(buffer, 1, buffer.length - 1);
                if (lastRead == -1) {
                    finished = true;
                    bufferLength = 1; // Only the preserved byte
                } else {
                    bufferLength = lastRead + 1;
                    finished = false;
                }
                currentIndex = 0; // Reset to beginning
            } else {
                // Previous buffer not fully drained. We are trying to read more data, if available
                int kept = bufferLength - currentIndex;
                System.arraycopy(buffer, currentIndex, buffer, 0, kept);
                int lastRead = inputStream.read(buffer, kept, buffer.length - kept);
                if (lastRead == -1) {
                    finished = true;
                    bufferLength = kept;
                } else {
                    bufferLength = lastRead + kept;
                    finished = false;
                }
                currentIndex = 0;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read more data", e);
        }
    }

    private void jsonNumberBuffering() throws IOException {
        if (replayMarked && mark > 0) {
            // Move the partial value to the beginning of the buffer to make room for more data
            int valueLen = bufferLength - mark;
            int freed = mark;
            System.arraycopy(buffer, mark, buffer, 0, valueLen);
            currentIndex = valueLen - 1; // Position at end of moved value
            mark = 0; // Reset start position
            int lastRead = inputStream.read(buffer, valueLen, buffer.length - valueLen);
            if (lastRead == -1) {
                finished = true;
                bufferLength = valueLen; // Only the moved value remains
            } else {
                bufferLength = valueLen + lastRead;
                finished = false;
            }
            if (jsonValueStart > 0) {
                jsonValueStart -= freed;
            }
        } else if (!replayMarked && jsonValueStart > 0) {
            // Move the partial value to the beginning of the buffer to make room for more data
            int valueLen = bufferLength - jsonValueStart;
            System.arraycopy(buffer, jsonValueStart, buffer, 0, valueLen);
            currentIndex = valueLen - 1; // Position at end of moved value
            jsonValueStart = 0; // Reset start position
            int lastRead = inputStream.read(buffer, valueLen, buffer.length - valueLen);
            if (lastRead == -1) {
                finished = true;
                bufferLength = valueLen; // Only the moved value remains
            } else {
                bufferLength = valueLen + lastRead;
                finished = false;
            }
        } else {
            // Short reads can leave room in the buffer; expand only when it is full.
            if (bufferLength == buffer.length) {
                growBuffer(bufferLength, (long) bufferLength + 1);
            }
            int lastRead = inputStream.read(buffer, bufferLength, buffer.length - bufferLength);
            if (lastRead == -1) {
                finished = true;
            } else {
                bufferLength = bufferLength + lastRead;
                finished = false;
            }
        }
    }

    private void fetchDoubleData() {
        // Compaction leaves the cursor on the last retained byte; continue at the next unread byte.
        int valueOffset = currentIndex - jsonValueStart;
        fetchData();
        currentIndex = jsonValueStart + valueOffset;
    }
}
