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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import io.helidon.common.Errors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.IterationParams;
import org.openjdk.jmh.results.AggregationPolicy;
import org.openjdk.jmh.results.AverageTimeResult;
import org.openjdk.jmh.results.BenchmarkResult;
import org.openjdk.jmh.results.IterationResult;
import org.openjdk.jmh.results.IterationResultMetaData;
import org.openjdk.jmh.results.ResultRole;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.results.ScalarResult;
import org.openjdk.jmh.results.ThroughputResult;
import org.openjdk.jmh.runner.IterationType;
import org.openjdk.jmh.runner.WorkloadParams;
import org.openjdk.jmh.runner.options.TimeValue;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class JmhBaselineTest {
    private static final String NAME = "io.helidon.benchmark.Filter.dispatch";

    @TempDir
    Path directory;

    private String originalErrorMargin;
    private String originalAllocationMargin;

    @BeforeEach
    void setMargins() {
        originalErrorMargin = System.getProperty("webserver.jmh.errorMargin");
        originalAllocationMargin = System.getProperty("webserver.jmh.allocationMargin");
        System.setProperty("webserver.jmh.errorMargin", "15");
        System.setProperty("webserver.jmh.allocationMargin", "8");
    }

    @AfterEach
    void restoreMargins() {
        restore("webserver.jmh.errorMargin", originalErrorMargin);
        restore("webserver.jmh.allocationMargin", originalAllocationMargin);
    }

    @Test
    void retainParameterizedBaselinesAndLabels() throws Exception {
        var zero = sample(100, 100, "0", 1);
        var sixteen = sample(200, 100, "16", 1);
        Path file = directory.resolve("baseline.json");
        BaseLine.save(file, Map.of("zero", BaseLine.create(zero), "sixteen", BaseLine.create(sixteen)));
        var baselines = BaseLine.load(file);
        assertThat(baselines.size(), is(2));
        var comparisons = Histogram.create(List.of(zero, sixteen), baselines).benchmarks;
        assertThat(comparisons.size(), is(4));
        assertThat(comparisons.getFirst().name(), containsString("filterCount=0"));
        assertThat(comparisons.get(2).name(), containsString("filterCount=16"));
        assertThat(comparisons.get(2).baseLineScore(), is(200.0));
    }

    @Test
    void retainSeparateModesForTheSameParameterizedMethod() throws Exception {
        var average = sample(100, 100, "16", 1, 0, Mode.AverageTime);
        var throughput = sample(100, 100, "16", 1, 0, Mode.Throughput);
        Path file = directory.resolve("mixed-modes.json");
        BaseLine.save(file, Map.of("average", BaseLine.create(average), "throughput", BaseLine.create(throughput)));
        var baselines = BaseLine.load(file);
        assertThat(baselines.size(), is(2));
        var comparisons = Histogram.create(List.of(average, throughput), baselines).benchmarks;
        assertThat(comparisons.size(), is(4));
        assertThat(comparisons.getFirst().mode(), is(Mode.AverageTime));
        assertThat(comparisons.get(2).mode(), is(Mode.Throughput));
        assertThat(comparisons.getFirst().name(), containsString("AverageTime"));
        assertThat(comparisons.get(2).name(), containsString("Throughput"));
    }

    @Test
    void rejectMissingBaselineInsteadOfAcceptingCurrentResults() {
        assertThrows(Errors.ErrorMessagesException.class,
                     () -> Histogram.create(List.of(sample(100, 100, null, 1)), new HashMap<>()));
    }

    @Test
    void rejectDuplicateCandidateCases() {
        var result = sample(100, 100, null, 1);
        assertThrows(Errors.ErrorMessagesException.class,
                     () -> Histogram.create(List.of(result, result), baseline(result)));
    }

    @Test
    void rejectMissingCandidateCases() {
        assertThrows(Errors.ErrorMessagesException.class,
                     () -> Histogram.create(List.of(), baseline(sample(100, 100, null, 1))));
    }

    @Test
    void rejectDifferentMeasurementConfiguration() {
        var old = sample(100, 100, null, 1);
        var current = sample(100, 100, null, 2);
        var error = assertThrows(Errors.ErrorMessagesException.class,
                                () -> Histogram.create(List.of(current), baseline(old)));
        assertThat(error.getMessage(), containsString("threads"));
    }

    @Test
    void compareAllocationAlongsideTiming() {
        var old = sample(100, 100, null, 1);
        var current = sample(100, 120, null, 1);
        var comparisons = Histogram.create(List.of(current), baseline(old)).benchmarks;
        assertThat(comparisons.size(), is(2));
        var runner = new JunitJmhRunnerTest();
        runner.renderResult(comparisons.getFirst());
        var error = assertThrows(AssertionError.class, () -> runner.renderResult(comparisons.getLast()));
        assertThat(error.getMessage(), containsString("gc.alloc.rate.norm"));
        assertThat(error.getMessage(), containsString("B/op"));
    }

    @Test
    void rejectNonFiniteTiming() {
        assertThrows(Errors.ErrorMessagesException.class,
                     () -> Histogram.create(List.of(sample(Double.NaN, 100, null, 1)),
                                            baseline(sample(100, 100, null, 1))));
    }

    @Test
    void requireExplicitBaselineCreationAndNeverRewriteOnVerification() throws Exception {
        Path file = directory.resolve("reviewed-baseline.json");
        var result = sample(100, 100, null, 1);
        assertThrows(IllegalStateException.class, () -> JunitJmhRunnerTest.comparisons(file, List.of(result), false));
        assertThat(Files.exists(file), is(false));
        JunitJmhRunnerTest.verifyResults(file, List.of(result), true);
        String established = Files.readString(file);
        JunitJmhRunnerTest.verifyResults(file, List.of(result), false);
        assertThat(Files.readString(file), is(established));
        assertThrows(AssertionError.class,
                     () -> JunitJmhRunnerTest.verifyResults(file, List.of(sample(200, 120, null, 1)), false));
        assertThat(Files.readString(file), is(established));
    }

    @Test
    void distinguishInconclusiveOverBudgetMeasurements() {
        var old = sample(100, 100, null, 1);
        var current = sample(125, 100, null, 1, 50);
        var comparison = Histogram.create(List.of(current), baseline(old)).benchmarks.getFirst();
        var error = assertThrows(AssertionError.class, () -> new JunitJmhRunnerTest().renderResult(comparison));
        assertThat(error.getMessage(), containsString("inconclusive"));
        assertThat(error.getMessage(), not(containsString("regression detected")));
    }

    @Test
    void allowZeroAllocationWithoutNaNRendering() {
        var result = sample(100, 0, null, 1);
        var comparisons = Histogram.create(List.of(result), baseline(result)).benchmarks;
        var allocation = comparisons.getLast();
        new JunitJmhRunnerTest().renderResult(allocation);
        assertThat(allocation.render(), not(containsString("NaN")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"NaN", "Infinity", "-1", "100", "sensitive-rejected-text"})
    void validateIndependentMarginsWithoutEchoingValues(String invalid) {
        String oldTime = System.getProperty("webserver.jmh.errorMargin");
        String oldAllocation = System.getProperty("webserver.jmh.allocationMargin");
        try {
            System.setProperty("webserver.jmh.errorMargin", invalid);
            System.setProperty("webserver.jmh.allocationMargin", "-1");
            var comparison = new Histogram().add("fixture", 100, 100, Mode.AverageTime, "ns/op").benchmarks.getFirst();
            var error = assertThrows(Errors.ErrorMessagesException.class,
                                     () -> new JunitJmhRunnerTest().renderResult(comparison));
            assertThat(error.getMessage(), containsString("webserver.jmh.errorMargin"));
            assertThat(error.getMessage(), containsString("webserver.jmh.allocationMargin"));
            assertThat(error.getMessage(), not(containsString("sensitive-rejected-text")));
        } finally {
            restore("webserver.jmh.errorMargin", oldTime);
            restore("webserver.jmh.allocationMargin", oldAllocation);
        }
    }

    @Test
    void reportIndependentMalformedBaselineConstraints() throws Exception {
        Path file = directory.resolve("invalid-baseline.json");
        Files.writeString(file, """
                [{"benchmark":"io.helidon.benchmark.Filter.dispatch", "parameters": null,
                  "configuration": null, "primaryMetric": null, "secondaryMetrics": null}]
                """);
        var error = assertThrows(Errors.ErrorMessagesException.class, () -> BaseLine.load(file));
        assertThat(error.getMessage(), containsString("parameters must not be null"));
        assertThat(error.getMessage(), containsString("configuration metadata is required"));
        assertThat(error.getMessage(), containsString("primaryMetric is required"));
        assertThat(error.getMessage(), containsString("secondaryMetrics must not be null"));
    }

    private static void restore(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }

    private static Map<String, BaseLine> baseline(RunResult result) {
        var baseline = BaseLine.create(result);
        return new HashMap<>(Map.of(baseline.key(), baseline));
    }

    private static RunResult sample(double nanos, double allocation, String filterCount, int threads) {
        return sample(nanos, allocation, filterCount, threads, 0);
    }

    private static RunResult sample(double nanos, double allocation, String filterCount, int threads, double spread) {
        return sample(nanos, allocation, filterCount, threads, spread, Mode.AverageTime);
    }

    private static RunResult sample(double nanos, double allocation, String filterCount, int threads, double spread, Mode mode) {
        var warmup = new IterationParams(IterationType.WARMUP, 2, TimeValue.seconds(1), 1);
        var measurement = new IterationParams(IterationType.MEASUREMENT, 4, TimeValue.seconds(1), 1);
        var workload = new WorkloadParams();
        if (filterCount != null) {
            workload.put("filterCount", filterCount, 0);
        }
        var params = new BenchmarkParams(NAME, NAME, false, threads, new int[] {threads}, List.of(),
                                         1, 0, warmup, measurement, mode, workload, TimeUnit.NANOSECONDS, 1,
                                         "java", List.of("-Xmx512m"), "test", "test", "test", "test", TimeValue.seconds(1));
        var iterations = new ArrayList<IterationResult>();
        for (int i = 0; i < 4; i++) {
            var iteration = new IterationResult(params, measurement, new IterationResultMetaData(1, 1));
            double value = nanos + (i % 2 == 0 ? spread : -spread);
            if (mode == Mode.Throughput) {
                iteration.addResult(new ThroughputResult(ResultRole.PRIMARY, NAME, value * 1000, 1000, TimeUnit.NANOSECONDS));
            } else {
                iteration.addResult(new AverageTimeResult(ResultRole.PRIMARY, NAME, 1000 / value, 1000, TimeUnit.NANOSECONDS));
            }
            iteration.addResult(new ScalarResult("gc.alloc.rate.norm", allocation, "B/op", AggregationPolicy.AVG));
            iterations.add(iteration);
        }
        return new RunResult(params, List.of(new BenchmarkResult(params, iterations)));
    }
}
