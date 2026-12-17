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

package io.helidon.webclient.benchmark.jmh;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static io.helidon.webclient.benchmark.jmh.Http1MultipartTrailersJmhBenchmark.ExchangeState.qualifyTrailerBuffering;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class Http1MultipartTrailersBenchmarkTest {
    @Test
    void qualifiesAfterSplitSingleWrites() {
        var exchanges = new AtomicInteger();
        assertThat(qualifyTrailerBuffering(false, () -> exchanges.incrementAndGet() == 3), is(true));
        assertThat(exchanges.get(), is(3));
    }

    @Test
    void stopsWhenEverySingleWriteIsSplit() {
        var exchanges = new AtomicInteger();
        assertThrows(IllegalStateException.class, () -> qualifyTrailerBuffering(false, () -> {
            exchanges.incrementAndGet();
            return false;
        }));
        assertThat(exchanges.get(), is(3));
    }

    @Test
    void rejectsUnexpectedBufferingImmediatelyForSeparateWrites() {
        var exchanges = new AtomicInteger();
        assertThrows(IllegalStateException.class,
                     () -> qualifyTrailerBuffering(true, () -> exchanges.incrementAndGet() == 1));
        assertThat(exchanges.get(), is(1));
    }
}
