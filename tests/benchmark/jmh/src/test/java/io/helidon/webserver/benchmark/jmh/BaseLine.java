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
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.helidon.common.Errors;

import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.bind.annotation.JsonbVisibility;
import org.eclipse.yasson.FieldAccessStrategy;
import org.eclipse.yasson.YassonConfig;
import org.openjdk.jmh.results.Result;
import org.openjdk.jmh.results.RunResult;

@JsonbVisibility(FieldAccessStrategy.class)
public class BaseLine {

    private static final Jsonb JSON_B = JsonbBuilder.newBuilder()
            .withConfig(new JsonbConfig()
                                .setProperty(YassonConfig.FORMATTING, true)
                                .withNullValues(true).withAdapters())
            .build();

    private String benchmark;
    private PrimaryMetric primaryMetric;
    private String configuration;

    public BaseLine() {
    }

    public BaseLine(String benchmark, double score, String scoreUnit) {
        this.benchmark = benchmark;
        this.primaryMetric = new PrimaryMetric(score, scoreUnit);
    }

    public static BaseLine create(RunResult runResult) {
        return new BaseLine(
                runResult.getParams().getBenchmark(),
                runResult.getPrimaryResult().getScore(),
                runResult.getPrimaryResult().getScoreUnit()
        );
    }

    static BaseLine capture(String benchmark, Result<?> result, String configuration) {
        var baseline = new BaseLine(benchmark, result.getScore(), result.getScoreUnit());
        double[] confidence = result.getScoreConfidence();
        baseline.primaryMetric.lower = confidence[0];
        baseline.primaryMetric.upper = confidence[1];
        baseline.configuration = configuration;
        return baseline;
    }

    public static void save(Path file, Map<String, BaseLine> baseLineMap) throws IOException {
        Path destination = file.toAbsolutePath();
        Path temporary = Files.createTempFile(destination.getParent(), ".jmh-baseline-", ".json");
        try {
            try (var output = Files.newOutputStream(temporary)) {
                JSON_B.toJson(baseLineMap.values(), output);
            }
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException | Error failure) {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException | RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    public static Map<String, BaseLine> load(Path file) throws IOException {
        List<BaseLine> baseLines;
        try (var input = Files.newInputStream(file)) {
            baseLines = JSON_B.fromJson(input, new ArrayList<BaseLine>() { }.getClass().getGenericSuperclass());
        }
        var errors = Errors.collector();
        Map<String, BaseLine> indexed = new LinkedHashMap<>();
        if (baseLines == null) {
            errors.fatal("JMH baseline must contain a list of measurements");
        } else {
            for (BaseLine baseline : baseLines) {
                if (baseline == null || baseline.benchmark == null || baseline.benchmark.isBlank()) {
                    errors.fatal("JMH baseline measurement name is required");
                } else if (indexed.putIfAbsent(baseline.benchmark, baseline) != null) {
                    errors.fatal("JMH baseline measurement names must be unique");
                }
            }
        }
        errors.collect().checkValid();
        return indexed;
    }

    public String getBenchmark() {
        return benchmark;
    }

    public String simpleBenchmarkName() {
        String[] fqdn = getBenchmark().split("\\.");
        return String.format("%s.%s", fqdn[fqdn.length - 2], fqdn[fqdn.length - 1]);
    }

    public PrimaryMetric getPrimaryMetric() {
        return primaryMetric;
    }

    void validateMeasurement(String unit, String expectedConfiguration, Errors.Collector errors) {
        if (!expectedConfiguration.equals(configuration)) {
            errors.fatal(benchmark + " benchmark configuration must match the current run");
        }
        if (primaryMetric == null) {
            errors.fatal(benchmark + " primaryMetric is required");
            return;
        }
        if (!unit.equals(primaryMetric.scoreUnit)) {
            errors.fatal(benchmark + " scoreUnit must be " + unit);
        }
        primaryMetric.validate(benchmark, "B/op".equals(unit), errors);
    }

    String configuration() {
        return configuration;
    }

    @JsonbVisibility(FieldAccessStrategy.class)
    public static class PrimaryMetric {
        private Double score;
        private String scoreUnit;
        private Double lower;
        private Double upper;

        public PrimaryMetric() {
        }

        public PrimaryMetric(double score, String scoreUnit) {
            this.score = score;
            this.scoreUnit = scoreUnit;
        }

        public double getScore() {
            return score;
        }

        public String getScoreUnit() {
            return scoreUnit;
        }

        private static boolean finite(String field, Double value, Errors.Collector errors) {
            if (value == null) {
                errors.fatal(field + " is required");
                return false;
            }
            if (!Double.isFinite(value)) {
                errors.fatal(field + " must be finite");
                return false;
            }
            return true;
        }

        private void validate(String name, boolean zeroAllowed, Errors.Collector errors) {
            boolean scorePresent = finite(name + ".score", score, errors);
            boolean lowerPresent = finite(name + ".lower", lower, errors);
            boolean upperPresent = finite(name + ".upper", upper, errors);
            if (scorePresent && (zeroAllowed ? score < 0 : score <= 0)) {
                errors.fatal(name + (zeroAllowed ? " score must be nonnegative" : " score must be positive"));
            }
            if (scorePresent && lowerPresent && lower > score) {
                errors.fatal(name + " confidence lower bound must not exceed the score");
            }
            if (scorePresent && upperPresent && upper < score) {
                errors.fatal(name + " confidence upper bound must not be less than the score");
            }
        }
    }
}
