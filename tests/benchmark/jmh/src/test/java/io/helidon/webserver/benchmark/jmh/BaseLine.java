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
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import io.helidon.common.Errors;

import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.bind.annotation.JsonbVisibility;
import org.eclipse.yasson.FieldAccessStrategy;
import org.eclipse.yasson.YassonConfig;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.results.Result;
import org.openjdk.jmh.results.RunResult;

/**
 * A machine-local, mode- and parameter-specific benchmark baseline. Verification never updates this snapshot.
 * Configuration values are retained for comparison but are not included in validation failures.
 */
@JsonbVisibility(FieldAccessStrategy.class)
public class BaseLine {
    static final String ALLOCATION = "gc.alloc.rate.norm";

    private static final Jsonb JSON_B = JsonbBuilder.newBuilder()
            .withConfig(new JsonbConfig().setProperty(YassonConfig.FORMATTING, true).withNullValues(true))
            .build();

    private String benchmark;
    private Map<String, String> parameters = new TreeMap<>();
    private Map<String, String> configuration = new TreeMap<>();
    private PrimaryMetric primaryMetric;
    private Map<String, PrimaryMetric> secondaryMetrics = new TreeMap<>();

    public BaseLine() {
    }

    public BaseLine(String benchmark, double score, String scoreUnit) {
        this.benchmark = benchmark;
        this.primaryMetric = new PrimaryMetric(score, scoreUnit);
    }

    public static BaseLine create(RunResult result) {
        var baseline = new BaseLine();
        BenchmarkParams params = result.getParams();
        baseline.benchmark = params.getBenchmark();
        params.getParamsKeys().forEach(key -> baseline.parameters.put(key, params.getParam(key)));
        baseline.configuration = configuration(params);
        baseline.primaryMetric = PrimaryMetric.create(result.getPrimaryResult());
        if (result.getSecondaryResults().containsKey(ALLOCATION)) {
            baseline.secondaryMetrics.put(ALLOCATION, PrimaryMetric.create(result.getSecondaryResults().get(ALLOCATION)));
        }
        return baseline;
    }

    public static void save(Path file, Map<String, BaseLine> baselines) throws IOException {
        Path target = file.toAbsolutePath();
        Path temporary = Files.createTempFile(target.getParent(), ".jmh-baseline-", ".json");
        try {
            try (var output = Files.newOutputStream(temporary)) {
                JSON_B.toJson(baselines.values(), output);
            }
            // Refuse non-atomic replacement rather than risking the last reviewed baseline.
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException | Error failure) {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException | RuntimeException | Error cleanup) {
                Throwable original = failure;
                if (cleanup != original) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    public static Map<String, BaseLine> load(Path file) throws IOException {
        try (var input = Files.newInputStream(file)) {
            List<BaseLine> baselines = JSON_B.fromJson(input, new ArrayList<BaseLine>() { }.getClass().getGenericSuperclass());
            return index(baselines);
        }
    }

    static Map<String, BaseLine> index(Collection<BaseLine> baselines) {
        var errors = Errors.collector();
        Map<String, BaseLine> indexed = new LinkedHashMap<>();
        if (baselines.isEmpty()) {
            errors.fatal("benchmark coverage must not be empty");
        }
        for (var baseline : baselines) {
            if (baseline == null) {
                errors.fatal("baseline entries must not be null");
                continue;
            }
            baseline.validate(errors);
            if (baseline.benchmark == null || baseline.parameters == null) {
                continue;
            }
            if (indexed.putIfAbsent(baseline.key(), baseline) != null) {
                errors.fatal("benchmark method, mode, and parameter combination must be unique");
            }
        }
        errors.collect().checkValid();
        return indexed;
    }

    public String getBenchmark() {
        return benchmark;
    }

    public String simpleBenchmarkName() {
        String[] parts = benchmark.split("\\.");
        String name = parts[parts.length - 2] + "." + parts[parts.length - 1];
        name += " [" + configuration.get("mode") + "]";
        return parameters.isEmpty() ? name : name + new TreeMap<>(parameters);
    }

    public PrimaryMetric getPrimaryMetric() {
        return primaryMetric;
    }

    String key() {
        String mode = configuration == null ? "" : configuration.getOrDefault("mode", "");
        return benchmark + " [" + mode + "]" + (parameters.isEmpty() ? "" : JSON_B.toJson(new TreeMap<>(parameters)));
    }

    Map<String, PrimaryMetric> secondaryMetrics() {
        return secondaryMetrics;
    }

    void compatibleWith(BaseLine current, Errors.Collector errors) {
        if (!configuration.keySet().equals(current.configuration.keySet())) {
            errors.fatal("benchmark configuration fields must match; regenerate legacy baselines explicitly");
        }
        configuration.forEach((field, value) -> {
            if (!value.equals(current.configuration.get(field))) {
                errors.fatal("benchmark configuration " + field + " must match the baseline");
            }
        });
        if (!primaryMetric.scoreUnit.equals(current.primaryMetric.scoreUnit)) {
            errors.fatal("benchmark " + benchmark + " primary score unit must match the baseline; "
                                 + "regenerate with webserver.jmh.resetBaseline=true");
        }
        if (!secondaryMetrics.keySet().equals(current.secondaryMetrics.keySet())) {
            errors.fatal("benchmark allocation metric coverage must match the baseline");
        }
        secondaryMetrics.forEach((name, metric) -> {
            var other = current.secondaryMetrics.get(name);
            if (other != null && !metric.scoreUnit.equals(other.scoreUnit)) {
                errors.fatal("benchmark " + name + " score unit must match the baseline");
            }
        });
    }

    private static Map<String, String> configuration(BenchmarkParams params) {
        Map<String, String> config = new TreeMap<>();
        config.put("mode", params.getMode().name());
        config.put("jmhVersion", params.getJmhVersion());
        config.put("jdkVersion", params.getJdkVersion());
        config.put("vmName", params.getVmName());
        config.put("vmVersion", params.getVmVersion());
        config.put("jvmArgs", JSON_B.toJson(params.getJvmArgs()));
        config.put("threads", Integer.toString(params.getThreads()));
        config.put("threadGroups", Arrays.toString(params.getThreadGroups()));
        config.put("forks", Integer.toString(params.getForks()));
        config.put("warmupForks", Integer.toString(params.getWarmupForks()));
        config.put("warmupIterations", Integer.toString(params.getWarmup().getCount()));
        config.put("warmupTime", params.getWarmup().getTime().toString());
        config.put("warmupBatchSize", Integer.toString(params.getWarmup().getBatchSize()));
        config.put("measurementIterations", Integer.toString(params.getMeasurement().getCount()));
        config.put("measurementTime", params.getMeasurement().getTime().toString());
        config.put("measurementBatchSize", Integer.toString(params.getMeasurement().getBatchSize()));
        config.put("operationsPerInvocation", Integer.toString(params.getOpsPerInvocation()));
        config.put("synchronizeIterations", Boolean.toString(params.shouldSynchIterations()));
        return config;
    }

    private void validate(Errors.Collector errors) {
        if (benchmark == null || benchmark.isBlank()) {
            errors.fatal("benchmark method name must not be blank");
        }
        if (parameters == null) {
            errors.fatal("benchmark parameters must not be null");
        }
        if (configuration == null || configuration.isEmpty()) {
            errors.fatal("benchmark configuration metadata is required; regenerate legacy baselines explicitly");
        } else {
            configuration.forEach((key, value) -> {
                if (value == null) {
                    errors.fatal("benchmark configuration " + key + " must not be null");
                }
            });
        }
        if (primaryMetric == null) {
            errors.fatal("benchmark primaryMetric is required");
        } else {
            primaryMetric.validate("primaryMetric", false, errors);
        }
        if (secondaryMetrics == null) {
            errors.fatal("benchmark secondaryMetrics must not be null");
        } else {
            secondaryMetrics.forEach((name, metric) -> {
                if (metric == null) {
                    errors.fatal("benchmark allocation metric must not be null");
                } else {
                    metric.validate(name, true, errors);
                    if (!"B/op".equals(metric.scoreUnit)) {
                        errors.fatal(name + " scoreUnit must be B/op");
                    }
                }
            });
        }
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
            this.lower = score;
            this.upper = score;
        }

        static PrimaryMetric create(Result<?> result) {
            var metric = new PrimaryMetric(result.getScore(), result.getScoreUnit());
            double[] interval = result.getScoreConfidence();
            metric.lower = interval[0];
            metric.upper = interval[1];
            return metric;
        }

        public double getScore() {
            return score;
        }

        public String getScoreUnit() {
            return scoreUnit;
        }

        double lower() {
            return lower;
        }

        double upper() {
            return upper;
        }

        private static void requiredNumber(String field, Double value, Errors.Collector errors) {
            if (value == null) {
                errors.fatal(field + " is required");
            } else if (!Double.isFinite(value)) {
                errors.fatal(field + " must be finite; collect more measurements");
            }
        }

        private void validate(String name, boolean zeroAllowed, Errors.Collector errors) {
            requiredNumber(name + ".score", score, errors);
            requiredNumber(name + ".lower", lower, errors);
            requiredNumber(name + ".upper", upper, errors);
            if (score != null && (zeroAllowed ? score < 0 : score <= 0)) {
                errors.fatal(name + (zeroAllowed ? " score must be nonnegative" : " score must be positive"));
            }
            if (score != null && lower != null && lower > score) {
                errors.fatal(name + " confidence lower bound must not exceed the score");
            }
            if (score != null && upper != null && upper < score) {
                errors.fatal(name + " confidence upper bound must not be less than the score");
            }
            if (scoreUnit == null || scoreUnit.isBlank()) {
                errors.fatal(name + " scoreUnit must not be blank");
            }
        }
    }
}
