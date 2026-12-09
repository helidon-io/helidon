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

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

import io.helidon.common.Errors;

import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.results.RunResult;

public class Histogram {
    private static final String REGRESSION_BAR = "▒";
    private static final String PROGRESSION_BAR = "█";

    final List<Benchmark> benchmarks = new ArrayList<>();
    private int maxLengthLabel;

    public static Histogram create(Collection<RunResult> results, Map<String, BaseLine> baseLineMap) {
        var current = BaseLine.index(results.stream().map(BaseLine::create).toList());
        var errors = Errors.collector();
        if (!current.keySet().equals(baseLineMap.keySet())) {
            errors.fatal("benchmark method/mode/parameter coverage must match the baseline; create or update the baseline explicitly");
        }
        current.forEach((key, value) -> {
            var baseline = baseLineMap.get(key);
            if (baseline != null) {
                baseline.compatibleWith(value, errors);
            }
        });
        errors.collect().checkValid();

        Histogram histogram = new Histogram();
        for (var result : results) {
            var candidate = BaseLine.create(result);
            var baseline = baseLineMap.get(candidate.key());
            histogram.add(baseline.simpleBenchmarkName(), baseline.getPrimaryMetric(), candidate.getPrimaryMetric(),
                          result.getParams().getMode());
            baseline.secondaryMetrics().forEach((name, metric) ->
                    histogram.add(baseline.simpleBenchmarkName() + "." + name, metric,
                                  candidate.secondaryMetrics().get(name), Mode.AverageTime));
        }
        return histogram;
    }

    public Histogram add(String label, double baseLineScore, double currentScore, Mode mode, String scoreUnit) {
        return add(label, new BaseLine.PrimaryMetric(baseLineScore, scoreUnit),
                   new BaseLine.PrimaryMetric(currentScore, scoreUnit), mode);
    }

    public String render(Benchmark b) {
        StringJoiner joiner = new StringJoiner("\n");
        double maxVal = Math.max(b.baseLineScore(), b.currentScore());
        int baseLinePercentage = Math.toIntExact(Math.round(maxVal == 0 ? 0 : b.baseLineScore() * 100 / maxVal));
        int currPercentage = Math.toIntExact(Math.round(maxVal == 0 ? 0 : b.currentScore() * 100 / maxVal));
        String bar = b.regression() ? REGRESSION_BAR : PROGRESSION_BAR;
        joiner.add(String.format("==================== %s", b));
        joiner.add(String.format("%" + maxLengthLabel + "s %s %.3f %s; CI [%.3f, %.3f]",
                                 "Baseline",
                                 bar.repeat(baseLinePercentage),
                                 b.baseLineScore(),
                                 b.scoreUnit(), b.baseline().lower(), b.baseline().upper()));
        joiner.add(String.format("%" + maxLengthLabel + "s %s %.3f %s; CI [%.3f, %.3f]",
                                 "Current",
                                 bar.repeat(currPercentage),
                                 b.currentScore(),
                                 b.scoreUnit(), b.current().lower(), b.current().upper()));
        return joiner.toString();
    }

    private Histogram add(String label, BaseLine.PrimaryMetric baseline, BaseLine.PrimaryMetric current, Mode mode) {
        benchmarks.add(new Benchmark(this, label, baseline, current, mode));
        maxLengthLabel = Math.max(maxLengthLabel, label.length());
        return this;
    }

    record Benchmark(Histogram histogram, String name, BaseLine.PrimaryMetric baseline,
                     BaseLine.PrimaryMetric current, Mode mode) {
        @Override
        public String toString() {
            char sign = regression() ? '-' : '+';
            double maxScore = Math.max(currentScore(), baseLineScore());
            double minScore = Math.min(currentScore(), baseLineScore());
            double percentage = maxScore == 0 ? 0 : (maxScore - minScore) / (maxScore / 100);
            return String.format("%s (%s%.2f%%)", name(), sign, percentage);
        }

        double baseLineScore() {
            return baseline.getScore();
        }

        double currentScore() {
            return current.getScore();
        }

        String scoreUnit() {
            return current.getScoreUnit();
        }

        boolean higherIsBetter() {
            return switch (mode) {
                case Throughput -> true;
                case AverageTime, SampleTime, SingleShotTime -> false;
                case All -> throw new IllegalArgumentException("A benchmark result must have a concrete mode");
            };
        }

        boolean regression() {
            return higherIsBetter() ? currentScore() < baseLineScore() : currentScore() > baseLineScore();
        }

        String render() {
            return histogram.render(this);
        }
    }
}
