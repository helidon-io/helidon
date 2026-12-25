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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.util.Arrays;
import java.util.Objects;

class ReadOnlyArrayData extends ReadOnlyBufferData {
    static final BufferData EMPTY = new ReadOnlyArrayData(BufferData.EMPTY_BYTES, 0, 0);

    private final byte[] bytes;
    private final int offset;
    private final int length;
    private final boolean sliceSharesBacking;
    private int position;

    ReadOnlyArrayData(byte[] bytes, int offset, int length) {
        this(bytes, offset, length, false);
    }

    ReadOnlyArrayData(byte[] bytes, int offset, int length, boolean sliceSharesBacking) {
        this.bytes = bytes;
        this.offset = offset;
        this.length = length;
        this.sliceSharesBacking = sliceSharesBacking;
        this.position = 0;
    }

    BufferData readOnlySlice(int sliceLength) {
        Objects.checkFromIndexSize(position, sliceLength, length);
        int sliceOffset = offset + position;
        BufferData result;
        if (sliceSharesBacking) {
            result = new ReadOnlyArrayData(bytes, sliceOffset, sliceLength, true);
        } else {
            byte[] copy = Arrays.copyOfRange(bytes, sliceOffset, sliceOffset + sliceLength);
            result = BufferData.createReadOnly(copy, 0, copy.length);
        }
        position += sliceLength;
        return result;
    }

    @Override
    public BufferData rewind() {
        position = 0;
        return this;
    }

    @Override
    public void writeTo(OutputStream out) {
        try {
            out.write(bytes, offset + position, length - position);
            position = length;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

    }

    @Override
    public int readFrom(InputStream in) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int readFrom(ByteBuffer buf) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int read() {
        if (position >= length) {
            throw new ArrayIndexOutOfBoundsException("This buffer has " + length + " bytes, requested to read at " + position);
        }
        return bytes[offset + position++] & 0xFF;

    }

    @Override
    public int read(byte[] bytes, int position, int length) {
        return readInto(bytes, position, length);
    }

    @Override
    public int readInto(byte[] target, int offset, int length) {
        Objects.requireNonNull(target, "target");
        int available = this.length - this.position;
        int toRead = Math.min(length, available);
        System.arraycopy(this.bytes, this.offset + this.position, target, offset, toRead);
        this.position += toRead;
        return toRead;

    }

    @Override
    public String readString(int length, Charset charset) {
        Objects.checkFromIndexSize(position, length, this.length);
        String result = new String(bytes, offset + position, length, charset);
        position += length;
        return result;
    }

    @Override
    public boolean consumed() {
        return position == length;
    }

    @Override
    public ByteBuffer[] readOnlyBuffers() {
        int available = length - position;
        if (available == 0) {
            return new ByteBuffer[0];
        }
        return new ByteBuffer[] {ByteBuffer.wrap(bytes, offset + position, available).asReadOnlyBuffer()};
    }

    @Override
    public int writeTo(ByteBuffer writeBuffer, int length) {
        int toWrite = Math.min(writeBuffer.limit() - writeBuffer.position(), this.length - this.position);
        toWrite = Math.min(toWrite, length);
        if (toWrite == 0) {
            return 0;
        }
        writeBuffer.put(this.bytes, offset + position, toWrite);
        position += toWrite;
        return toWrite;

    }

    @Override
    public String debugDataBinary() {
        return BufferUtil.debugDataBinary(bytes, offset + position, offset + length);
    }

    @Override
    public String debugDataHex(boolean fullBuffer) {
        if (fullBuffer) {
            return BufferUtil.debugDataHex(bytes, offset, offset + length);
        } else {
            return BufferUtil.debugDataHex(bytes, offset + position, offset + length);
        }

    }

    @Override
    public int available() {
        return length - position;
    }

    @Override
    public void skip(int length) {
        int actualLength = Math.min(length, available());
        Objects.checkFromIndexSize(position, actualLength, this.length);
        position += actualLength;
    }

    @Override
    public int indexOf(byte aByte) {
        for (int i = position; i < length; i++) {
            if (aByte == bytes[offset + i]) {
                return i - position;
            }
        }
        return -1;

    }

    @Override
    public int lastIndexOf(byte aByte, int length) {
        if (length <= 0) {
            return -1;
        }
        int searchLength = Math.min(length, available());
        for (int i = (position + searchLength) - 1; i >= position; i--) {
            byte b = bytes[offset + i];
            if (b == aByte) {
                return i - position;
            }
        }
        return -1;
    }

    @Override
    public BufferData trim(int x) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int get(int index) {
        Objects.checkIndex(index, available());
        return bytes[offset + position + index] & 0xFF;
    }
}
