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
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HeadersStorageTest {
    private static final HeaderName CUSTOM_NAME = HeaderNames.create("x-storage-test");
    private static final Header CUSTOM = HeaderValues.create(CUSTOM_NAME, "custom");
    private static final Header KNOWN = HeaderValues.create(HeaderNames.CONTENT_TYPE, "text/plain");

    @Test
    void emptyHeadersSupportReadsRemovalAndClearBeforeFirstSet() {
        var headers = WritableHeaders.create();
        var removed = new AtomicInteger();
        assertThat(headers.size(), is(0));
        assertThat(headers.contains(HeaderNames.CONTENT_TYPE), is(false));
        assertThat(headers.contains(KNOWN), is(false));
        assertThat(headers.all(HeaderNames.CONTENT_TYPE, () -> List.of("fallback")), is(List.of("fallback")));
        assertThrows(NoSuchElementException.class, () -> headers.get(HeaderNames.CONTENT_TYPE));
        assertThat(headers.remove(HeaderNames.CONTENT_TYPE, _ -> removed.incrementAndGet()), sameInstance(headers));
        assertThat(headers.remove(CUSTOM_NAME, _ -> removed.incrementAndGet()), sameInstance(headers));
        assertThat(removed.get(), is(0));
        assertThat(headers.clear(), sameInstance(headers));
        assertThat(headers.stream().toList(), is(List.of()));
        headers.setIfAbsent(KNOWN);
        assertThat(headers.get(HeaderNames.CONTENT_TYPE).get(), is("text/plain"));
    }

    @Test
    void customHeadersSurviveFirstKnownHeaderAndIndependentRemoval() {
        var headers = WritableHeaders.create().set(CUSTOM);
        assertThat(headers.get(CUSTOM_NAME).get(), is("custom"));
        assertThat(headers.contains(HeaderNames.CONTENT_TYPE), is(false));
        assertThat(headers.stream().map(Header::headerName).toList(), is(List.of(CUSTOM_NAME)));
        headers.add(KNOWN);
        assertThat(headers.size(), is(2));
        assertThat(headers.stream().map(Header::headerName).toList(), is(List.of(HeaderNames.CONTENT_TYPE, CUSTOM_NAME)));
        headers.remove(HeaderNames.CONTENT_TYPE);
        assertThat(headers.size(), is(1));
        assertThat(headers.get(CUSTOM_NAME).get(), is("custom"));
        headers.remove(CUSTOM_NAME);
        assertThat(headers.size(), is(0));
    }

    @Test
    void clearAndReuseWorkForEmptyCustomAndKnownHeaders() {
        for (List<Header> initial : List.of(List.<Header>of(), List.of(CUSTOM), List.of(KNOWN, CUSTOM))) {
            var headers = WritableHeaders.create();
            initial.forEach(headers::set);
            headers.clear();
            assertThat(headers.size(), is(0));
            assertThat(headers.contains(HeaderNames.CONTENT_TYPE), is(false));
            assertThat(headers.contains(CUSTOM_NAME), is(false));
            assertThat(headers.stream().toList(), is(List.of()));
            headers.set(KNOWN).set(CUSTOM);
            assertThat(headers.get(HeaderNames.CONTENT_TYPE).get(), is("text/plain"));
            assertThat(headers.get(CUSTOM_NAME).get(), is("custom"));
            assertThat(headers.size(), is(2));
        }
    }

    @Test
    void copiesKeepKnownAndCustomMembershipIndependent() {
        var source = WritableHeaders.create().set(KNOWN).set(CUSTOM);
        var copy = WritableHeaders.create(source);
        source.set(HeaderNames.CONTENT_TYPE, "source").remove(CUSTOM_NAME);
        assertThat(copy.get(HeaderNames.CONTENT_TYPE).allValues(), is(List.of("text/plain")));
        assertThat(copy.get(CUSTOM_NAME).allValues(), is(List.of("custom")));
        copy.set(CUSTOM_NAME, "copy").remove(HeaderNames.CONTENT_TYPE);
        assertThat(source.get(HeaderNames.CONTENT_TYPE).get(), is("source"));
        assertThat(source.contains(CUSTOM_NAME), is(false));
        var emptyCopy = WritableHeaders.create(WritableHeaders.create());
        emptyCopy.from(copy);
        copy.clear();
        assertThat(emptyCopy.contains(HeaderNames.CONTENT_TYPE), is(false));
        assertThat(emptyCopy.get(CUSTOM_NAME).get(), is("copy"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void iteratorSeesFirstKnownHeaderAndExistingCustomHeaders(boolean custom) {
        var headers = WritableHeaders.create();
        if (custom) {
            headers.set(CUSTOM);
        }
        headers.set(KNOWN);
        var iterator = headers.iterator();
        assertThat(iterator.hasNext(), is(true));
        assertThat(iterator.next().headerName(), is(HeaderNames.CONTENT_TYPE));
        if (custom) {
            assertThat(iterator.hasNext(), is(true));
            assertThat(iterator.next().headerName(), is(CUSTOM_NAME));
        }
        assertThat(iterator.hasNext(), is(false));
    }

    @Test
    void trailersWrapKeepsDelegateAliasingAndIndependentInstances() {
        var delegate = WritableHeaders.create();
        var trailers = ServerResponseTrailers.wrap(delegate);
        var separate = ServerResponseTrailers.create();
        assertThat(trailers.set(KNOWN), sameInstance(trailers));
        assertThat(delegate.get(HeaderNames.CONTENT_TYPE).get(), is("text/plain"));
        delegate.set(CUSTOM);
        assertThat(trailers.get(CUSTOM_NAME).get(), is("custom"));
        assertThat(separate.size(), is(0));
        trailers.clear();
        assertThat(delegate.size(), is(0));
        delegate.set(KNOWN);
        assertThat(trailers.get(HeaderNames.CONTENT_TYPE).get(), is("text/plain"));
    }

    @Test
    void unstoredKnownNamesRemainAbsentAfterLowerKnownNameIsSet() {
        var headers = WritableHeaders.create().set(HeaderNames.HOST, "example.test").set(CUSTOM);
        var removed = new AtomicInteger();
        for (var name : List.of(HeaderNames.CONTENT_TYPE, HeaderNames.X_HELIDON_CN)) {
            assertThat(headers.contains(name), is(false));
            assertThat(headers.contains(HeaderValues.create(name, "missing")), is(false));
            assertThat(headers.all(name, () -> List.of("fallback")), is(List.of("fallback")));
            assertThrows(NoSuchElementException.class, () -> headers.get(name));
            headers.remove(name, _ -> removed.incrementAndGet());
        }
        assertThat(removed.get(), is(0));
        assertThat(headers.size(), is(2));
        assertThat(headers.get(HeaderNames.HOST).get(), is("example.test"));
        assertThat(headers.get(CUSTOM_NAME).get(), is("custom"));
    }

    @Test
    void iteratorCreatedBeforeHigherKnownNamesSeesPreservedValuesInOrder() {
        var headers = WritableHeaders.create().set(HeaderNames.HOST, "example.test").set(CUSTOM);
        var iterator = headers.iterator();
        headers.set(KNOWN).set(HeaderNames.X_HELIDON_CN, "peer");
        List<HeaderName> names = new ArrayList<>();
        iterator.forEachRemaining(header -> names.add(header.headerName()));
        assertThat(names, is(List.of(HeaderNames.HOST, HeaderNames.CONTENT_TYPE, HeaderNames.X_HELIDON_CN, CUSTOM_NAME)));
        assertThat(headers.get(HeaderNames.HOST).get(), is("example.test"));
        assertThat(headers.get(HeaderNames.CONTENT_TYPE).get(), is("text/plain"));
        assertThat(headers.get(HeaderNames.X_HELIDON_CN).get(), is("peer"));
        assertThat(headers.get(CUSTOM_NAME).get(), is("custom"));
    }

    @Test
    void copyAndWrappedTrailersKeepMembershipAcrossHigherKnownNamesAndClear() {
        var source = WritableHeaders.create().set(HeaderNames.HOST, "example.test").set(CUSTOM);
        var copy = WritableHeaders.create(source);
        var trailers = ServerResponseTrailers.wrap(source);
        source.set(KNOWN);
        trailers.set(HeaderNames.X_HELIDON_CN, "peer");
        assertThat(copy.contains(HeaderNames.CONTENT_TYPE), is(false));
        assertThat(copy.contains(HeaderNames.X_HELIDON_CN), is(false));
        assertThat(source.get(HeaderNames.X_HELIDON_CN).get(), is("peer"));
        source.clear();
        assertThat(trailers.size(), is(0));
        assertThat(copy.get(HeaderNames.HOST).get(), is("example.test"));
        assertThat(copy.get(CUSTOM_NAME).get(), is("custom"));
        trailers.set(HeaderNames.HOST, "reused.test").set(HeaderNames.X_HELIDON_CN, "reused-peer");
        assertThat(source.get(HeaderNames.HOST).get(), is("reused.test"));
        assertThat(source.get(HeaderNames.X_HELIDON_CN).get(), is("reused-peer"));
    }

    @Test
    void highestKnownNameCanBeTheFirstKnownValue() {
        var headers = WritableHeaders.create().set(HeaderNames.X_HELIDON_CN, "peer");
        headers.set(HeaderNames.HOST, "example.test").set(KNOWN);
        assertThat(headers.get(HeaderNames.X_HELIDON_CN).get(), is("peer"));
        assertThat(headers.get(HeaderNames.HOST).get(), is("example.test"));
        assertThat(headers.get(HeaderNames.CONTENT_TYPE).get(), is("text/plain"));
        headers.remove(HeaderNames.X_HELIDON_CN);
        assertThat(headers.contains(HeaderNames.X_HELIDON_CN), is(false));
        assertThat(headers.size(), is(2));
    }

    @Test
    void knownBoundaryNamesKeepCountValuesAndOrder() {
        var headers = WritableHeaders.create().set(CUSTOM);
        headers.remove(HeaderNames.X_FORWARDED_FOR);
        headers.set(HeaderNames.X_HELIDON_CN, "peer")
                .set(HeaderNames.X_FORWARDED_FOR, "forwarded")
                .set(HeaderNames.X_CONTENT_TYPE_OPTIONS, "nosniff")
                .set(HeaderNames.ACCEPT, "text/plain");
        assertThat(headers.size(), is(5));
        assertThat(headers.stream().map(Header::headerName).toList(),
                   is(List.of(HeaderNames.ACCEPT, HeaderNames.X_CONTENT_TYPE_OPTIONS,
                              HeaderNames.X_FORWARDED_FOR, HeaderNames.X_HELIDON_CN, CUSTOM_NAME)));
        headers.set(HeaderNames.X_CONTENT_TYPE_OPTIONS, "replacement")
                .setIfAbsent(HeaderValues.create(HeaderNames.X_CONTENT_TYPE_OPTIONS, "ignored"))
                .add(HeaderNames.X_CONTENT_TYPE_OPTIONS, "another")
                .add(HeaderNames.X_FORWARDED_FOR, "another")
                .setIfAbsent(HeaderValues.create(HeaderNames.X_FORWARDED_FOR, "ignored"))
                .setIfAbsent(HeaderValues.create(HeaderNames.X_HELIDON_CN, "ignored"));
        assertThat(headers.size(), is(5));
        assertThat(headers.get(HeaderNames.ACCEPT).get(), is("text/plain"));
        assertThat(headers.get(HeaderNames.X_CONTENT_TYPE_OPTIONS).allValues(), is(List.of("replacement", "another")));
        assertThat(headers.get(HeaderNames.X_FORWARDED_FOR).allValues(), is(List.of("forwarded", "another")));
        assertThat(headers.get(HeaderNames.X_HELIDON_CN).get(), is("peer"));
        var removed = new AtomicInteger();
        for (var name : List.of(HeaderNames.ACCEPT, HeaderNames.X_CONTENT_TYPE_OPTIONS,
                                HeaderNames.X_FORWARDED_FOR, HeaderNames.X_HELIDON_CN)) {
            headers.remove(name, _ -> removed.incrementAndGet());
            headers.remove(name, _ -> removed.incrementAndGet());
            assertThat(headers.contains(name), is(false));
        }
        assertThat(removed.get(), is(4));
        assertThat(headers.size(), is(1));
        assertThat(headers.get(CUSTOM_NAME).get(), is("custom"));
    }

    @Test
    void boundaryCopiesFromAndClearKeepMembershipIndependent() {
        var source = WritableHeaders.create().set(CUSTOM);
        var names = List.of(HeaderNames.ACCEPT, HeaderNames.X_CONTENT_TYPE_OPTIONS,
                            HeaderNames.X_FORWARDED_FOR, HeaderNames.X_HELIDON_CN);
        names.forEach(name -> source.set(name, "original"));
        var copy = WritableHeaders.create(source);
        var from = WritableHeaders.create().from(source);
        source.clear();
        names.forEach(name -> source.setIfAbsent(HeaderValues.create(name, "reused")));
        assertThat(source.size(), is(4));
        assertThat(copy.size(), is(5));
        assertThat(from.size(), is(5));
        for (var name : names) {
            assertThat(source.get(name).get(), is("reused"));
            assertThat(copy.get(name).get(), is("original"));
            assertThat(from.get(name).get(), is("original"));
        }
        copy.remove(HeaderNames.X_CONTENT_TYPE_OPTIONS).remove(HeaderNames.X_FORWARDED_FOR);
        from.clear();
        assertThat(copy.size(), is(3));
        assertThat(from.stream().toList(), is(List.of()));
        assertThat(source.size(), is(4));
    }

    @Test
    void boundaryIteratorAdvancesOnlyInNext() {
        var headers = WritableHeaders.create().set(HeaderNames.ACCEPT, "first")
                .set(HeaderNames.X_CONTENT_TYPE_OPTIONS, "low")
                .set(HeaderNames.X_FORWARDED_FOR, "high")
                .set(HeaderNames.X_HELIDON_CN, "last")
                .set(CUSTOM);
        var iterator = headers.iterator();
        assertThat(iterator.hasNext(), is(true));
        assertThat(iterator.hasNext(), is(true));
        assertThat(iterator.next().headerName(), is(HeaderNames.ACCEPT));
        assertThat(iterator.next().headerName(), is(HeaderNames.X_CONTENT_TYPE_OPTIONS));
        assertThat(iterator.hasNext(), is(true));
        assertThat(iterator.hasNext(), is(true));
        assertThat(iterator.next().headerName(), is(HeaderNames.X_FORWARDED_FOR));
        assertThat(iterator.hasNext(), is(true));
        assertThat(iterator.next().headerName(), is(HeaderNames.X_HELIDON_CN));
        assertThat(iterator.hasNext(), is(true));
        assertThat(iterator.next().headerName(), is(CUSTOM_NAME));
        assertThat(iterator.hasNext(), is(false));
        assertThat(iterator.hasNext(), is(false));
        assertThrows(NoSuchElementException.class, iterator::next);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void boundaryIteratorDoesNotRepeatLowNamesWhenHighNamesAreAbsent(boolean reuseHigh) {
        var headers = WritableHeaders.create();
        if (reuseHigh) {
            headers.set(HeaderNames.X_HELIDON_CN, "previous").clear();
        }
        headers.set(HeaderNames.ACCEPT, "first").set(HeaderNames.X_CONTENT_TYPE_OPTIONS, "last");
        var iterator = headers.iterator();
        assertThat(iterator.hasNext(), is(true));
        assertThat(iterator.next().headerName(), is(HeaderNames.ACCEPT));
        assertThat(iterator.hasNext(), is(true));
        assertThat(iterator.next().headerName(), is(HeaderNames.X_CONTENT_TYPE_OPTIONS));
        assertThat(iterator.hasNext(), is(false));

        var reused = headers.iterator();
        assertThat(reused.hasNext(), is(true));
        assertThat(reused.hasNext(), is(true));
        headers.clear().set(HeaderNames.X_FORWARDED_FOR, "reused");
        assertThat(reused.next(), nullValue());
        assertThat(reused.hasNext(), is(true));
        assertThat(reused.next().headerName(), is(HeaderNames.X_FORWARDED_FOR));
        assertThat(reused.hasNext(), is(false));
    }
}
