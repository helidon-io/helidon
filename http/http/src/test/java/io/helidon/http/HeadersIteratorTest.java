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

package io.helidon.http;

import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HeadersIteratorTest {

    static Stream<List<HeaderName>> headerNames() {
        var custom = HeaderNames.create("x-custom");
        var otherCustom = HeaderNames.create("x-other-custom");
        return Stream.of(List.of(),
                         List.of(HeaderNames.ACCEPT),
                         List.of(HeaderNames.ACCEPT, HeaderNames.CONTENT_TYPE),
                         List.of(custom, otherCustom),
                         List.of(HeaderNames.ACCEPT, HeaderNames.CONTENT_TYPE, custom, otherCustom));
    }

    @ParameterizedTest
    @MethodSource("headerNames")
    void repeatedHasNextDoesNotConsumeHeaders(List<HeaderName> names) {
        var iterator = headers(names).iterator();
        List<HeaderName> actual = new ArrayList<>();
        for (int i = 0; i < names.size(); i++) {
            assertThat("header available at index " + i, iterator.hasNext(), is(true));
            assertThat("repeated check at index " + i, iterator.hasNext(), is(true));
            actual.add(iterator.next().headerName());
        }
        assertThat(actual, containsInAnyOrder(names.toArray()));
        assertThat(iterator.hasNext(), is(false));
        assertThat(iterator.hasNext(), is(false));
        assertThrows(NoSuchElementException.class, iterator::next);
    }

    @ParameterizedTest
    @MethodSource("headerNames")
    void nextConsumesHeadersWithoutHasNext(List<HeaderName> names) {
        var iterator = headers(names).iterator();
        List<HeaderName> actual = new ArrayList<>();
        for (int i = 0; i < names.size(); i++) {
            actual.add(iterator.next().headerName());
        }
        assertThat(actual, containsInAnyOrder(names.toArray()));
        assertThrows(NoSuchElementException.class, iterator::next);
        assertThat(iterator.hasNext(), is(false));
        assertThrows(NoSuchElementException.class, iterator::next);
    }

    @ParameterizedTest
    @MethodSource("headerNames")
    void forEachRemainingConsumesEachHeaderOnce(List<HeaderName> names) {
        var iterator = headers(names).iterator();
        List<HeaderName> actual = new ArrayList<>();
        if (!names.isEmpty()) {
            assertThat(iterator.hasNext(), is(true));
            actual.add(iterator.next().headerName());
        }
        iterator.forEachRemaining(header -> actual.add(header.headerName()));
        assertThat(actual, containsInAnyOrder(names.toArray()));
        assertThat(iterator.hasNext(), is(false));
        assertThrows(NoSuchElementException.class, iterator::next);
    }

    private static WritableHeaders<?> headers(List<HeaderName> names) {
        var headers = WritableHeaders.create();
        names.forEach(name -> headers.set(name, "value"));
        return headers;
    }
}
