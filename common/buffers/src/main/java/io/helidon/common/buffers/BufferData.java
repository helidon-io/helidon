/*
 * Copyright (c) 2022, 2026 Oracle and/or its affiliates.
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

package io.helidon.common.buffers;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

import io.helidon.common.Api;

/**
 * Wrapper around a byte array.
 */
@Api.Stable
public interface BufferData {
    /**
     * Empty byte array.
     */
    byte[] EMPTY_BYTES = new byte[0];

    /**
     * Fixed size buffer data.
     *
     * @param length length of the underlying buffer
     * @return new byte array buffer data
     */
    static BufferData create(int length) {
        return new FixedBufferData(length);
    }

    /**
     * Fixed size buffer data fully written.
     * @param bytes byte array
     * @return new byte array buffer data with write position moved to the last byte
     */
    static BufferData create(byte[] bytes) {
        return new FixedBufferData(bytes);
    }

    /**
     * Fixed size buffer data fully written.
     *
     * @param bytes byte array
     * @param position position within the byte array
     * @param length number of bytes from position that contain the data
     * @return new byte array buffer data read to be read
     */
    static BufferData create(byte[] bytes, int position, int length) {
        return new FixedBufferData(bytes, position, length);
    }

    /**
     * Fixed size buffer data fully written.
     * @param bytes byte array
     * @param offset offset within the byte array
     * @param length length
     * @return new byte array buffer data that are read only
     */
    static BufferData createReadOnly(byte[] bytes, int offset, int length) {
        return new ReadOnlyArrayData(bytes, offset, length, true);
    }

    /**
     * Consume a range from the source and return an independently positioned read-only view of exactly that range.
     *
     * <p>Sources created with
     * {@link #createReadOnly(byte[], int, int)} share their backing array with the
     * returned view. The caller must not modify that array while either buffer is in use. All other sources use an exact
     * defensive copy on the first slice. A slice backed by such a private copy may share that copy when it is re-sliced.
     * The returned logical range never includes bytes before or after the consumed source range,
     * including after {@link #rewind()}.
     *
     * @param source source buffer
     * @param length number of bytes to consume
     * @return independently positioned read-only range
     * @throws IndexOutOfBoundsException if length is negative or exceeds the available source bytes
     */
    @Api.Internal
    static BufferData readOnlySlice(BufferData source, int length) {
        Objects.requireNonNull(source, "source");
        Objects.checkFromIndexSize(0, length, source.available());
        if (length == 0) {
            return ReadOnlyArrayData.EMPTY;
        }
        if (source instanceof ReadOnlyArrayData arrayData) {
            return arrayData.readOnlySlice(length);
        }

        byte[] copy = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = source.read(copy, offset, length - offset);
            if (read <= 0) {
                throw new IllegalStateException("Buffer reported available data but did not provide it");
            }
            offset += read;
        }
        return BufferData.createReadOnly(copy, 0, copy.length);
    }

    /**
     * Write shared bytes to a target without allowing an arbitrary target implementation to retain the byte array.
     *
     * @param target target buffer
     * @param bytes shared bytes to write
     */
    @Api.Internal
    static void writeFromShared(BufferData target, byte[] bytes) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(bytes, "bytes");
        target.writeFrom(bytes, 0, bytes.length);
    }

    /**
     * Growing buffer data.
     * The buffer will grow when necessary to accommodate more bytes.
     * @param initialLength initial buffer length
     * @return growing buffer data
     */
    static BufferData growing(int initialLength) {
        return new GrowingBufferData(initialLength);
    }

    /**
     * Buffer data mapping multiple buffers.
     * @param data data to wrap
     * @return composite buffer data
     */
    static BufferData create(BufferData... data) {
        if (data.length == 1) {
            return data[0];
        }
        if (data.length == 0) {
            return BufferUtil.EMPTY_BUFFER;
        }

        return new CompositeArrayBufferData(data);
    }

    /**
     * Composite buffer data that are mutable.
     * @return composite buffer
     */
    static CompositeBufferData createComposite() {
        return new CompositeListBufferData();
    }

    /**
     * Composite buffer data that are mutable with initial value.
     *
     * @param first first buffer to be added to the composite buffer
     * @return composite buffer
     */
    static CompositeBufferData createComposite(BufferData first) {
        return new CompositeListBufferData(first);
    }

    /**
     * Create composite buffer data from a list.
     *
     * @param data list of buffers to use
     * @return composite buffer
     */
    static BufferData create(List<BufferData> data) {
        if (data.size() == 1) {
            return data.iterator().next();
        }
        if (data.isEmpty()) {
            return BufferUtil.EMPTY_BUFFER;
        }
        return new CompositeListBufferData(data);
    }

    /**
     * Integer to binary string.
     *
     * @param value integer to print as binary
     * @return binary value
     */
    static String toBinaryString(int value) {
        return BufferUtil.toBinaryString(value);
    }

    /**
     * Get 31 bits of an integer, ignoring the first bit.
     * @param value integer value (32 bits)
     * @return integer value (31 bits)
     */
    static int toInt31(int value) {
        return value & 0x7FFFFFFF;
    }

    /**
     * Empty buffer data.
     * @return empty buffer
     */
    static BufferData empty() {
        return BufferUtil.EMPTY_BUFFER;
    }

    /**
     * Create buffer data from a string.
     * @param stringValue UTF-8 string
     * @return buffer data with bytes of the string
     */
    static BufferData create(String stringValue) {
        Objects.requireNonNull(stringValue);
        if (stringValue.isEmpty()) {
            return empty();
        }
        return create(stringValue.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Reset read and write position of this buffer.
     * Does not impact length.
     *
     * @return this instance
     */
    BufferData reset();

    /**
     * Set read position to 0, so others may read the same data from the start.
     *
     * @return this instance
     */
    BufferData rewind();

    /**
     * Reset read and write position and make the buffer empty.
     * Growing buffer length is set to 0
     *
     * @return this instance
     */
    BufferData clear();

    /**
     * Write all available bytes of this buffer to the output stream.
     *
     * @param out output stream
     */
    void writeTo(OutputStream out);

    /**
     * Read bytes from the input stream.
     * Reads at least 1 byte.
     * @param in input stream
     * @return number of bytes read, -1 if the input stream is finished
     */
    int readFrom(InputStream in);

    /**
     * Read bytes from the provided buffer.
     *
     * @param buf byte buffer with data
     * @return number of bytes read, -1 if the buffer is finished
     */
    int readFrom(ByteBuffer buf);

    /**
     * Read a single byte from this buffer.
     * @return next byte
     */
    int read();

    /**
     * Read bytes from this buffer into the provided buffer.
     * @param bytes buffer to write to
     * @return number of bytes actually written to the provided buffer
     */
    default int read(byte[] bytes) {
        return read(bytes, 0, bytes.length);
    }

    /**
     * Read bytes from this buffer into the provided buffer.
     *
     * @param bytes buffer to write to
     * @param position position in the buffer
     * @param length length that can be written
     * @return actual number of bytes written
     */
    int read(byte[] bytes, int position, int length);

    /**
     * Read up to {@code length} bytes from this buffer into the target array, consuming the actual number of bytes read.
     * A read may return fewer bytes than requested. Only the actual transferred range must fit in the target array.
     * Implementations must not retain the target array or expose it to other code.
     * If the target overlaps this buffer's storage, the result must be the same as reading into a separate array and
     * then copying the bytes read into the target.
     * If this method throws, the buffer and target array may already have changed.
     *
     * @param target array to write to
     * @param offset offset in the target array
     * @param length maximum number of bytes to read
     * @return actual number of bytes read and consumed
     */
    default int readInto(byte[] target, int offset, int length) {
        Objects.requireNonNull(target, "target");
        byte[] copy = new byte[length];
        int read = read(copy);
        System.arraycopy(copy, 0, target, offset, read);
        return read;
    }

    /**
     * Do an operation on each byte in this buffer.
     *
     * @param length number of bytes to go through
     * @param consumer function that consumes a byte and returns {@code true} if we should proceed to the next byte
     */
    default void forEach(int length, Function<Byte, Boolean> consumer) {
        for (int i = 0; i < length; i++) {
            if (!consumer.apply((byte) read())) {
                break;
            }
        }
    }

    /**
     * Read a UTF-8 string from this buffer.
     *
     * @param length number of bytes to read
     * @return string from the bytes
     */
    default String readString(int length) {
        return readString(length, StandardCharsets.UTF_8);
    }

    /**
     * Read a string from this buffer.
     *
     * @param length number of bytes to read
     * @param charset charset of the string, such as {@link java.nio.charset.StandardCharsets#UTF_8} or {@link java.nio.charset.StandardCharsets#US_ASCII}
     * @return string from the bytes
     */
    String readString(int length, Charset charset);

    /**
     * Whether this buffer is fully consumed (all available bytes were read).
     * @return if this buffer is consumed
     */
    boolean consumed();

    /**
     * Read 16-bit integer.
     *
     * @return integer from the next 2 bytes
     */
    default int readInt16() {
        int ch1 = read();
        int ch2 = read();

        return (ch1 << 8) + ch2;
    }

    /**
     * Read a 24-bit integer.
     *
     * @return integer from the next 3 bytes
     */
    default int readInt24() {
        int ch1 = read();
        int ch2 = read();
        int ch3 = read();

        return (ch1 << 16) + (ch2 << 8) + ch3;
    }

    /**
     * Read 32-bit integer.
     *
     * @return integer from the next 4 bytes
     */
    default int readInt32() {
        int ch1 = read();
        int ch2 = read();
        int ch3 = read();
        int ch4 = read();

        return (ch1 << 24) + (ch2 << 16) + (ch3 << 8) + ch4;
    }

    /**
     * Read 32-bit unsigned integer (must be represented as a long, as Java integer is 32-bit signed).
     *
     * @return long from the next 4 bytes
     */
    default long readUnsignedInt32() {
        int ch1 = read();
        int ch2 = read();
        int ch3 = read();
        int ch4 = read();

        return ((long) ch1 << 24) + ((long) ch2 << 16) + ((long) ch3 << 8) + ch4;
    }

    /**
     * Read 64-bit long.
     *
     * @return long from the next 8 bytes
     */
    default long readLong() {
        return ((long) read() << 56)
                + ((long) (read() & 255) << 48)
                + ((long) (read() & 255) << 40)
                + ((long) (read() & 255) << 32)
                + ((long) (read() & 255) << 24)
                + ((read() & 255) << 16)
                + ((read() & 255) << 8)
                + ((read() & 255));
    }

    /**
     * Write 8-bit integer.
     *
     * @param number integer to write as a single byte
     * @return this buffer
     */
    default BufferData writeInt8(int number) {
        return write(number);
    }

    /**
     * Write 16-bit integer.
     *
     * @param number integer to write as 2 bytes
     * @return this buffer
     */
    default BufferData writeInt16(int number) {
        write((byte) (number >>> 8));
        write((byte) number);
        return this;
    }

    /**
     * Write 24-bit integer.
     *
     * @param number integer to write as 3 bytes
     * @return this buffer
     */
    default BufferData writeInt24(int number) {
        write((byte) (number >>> 16));
        write((byte) (number >>> 8));
        write((byte) number);
        return this;
    }

    /**
     * Write 32-bit integer.
     *
     * @param number integer to write as 4 bytes
     * @return this buffer
     */
    default BufferData writeInt32(int number) {
        write((byte) (number >>> 24));
        write((byte) (number >>> 16));
        write((byte) (number >>> 8));
        write((byte) number);
        return this;
    }

    /**
     * Write 32-bit unsigned integer.
     *
     * @param number long to write as 4 bytes
     * @return this buffer
     */
    default BufferData writeUnsignedInt32(long number) {
        write((byte) (number >>> 24));
        write((byte) (number >>> 16));
        write((byte) (number >>> 8));
        write((byte) number);
        return this;
    }

    /**
     * Write 64-bit integer.
     *
     * @param number long to write as 8 bytes
     * @return this buffer
     */
    default BufferData writeInt64(long number) {
        write((byte) (number >>> 56));
        write((byte) (number >>> 48));
        write((byte) (number >>> 40));
        write((byte) (number >>> 32));
        write((byte) (number >>> 24));
        write((byte) (number >>> 16));
        write((byte) (number >>> 8));
        write((byte) number);
        return this;
    }

    /**
     * Write a byte.
     *
     * @param value value
     * @return this buffer
     */
    BufferData write(int value);

    /**
     * Write n bytes from this buffer to the provided buffer.
     *
     * @param writeBuffer buffer to write to
     * @param length number of bytes to write
     * @return number of bytes actually written
     */
    int writeTo(ByteBuffer writeBuffer, int length);

    /**
     * Read-only views of the unread bytes in this buffer.
     * <p>
     * The returned views cover exactly {@link #available()} bytes and share this buffer's storage. The caller must not
     * modify the storage while the views are in use. This method does not change read position; the caller must
     * {@link #skip(int)} the transferred byte count after writing the views.
     *
     * @return read-only views, or {@code null} if this buffer implementation does not provide views
     */
    @Api.Internal
    default ByteBuffer[] readOnlyBuffers() {
        return null;
    }

    /**
     * Write the byte array to this buffer.
     *
     * @param bytes byte to write
     */
    default void write(byte[] bytes) {
        write(bytes, 0, bytes.length);
    }

    /**
     * Write the byte array to this buffer.
     *
     * @param bytes bytes to write
     * @param offset offset within the array
     * @param length number of bytes to write (from the offset)
     */
    void write(byte[] bytes, int offset, int length);

    /**
     * Write bytes from the source array to this buffer.
     * Implementations must not retain the source array or expose it to other code.
     * If the source overlaps this buffer's storage, the result must be the same as copying the source range into a
     * separate array and then writing that copy to this buffer.
     * If this method throws, the buffer may already have changed.
     *
     * @param source array to read from
     * @param offset offset in the source array
     * @param length number of bytes to write
     */
    default void writeFrom(byte[] source, int offset, int length) {
        Objects.requireNonNull(source, "source");
        Objects.checkFromIndexSize(offset, length, source.length);
        byte[] copy = new byte[length];
        System.arraycopy(source, offset, copy, 0, length);
        write(copy, 0, length);
    }

    /**
     * Write the provided buffer to this buffer.
     * @param toWrite buffer to write
     */
    default void write(BufferData toWrite) {
        write(toWrite, toWrite.available());
    }

    /**
     * Write n bytes from the provided buffer to this buffer.
     * @param toWrite buffer to write
     * @param length number of bytes to write
     */
    void write(BufferData toWrite, int length);

    /**
     * HPack integer value (may be 1 or more bytes).
     *
     * @param originalValue value (only bitsOfPrefix are used, bits before that are ignored)
     * @param bitsOfPrefix number of bits significant in the value, between {@code 1} and {@code 8}
     * @return integer value
     * @throws java.lang.IllegalArgumentException if the prefix width is outside the supported range
     */
    default int readHpackInt(int originalValue, int bitsOfPrefix) {
        return PrefixedIntegerCodec.readInt(this, originalValue, bitsOfPrefix);
    }

    /**
     * Write hpack integer to this buffer.
     *
     * @param value the full non-negative value we want to write
     * @param prefixedInt value to store in the other bits of the first byte
     * @param bitPrefix bits reserved for our value in the first byte, between {@code 1} and {@code 8}
     * @return this instance
     * @throws java.lang.IllegalArgumentException if the value or prefix width is outside the supported range
     */
    default BufferData writeHpackInt(int value, int prefixedInt, int bitPrefix) {
        return PrefixedIntegerCodec.writeInt(this, value, prefixedInt, bitPrefix);
    }

    /**
     * Debug this buffer as binary string.
     *
     * @return binary string debug data (including headers)
     */
    String debugDataBinary();

    /**
     * Debug this buffer as hex string.
     *
     * @param fullBuffer whether to debug all bytes in this buffer ({@code true}), or only unread bytes {@code false})
     * @return hex debug data (including headers)
     */
    String debugDataHex(boolean fullBuffer);

    /**
     * Debug the full buffer.
     * @return hex debug data (including headers)
     */
    default String debugDataHex() {
        return debugDataHex(true);
    }

    /**
     * Copy the underlying data into a new buffer that does not retain any reference.
     * Reads this buffer fully and creates a new instance that is not completed.
     *
     * @return copy of data
     */
    default BufferData copy() {
        byte[] copy = new byte[available()];
        read(copy, 0, available());
        return BufferData.create(copy);
    }

    /**
     * Number of bytes available for reading.
     *
     * @return available bytes
     */
    int available();

    /**
     * Skip the next n bytes (move read position).
     * @param length number of bytes to skip
     */
    void skip(int length);

    /**
     * Find index of the provided byte from the current position.
     *
     * @param aByte byte to find
     * @return index of the byte, or {@code -1} if not found
     */
    int indexOf(byte aByte);

    /**
     * Find last index of the provided byte from the current position.
     *
     * @param aByte byte to find
     * @return index of the byte, or {@code -1} if not found
     */
    default int lastIndexOf(byte aByte) {
        return lastIndexOf(aByte, available());
    }

    /**
     * Find last index of the provided byte from the current position.
     *
     * @param aByte byte to find
     * @param length maximal length to search for (e.g. this will be the last byte before reaching the length)
     * @return index of the byte, or {@code -1} if not found
     */
    int lastIndexOf(byte aByte, int length);

    /**
     * Trim the last x bytes from a buffer (remove them).
     *
     * @param x trim by this number of bytes
     * @return this instance
     */
    BufferData trim(int x);

    /**
     * Number of bytes that can be written to this instance.
     *
     * @return capacity of this buffer
     */
    int capacity();

    /**
     * Write ascii string to this buffer.
     * @param text ascii string to write
     */
    default void writeAscii(String text) {
        write(text.getBytes(StandardCharsets.US_ASCII));
    }

    /**
     * Get byte at index (current read position + index).
     * Does not modify any position.
     *
     * @param index index to get
     * @return byte at the index
     */
    int get(int index);

    /**
     * Read the content of this data as bytes.
     * This method always creates a new byte array.
     *
     * @return byte array with {@link #available()} bytes, may be empty
     */
    default byte[] readBytes() {
        byte[] bytes = new byte[available()];
        read(bytes);
        return bytes;
    }

    /**
     * Converts this buffer into an {@link java.io.InputStream} that reads
     * all available bytes from the buffer. This method never resets
     * or rewinds the buffer.
     *
     * @return an input stream backed by this buffer
     * @deprecated this method will be removed without replacement
     */
    @Deprecated(forRemoval = true, since = "27.0.0")
    default InputStream asInputStream() {
        return new InputStream() {
            @Override
            public int read() {
                return BufferData.this.available() > 0 ? BufferData.this.read() : -1;
            }
        };
    }
}
