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

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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

@ResourceLock(value = Resources.SYSTEM_PROPERTIES, mode = ResourceAccessMode.READ)
public class JunitJmhRunnerTest {

    private static final String ERROR_MARGIN_PERCENT_DEFAULT = "15";
    private static final String ALL_BENCHMARKS = ".*JmhTest";
    private static final String HTTP2_REUSE_BENCHMARK =
            ".*HttpJmhTest.http2MaxConcurrentStreamReuseLargeResponse";
    private static final String HTTP2_FLOW_CONTROL_BENCHMARK = ".*Http2FlowControlJmhTest.*";
    private static final int DEFAULT_THREADS = 8;
    private static final int HTTP2_REUSE_THREADS = 1;

    static Stream<Histogram.Benchmark> httpBenchmarks() throws RunnerException, IOException {
        JmhBaselineFiles.validate();
        Options defaultOptions = optionsBuilder(JmhBaselineFiles.GENERAL_RESULT.toString())
                .include(ALL_BENCHMARKS)
                .exclude(HTTP2_REUSE_BENCHMARK)
                .exclude(HTTP2_FLOW_CONTROL_BENCHMARK)
                .exclude(".*StaticContentPreCompressedJmhTest\\.warmJar.*")
                .exclude(".*Http2ConnectionWriterJmhTest.*")
                .threads(DEFAULT_THREADS)
                .build();

        Options http2ReuseOptions = optionsBuilder(JmhBaselineFiles.HTTP2_REUSE_RESULT.toString())
                .include(HTTP2_REUSE_BENCHMARK)
                .threads(HTTP2_REUSE_THREADS)
                .build();

        Options http2FlowControlOptions = optionsBuilder(JmhBaselineFiles.HTTP2_FLOW_CONTROL_RESULT.toString())
                .include(HTTP2_FLOW_CONTROL_BENCHMARK)
                .build();

        Collection<RunResult> runResults = new ArrayList<>();
        runResults.addAll(new Runner(defaultOptions).run());
        runResults.addAll(new Runner(http2ReuseOptions).run());
        runResults.addAll(new Runner(http2FlowControlOptions).run());

        boolean resetBaseline = Boolean.parseBoolean(System.getProperty("webserver.jmh.resetBaseline", "false"));

        File baseLineFile = JmhBaselineFiles.GENERAL_BASELINE.toFile();
        Map<String, BaseLine> baseLineMap;
        if (resetBaseline || !baseLineFile.exists()) {
            baseLineMap = runResults.stream()
                    .map(BaseLine::create)
                    .collect(Collectors.toMap(BaseLine::getBenchmark, Function.identity()));
        } else {
            baseLineMap = BaseLine.load(baseLineFile.toPath());
        }

        Histogram histogram = Histogram.create(runResults, baseLineMap);

        BaseLine.save(baseLineFile.toPath(), baseLineMap);

        return histogram.benchmarks.stream();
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

    @ParameterizedTest(name = "{0}")
    @MethodSource("httpBenchmarks")
    void renderResult(Histogram.Benchmark benchmark) {
        int errorMargin = Integer.parseInt(System.getProperty("webserver.jmh.errorMargin", ERROR_MARGIN_PERCENT_DEFAULT));
        double errMargin = (benchmark.currentScore() / 100) * errorMargin;
        String errMarginDesc = String.format("%s%%(%.2f)", errorMargin, errMargin);
        assertWithinBudget(benchmark, errMargin, errMarginDesc);
    }

    static void assertWithinBudget(Histogram.Benchmark benchmark, double errMargin, String errMarginDesc) {
        String render = benchmark.render();
        boolean higherIsBetter = benchmark.higherIsBetter();
        MatcherAssert.assertThat(
                "\n" + render + "\n" +
                        benchmark.name() + " regression detected. Error margin " + errMarginDesc,
                higherIsBetter ? benchmark.currentScore() + errMargin : benchmark.currentScore() - errMargin,
                higherIsBetter ? Matchers.greaterThanOrEqualTo(benchmark.baseLineScore())
                        : Matchers.lessThanOrEqualTo(benchmark.baseLineScore()));

        System.out.println(render);

        if (benchmark.regression()) {
            System.out.println("⚠ Still within the error margin " + errMarginDesc);
        }
    }
}
