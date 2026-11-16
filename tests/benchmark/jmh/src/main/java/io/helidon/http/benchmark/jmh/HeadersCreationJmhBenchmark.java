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

package io.helidon.http.benchmark.jmh;

import java.util.Arrays;
import java.util.Comparator;

import io.helidon.http.Header;
import io.helidon.http.HeaderName;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.WritableHeaders;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.infra.Blackhole;

public class HeadersCreationJmhBenchmark {
    private static final HeaderName CUSTOM_HEADER = HeaderNames.create("X-Custom");

    @Benchmark
    public WritableHeaders<?> create() {
        return WritableHeaders.create();
    }

    @Benchmark
    public void createAndCheckMissingCustomHeader(Blackhole blackhole) {
        WritableHeaders<?> headers = WritableHeaders.create();
        blackhole.consume(headers.contains(CUSTOM_HEADER));
        blackhole.consume(headers);
    }

    @Benchmark
    public WritableHeaders<?> createAndRemoveMissingCustomHeader() {
        return WritableHeaders.create()
                .remove(CUSTOM_HEADER);
    }

    @Benchmark
    public WritableHeaders<?> createAndClear() {
        return WritableHeaders.create()
                .clear();
    }

    @Benchmark
    public WritableHeaders<?> createWithLayout(LayoutState state) {
        var headers = WritableHeaders.create();
        for (var header : state.headers) {
            headers.set(header);
        }
        return headers;
    }

    @Benchmark
    public int populatedSize(LayoutState state) {
        return state.populated.size();
    }

    @Benchmark
    public void iteratePopulated(LayoutState state, Blackhole blackhole) {
        for (var header : state.populated) {
            blackhole.consume(header);
        }
    }

    @Benchmark
    public WritableHeaders<?> clearAndRefill(LayoutState state) {
        state.reusable.clear();
        for (var header : state.headers) {
            state.reusable.set(header);
        }
        return state.reusable;
    }

    @State(Scope.Thread)
    public static class LayoutState {
        @Param({"request", "response", "growth", "highFirst"})
        private String layout;

        private Header[] headers;
        private WritableHeaders<?> populated;
        private WritableHeaders<?> reusable;

        @Setup
        public void setup() {
            Header host = HeaderValues.createCached(HeaderNames.HOST, "example.test");
            Header contentType = HeaderValues.createCached(HeaderNames.CONTENT_TYPE, "text/plain");
            Header peer = HeaderValues.createCached(HeaderNames.X_HELIDON_CN, "peer");
            headers = switch (layout) {
            case "request" -> new Header[] {host, HeaderValues.createCached(HeaderNames.USER_AGENT, "benchmark-agent")};
            case "response" -> new Header[] {contentType,
                    HeaderValues.createCached(HeaderNames.DATE, "Mon, 01 Jan 2024 00:00:00 GMT"),
                    HeaderValues.createCached(HeaderNames.CONTENT_LENGTH, "13"),
                    HeaderValues.createCached(HeaderNames.SERVER, "Helidon")};
            case "growth" -> new Header[] {host, contentType, peer};
            case "highFirst" -> new Header[] {peer, contentType, host};
            default -> throw new IllegalArgumentException("Unknown header layout: " + layout);
            };

            var created = new HeadersCreationJmhBenchmark().createWithLayout(this);
            var reversed = WritableHeaders.create();
            for (int i = headers.length - 1; i >= 0; i--) {
                reversed.set(headers[i]);
            }
            var expectedOrder = Arrays.stream(headers)
                    .map(Header::headerName)
                    .sorted(Comparator.comparingInt(HeaderName::index))
                    .toList();
            if (created.size() != headers.length
                    || !created.stream().map(Header::headerName).toList().equals(expectedOrder)
                    || !reversed.stream().map(Header::headerName).toList().equals(expectedOrder)) {
                throw new IllegalStateException("Header construction changed values or iteration order for " + layout);
            }
            for (var header : headers) {
                if (!created.get(header.headerName()).get().equals(header.get())
                        || !reversed.get(header.headerName()).get().equals(header.get())) {
                    throw new IllegalStateException("Header construction changed " + header.name());
                }
            }
            populated = WritableHeaders.create(created);
            reusable = WritableHeaders.create(created);
            var benchmark = new HeadersCreationJmhBenchmark();
            benchmark.clearAndRefill(this);
            if (benchmark.populatedSize(this) != headers.length
                    || reusable.size() != headers.length
                    || !populated.stream().map(Header::headerName).toList().equals(expectedOrder)
                    || !reusable.stream().map(Header::headerName).toList().equals(expectedOrder)) {
                throw new IllegalStateException("Populated header operations changed size or order for " + layout);
            }
            for (var header : headers) {
                if (!populated.get(header.headerName()).get().equals(header.get())
                        || !reusable.get(header.headerName()).get().equals(header.get())) {
                    throw new IllegalStateException("Populated header operations changed " + header.name());
                }
            }
            created.clear();
            if (reversed.size() != headers.length || populated.size() != headers.length || reusable.size() != headers.length) {
                throw new IllegalStateException("Header constructions share mutable storage");
            }
            reusable.clear();
            if (reusable.size() != 0 || reusable.iterator().hasNext() || populated.size() != headers.length) {
                throw new IllegalStateException("Clearing reusable headers changed independent populated headers");
            }
            benchmark.clearAndRefill(this);
        }
    }
}
