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

package io.helidon.config;

import java.util.regex.Pattern;

import io.helidon.webserver.observe.config.ConfigObserveJmhBenchmark;

import org.junit.jupiter.api.Test;
import org.openjdk.jmh.profile.GCProfiler;
import org.openjdk.jmh.results.format.ResultFormatType;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;

class ConfigurationJmhRunnerTest {
    private static final boolean SMOKE = Boolean.getBoolean("configuration.jmh.smoke");

    @Test
    void runSourceBenchmarks() throws RunnerException {
        var options = options("sources")
                .include("^" + Pattern.quote(ConfigSourcesJmhBenchmark.class.getName())
                                 + "\\.(mapLoad|mapUnchangedPoll)$")
                .threads(1)
                .addProfiler(GCProfiler.class);
        if (SMOKE) {
            options.param("mapSize", "16");
        }
        new Runner(options.build()).run();
    }

    @Test
    void runConcurrentChangesBenchmark() throws RunnerException {
        var options = options("changes")
                .include("^" + Pattern.quote(ConfigChangesJmhBenchmark.class.getName()) + "\\.partialUpdates$")
                .threads(2)
                .addProfiler(GCProfiler.class);
        if (SMOKE) {
            options.param("propertyCount", "16");
        }
        new Runner(options.build()).run();
    }

    @Test
    void runClasspathIncludesBenchmark() throws RunnerException {
        var options = options("classpath")
                .include("^" + Pattern.quote(ClasspathIncludesJmhBenchmark.class.getName()) + "\\.createAllAndReadIncludes$")
                .threads(1)
                .addProfiler(GCProfiler.class);
        if (SMOKE) {
            options.param("jarCount", "1", "16")
                    .param("includeCount", "1");
        }
        new Runner(options.build()).run();
    }

    @Test
    void runObserveBenchmarks() throws RunnerException {
        var options = options("observe")
                .include("^" + Pattern.quote(ConfigObserveJmhBenchmark.class.getName()) + "\\.(warmValue|coldValue)$")
                .threads(1);
        if (SMOKE) {
            options.param("key", "server.port");
        }
        // Cold invocation fixtures allocate a client outside the measured lookup, so omit the allocation profiler.
        new Runner(options.build()).run();
    }

    private static OptionsBuilder options(String name) {
        var options = new OptionsBuilder();
        options.forks(Integer.getInteger("configuration.jmh.forks", SMOKE ? 1 : 3))
                .warmupIterations(Integer.getInteger("configuration.jmh.warmupIterations", SMOKE ? 1 : 5))
                .warmupTime(TimeValue.milliseconds(Long.getLong("configuration.jmh.warmupMillis", SMOKE ? 100 : 500)))
                .measurementIterations(Integer.getInteger("configuration.jmh.measurementIterations", SMOKE ? 1 : 8))
                .measurementTime(TimeValue.milliseconds(Long.getLong("configuration.jmh.measurementMillis", SMOKE ? 100 : 1_000)))
                .shouldFailOnError(true)
                .resultFormat(ResultFormatType.JSON)
                .result(System.getProperty("configuration.jmh." + name + ".result",
                                           "target/configuration-" + name + "-jmh.json"));
        return options;
    }
}
