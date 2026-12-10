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

package io.helidon.webserver.benchmark.jmh;

import io.helidon.webserver.cors.CorsFilterJmhBenchmark;
import io.helidon.webserver.http1.HttpObservationJmhBenchmark;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;

class HttpObservationBenchmarkTest {
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 4, 16})
    void filtersCompleteEveryInvocation(int count) throws Exception {
        var state = new HttpObservationJmhBenchmark.FilterState();
        state.filterCount = count;
        state.setup();
        var benchmark = new HttpObservationJmhBenchmark();
        long expected = benchmark.filterDispatch(state);
        assertThat(expected, greaterThan(0L));
        for (int i = 0; i < 10; i++) {
            assertThat(benchmark.filterDispatch(state), is(expected));
        }
    }

    @ParameterizedTest
    @CsvSource({"direct, 32", "direct, 16384", "buffered, 32", "buffered, 16384", "chunked, 32", "chunked, 16384"})
    void writesCompleteEveryInvocation(String mode, int size) throws Exception {
        var state = new HttpObservationJmhBenchmark.ResponseState();
        state.mode = mode;
        state.payloadSize = size;
        state.setup();
        var benchmark = new HttpObservationJmhBenchmark();
        long expected = benchmark.responseWrite(state);
        assertThat(expected, greaterThan(0L));
        for (int i = 0; i < 10; i++) {
            assertThat(benchmark.responseWrite(state), is(expected));
        }
    }

    @ParameterizedTest
    @CsvSource({"https://example.com, false", "https://example.com, true",
                "https://example.com:443, false", "https://example.com:443, true"})
    void allowedPreflightCompletesEveryInvocation(String origin, boolean existingListener) {
        var benchmark = new CorsFilterJmhBenchmark();
        benchmark.origin = origin;
        benchmark.existingListener = existingListener;
        benchmark.setup();
        long expected = benchmark.allowedOptions();
        assertThat(expected, greaterThan(0L));
        for (int i = 0; i < 10; i++) {
            assertThat(benchmark.allowedOptions(), is(expected));
        }
    }

}
