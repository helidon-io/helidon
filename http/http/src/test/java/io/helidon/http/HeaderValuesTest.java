/*
 * Copyright (c) 2024, 2026 Oracle and/or its affiliates.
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

package io.helidon.http;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HeaderValuesTest {
    @Test
    void testEmptyValuesFail() {
        assertThrows(IllegalArgumentException.class, () -> HeaderValues.create("Name", List.of()));
        assertThrows(IllegalArgumentException.class, () -> HeaderValues.create("Name"));
        assertThrows(IllegalArgumentException.class, () -> HeaderValues.create(HeaderNames.CONTENT_DISPOSITION, List.of()));
        assertThrows(IllegalArgumentException.class, () -> HeaderValues.create(HeaderNames.CONTENT_DISPOSITION));
    }

    @Test
    void testConstantValue() {
        // test a value to make sure we do not have a problem with initialization
        Header connectionClose = HeaderValues.CONNECTION_CLOSE;
        assertThat(connectionClose.name().toLowerCase(Locale.ROOT), is("connection"));
        assertThat(connectionClose.headerName(), is(HeaderNames.CONNECTION));
        assertThat(connectionClose.get(), is("close"));
    }

    @Test
    void testLatin1ValueBytes() {
        String value = "\u0080value\u00ff";
        byte[] expected = value.getBytes(StandardCharsets.ISO_8859_1);

        assertThat(HeaderValues.create("Name", value).valueBytes(), is(expected));
        assertThat(HeaderValues.createCached("Name", value).valueBytes(), is(expected));
        assertThat(HeaderValues.createCached(HeaderNames.create("Name"), true, true, value).valueBytes(), is(expected));
    }

    @Test
    void testRejectsNonLatin1ValueBytes() {
        String value = "invalid\u0100value";

        assertThrows(IllegalArgumentException.class, () -> HeaderValues.create("Name", value).valueBytes());
        assertThrows(IllegalArgumentException.class, () -> HeaderValues.createCached("Name", value));
        assertThrows(IllegalArgumentException.class,
                     () -> HeaderValues.createCached(HeaderNames.create("Name"), true, true, value));
    }

    @Test
    void repeatedAddsReuseOwnedWritableHeader() {
        HeaderName name = HeaderNames.COOKIE;
        Header initial = HeaderValues.create(name, "one");
        WritableHeaders<?> headers = WritableHeaders.create()
                .add(initial)
                .add(name, "two");
        Header owned = headers.get(name);

        headers.add(name, "three");
        headers.add(name, "four");

        assertThat(headers.get(name), sameInstance(owned));
        assertThat(owned.allValues(), contains("one", "two", "three", "four"));
        assertThat(initial.allValues(), contains("one"));
    }

    @Test
    void repeatedAddsDoNotMutateSuppliedWritableHeader() {
        HeaderName name = HeaderNames.COOKIE;
        HeaderWriteable supplied = HeaderWriteable.create(HeaderValues.create(name, "one"));
        WritableHeaders<?> headers = WritableHeaders.create()
                .set(supplied)
                .add(name, "two")
                .add(name, "three");

        assertThat(supplied.allValues(), contains("one"));
        assertThat(headers.get(name).allValues(), contains("one", "two", "three"));
    }
}
