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

import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.profile.GCProfiler;
import org.openjdk.jmh.results.format.ResultFormatType;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;

class Http2ServerWriterJmhRunnerTest {
    private static final String PREFIX = "http2.server.writer.jmh.";

    @Test
    void compareServerWriter() throws RunnerException {
        String result = System.getProperty(PREFIX + "result", "target/http2-server-writer-jmh");
        String heap = System.getProperty(PREFIX + "heap", "1g");
        for (Mode mode : new Mode[] {Mode.Throughput, Mode.SampleTime}) {
            var options = new OptionsBuilder()
                    .include("^" + Pattern.quote(HttpJmhTest.class.getName() + ".http2MultiplexedSmallResponse") + "$")
                    .param("maxConcurrentStreams", "1", "64")
                    .threads(Integer.getInteger(PREFIX + "threads", 8))
                    .forks(Integer.getInteger(PREFIX + "forks", 3))
                    .warmupIterations(Integer.getInteger(PREFIX + "warmupIterations", 5))
                    .warmupTime(TimeValue.milliseconds(Integer.getInteger(PREFIX + "warmupMillis", 2000)))
                    .measurementIterations(Integer.getInteger(PREFIX + "measurementIterations", 8))
                    .measurementTime(TimeValue.milliseconds(Integer.getInteger(PREFIX + "measurementMillis", 3000)))
                    .jvmArgsAppend("-Xms" + heap, "-Xmx" + heap)
                    .mode(mode)
                    .timeUnit(mode == Mode.Throughput ? TimeUnit.SECONDS : TimeUnit.MICROSECONDS)
                    .addProfiler(GCProfiler.class)
                    .shouldFailOnError(true)
                    .resultFormat(ResultFormatType.JSON)
                    .result(result + "-" + mode.shortLabel() + ".json")
                    .output(result + "-" + mode.shortLabel() + ".log")
                    .build();
            new Runner(options).run();
        }
    }
}
