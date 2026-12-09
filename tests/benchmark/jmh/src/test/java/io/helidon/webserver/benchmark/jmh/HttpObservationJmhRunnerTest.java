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

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import io.helidon.common.Errors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.openjdk.jmh.profile.GCProfiler;
import org.openjdk.jmh.results.format.ResultFormatType;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;

@ResourceLock(value = Resources.SYSTEM_PROPERTIES, mode = ResourceAccessMode.READ)
class HttpObservationJmhRunnerTest {
    @Test
    void run() throws RunnerException, IOException {
        Path baseline = Path.of(System.getProperty("http.observation.jmh.baseline", "http-observation-jmh-baseline.json"));
        boolean reset = Boolean.getBoolean("webserver.jmh.resetBaseline");
        Path resultFile = Path.of(System.getProperty("http.observation.jmh.result", "target/http-observation-jmh.json"));
        JunitJmhRunnerTest.requireBaseline(baseline, reset, List.of(resultFile));
        var results = new Runner(new OptionsBuilder()
                .include(".*(HttpObservationJmhBenchmark|CorsFilterJmhBenchmark).*")
                .forks(Integer.getInteger("http.observation.jmh.forks", 3))
                .threads(Integer.getInteger("http.observation.jmh.threads", 1))
                .warmupIterations(Integer.getInteger("http.observation.jmh.warmupIterations", 5))
                .warmupTime(TimeValue.milliseconds(Long.getLong("http.observation.jmh.iterationMillis", 1000)))
                .measurementIterations(Integer.getInteger("http.observation.jmh.measurementIterations", 8))
                .measurementTime(TimeValue.milliseconds(Long.getLong("http.observation.jmh.iterationMillis", 1000)))
                .jvmArgsAppend("-Xms512m", "-Xmx512m")
                .addProfiler(GCProfiler.class)
                .shouldFailOnError(true)
                .resultFormat(ResultFormatType.JSON)
                .result(resultFile.toString())
                .build()).run();
        var errors = Errors.collector();
        for (var result : results) {
            if (!result.getSecondaryResults().containsKey(BaseLine.ALLOCATION)) {
                errors.fatal(result.getParams().getBenchmark() + " requires the gc.alloc.rate.norm allocation measurement");
            }
        }
        errors.collect().checkValid();
        JunitJmhRunnerTest.verifyResults(baseline, results, reset);
    }
}
