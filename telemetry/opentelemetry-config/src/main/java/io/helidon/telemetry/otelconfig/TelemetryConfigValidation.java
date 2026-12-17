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

package io.helidon.telemetry.otelconfig;

import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import io.helidon.common.Errors;
import io.helidon.config.Config;
import io.helidon.config.ConfigException;
import io.helidon.config.ConfigValue;

import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.sdk.common.InternalTelemetryVersion;
import io.opentelemetry.sdk.common.export.MemoryMode;

final class TelemetryConfigValidation {
    private TelemetryConfigValidation() {
    }

    static void validate(Config config) {
        var errors = Errors.collector();
        read(config.get("service")::asString, "service", "must be a string", errors);
        for (var key : List.of("enabled", "global", "registered")) {
            read(config.get(key)::asBoolean, key, "must be a boolean", errors);
        }
        validatePropagators(config.get("propagators"), errors);

        var tracing = config.get("signals.tracing");
        validateSampler(tracing.get("sampler"), errors);
        validateLimits(tracing.get("span-limits"), "signals.tracing.span-limits",
                       List.of("max-attributes", "max-events", "max-links", "max-attributes-per-event",
                               "max-attributes-per-link", "max-attribute-value-length"), errors);
        var traceExporters = validateExporters(tracing, "signals.tracing", SpanExporterType.OTLP, errors);
        validateProcessors(tracing, "signals.tracing", traceExporters, errors);

        var metrics = config.get("signals.metrics");
        var metricExporters = validateExporters(metrics, "signals.metrics", MetricExporterType.OTLP, errors);
        validateReaders(metrics, metricExporters, errors);
        validateViews(metrics, errors);

        var logging = config.get("signals.logging");
        read(() -> logging.get("minimum-severity").as(Severity.class),
             "signals.logging.minimum-severity", "must be a severity", errors);
        for (var key : List.of("enabled", "trace-based")) {
            read(logging.get(key)::asBoolean, "signals.logging." + key, "must be a boolean", errors);
        }
        validateLimits(logging.get("log-limits"), "signals.logging.log-limits",
                       List.of("max-number-of-attributes", "max-attribute-value-length"), errors);
        var logExporters = validateExporters(logging, "signals.logging", LogExporterType.OTLP, errors);
        validateProcessors(logging, "signals.logging", logExporters, errors);

        errors.collect().checkValid();
    }

    static void validateExporterNames(Config exporter) {
        var key = exporter.key();
        if (key.isRoot() || !"exporters".equals(key.parent().name())) {
            return;
        }

        // Standalone signal builders map one exporter at a time. Check the list before mapping the first.
        var exporters = exporter.root().get(key.parent());
        var entries = exporters.asNodeList().orElseGet(List::of);
        if (entries.size() > 1 && key.equals(entries.getFirst().key())) {
            var errors = Errors.collector();
            validateExporterNames(entries, exporters.key().toString(), errors);
            errors.collect().checkValid();
        }
    }

    private static <T extends Enum<T>> Optional<Set<String>> validateExporters(Config config,
                                                                              String signal,
                                                                              T otlp,
                                                                              Errors.Collector errors) {
        String field = signal + ".exporters";
        var exporterNodes = config.get("exporters");
        var exporterList = exporterNodes.exists()
                ? read(exporterNodes::asNodeList, field, "must be a list of configuration entries", errors)
                : Optional.of(List.<Config>of());
        var exporters = exporterList.orElseGet(List::of);
        var names = exporterList.flatMap(entries -> validateExporterNames(entries, field, errors));
        for (int i = 0; i < exporters.size(); i++) {
            var exporter = exporters.get(i);
            String entry = field + "[" + i + "]";
            var typeNode = exporter.get("type");
            var type = read(() -> typeNode.as(otlp.getDeclaringClass()),
                            entry + ".type", "must be a supported exporter type", errors);
            if (!typeNode.exists() || type.filter(otlp::equals).isPresent()) {
                validateOtlpExporter(exporter, entry, errors);
            }
            if (otlp == MetricExporterType.OTLP) {
                validateMetricExporterPreferences(exporter, entry, errors);
            }
        }
        return names;
    }

    private static Optional<Set<String>> validateExporterNames(List<Config> exporters,
                                                               String field,
                                                               Errors.Collector errors) {
        var firstDefinitions = new HashMap<String, Integer>();
        boolean complete = true;
        for (int i = 0; i < exporters.size(); i++) {
            var exporter = exporters.get(i);
            var nameNode = exporter.get("name");
            String nameField = field + "[" + i + "].name";
            var name = read(nameNode::asString, nameField, "must be a string", errors);
            if (nameNode.exists() && name.isEmpty()) {
                complete = false;
                continue;
            }

            var first = firstDefinitions.putIfAbsent(name.orElseGet(exporter::name), i);
            if (first != null) {
                errors.fatal(nameField + " must be unique within the signal (also used by " + field + "[" + first + "])");
            }
        }
        return complete ? Optional.of(Set.copyOf(firstDefinitions.keySet())) : Optional.empty();
    }

    private static void validateOtlpExporter(Config config, String field, Errors.Collector errors) {
        OtlpExporterConfigSupport.CustomMethods.validateClientTls(config, field + ".client", errors);
        read(() -> config.get("protocol").as(OtlpExporterProtocolType::from),
             field + ".protocol", "must be http/proto or grpc", errors);
        read(() -> config.get("endpoint").as(URI.class), field + ".endpoint", "must be a URI", errors);
        read(() -> config.get("compression").as(CompressionType.class),
             field + ".compression", "must be a supported compression type", errors);
        read(() -> config.get("memory-mode").as(MemoryMode.class),
             field + ".memory-mode", "must be a supported memory mode", errors);
        read(() -> config.get("internal-telemetry-version").as(InternalTelemetryVersion.class),
             field + ".internal-telemetry-version", "must be a supported internal telemetry version", errors);
        for (var key : List.of("timeout", "connect-timeout")) {
            read(() -> config.get(key).as(Duration.class), field + "." + key, "must be a duration", errors);
        }
    }

    private static void validateProcessors(Config config, String signal, Optional<Set<String>> names, Errors.Collector errors) {
        String field = signal + ".processors";
        var processors = nodes(config.get("processors"), field, errors);
        for (int i = 0; i < processors.size(); i++) {
            String entry = field + "[" + i + "]";
            var processor = processors.get(i);
            var typeNode = processor.get("type");
            var type = read(() -> typeNode.as(ProcessorType.class), entry + ".type", "must be simple or batch", errors);
            if (!typeNode.exists()) {
                errors.fatal(entry + ".type is required");
            }
            if (type.filter(ProcessorType.BATCH::equals).isPresent()) {
                for (var key : List.of("max-queue-size", "max-export-batch-size")) {
                    var size = read(processor.get(key)::asInt, entry + "." + key, "must be an integer", errors);
                    if (size.filter(value -> value <= 0).isPresent()) {
                        errors.fatal(entry + "." + key + " must be greater than zero");
                    }
                }
                for (var key : List.of("schedule-delay", "timeout")) {
                    var duration = read(() -> processor.get(key).as(Duration.class),
                                        entry + "." + key, "must be a duration", errors);
                    if (duration.filter(Duration::isNegative).isPresent()) {
                        errors.fatal(entry + "." + key + " must be non-negative");
                    }
                }
            }
            var references = read(() -> processor.get("exporters").asList(String.class),
                                  entry + ".exporters", "must be a list of exporter names", errors);
            if (references.isPresent() && names.isPresent()) {
                OtelConfigSupport.validateProcessorExporterReferences(references.get(),
                                                                    names.get(),
                                                                    entry + ".exporters",
                                                                    errors);
            }
        }
    }

    private static void validateReaders(Config config, Optional<Set<String>> names, Errors.Collector errors) {
        String field = "signals.metrics.readers";
        var readers = nodes(config.get("readers"), field, errors);
        for (int i = 0; i < readers.size(); i++) {
            String entry = field + "[" + i + "]";
            var reader = readers.get(i);
            read(() -> reader.get("type").as(MetricReaderType.class), entry + ".type", "must be periodic", errors);
            var interval = read(() -> reader.get("interval").as(Duration.class),
                                entry + ".interval", "must be a duration", errors);
            if (interval.filter(value -> value.isZero() || value.isNegative()).isPresent()) {
                errors.fatal(entry + ".interval must be greater than zero");
            }
            var referenceNode = reader.get("exporter");
            var reference = read(referenceNode::asString, entry + ".exporter", "must be an exporter name", errors);
            if ((!referenceNode.exists() || reference.isPresent()) && names.isPresent()) {
                OpenTelemetryMetricsConfigSupport.validateReaderExporter(reference, names.get(), entry + ".exporter", errors);
            }
        }
    }

    private static void validateSampler(Config config, Errors.Collector errors) {
        var type = read(() -> config.get("type").as(SamplerType.class),
                        "signals.tracing.sampler.type", "must be a supported sampler type", errors);
        var paramNode = config.get("param");
        var param = read(paramNode::asDouble, "signals.tracing.sampler.param", "must be a number", errors);
        if (type.filter(value -> value == SamplerType.TRACEIDRATIO
                || value == SamplerType.PARENTBASED_TRACEIDRATIO).isPresent()) {
            if (!paramNode.exists()) {
                errors.fatal("signals.tracing.sampler.param is required for ratio-based sampling");
            }
            if (param.filter(value -> !(value >= 0 && value <= 1)).isPresent()) {
                errors.fatal("signals.tracing.sampler.param must be between 0 and 1 inclusive");
            }
        }
    }

    private static void validatePropagators(Config config, Errors.Collector errors) {
        var names = config.isList()
                ? read(() -> config.asList(String.class), "propagators", "must contain propagator names", errors)
                : read(config::asString, "propagators", "must contain propagator names", errors)
                        .map(value -> List.of(value.split(",")));
        var values = names.orElseGet(List::of);
        for (int i = 0; i < values.size(); i++) {
            try {
                ContextPropagationType.from(values.get(i));
            } catch (IllegalArgumentException _) {
                errors.fatal("propagators[" + i + "] must be a supported propagator");
            }
        }
    }

    private static void validateLimits(Config config, String field, List<String> keys, Errors.Collector errors) {
        for (var key : keys) {
            var limit = read(config.get(key)::asInt, field + "." + key, "must be an integer", errors);
            if (limit.filter(value -> value < 0).isPresent()) {
                errors.fatal(field + "." + key + " must be non-negative");
            }
        }
    }

    private static void validateViews(Config config, Errors.Collector errors) {
        String field = "signals.metrics.views";
        var views = nodes(config.get("views"), field, errors);
        for (int i = 0; i < views.size(); i++) {
            var view = views.get(i);
            String entry = field + "[" + i + "]";
            String limitField = entry + ".cardinality-limit";
            var limit = read(view.get("cardinality-limit")::asInt, limitField, "must be an integer", errors);
            if (limit.isPresent() && limit.get() <= 0) {
                errors.fatal(limitField + " must be greater than zero");
            }
            validateAggregation(view.get("aggregation"), entry + ".aggregation", AggregationType.class, errors);
        }
    }

    private static void validateMetricExporterPreferences(Config config, String field, Errors.Collector errors) {
        var temporality = config.get("temporality-preference");
        read(() -> temporality.as(MetricExporterConfigSupport.CustomMethods::createTemporalityPreference),
             field + ".temporality-preference", "must be a supported temporality preference", errors);
        var aggregation = config.get("default-histogram-aggregation");
        if (aggregation.exists()) {
            validateAggregation(aggregation, field + ".default-histogram-aggregation",
                                MetricDefaultHistogramAggregationType.class, errors);
        }
    }

    private static void validateAggregation(Config config,
                                            String field,
                                            Class<? extends Enum<?>> aggregationType,
                                            Errors.Collector errors) {
        var typeNode = config.get("type");
        var type = read(() -> typeNode.as(aggregationType), field + ".type", "must be a supported aggregation type", errors);
        if (!typeNode.exists()) {
            errors.fatal(field + ".type is required");
        }
        var aggregation = type.map(Enum::name).orElse("");
        switch (aggregation) {
            case "EXPLICIT_BUCKET_HISTOGRAM" -> validateBoundaries(config, field, errors);
            case "BASE2_EXPONENTIAL_BUCKET_HISTOGRAM" -> {
                read(config.get("record-min-max")::asBoolean, field + ".record-min-max", "must be a boolean", errors);
                read(config.get("max-buckets")::asInt, field + ".max-buckets", "must be an integer", errors);
                read(config.get("max-scale")::asInt, field + ".max-scale", "must be an integer", errors);
                if (config.get("max-buckets").exists() != config.get("max-scale").exists()) {
                    errors.fatal(field + ".max-buckets and " + field + ".max-scale must be configured together");
                }
            }
            default -> {
                // Other aggregation types do not have bucket settings.
            }
        }
    }

    private static void validateBoundaries(Config config, String field, Errors.Collector errors) {
        read(config.get("record-min-max")::asBoolean, field + ".record-min-max", "must be a boolean", errors);
        var boundaries = read(() -> config.get("bucket-boundaries").asList(Double.class),
                              field + ".bucket-boundaries", "must be a list of numbers", errors).orElseGet(List::of);
        for (int i = 0; i < boundaries.size(); i++) {
            double boundary = boundaries.get(i);
            String indexedEntry = field + ".bucket-boundaries[" + i + "]";
            if (!Double.isFinite(boundary)) {
                errors.fatal(indexedEntry + " must be finite");
            }
            if (i > 0 && boundary <= boundaries.get(i - 1)) {
                errors.fatal(indexedEntry + " must be greater than the preceding boundary");
            }
        }
    }

    private static List<Config> nodes(Config config, String field, Errors.Collector errors) {
        return read(config::asNodeList, field, "must be a list of configuration entries", errors).orElseGet(List::of);
    }

    private static <T> Optional<T> read(Supplier<ConfigValue<T>> value,
                                        String field,
                                        String constraint,
                                        Errors.Collector errors) {
        try {
            return value.get().asOptional();
        } catch (ConfigException | IllegalArgumentException _) {
            errors.fatal(field + " " + constraint);
            return Optional.empty();
        }
    }
}
