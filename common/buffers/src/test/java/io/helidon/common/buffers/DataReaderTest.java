/*
 * Copyright (c) 2024, 2027 Oracle and/or its affiliates.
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

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DataReaderTest {

    @Test
    void reusedNodeDoesNotInvalidateLazyString() {
        Iterator<byte[]> chunks = List.of("first".getBytes(StandardCharsets.US_ASCII),
                                          "second".getBytes(StandardCharsets.US_ASCII))
                .iterator();
        DataReader reader = DataReader.create(() -> chunks.hasNext() ? chunks.next() : null);

        LazyString first = reader.readLazyString(StandardCharsets.US_ASCII, 5);
        assertThat(reader.readAsciiString(6), is("second"));
        assertThat(first.toString(), is("first"));
    }

    @Test
    void testReadString() {
        byte[] data = "Caf\u00e9".getBytes(StandardCharsets.ISO_8859_1);
        DataReader dataReader = DataReader.create(() -> data);

        assertThat(dataReader.readString(data.length, StandardCharsets.ISO_8859_1), is("Caf\u00e9"));
    }

    @Test
    void testReadStringAcrossBuffers() {
        byte[][] data = {
                "Ca".getBytes(StandardCharsets.ISO_8859_1),
                "f\u00e9".getBytes(StandardCharsets.ISO_8859_1)
        };
        AtomicInteger index = new AtomicInteger();
        DataReader dataReader = DataReader.create(() -> index.get() < data.length ? data[index.getAndIncrement()] : null);

        assertThat(dataReader.readString(4, StandardCharsets.ISO_8859_1), is("Caf\u00e9"));
    }

    @Test
    void testReadStringRejectsNullCharsetBeforePullingData() {
        AtomicInteger pulls = new AtomicInteger();
        DataReader dataReader = DataReader.create(() -> {
            pulls.incrementAndGet();
            return new byte[] {0};
        });

        assertThrows(NullPointerException.class, () -> dataReader.readString(1, null));
        assertThat(pulls.get(), is(0));
    }

    @Test
    void testFindNewLineWithLoneCR() {
        // reading N bytes at a time until a new line is found
        // with data containing a lone CR

        byte[] data = "00\r0\r\n".getBytes(StandardCharsets.US_ASCII);
        AtomicReference<byte[]> ref = new AtomicReference<>(data);
        DataReader dataReader = DataReader.create(() -> ref.getAndSet(null), true);

        int n = 2;
        assertThat(dataReader.findNewLine(n), is(n));
        dataReader.skip(n);
        assertThat(dataReader.findNewLine(n), is(n));
        dataReader.skip(n);
        assertThat(dataReader.findNewLine(n), is(0));
    }

    @Test
    void testFindNewLineWithMultipleLoneCR() {
        // if the stream index is accumulated with the node index for each lone CR
        // it may exceed max and the new line is ignored

        byte[] data = "00\r\r\r\n".getBytes(StandardCharsets.US_ASCII);
        AtomicReference<byte[]> ref = new AtomicReference<>(data);
        DataReader dataReader = DataReader.create(() -> ref.getAndSet(null), true);

        int n = 5;
        assertThat(dataReader.findNewLine(n), is(4));
    }

    @Test
    void testFindNewLineWithMultipleLoneWithinMax() {
        // if the stream index is not updated for each lone CR
        // the computed search range is too big and a value greater than max is returned

        byte[] data = "00\r00\r\n00".getBytes(StandardCharsets.US_ASCII);
        AtomicReference<byte[]> ref = new AtomicReference<>(data);
        DataReader dataReader = DataReader.create(() -> ref.getAndSet(null), true);

        int n = 4;
        assertThat(dataReader.findNewLine(n), is(n));
        dataReader.skip(n);
        assertThat(dataReader.findNewLine(n), is(1));
    }

    @Test
    void testConsumedNodeIsUnlinked() throws Exception {
        Iterator<byte[]> chunks = List.of(new byte[] {1, 2}, new byte[] {3, 4}, new byte[] {5, 6}).iterator();
        DataReader dataReader = DataReader.create(() -> chunks.hasNext() ? chunks.next() : null);

        assertThat(dataReader.read(), is((byte) 1));
        Object consumed = field(DataReader.class, "head").get(dataReader);
        // spans two chunks, so the second one is linked as a new node instead of reusing the first
        dataReader.readBuffer(2);
        assertThat(dataReader.read(), is((byte) 4));

        // a consumed node must not keep the rest of the stream reachable (GC nepotism once it is promoted)
        assertThat(field(consumed.getClass(), "next").get(consumed), is(nullValue()));
    }

    @Test
    void testReadAcrossBufferedEmptyChunk() {
        Iterator<byte[]> chunks = List.of("ab".getBytes(StandardCharsets.US_ASCII), new byte[0],
                                          "cd\r\n".getBytes(StandardCharsets.US_ASCII)).iterator();
        DataReader dataReader = DataReader.create(() -> chunks.hasNext() ? chunks.next() : null);

        // finding the new line buffers all three chunks before the line is read
        assertThat(dataReader.readLine(), is("abcd"));
    }

    private static Field field(Class<?> type, String name) throws NoSuchFieldException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
