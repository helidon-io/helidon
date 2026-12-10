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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import io.helidon.common.Errors;
import io.helidon.webserver.http1.Http1ResponseWriteJmhBenchmark;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.profile.GCProfiler;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.results.format.ResultFormatType;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;

import static org.junit.jupiter.api.Assertions.assertAll;

@ResourceLock(value = Resources.SYSTEM_PROPERTIES, mode = ResourceAccessMode.READ)
class Http1ResponseWriteJmhRunnerTest {
    private static final String PREFIX = "http1.response.write.jmh.";
    private static final String RESET_PROPERTY = PREFIX + "resetBaseline";
    private static final String METHOD = Http1ResponseWriteJmhBenchmark.class.getName() + ".responseWrite";
    private static final String TIME = "ns/op";
    private static final String ALLOCATION = "B/op";
    private static final String ALLOCATION_METRIC = "gc.alloc.rate.norm";
    private static final Map<String, String> EXPECTED_MEASUREMENTS = expectedMeasurements();

    @Test
    void compareResponseWrites() throws IOException, RunnerException {
        Path baselineFile = JmhBaselineFiles.responseWriteBaseline();
        boolean reset = Boolean.getBoolean(RESET_PROPERTY);
        JmhBaselineFiles.validate(baselineFile);
        if (!reset && !Files.isRegularFile(baselineFile)) {
            throw new IllegalStateException("An HTTP/1 response-write baseline is required. Establish it with -D"
                                                    + RESET_PROPERTY + "=true");
        }
        Map<String, BaseLine> baseline = reset ? Map.of() : BaseLine.load(baselineFile);
        var settings = settings();
        var results = new Runner(new OptionsBuilder()
                .include("^" + Pattern.quote(METHOD) + "$")
                .forks(settings.forks())
                .threads(1)
                .warmupIterations(settings.warmups())
                .warmupTime(settings.iterationTime())
                .measurementIterations(settings.measurements())
                .measurementTime(settings.iterationTime())
                .jvmArgsAppend("-Xms512m", "-Xmx512m")
                .addProfiler(GCProfiler.class)
                .shouldFailOnError(true)
                .resultFormat(ResultFormatType.JSON)
                .result(JmhBaselineFiles.RESPONSE_WRITE_RESULT.toString())
                .build()).run();
        var current = measurements(results);
        if (reset) {
            BaseLine.save(baselineFile, current);
            System.out.println("HTTP/1 response-write baseline established for six workloads.");
        } else {
            verify(baseline, current, settings.timeMargin(), settings.allocationMargin());
        }
    }

    static void verify(Map<String, BaseLine> baseline,
                       Map<String, BaseLine> current,
                       double timeMargin,
                       double allocationMargin) {
        var errors = Errors.collector();
        validateCoverage("baseline", baseline.keySet(), errors);
        validateCoverage("current run", current.keySet(), errors);
        for (var entry : EXPECTED_MEASUREMENTS.entrySet()) {
            String name = entry.getKey();
            BaseLine reference = baseline.get(name);
            BaseLine measured = current.get(name);
            if (reference != null && measured != null) {
                reference.validateMeasurement(entry.getValue(), measured.configuration(), errors);
            }
        }
        errors.collect().checkValid();
        var histogram = new Histogram();
        EXPECTED_MEASUREMENTS.forEach((name, unit) -> histogram.add(name,
                                                                    baseline.get(name).getPrimaryMetric().getScore(),
                                                                    current.get(name).getPrimaryMetric().getScore(),
                                                                    Mode.AverageTime,
                                                                    unit));
        assertAll(histogram.benchmarks.stream().map(benchmark -> () -> {
            boolean allocation = ALLOCATION.equals(benchmark.scoreUnit());
            double allowance = allocation ? allocationMargin : benchmark.currentScore() * timeMargin / 100;
            String description = allocation ? allocationMargin + " B/op" : timeMargin + "% of current time";
            JunitJmhRunnerTest.assertWithinBudget(benchmark, allowance, description);
        }));
    }

    private static Map<String, BaseLine> measurements(Collection<RunResult> results) {
        var errors = Errors.collector();
        Map<String, BaseLine> current = new LinkedHashMap<>();
        Set<String> cases = new LinkedHashSet<>();
        for (RunResult result : results) {
            BenchmarkParams params = result.getParams();
            String label = caseName(params.getParam("writeMode"), params.getParam("payloadSize"));
            if (!METHOD.equals(params.getBenchmark()) || params.getMode() != Mode.AverageTime
                    || !EXPECTED_MEASUREMENTS.containsKey(label + " time")) {
                errors.fatal("Unexpected HTTP/1 response-write workload");
                continue;
            }
            if (!cases.add(label)) {
                errors.fatal(label + " was measured more than once");
                continue;
            }
            String configuration = configuration(params);
            current.put(label + " time", BaseLine.capture(label + " time", result.getPrimaryResult(), configuration));
            var allocation = result.getSecondaryResults().get(ALLOCATION_METRIC);
            if (allocation != null) {
                current.put(label + " allocation", BaseLine.capture(label + " allocation", allocation, configuration));
            }
        }
        validateCoverage("current run", current.keySet(), errors);
        current.forEach((name, row) -> row.validateMeasurement(EXPECTED_MEASUREMENTS.get(name), row.configuration(), errors));
        errors.collect().checkValid();
        return current;
    }

    private static void validateCoverage(String source, Set<String> measurements, Errors.Collector errors) {
        for (String expected : EXPECTED_MEASUREMENTS.keySet()) {
            if (!measurements.contains(expected)) {
                errors.fatal(source + " is missing " + expected);
            }
        }
        if (!EXPECTED_MEASUREMENTS.keySet().containsAll(measurements)) {
            errors.fatal(source + " includes unexpected HTTP/1 response-write measurements");
        }
    }

    private static Map<String, String> expectedMeasurements() {
        Map<String, String> measurements = new LinkedHashMap<>();
        for (String mode : List.of("direct", "buffered", "chunked")) {
            for (String size : List.of("32", "16384")) {
                String label = caseName(mode, size);
                measurements.put(label + " time", TIME);
                measurements.put(label + " allocation", ALLOCATION);
            }
        }
        return measurements;
    }

    private static String caseName(String mode, String size) {
        return "HTTP/1 " + mode + " " + size + " B";
    }

    private static String configuration(BenchmarkParams params) {
        return String.join("; ", params.getBenchmark(), params.getMode().name(), params.getJmhVersion(),
                           params.getJdkVersion(), params.getVmName(), params.getVmVersion(), params.getJvmArgs().toString(),
                           Integer.toString(params.getThreads()), Integer.toString(params.getForks()),
                           params.getWarmup().toString(), params.getMeasurement().toString());
    }

    private static Settings settings() {
        var errors = Errors.collector();
        int forks = positiveInt(PREFIX + "forks", "3", errors);
        int warmups = positiveInt(PREFIX + "warmupIterations", "5", errors);
        int measurements = positiveInt(PREFIX + "measurementIterations", "8", errors);
        int millis = positiveInt(PREFIX + "iterationMillis", "1000", errors);
        double timeMargin = margin("webserver.jmh.errorMargin", "15", errors);
        double allocationMargin = margin("webserver.jmh.allocationMargin", "8", errors);
        if (timeMargin >= 100) {
            errors.fatal("webserver.jmh.errorMargin must be less than 100 percent");
        }
        errors.collect().checkValid();
        return new Settings(forks, warmups, measurements, TimeValue.milliseconds(millis), timeMargin, allocationMargin);
    }

    private static int positiveInt(String property, String value, Errors.Collector errors) {
        try {
            int configured = Integer.parseInt(System.getProperty(property, value));
            if (configured > 0) {
                return configured;
            }
        } catch (NumberFormatException _) {
            // Report the invalid property without echoing its value.
        }
        errors.fatal(property + " must be a positive integer");
        return 0;
    }

    private static double margin(String property, String value, Errors.Collector errors) {
        try {
            double configured = Double.parseDouble(System.getProperty(property, value));
            if (Double.isFinite(configured) && configured >= 0) {
                return configured;
            }
        } catch (NumberFormatException _) {
            // Report the invalid property without echoing its value.
        }
        errors.fatal(property + " must be a finite nonnegative number");
        return 0;
    }

    private record Settings(int forks,
                            int warmups,
                            int measurements,
                            TimeValue iterationTime,
                            double timeMargin,
                            double allocationMargin) {
    }
}
