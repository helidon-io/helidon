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
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ServerResponseTrailersStorageTest {
    private static final HeaderName CUSTOM_NAME = HeaderNames.create("x-trailer-storage-test");
    private static final Header KNOWN = HeaderValues.create(HeaderNames.CONTENT_TYPE, "text/plain");

    @Test
    void emptyReadsAndRemovalKeepTrailersUsableForLaterWrites() {
        var trailers = ServerResponseTrailers.create();
        var removed = new AtomicInteger();
        assertThat(trailers.size(), is(0));
        assertThat(trailers.contains(HeaderNames.CONTENT_TYPE), is(false));
        assertThat(trailers.contains(KNOWN), is(false));
        assertThat(trailers.all(CUSTOM_NAME, () -> List.of("fallback")), is(List.of("fallback")));
        assertThat(trailers.acceptedTypes(), is(List.of()));
        assertThrows(NoSuchElementException.class, () -> trailers.get(HeaderNames.CONTENT_TYPE));
        assertThat(trailers.remove(HeaderNames.CONTENT_TYPE, _ -> removed.incrementAndGet()), sameInstance(trailers));
        assertThat(removed.get(), is(0));
        assertThat(trailers.clear(), sameInstance(trailers));
        assertThat(trailers.setIfAbsent(KNOWN), sameInstance(trailers));
        assertThat(trailers.get(HeaderNames.CONTENT_TYPE).get(), is("text/plain"));
    }

    @Test
    void clearAndReusePreserveWrapperAndIndependentInstances() {
        var trailers = ServerResponseTrailers.create();
        var separate = ServerResponseTrailers.create();
        assertThat(trailers.add(KNOWN), sameInstance(trailers));
        trailers.set(CUSTOM_NAME, "custom");
        assertThat(trailers.size(), is(2));
        assertThat(separate.size(), is(0));
        assertThat(trailers.clear(), sameInstance(trailers));
        assertThat(trailers.size(), is(0));
        assertThat(trailers.stream().toList(), is(List.of()));
        assertThat(trailers.from(WritableHeaders.create().set(KNOWN)), sameInstance(trailers));
        var iterator = trailers.iterator();
        assertThat(iterator.hasNext(), is(true));
        assertThat(iterator.next().get(), is("text/plain"));
        assertThat(iterator.hasNext(), is(false));
        assertThat(trailers.remove(HeaderNames.CONTENT_TYPE), sameInstance(trailers));
        assertThat(trailers.size(), is(0));
    }

    @Test
    @Timeout(10)
    void concurrentEmptyReadsPermitSubsequentKnownHeaderInsertion() throws Exception {
        var trailers = ServerResponseTrailers.create();
        CountDownLatch ready = new CountDownLatch(12);
        CountDownLatch release = new CountDownLatch(1);
        List<FutureTask<Iterator<Header>>> readers = new ArrayList<>();
        List<Iterator<Header>> iterators = new ArrayList<>();
        try {
            for (int i = 0; i < 12; i++) {
                FutureTask<Iterator<Header>> reader = new FutureTask<>(() -> {
                    ready.countDown();
                    assertThat(release.await(5, TimeUnit.SECONDS), is(true));
                    return trailers.iterator();
                });
                readers.add(reader);
                Thread.ofVirtual().start(reader);
            }
            assertThat(ready.await(5, TimeUnit.SECONDS), is(true));
            release.countDown();
            for (var reader : readers) {
                iterators.add(reader.get(5, TimeUnit.SECONDS));
            }
            for (var iterator : iterators) {
                assertThat(iterator.hasNext(), is(false));
                assertThrows(NoSuchElementException.class, iterator::next);
            }
            // Mutations start only after all concurrent reads and backing initialization have completed.
            trailers.set(KNOWN);
            assertThat(trailers.get(HeaderNames.CONTENT_TYPE).get(), is("text/plain"));
            assertThat(trailers.stream().map(Header::headerName).toList(), is(List.of(HeaderNames.CONTENT_TYPE)));
        } finally {
            release.countDown();
            for (var reader : readers) {
                reader.get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void createFromExistingCopiesMembershipBeforeFirstTrailerRead() {
        var source = WritableHeaders.create().set(KNOWN).set(CUSTOM_NAME, "original");
        var trailers = ServerResponseTrailers.create(source);
        source.clear();
        source.set(HeaderNames.CONTENT_TYPE, "source").set(CUSTOM_NAME, "replacement");
        assertThat(trailers.get(HeaderNames.CONTENT_TYPE).get(), is("text/plain"));
        assertThat(trailers.get(CUSTOM_NAME).get(), is("original"));
        trailers.clear();
        assertThat(source.get(HeaderNames.CONTENT_TYPE).get(), is("source"));
        assertThat(source.get(CUSTOM_NAME).get(), is("replacement"));
    }

    @Test
    void wrappingRetainsAliasingBeforeFirstOperationAndAfterClear() {
        var source = WritableHeaders.create();
        var trailers = ServerResponseTrailers.wrap(source);
        source.set(KNOWN);
        assertThat(trailers.get(HeaderNames.CONTENT_TYPE).get(), is("text/plain"));
        assertThat(trailers.set(CUSTOM_NAME, "custom"), sameInstance(trailers));
        assertThat(source.get(CUSTOM_NAME).get(), is("custom"));
        source.clear();
        assertThat(trailers.size(), is(0));
        trailers.set(KNOWN);
        assertThat(source.get(HeaderNames.CONTENT_TYPE).get(), is("text/plain"));
    }

    @Test
    void nullExistingCopyFailsImmediatelyAndNullWrappedDelegateFailsOnUse() {
        assertThrows(NullPointerException.class, () -> ServerResponseTrailers.create((Headers) null));
        var trailers = ServerResponseTrailers.wrap(null);
        assertThrows(NullPointerException.class, trailers::size);
    }
}
