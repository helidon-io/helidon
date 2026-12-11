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

package io.helidon.http.tests.integration.encoding.gzip;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.io.UncheckedIOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipException;

import io.helidon.http.encoding.gzip.GzipEncoding;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class GzipDecoderTest {
    @Test
    void readsSingleMemberWithSingleByteReads() throws IOException {
        try (var decoded = decoder(member("single member"))) {
            var actual = new ByteArrayOutputStream();
            int value;
            while ((value = decoded.read()) != -1) {
                actual.write(value);
            }
            assertThat(actual.toString(StandardCharsets.UTF_8), is("single member"));
            assertThat(decoded.read(), is(-1));
        }
    }

    @Test
    void readsMembersSeparatedByEmptyMembers() throws IOException {
        assertThat(decode(concat(member(""), member("first"), member(""), member("second"), member(""))),
                   is("firstsecond"));
    }

    @Test
    void readsAnEmptyMember() throws IOException {
        assertThat(decode(member("")), is(""));
    }

    @Test
    void readsOptionalHeaderFieldsWithShortTransportReads() throws IOException {
        byte[] compressed = optionalHeaderMember("optional header");
        try (var decoded = GzipEncoding.create().decoder().apply(new ShortReadInputStream(compressed))) {
            assertThat(new String(decoded.readAllBytes(), StandardCharsets.UTF_8), is("optional header"));
        }
    }

    @Test
    void constructsWithoutReadingBeyondTheMandatoryHeader() throws IOException {
        String entity = "payload after mandatory header";
        assertConstructorReadsOnlyHeader(member(entity), 10, entity);
    }

    @Test
    void constructsWithoutReadingBeyondOptionalHeaderFields() throws IOException {
        String entity = "payload after optional header";
        byte[] compressed = optionalHeaderMember(entity);
        int headerLength = compressed.length - member(entity).length + 10;
        assertConstructorReadsOnlyHeader(compressed, headerLength, entity);
    }

    @Test
    void skipsDecodedBytesAcrossMembers() throws IOException {
        try (var decoded = decoder(concat(member("first"), member("second")))) {
            assertThat(decoded.skip(7), is(7L));
            assertThat(new String(decoded.readAllBytes(), StandardCharsets.UTF_8), is("cond"));
            assertThat(decoded.skip(1), is(0L));
        }
    }

    @Test
    void supportsOffsetAndZeroLengthReads() throws IOException {
        try (var decoded = decoder(member("abc"))) {
            byte[] target = new byte[5];
            assertThat(decoded.read(target, 2, 0), is(0));
            assertThat(decoded.read(target, 1, 3), is(3));
            assertThat(Arrays.copyOfRange(target, 1, 4), is("abc".getBytes(StandardCharsets.UTF_8)));
            assertThat(decoded.read(), is(-1));
            assertThat(decoded.read(target, 2, 0), is(0));
            assertThrows(IndexOutOfBoundsException.class, () -> decoded.read(target, -1, 1));
        }
    }

    @Test
    void rejectsIncorrectMemberChecksum() throws IOException {
        byte[] compressed = member("checksum");
        compressed[compressed.length - 8] ^= 1;
        try (var decoded = decoder(compressed)) {
            assertThrows(ZipException.class, decoded::readAllBytes);
        }
    }

    @Test
    void rejectsIncorrectMemberSize() throws IOException {
        byte[] compressed = member("size");
        compressed[compressed.length - 4] ^= 1;
        try (var decoded = decoder(compressed)) {
            assertThrows(ZipException.class, decoded::readAllBytes);
        }
    }

    @Test
    void rejectsIncorrectOptionalHeaderChecksum() throws IOException {
        byte[] compressed = optionalHeaderMember("header checksum");
        compressed[12] ^= 1;
        assertThrows(UncheckedIOException.class, () -> decoder(compressed));
    }

    @Test
    void rejectsTruncatedMemberTrailer() throws IOException {
        byte[] compressed = member("trailer");
        try (var decoded = decoder(Arrays.copyOf(compressed, compressed.length - 1))) {
            assertThrows(EOFException.class, decoded::readAllBytes);
        }
    }

    @Test
    void acceptsTrailingBytesAfterACompleteMember() throws IOException {
        assertThat(decode(concat(member("complete"), "trailing text".getBytes(StandardCharsets.US_ASCII))),
                   is("complete"));
    }

    @Test
    void rejectsTruncatedSubsequentMemberHeader() throws IOException {
        byte[] compressed = concat(member("complete"), new byte[] {0x1f, (byte) 0x8b});
        assertThrows(EOFException.class, () -> decode(compressed));
    }

    @Test
    void retriesAfterTimeoutDuringMember() throws IOException {
        var compressed = new ByteArrayOutputStream();
        int split;
        try (var gzip = new GZIPOutputStream(compressed, true)) {
            gzip.write("first".getBytes(StandardCharsets.UTF_8));
            gzip.flush();
            split = compressed.size();
            gzip.write("second".getBytes(StandardCharsets.UTF_8));
        }
        byte[] bytes = compressed.toByteArray();
        var prefix = new ByteArrayInputStream(bytes, 0, split);
        var suffix = new FilterInputStream(new ByteArrayInputStream(bytes, split, bytes.length - split)) {
            private boolean timedOut;

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                if (!timedOut) {
                    timedOut = true;
                    throw new SocketTimeoutException("Read timed out");
                }
                return super.read(buffer, offset, length);
            }
        };
        try (var decoded = GzipEncoding.create().decoder().apply(new SequenceInputStream(prefix, suffix))) {
            assertThat(new String(decoded.readNBytes(5), StandardCharsets.UTF_8), is("first"));
            assertThrows(SocketTimeoutException.class, decoded::read);
            assertThat(new String(decoded.readAllBytes(), StandardCharsets.UTF_8), is("second"));
        }
    }

    @Test
    void consumesTrailingBytesThroughSourceEnd() throws IOException {
        byte[] trailing = new byte[4096];
        Arrays.fill(trailing, (byte) 'x');
        var source = new ByteArrayInputStream(concat(member("complete"), trailing));
        try (var decoded = GzipEncoding.create().decoder().apply(source)) {
            assertThat(new String(decoded.readAllBytes(), StandardCharsets.UTF_8), is("complete"));
            assertThat("Decoded EOF requires consuming the source", source.available(), is(0));
        }
    }

    @Test
    void propagatesSourceFailureWhenLookingForAnotherMember() throws IOException {
        for (IOException failure : List.of(new IOException("Source failed"),
                                          new EOFException("Source failed"),
                                          new ZipException("Source failed"))) {
            var source = failingSource(member("complete"), failure);
            try (var decoded = GzipEncoding.create().decoder().apply(source)) {
                assertThat(assertThrows(IOException.class, decoded::readAllBytes), sameInstance(failure));
                assertThat(assertThrows(IOException.class, decoded::read), sameInstance(failure));
            }
        }
    }

    @Test
    void retainsUncheckedFailureAfterTrailingBytes() throws IOException {
        var failure = new IllegalStateException("Source framing failed");
        var data = new ByteArrayInputStream(concat(member("complete"), new byte[600]));
        var source = new SequenceInputStream(data, new InputStream() {
            @Override
            public int read() {
                throw failure;
            }
        });
        try (var decoded = GzipEncoding.create().decoder().apply(source)) {
            assertThat(assertThrows(IllegalStateException.class, decoded::readAllBytes), sameInstance(failure));
            assertThat(assertThrows(IllegalStateException.class, decoded::read), sameInstance(failure));
        }
    }

    @Test
    void propagatesSourceFailureAfterTrailingBytes() throws IOException {
        byte[] trailing = new byte[4096];
        Arrays.fill(trailing, (byte) 'x');
        var failure = new IOException("Source failed");
        var source = failingSource(concat(member("complete"), trailing), failure);
        try (var decoded = GzipEncoding.create().decoder().apply(source)) {
            assertThat(assertThrows(IOException.class, decoded::readAllBytes), sameInstance(failure));
        }
    }

    @Test
    void closesTheSourceOnceAndRejectsFurtherReads() throws IOException {
        var source = new ShortReadInputStream(member("close"));
        var decoded = GzipEncoding.create().decoder().apply(source);
        decoded.close();
        decoded.close();
        assertThat(source.closeCount, is(1));
        assertThrows(IOException.class, decoded::read);
    }

    private static InputStream decoder(byte[] compressed) {
        return GzipEncoding.create().decoder().apply(new ByteArrayInputStream(compressed));
    }

    private static InputStream failingSource(byte[] compressed, IOException failure) {
        return new SequenceInputStream(new ByteArrayInputStream(compressed), new InputStream() {
            @Override
            public int read() throws IOException {
                throw failure;
            }
        });
    }

    private static void assertConstructorReadsOnlyHeader(byte[] compressed, int headerLength, String entity) throws IOException {
        var source = new HeaderOnlyInputStream(compressed, headerLength);
        try (var decoded = GzipEncoding.create().decoder().apply(source)) {
            assertThat("Decoder construction must consume exactly the gzip header", source.position, is(headerLength));
            source.payloadAllowed = true;
            assertThat(new String(decoded.readAllBytes(), StandardCharsets.UTF_8), is(entity));
        }
    }

    private static String decode(byte[] compressed) throws IOException {
        try (var decoded = decoder(compressed)) {
            return new String(decoded.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static byte[] member(String text) throws IOException {
        var compressed = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(compressed)) {
            gzip.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return compressed.toByteArray();
    }

    private static byte[] optionalHeaderMember(String text) throws IOException {
        byte[] compressed = member(text);
        var header = new ByteArrayOutputStream();
        compressed[3] = 2 | 4 | 8 | 16; // FHCRC, FEXTRA, FNAME and FCOMMENT
        header.write(compressed, 0, 10);
        header.writeBytes(new byte[] {2, 0, 1, 2});
        header.writeBytes("name.txt\0comment\0".getBytes(StandardCharsets.US_ASCII));
        var crc = new CRC32();
        crc.update(header.toByteArray());
        header.write((int) crc.getValue() & 0xff);
        header.write((int) (crc.getValue() >>> 8) & 0xff);
        header.write(compressed, 10, compressed.length - 10);
        return header.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        var bytes = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            bytes.writeBytes(part);
        }
        return bytes.toByteArray();
    }

    private static final class HeaderOnlyInputStream extends InputStream {
        private final byte[] compressed;
        private final int headerLength;
        private int position;
        private boolean payloadAllowed;

        private HeaderOnlyInputStream(byte[] compressed, int headerLength) {
            this.compressed = compressed;
            this.headerLength = headerLength;
        }

        @Override
        public int read() {
            if (!payloadAllowed && position >= headerLength) {
                throw new AssertionError("Decoder construction requested compressed payload");
            }
            return position == compressed.length ? -1 : compressed[position++] & 0xff;
        }
    }

    private static final class ShortReadInputStream extends ByteArrayInputStream {
        private int closeCount;

        private ShortReadInputStream(byte[] compressed) {
            super(compressed);
        }

        @Override
        public int read(byte[] bytes, int offset, int length) {
            return super.read(bytes, offset, Math.min(length, 1));
        }

        @Override
        public void close() {
            closeCount++;
        }
    }
}
