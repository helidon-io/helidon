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

import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

import io.helidon.common.Api;

import static io.helidon.json.JsonParserArray.WHITESPACE_CHARS;

/**
 * A JSON parser interface for parsing JSON data from various sources.
 * <p>
 * The parser operates on a byte-by-byte basis, providing low-level access to
 * JSON tokens and values.
 */
@Api.Preview
public interface JsonParser {

    /**
     * Maximum number of nested JSON object and array structures supported by this parser.
     * The root object or array counts as one structure.
     */
    int MAX_NESTING_DEPTH = 1_000;

    /**
     * Result of {@link #nextProperty(JsonStringMatcher)} at the closing brace of an object.
     */
    int END_OBJECT = -2;

    /**
     * Create a new JSON parser from a JSON string.
     * <p>
     * This method creates an in-memory parser that processes the entire JSON string
     * at once. Suitable for parsing small to medium-sized JSON content.
     * </p>
     *
     * @param json the JSON string to parse
     * @return a new JsonParser instance
     */
    static JsonParser create(String json) {
        Objects.requireNonNull(json);
        return create(json.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Create a new JSON parser from a byte array.
     * <p>
     * This method creates an in-memory parser that processes the entire JSON byte array
     * at once. Suitable for parsing small to medium-sized JSON content.
     * </p>
     *
     * @param json the JSON byte array to parse
     * @return a new JsonParser instance
     */
    static JsonParser create(byte[] json) {
        Objects.requireNonNull(json);
        if (json.length == 0) {
            throw new JsonDecodingException("Empty byte array provided");
        }
        JsonParserArray parser = new JsonParserArray(json);
        if (WHITESPACE_CHARS[json[0] & 0xff]) {
            parser.nextToken();
        }
        return parser;
    }

    /**
     * Create a new JSON parser from a byte array.
     * <p>
     * This method creates an in-memory parser that processes the entire JSON byte array
     * at once. Suitable for parsing small to medium-sized JSON content.
     * </p>
     *
     * @param json the JSON byte array to parse
     * @param start start index of the json
     * @param length length of the json
     * @return a new JsonParser instance
     */
    static JsonParser create(byte[] json, int start, int length) {
        Objects.requireNonNull(json);
        if (start < 0 || length < 0 || start > json.length || length > json.length - start) {
            throw new JsonException("Invalid start/length: start="
                                            + start + ", length=" + length + ", array length=" + json.length);
        } else if (length == 0) {
            throw new JsonDecodingException("Empty byte array provided");
        }
        JsonParserArray parser = new JsonParserArray(json, start, length);
        if (WHITESPACE_CHARS[json[start] & 0xff]) {
            parser.nextToken();
        }
        return parser;
    }

    /**
     * Create a new JSON parser from an input stream with default buffer size.
     * <p>
     * This method creates a streaming parser that reads JSON content from the
     * input stream incrementally. Suitable for parsing large JSON content or
     * streaming sources.
     * </p>
     *
     * @param inputStream the input stream containing JSON data
     * @return a new JsonParser instance
     */
    static JsonParser create(InputStream inputStream) {
        return create(inputStream, JsonParserStream.DEFAULT_BUFFER_SIZE);
    }

    /**
     * Create a new JSON parser from an input stream with specified buffer size.
     * <p>
     * This method creates a streaming parser with a custom buffer size for
     * reading JSON content from the input stream. Use this when you need to
     * control memory usage for large JSON documents.
     * </p>
     *
     * @param inputStream the input stream containing JSON data
     * @param bufferSize the buffer size in bytes for reading from the stream
     * @return a new JsonParser instance
     */
    static JsonParser create(InputStream inputStream, int bufferSize) {
        return create(inputStream, bufferSize, Integer.MAX_VALUE);
    }

    /**
     * Create a streaming parser with a limit on buffer growth while a {@linkplain #mark() mark} is active.
     * The parser can use its existing buffer at any size. A limit of zero prevents growth while marked.
     *
     * @param inputStream the input stream containing JSON data
     * @param bufferSize initial buffer size in bytes, at least 6
     * @param maxReplayBytes maximum capacity in bytes for a buffer grown while marked
     * @return a new parser positioned at the first token
     * @throws IllegalArgumentException if the buffer size is less than 6 or the replay limit is negative
     */
    static JsonParser create(InputStream inputStream, int bufferSize, int maxReplayBytes) {
        Objects.requireNonNull(inputStream);
        if (bufferSize <= 5) {
            throw new IllegalArgumentException("Buffer size must be greater than 5");
        }
        if (maxReplayBytes < 0) {
            throw new IllegalArgumentException("max-replay-size must be non-negative");
        }
        JsonParserStream parser = new JsonParserStream(inputStream, bufferSize, maxReplayBytes);
        if (WHITESPACE_CHARS[parser.currentByte() & 0xff]) {
            parser.nextToken();
        }
        return parser;
    }

    /**
     * Create a new JSON parser from a pre-parsed JsonValue.
     * <p>
     * This method wraps an existing JsonValue in a parser interface,
     * allowing JsonValue objects to be used wherever a JsonParser is expected.
     * </p>
     *
     * @param value the JsonValue to wrap in a parser
     * @return a new JsonParser instance
     */
    static JsonParser create(JsonValue value) {
        Objects.requireNonNull(value);
        return new JsonValueParser(value);
    }

    /**
     * Create a new JSON parser from a reader.
     * <p>
     * This method creates a streaming parser that reads JSON content from the
     * reader incrementally. Suitable for parsing large JSON content or
     * streaming sources.
     * </p>
     *
     * @param reader the reader containing JSON data
     * @return a new JsonParser instance
     */
    static JsonParser create(Reader reader) {
        return create(reader, Integer.MAX_VALUE);
    }

    /**
     * Create a parser from a reader using the default buffer size and the replay limit described by
     * {@link #create(InputStream, int, int)}.
     *
     * @param reader the reader containing JSON data
     * @param maxReplayBytes maximum capacity in bytes for a buffer grown while marked
     * @return a new parser positioned at the first token
     * @throws IllegalArgumentException if the replay limit is negative
     */
    static JsonParser create(Reader reader, int maxReplayBytes) {
        return create(new ReaderInputStream(Objects.requireNonNull(reader)),
                      JsonParserStream.DEFAULT_BUFFER_SIZE,
                      maxReplayBytes);
    }

    /**
     * Checks if there are more tokens available in the JSON stream.
     * <p>
     * This method should be called before attempting to read any tokens
     * to avoid exceptions when reaching the end of the JSON content.
     * </p>
     *
     * @return true if more tokens are available, false if end of stream is reached
     */
    boolean hasNext();

    /**
     * Reads the next JSON token without consuming it.
     * <p>
     * This method advances the parser to the next significant token (skipping
     * whitespace) but does not consume it. The token can then be read using
     * appropriate read methods.
     * </p>
     *
     * @return the byte value of the next token
     * @throws JsonException if no more tokens are available or parsing fails
     */
    byte nextToken();

    /**
     * Return the last byte that was read from the stream.
     * <p>
     * This method can be used to inspect the current parser position without
     * advancing it. Useful for debugging or conditional parsing logic.
     * </p>
     *
     * @return the last byte read, or 0 if no bytes have been read yet
     */
    byte currentByte();

    /**
     * Reads a complete JSON value from the current position.
     * <p>
     * This method parses and returns the next complete JSON value (object, array,
     * string, number, boolean, or null) from the current parser position.
     * </p>
     *
     * @return the parsed JsonValue
     * @throws JsonException if parsing fails or no value is available
     * @see JsonValue
     */
    JsonValue readJsonValue();

    /**
     * Reads a JSON object from the current position.
     * <p>
     * This method expects the next token to be an object start ('{') and
     * parses the complete object including all nested values.
     * </p>
     *
     * @return the parsed JsonObject
     * @throws JsonException if the next token is not an object or parsing fails
     * @see JsonObject
     */
    JsonObject readJsonObject();

    /**
     * Reads a JSON array from the current position.
     * <p>
     * This method expects the next token to be an array start ('[') and
     * parses the complete array including all nested values.
     * </p>
     *
     * @return the parsed JsonArray
     * @throws JsonException if the next token is not an array or parsing fails
     * @see JsonArray
     */
    JsonArray readJsonArray();

    /**
     * Reads a JSON string value from the current position.
     * <p>
     * This method expects the next token to be a string and returns
     * the parsed string value.
     * </p>
     *
     * @return the parsed JsonString
     * @throws JsonException if the next token is not a string or parsing fails
     * @see JsonString
     */
    JsonString readJsonString();

    /**
     * Reads a JSON number value from the current position.
     * <p>
     * This method expects the next token to be a number and returns
     * the parsed numeric value. Numbers returned by built-in parsers retain their originating parser's cumulative
     * BigInteger expansion budget described by {@link #readBigInteger()}.
     * </p>
     *
     * @return the parsed JsonNumber
     * @throws JsonException if the next token is not a number or parsing fails
     * @see JsonNumber
     */
    JsonNumber readJsonNumber();

    /**
     * Reads a string value from the current position. The value has to start and end with the {@code "}.
     * <p>
     * This method expects the next token to be a string and returns
     * the string content as a Java String.
     * </p>
     *
     * @return the string value
     * @throws JsonException if the next token is not a string or parsing fails
     */
    String readString();

    /**
     * Read a string and match its complete decoded value against the registered names.
     * Implementations may match directly against input bytes without allocating a string.
     * The parser advances exactly as for {@link #readString()}, including for an unknown value.
     *
     * @param matcher recognizer for the expected decoded strings
     * @return zero-based position among the registered names, or {@code -1} if the string is absent
     * @throws JsonException if the current token is not a string or parsing fails
     */
    default int readString(JsonStringMatcher matcher) {
        Objects.requireNonNull(matcher);
        if (currentByte() != '"') {
            throw createException("Start of a string expected", currentByte());
        }
        return matcher.match(readString());
    }

    /**
     * Read a property name and advance past its colon to the next token.
     * The parser must be on the opening quote of the name.
     *
     * @param matcher recognizer for the expected decoded property names
     * @return the matching ordinal, or {@code -1} for an unknown name
     * @throws JsonException if the name or colon is malformed, or the input ends before the value token
     */
    default int readProperty(JsonStringMatcher matcher) {
        Objects.requireNonNull(matcher);
        byte token = currentByte();
        if (token != '"') {
            throw createException("Expected a quoted property name", token);
        }
        int ordinal = readString(matcher);
        Parsers.propertyValue(this);
        return Math.max(-1, ordinal);
    }

    /**
     * Advance from a completed property value to the next property or the closing brace.
     * A comma must be followed by a quoted name and a colon. At the end of the object the cursor stays on its closing brace.
     *
     * @param matcher recognizer for the expected decoded property names
     * @return the matching ordinal, {@code -1} for an unknown property, or {@link #END_OBJECT} at the end of the object
     * @throws JsonException if the name or its surrounding delimiters are malformed, or the input ends prematurely
     */
    default int nextProperty(JsonStringMatcher matcher) {
        return Parsers.nextProperty(this, Objects.requireNonNull(matcher));
    }

    /**
     * Try to consume the expected property from its opening quote through its colon.
     * On success the parser is positioned on the first token of the value. A parser may decline
     * the probe without changing its position, including when the header crosses an input refill.
     *
     * @param key expected property name
     * @return whether the complete header was consumed
     */
    default boolean tryReadProperty(JsonKey key) {
        Objects.requireNonNull(key);
        return false;
    }

    /**
     * Try to advance from the end of an object member's value to the value of the expected next property.
     * A successful probe consumes the comma, the complete property name and its colon, and positions the
     * parser on the first token of the value. A parser can decline the probe, including when it needs
     * to refill its input. On a failed probe the current position is preserved.
     *
     * @param key expected property name
     * @return whether the parser advanced to the value
     */
    default boolean tryNextProperty(JsonKey key) {
        Objects.requireNonNull(key);
        return false;
    }

    /**
     * Reads a string value and returns its FNV-1a hash.
     * <p>
     * This method avoids string object allocation. Hashes are not unique and must not be used alone
     * to identify a string. Use {@link #readString(JsonStringMatcher)} to match complete decoded names
     * using a string matcher.
     * </p>
     *
     * @return the hash of the string value
     * @throws JsonException if the next token is not a string or parsing fails
     * @deprecated use {@link #readString(JsonStringMatcher)} to match complete string values
     */
    @Deprecated(since = "28.0.0", forRemoval = true)
    int readStringAsHash();

    /**
     * Reads a char value from the current position. The value has to start and end with the {@code "}.
     * <p>
     * This method expects the next token to be a string and returns
     * the string content as a Java char value. The decoded string must contain exactly one Java {@code char}.
     * Whitespace inside the string is significant and is not skipped.
     * </p>
     *
     * @return the char value
     * @throws JsonException if the next token is not a string or parsing fails
     */
    char readChar();

    /**
     * Reads a boolean value from the current position.
     * <p>
     * This method expects the next token to be a boolean (true/false) and
     * returns the corresponding Java boolean value.
     * </p>
     *
     * @return the boolean value
     * @throws JsonException if the next token is not a boolean or parsing fails
     */
    boolean readBoolean();

    /**
     * Reads a numeric value as a byte.
     * <p>
     * This method expects the next token to be a number and converts it to a byte.
     * </p>
     *
     * @return the byte value
     * @throws JsonException if parsing fails
     */
    byte readByte();

    /**
     * Reads a numeric value as a short.
     * <p>
     * This method expects the next token to be a number and converts it to a short.
     * </p>
     *
     * @return the short value
     * @throws JsonException if parsing fails
     */
    short readShort();

    /**
     * Reads a numeric value as an int.
     * <p>
     * This method expects the next token to be a number and converts it to an int.
     * </p>
     *
     * @return the int value
     * @throws JsonException if parsing fails
     */
    int readInt();

    /**
     * Reads a numeric value as a long.
     * <p>
     * This method expects the next token to be a number and converts it to a long.
     * </p>
     *
     * @return the long value
     * @throws JsonException if parsing fails
     */
    long readLong();

    /**
     * Reads a numeric value as a float.
     * <p>
     * This method expects the next token to be a number and converts it to a float.
     * It also accepts quoted {@code NaN}, {@code Infinity}, and {@code -Infinity}
     * values emitted by the JSON generator.
     * </p>
     *
     * @return the float value
     * @throws JsonException if parsing fails
     */
    float readFloat();

    /**
     * Reads a numeric value as a double.
     * <p>
     * This method expects the next token to be a number and converts it to a double.
     * It also accepts quoted {@code NaN}, {@code Infinity}, and {@code -Infinity}
     * values emitted by the JSON generator.
     * </p>
     *
     * @return the double value
     * @throws JsonException if parsing fails
     */
    double readDouble();

    /**
     * Reads a numeric value as {@link BigInteger}.
     * <p>
     * For a nonzero value with a negative scale, a conversion may introduce at most 4,096 trailing decimal digits.
     * Built-in parsers permit at most 65,536 such digits cumulatively over the parser lifetime. This aggregate budget
     * is monotonic; marking, clearing a mark, or resetting to a mark does not restore it.
     * </p>
     *
     * @return the big integer value
     * @throws JsonException if parsing fails or the conversion exceeds either expansion budget
     */
    BigInteger readBigInteger();

    /**
     * Reads a numeric value as {@link BigDecimal}.
     *
     * @return the big decimal value
     */
    BigDecimal readBigDecimal();

    /**
     * Reads a binary value.
     *
     * @return the decoded binary value
     */
    byte[] readBinary();

    /**
     * Checks if the current position contains a null value.
     * <p>
     * This method peeks at the next value to determine if it's null and advances
     * the parser position if it is.
     * </p>
     *
     * @return true if the next value is null, false otherwise
     * @throws JsonException if parsing fails
     */
    boolean checkNull();

    /**
     * Skips the current JSON value.
     * <p>
     * For an array element or object member value, the next call to {@link #nextToken()}
     * returns a comma if another element or member follows, or the closing token of the enclosing array or object.
     * The value is skipped without constructing Java objects.
     * Built-in text parsers reject a comma or colon at the current position and validate the syntax
     * of skipped numbers without converting them to a Java numeric type.
     * </p>
     * @throws JsonException if parsing fails
     */
    void skip();

    /**
     * Create a JsonException with the given message.
     * Built-in parsers return {@link JsonDecodingException} to identify failures caused by JSON input.
     *
     * @param message the exception message
     * @return a JsonException
     */
    JsonException createException(String message);

    /**
     * Create a JsonException with the given message and cause.
     * Built-in parsers return {@link JsonDecodingException} to identify failures caused by JSON input.
     *
     * @param message the exception message
     * @param e the cause
     * @return a JsonException
     */
    JsonException createException(String message, Exception e);

    /**
     * Create a JsonException with the given message and found byte information.
     *
     * @param message the exception message
     * @param c the byte that caused the exception
     * @return a JsonException
     */
    default JsonException createException(String message, byte c) {
        if (message.endsWith(".")) {
            return createException(message + " Found: " + Parsers.toPrintableForm(c));
        }
        return createException(message + ". Found: " + Parsers.toPrintableForm(c));
    }

    /**
     * Marks the current position in the JSON.
     * <p>
     * This method saves the current parser position so it can be returned to later
     * using {@link #resetToMark()}. Useful for backtracking during parsing operations.
     * </p>
     * A native stream parser retains marked input in its buffer. Its replay size limit is fixed at creation. When growing
     * the buffer would exceed that limit, the parser throws a {@link JsonException} before reading further from the stream.
     * Existing capacity remains available for replay until the mark is cleared or reset.
     */
    void mark();

    /**
     * Clears the current mark.
     * <p>
     * This method clears any previously set mark. Should be always called when backtracking is no longer needed.
     * </p>
     */
    void clearMark();

    /**
     * Resets the parser position to the previously marked position.
     * <p>
     * This method restores the parser to the position that was saved with {@link #mark()}.
     * Allows for backtracking to a previous parsing state.
     * </p>
     */
    void resetToMark();

}
