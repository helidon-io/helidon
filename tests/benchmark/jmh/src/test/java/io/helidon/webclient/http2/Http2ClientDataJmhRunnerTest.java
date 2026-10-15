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

package io.helidon.webclient.http2;

import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.openjdk.jmh.profile.GCProfiler;
import org.openjdk.jmh.results.format.ResultFormatType;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;

class Http2ClientDataJmhRunnerTest {
    @Test
    void run() throws RunnerException {
        String include = System.getProperty("http2.client.data.jmh.include",
                                            "^" + Pattern.quote(Http2ClientDataJmhBenchmark.class.getName()) + ".*$");
        String result = System.getProperty("http2.client.data.jmh.result", "target/http2-client-data-jmh.json");
        Options options = new OptionsBuilder()
                .include(include)
                .forks(Integer.getInteger("http2.client.data.jmh.forks", 3))
                .threads(Integer.getInteger("http2.client.data.jmh.threads", 1))
                .warmupIterations(Integer.getInteger("http2.client.data.jmh.warmupIterations", 5))
                .warmupTime(TimeValue.milliseconds(Integer.getInteger("http2.client.data.jmh.warmupMillis", 1000)))
                .measurementIterations(Integer.getInteger("http2.client.data.jmh.measurementIterations", 8))
                .measurementTime(TimeValue.milliseconds(Integer.getInteger("http2.client.data.jmh.measurementMillis", 1000)))
                .addProfiler(GCProfiler.class)
                .shouldFailOnError(true)
                .resultFormat(ResultFormatType.JSON)
                .result(result)
                .build();
        new Runner(options).run();
    }
}
