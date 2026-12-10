/*
 * Copyright (c) 2022, 2026 Oracle and/or its affiliates.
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
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.nio.file.InvalidPathException;
import java.util.stream.Stream;

import io.helidon.common.Errors;

import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.results.format.ResultFormatType;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.ChainedOptionsBuilder;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;

import static org.junit.jupiter.api.Assertions.assertAll;

@ResourceLock(value = Resources.SYSTEM_PROPERTIES, mode = ResourceAccessMode.READ)
public class JunitJmhRunnerTest {

    private static final String ALLOCATION_MARGIN_DEFAULT = "8";
    private static final String ERROR_MARGIN_PERCENT_DEFAULT = "15";
    private static final String ALL_BENCHMARKS = ".*JmhTest";
    private static final String HTTP2_REUSE_BENCHMARK =
            ".*HttpJmhTest.http2MaxConcurrentStreamReuseLargeResponse";
    private static final String HTTP2_FLOW_CONTROL_BENCHMARK = ".*Http2FlowControlJmhTest.*";
    private static final int DEFAULT_THREADS = 8;
    private static final int HTTP2_REUSE_THREADS = 1;

    static Stream<Histogram.Benchmark> httpBenchmarks() throws RunnerException, IOException {
        Path baseline = Path.of(System.getProperty("webserver.jmh.baseline", "jmh-baseline.json"));
        boolean reset = Boolean.getBoolean("webserver.jmh.resetBaseline");
        Path result = Path.of("target/benchmark-result.json");
        Path reuseResult = Path.of("target/benchmark-result-http2-reuse.json");
        Path flowControlResult = Path.of("target/benchmark-result-http2-flow-control.json");
        requireBaseline(baseline, reset, List.of(result, reuseResult, flowControlResult));
        Options defaultOptions = optionsBuilder(result.toString())
                .include(ALL_BENCHMARKS)
                .exclude(HTTP2_REUSE_BENCHMARK)
                .exclude(HTTP2_FLOW_CONTROL_BENCHMARK)
                .exclude(".*StaticContentPreCompressedJmhTest\\.warmJar.*")
                .exclude(".*Http2ConnectionWriterJmhTest.*")
                .threads(DEFAULT_THREADS)
                .build();

        Options http2ReuseOptions = optionsBuilder(reuseResult.toString())
                .include(HTTP2_REUSE_BENCHMARK)
                .threads(HTTP2_REUSE_THREADS)
                .build();

        Options http2FlowControlOptions = optionsBuilder(flowControlResult.toString())
                .include(HTTP2_FLOW_CONTROL_BENCHMARK)
                .build();

        Collection<RunResult> runResults = new ArrayList<>();
        runResults.addAll(new Runner(defaultOptions).run());
        runResults.addAll(new Runner(http2ReuseOptions).run());
        runResults.addAll(new Runner(http2FlowControlOptions).run());

        return comparisons(baseline, runResults, reset).stream();
    }

    static void requireBaseline(Path file, boolean reset) {
        if (!reset && !Files.isRegularFile(file)) {
            throw new IllegalStateException("JMH baseline file is required; establish one explicitly with "
                                                    + "-Dwebserver.jmh.resetBaseline=true");
        }
    }

    static void requireBaseline(Path file, boolean reset, Collection<Path> resultFiles) throws IOException {
        var errors = Errors.collector();
        if (!reset && !Files.isRegularFile(file)) {
            errors.fatal("JMH baseline file is required; establish one explicitly with webserver.jmh.resetBaseline=true");
        }
        var baselines = new LinkedHashMap<String, Path>();
        configuredPath(baselines, "webserver.jmh.baseline", "jmh-baseline.json", errors);
        configuredPath(baselines, "http.observation.jmh.baseline", "http-observation-jmh-baseline.json", errors);
        var baselineEntries = new ArrayList<>(baselines.entrySet());
        if (baselineEntries.size() == 2
                && sameFile(baselineEntries.get(0).getValue(), baselineEntries.get(1).getValue())) {
            errors.fatal("webserver.jmh.baseline and http.observation.jmh.baseline must refer to different files");
        }
        addSelectedPath(baselines, "selected JMH baseline", file);
        var outputs = new LinkedHashMap<String, Path>();
        outputs.put("general JMH result", Path.of("target/benchmark-result.json"));
        outputs.put("HTTP/2 reuse JMH result", Path.of("target/benchmark-result-http2-reuse.json"));
        outputs.put("HTTP/2 flow-control JMH result", Path.of("target/benchmark-result-http2-flow-control.json"));
        configuredPath(outputs, "http.observation.jmh.result", "target/http-observation-jmh.json", errors);
        int index = 0;
        for (Path result : resultFiles) {
            addSelectedPath(outputs, "selected JMH result " + index++, result);
        }
        for (var baseline : baselines.entrySet()) {
            for (var output : outputs.entrySet()) {
                if (sameFile(baseline.getValue(), output.getValue())) {
                    errors.fatal(baseline.getKey() + " and " + output.getKey() + " must refer to different files");
                }
            }
        }
        errors.collect().checkValid();
    }

    static Collection<Histogram.Benchmark> comparisons(Path file, Collection<RunResult> results, boolean reset)
            throws IOException {
        requireBaseline(file, reset);
        margins();
        var current = BaseLine.index(results.stream().map(BaseLine::create).toList());
        var baseline = reset ? current : BaseLine.load(file);
        Histogram histogram = Histogram.create(results, baseline);
        if (reset) {
            BaseLine.save(file, current);
            System.out.println("JMH baseline explicitly established; this run is not regression verification.");
        }
        return histogram.benchmarks;
    }

    static void verifyResults(Path file, Collection<RunResult> results, boolean reset) throws IOException {
        var comparisons = comparisons(file, results, reset);
        var runner = new JunitJmhRunnerTest();
        assertAll(comparisons.stream().map(benchmark -> () -> runner.renderResult(benchmark)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("httpBenchmarks")
    void renderResult(Histogram.Benchmark benchmark) {
        String render = benchmark.render();

        Margins margins = margins();
        double errorMargin = margins.percent();
        double allocationMargin = margins.allocation();
        boolean allocation = benchmark.scoreUnit().equals("B/op");
        double errMargin = allocation ? allocationMargin : (benchmark.currentScore() / 100) * errorMargin;
        String errMarginDesc = allocation ? allocationMargin + " B/op" : String.format("%.2f%%(%.2f)", errorMargin, errMargin);
        boolean higherIsBetter = benchmark.higherIsBetter();
        boolean separated = allocation
                ? benchmark.current().lower() > benchmark.baseline().upper() + allocationMargin
                : higherIsBetter
                        ? benchmark.current().upper() * (1 + errorMargin / 100) < benchmark.baseline().lower()
                        : benchmark.current().lower() * (1 - errorMargin / 100) > benchmark.baseline().upper();
        String diagnosis = separated ? " regression detected." : " comparison inconclusive; budget exceeded; repeat measurements.";
        MatcherAssert.assertThat(
                "\n" + render + "\n" + benchmark.name() + diagnosis + " Error margin " + errMarginDesc,
                higherIsBetter ? benchmark.currentScore() + errMargin : benchmark.currentScore() - errMargin,
                higherIsBetter ? Matchers.greaterThanOrEqualTo(benchmark.baseLineScore())
                        : Matchers.lessThanOrEqualTo(benchmark.baseLineScore()));

        System.out.println(render);

        if (benchmark.regression()) {
            System.out.println("⚠ Still within the error margin " + errMarginDesc);
        }
    }

    private static void configuredPath(Map<String, Path> paths, String key, String defaultValue,
                                       Errors.Collector errors) {
        try {
            paths.put(key, Path.of(System.getProperty(key, defaultValue)));
        } catch (InvalidPathException _) {
            errors.fatal(key + " must identify a valid file path");
        }
    }

    private static void addSelectedPath(Map<String, Path> paths, String name, Path selected) throws IOException {
        for (Path existing : paths.values()) {
            if (sameFile(existing, selected)) {
                return;
            }
        }
        paths.put(name, selected);
    }

    private static boolean sameFile(Path first, Path second) throws IOException {
        return canonical(first).equals(canonical(second))
                || (Files.exists(first) && Files.exists(second) && Files.isSameFile(first, second));
    }

    private static Path canonical(Path file) throws IOException {
        // Resolve existing symlinks before normalizing '..', including when the output does not exist yet.
        Path path = file.toAbsolutePath();
        Path existing = path;
        while (!Files.exists(existing)) {
            existing = existing.getParent();
        }
        return existing.toRealPath().resolve(existing.relativize(path)).normalize();
    }

    private static Margins margins() {
        var errors = Errors.collector();
        double percent = margin("webserver.jmh.errorMargin", ERROR_MARGIN_PERCENT_DEFAULT, true, errors);
        double allocation = margin("webserver.jmh.allocationMargin", ALLOCATION_MARGIN_DEFAULT, false, errors);
        errors.collect().checkValid();
        return new Margins(percent, allocation);
    }

    private static double margin(String key, String defaultValue, boolean percentage, Errors.Collector errors) {
        double value = Double.NaN;
        try {
            value = Double.parseDouble(System.getProperty(key, defaultValue));
        } catch (NumberFormatException _) {
            // Report the constraint without echoing the rejected property value.
        }
        if (!Double.isFinite(value)) {
            errors.fatal(key + " must be a finite number");
        }
        if (value < 0) {
            errors.fatal(key + " must be nonnegative");
        }
        if (percentage && value >= 100) {
            errors.fatal(key + " must be less than 100 percent");
        }
        return value;
    }

    private static ChainedOptionsBuilder optionsBuilder(String resultFile) {
        return new OptionsBuilder()
                .forks(1)
                .shouldFailOnError(true)
                .resultFormat(ResultFormatType.JSON)
                .result(resultFile)
                .warmupIterations(10)
                .warmupTime(TimeValue.seconds(1))
                .measurementIterations(8)
                .measurementTime(TimeValue.seconds(2));
    }

    private record Margins(double percent, double allocation) {
    }
}
