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

package io.helidon.http.encoding.gzip;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.zip.CRC32;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipException;

/**
 * Reads gzip members iteratively and returns each available decoded prefix.
 */
final class GzipInputStream extends InflaterInputStream {
    private static final int HEADER_CRC = 2;
    private static final int EXTRA_FIELD = 4;
    private static final int FILE_NAME = 8;
    private static final int COMMENT = 16;

    private final CRC32 checksum = new CRC32();

    private int position;
    private boolean finished;
    private boolean closed;
    private boolean checkingNextMember;
    private IOException completionFailure;

    GzipInputStream(InputStream input) throws IOException {
        super(Objects.requireNonNull(input), new Inflater(true), 512);
        try {
            if (!readHeader()) {
                throw new EOFException("Missing gzip header");
            }
        } catch (IOException | RuntimeException | Error e) {
            inf.end();
            throw e;
        }
    }

    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
        ensureOpen();
        Objects.checkFromIndexSize(offset, length, bytes.length);
        if (length == 0) {
            return 0;
        }
        if (completionFailure != null) {
            throw completionFailure;
        }
        while (!finished) {
            int count = super.read(bytes, offset, length);
            if (count > 0) {
                checksum.update(bytes, offset, count);
                return count;
            }
            if (inf.needsDictionary()) {
                throw new ZipException("Gzip member requires a dictionary");
            }
            position = len - inf.getRemaining();
            readTrailer();
            nextMember();
        }
        return -1;
    }

    @Override
    public int available() throws IOException {
        ensureOpen();
        return finished ? 0 : 1;
    }

    @Override
    public void close() throws IOException {
        if (!closed) {
            closed = true;
            try {
                super.close();
            } finally {
                inf.end();
            }
        }
    }

    @Override
    protected void fill() throws IOException {
        if (!refill(buf.length)) {
            throw new EOFException("Incomplete gzip member");
        }
        supplyBufferedInput();
    }

    private void nextMember() throws IOException {
        checkingNextMember = true;
        try {
            if (readHeader()) {
                inf.reset();
                supplyBufferedInput();
                return;
            }
        } catch (EOFException | ZipException e) {
            if (completionFailure != null) {
                throw e;
            }
            // Tolerate trailing non-member data, but verify the end of the framed input before completing.
            if (e instanceof ZipException) {
                while (refill(buf.length)) {
                    position = len;
                }
            }
        } finally {
            checkingNextMember = false;
        }
        finished = true;
    }

    private boolean readHeader() throws IOException {
        checksum.reset();
        int first = readRawByte();
        if (first == -1) {
            return false;
        }
        checksum.update(first);
        if (first != 0x1f || readHeaderByte() != 0x8b) {
            throw new ZipException("Invalid gzip header");
        }
        if (readHeaderByte() != 8) {
            throw new ZipException("Unsupported gzip compression method");
        }
        int flags = readHeaderByte();
        skipHeaderBytes(6); // Modification time, compression flags and originating OS.
        if ((flags & EXTRA_FIELD) != 0) {
            int extraLength = readHeaderByte() | (readHeaderByte() << 8);
            skipHeaderBytes(extraLength);
        }
        if ((flags & FILE_NAME) != 0) {
            skipHeaderString();
        }
        if ((flags & COMMENT) != 0) {
            skipHeaderString();
        }
        if ((flags & HEADER_CRC) != 0) {
            long expected = checksum.getValue() & 0xffff;
            if (readUnsigned(2) != expected) {
                throw new ZipException("Invalid gzip header checksum");
            }
        }
        checksum.reset();
        return true;
    }

    private void readTrailer() throws IOException {
        if (readUnsigned(4) != checksum.getValue()
                || readUnsigned(4) != (inf.getBytesWritten() & 0xffffffffL)) {
            throw new ZipException("Invalid gzip trailer");
        }
    }

    private void skipHeaderBytes(int count) throws IOException {
        while (count > 0) {
            if (position == len && !refill(Math.min(count, buf.length))) {
                throw new EOFException("Incomplete gzip header");
            }
            int skipped = Math.min(count, len - position);
            checksum.update(buf, position, skipped);
            position += skipped;
            count -= skipped;
        }
    }

    private void skipHeaderString() throws IOException {
        while (readHeaderByte() != 0) {
            // Optional gzip strings are terminated by a zero byte.
        }
    }

    private int readHeaderByte() throws IOException {
        int value = readRequiredByte();
        checksum.update(value);
        return value;
    }

    private long readUnsigned(int count) throws IOException {
        long value = 0;
        for (int i = 0; i < count; i++) {
            value |= (long) readRequiredByte() << (8 * i);
        }
        return value;
    }

    private int readRequiredByte() throws IOException {
        int value = readRawByte();
        if (value == -1) {
            throw new EOFException("Incomplete gzip framing");
        }
        return value;
    }

    private int readRawByte() throws IOException {
        if (position < len) {
            return buf[position++] & 0xff;
        }
        try {
            return in.read();
        } catch (IOException e) {
            throw sourceFailure(e);
        }
    }

    private boolean refill(int length) throws IOException {
        int count;
        try {
            count = in.read(buf, 0, length);
        } catch (IOException e) {
            throw sourceFailure(e);
        }
        if (count == -1) {
            return false;
        }
        if (count == 0) {
            throw sourceFailure(new IOException("No compressed data returned by input stream"));
        }
        position = 0;
        len = count;
        return true;
    }

    private IOException sourceFailure(IOException failure) {
        if (checkingNextMember) {
            completionFailure = failure;
        }
        return failure;
    }

    private void supplyBufferedInput() {
        if (position < len) {
            inf.setInput(buf, position, len - position);
        }
    }

    private void ensureOpen() throws IOException {
        if (closed) {
            throw new IOException("Gzip stream is closed");
        }
    }
}
