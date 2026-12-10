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

import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import io.helidon.http.http2.Http2HeadersJmhBenchmark;

import org.junit.jupiter.api.Test;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.profile.GCProfiler;
import org.openjdk.jmh.results.format.ResultFormatType;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;

class Http2HeadersJmhRunnerTest {
    @Test
    void runExactBenchmarks() throws RunnerException {
        String include = System.getProperty("http2.headers.jmh.include",
                                            "^" + Pattern.quote(Http2HeadersJmhBenchmark.class.getName())
                                                    + "\\.(decodeRequest|decodeResponse|decodeRequestTrailers|"
                                                    + "decodeResponseTrailers|validateScheme)$");
        Options options = new OptionsBuilder()
                .include(include)
                .threads(1)
                .forks(Integer.getInteger("http2.headers.jmh.forks", 3))
                .warmupIterations(Integer.getInteger("http2.headers.jmh.warmupIterations", 3))
                .warmupTime(TimeValue.milliseconds(Long.getLong("http2.headers.jmh.warmupMillis", 500)))
                .measurementIterations(Integer.getInteger("http2.headers.jmh.measurementIterations", 5))
                .measurementTime(TimeValue.milliseconds(Long.getLong("http2.headers.jmh.measurementMillis", 1_000)))
                .mode(Mode.AverageTime)
                .timeUnit(TimeUnit.NANOSECONDS)
                .jvmArgsAppend("-Xms512m", "-Xmx512m", "-XX:+UseG1GC",
                               "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"))
                .addProfiler(GCProfiler.class)
                .shouldFailOnError(true)
                .resultFormat(ResultFormatType.JSON)
                .result(System.getProperty("http2.headers.jmh.result", "target/http2-headers-jmh.json"))
                .build();
        new Runner(options).run();
    }
}
