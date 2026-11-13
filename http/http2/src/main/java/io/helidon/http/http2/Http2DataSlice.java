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

package io.helidon.http.http2;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.util.Arrays;

import io.helidon.common.buffers.BufferData;

/**
 * Read-only DATA range that prevents an output-stream target from retaining shared backing bytes.
 */
final class Http2DataSlice implements BufferData {
    private final BufferData data;

    Http2DataSlice(BufferData data) {
        this.data = data;
    }

    @Override
    public BufferData reset() {
        throw new UnsupportedOperationException();
    }

    @Override
    public BufferData rewind() {
        data.rewind();
        return this;
    }

    @Override
    public BufferData clear() {
        throw new UnsupportedOperationException();
    }

    @Override
    public void writeTo(OutputStream out) {
        // An arbitrary output target must not receive backing bytes shared with another fragment.
        // Delegating also preserves the cursor if the output target throws before completing the write.
        data.writeTo(new OutputStream() {
            @Override
            public void write(int value) throws IOException {
                out.write(value);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                out.write(Arrays.copyOfRange(bytes, offset, offset + length));
            }
        });
    }

    @Override
    public int readFrom(InputStream input) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int readFrom(ByteBuffer buffer) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int read() {
        return data.read();
    }

    @Override
    public int read(byte[] bytes, int position, int length) {
        return data.read(bytes, position, length);
    }

    @Override
    public String readString(int length, Charset charset) {
        return data.readString(length, charset);
    }

    @Override
    public boolean consumed() {
        return data.consumed();
    }

    @Override
    public BufferData write(int value) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int writeTo(ByteBuffer buffer, int length) {
        return data.writeTo(buffer, length);
    }

    @Override
    public void write(byte[] bytes, int offset, int length) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void write(BufferData source, int length) {
        throw new UnsupportedOperationException();
    }

    @Override
    public String debugDataBinary() {
        return data.debugDataBinary();
    }

    @Override
    public String debugDataHex(boolean fullBuffer) {
        return data.debugDataHex(fullBuffer);
    }

    @Override
    public int available() {
        return data.available();
    }

    @Override
    public void skip(int length) {
        data.skip(length);
    }

    @Override
    public int indexOf(byte value) {
        return data.indexOf(value);
    }

    @Override
    public int lastIndexOf(byte value, int length) {
        return data.lastIndexOf(value, length);
    }

    @Override
    public BufferData trim(int length) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int capacity() {
        return data.capacity();
    }

    @Override
    public int get(int index) {
        return data.get(index);
    }

    BufferData readOnlySlice(int length) {
        return new Http2DataSlice(BufferData.readOnlySlice(data, length));
    }
}
