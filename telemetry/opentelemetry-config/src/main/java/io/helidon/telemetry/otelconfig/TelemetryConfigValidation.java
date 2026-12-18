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

import java.net.MalformedURLException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import io.helidon.common.Errors;
import io.helidon.common.configurable.Resource;
import io.helidon.config.Config;
import io.helidon.config.ConfigException;
import io.helidon.config.ConfigValue;

import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.sdk.common.InternalTelemetryVersion;
import io.opentelemetry.sdk.common.export.MemoryMode;
import io.opentelemetry.sdk.metrics.InstrumentType;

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

        validateTracing(config.get("signals.tracing"), Set.of(), errors);
        validateMetrics(config.get("signals.metrics"), Set.of(), errors);
        validateLogging(config.get("signals.logging"), Set.of(), errors);
        errors.collect().checkValid();
    }

    static void validateTracing(Config config, Set<String> configuredExporters) {
        var errors = Errors.collector();
        validateTracing(config, configuredExporters, errors);
        errors.collect().checkValid();
    }

    static void validateMetrics(Config config, Set<String> configuredExporters) {
        var errors = Errors.collector();
        validateMetrics(config, configuredExporters, errors);
        errors.collect().checkValid();
    }

    static void validateLogging(Config config, Set<String> configuredExporters) {
        var errors = Errors.collector();
        validateLogging(config, configuredExporters, errors);
        errors.collect().checkValid();
    }

    private static void validateTracing(Config config, Set<String> configuredExporters, Errors.Collector errors) {
        String prefix = fieldPrefix(config);
        validateSampler(config.get("sampler"), prefix + "sampler", errors);
        validateLimits(config.get("span-limits"), prefix + "span-limits",
                       List.of("max-attributes", "max-events", "max-links", "max-attributes-per-event",
                               "max-attributes-per-link", "max-attribute-value-length"), errors);
        var exporters = validateExporters(config.get("exporters"), prefix + "exporters", SpanExporterType.OTLP,
                                          configuredExporters, errors);
        validateProcessors(config.get("processors"), prefix + "processors", exporters, errors);
        validateAttributes(config.get("attributes"), prefix + "attributes", errors);
    }

    private static void validateMetrics(Config config, Set<String> configuredExporters, Errors.Collector errors) {
        String prefix = fieldPrefix(config);
        var exporters = validateExporters(config.get("exporters"), prefix + "exporters", MetricExporterType.OTLP,
                                          configuredExporters, errors);
        validateReaders(config.get("readers"), prefix + "readers", exporters, errors);
        validateViews(config.get("views"), prefix + "views", errors);
        validateAttributes(config.get("attributes"), prefix + "attributes", errors);
    }

    private static void validateLogging(Config config, Set<String> configuredExporters, Errors.Collector errors) {
        String prefix = fieldPrefix(config);
        read(() -> config.get("minimum-severity").as(Severity.class),
             prefix + "minimum-severity", "must be a severity", errors);
        for (var key : List.of("enabled", "trace-based")) {
            read(config.get(key)::asBoolean, prefix + key, "must be a boolean", errors);
        }
        validateLimits(config.get("log-limits"), prefix + "log-limits",
                       List.of("max-number-of-attributes", "max-attribute-value-length"), errors);
        var exporters = validateExporters(config.get("exporters"), prefix + "exporters", LogExporterType.OTLP,
                                          configuredExporters, errors);
        validateProcessors(config.get("processors"), prefix + "processors", exporters, errors);
        validateAttributes(config.get("attributes"), prefix + "attributes", errors);
    }

    private static <T extends Enum<T>> Optional<Set<String>> validateExporters(Config exporterNodes,
                                                                              String field,
                                                                              T otlp,
                                                                              Set<String> configuredExporters,
                                                                              Errors.Collector errors) {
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
            boolean usesOtlp = !typeNode.exists() || type.filter(otlp::equals).isPresent();
            boolean metricExporter = otlp == MetricExporterType.OTLP;
            if (usesOtlp || metricExporter) {
                validateOtlpExporter(exporter, entry, usesOtlp, errors);
            }
            if (metricExporter) {
                validateMetricExporterPreferences(exporter, entry, errors);
            }
        }
        return names.map(declaredNames -> {
            var available = new HashSet<>(configuredExporters);
            available.addAll(declaredNames);
            return available;
        });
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

    private static void validateOtlpExporter(Config config, String field, boolean usesOtlp, Errors.Collector errors) {
        if (usesOtlp) {
            OtlpExporterConfigSupport.CustomMethods.validateClientTls(config, field + ".client", errors);
        }
        read(() -> config.get("protocol").as(OtlpExporterProtocolType::from),
             field + ".protocol", "must be http/proto or grpc", errors);
        var endpoint = read(() -> config.get("endpoint").as(URI.class), field + ".endpoint", "must be a URI", errors);
        if (usesOtlp) {
            endpoint.ifPresent(uri -> validateEndpoint(uri, field + ".endpoint", errors));
        }
        read(config.get("headers").detach()::asMap, field + ".headers", "must contain string values", errors);
        read(() -> config.get("compression").as(CompressionType.class),
             field + ".compression", "must be a supported compression type", errors);
        read(() -> config.get("memory-mode").as(MemoryMode.class),
             field + ".memory-mode", "must be a supported memory mode", errors);
        read(() -> config.get("internal-telemetry-version").as(InternalTelemetryVersion.class),
             field + ".internal-telemetry-version", "must be a supported internal telemetry version", errors);
        for (var key : List.of("timeout", "connect-timeout")) {
            String timeoutField = field + "." + key;
            if (usesOtlp) {
                var timeout = validateDuration(config.get(key), timeoutField, errors);
                if (timeout.filter(Duration::isNegative).isPresent()) {
                    errors.fatal(timeoutField + " must be non-negative");
                }
            } else {
                read(() -> config.get(key).as(Duration.class), timeoutField, "must be a duration", errors);
            }
        }
        validateRetryPolicy(config.get("retry-policy"), field + ".retry-policy", errors);
        for (var key : List.of("client.key", "client.certificate", "certificate")) {
            validateCertificateResource(config.get(key), field + "." + key, errors);
        }
    }

    private static void validateEndpoint(URI endpoint, String field, Errors.Collector errors) {
        String scheme = endpoint.getScheme();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            errors.fatal(field + " must use the http or https scheme");
            return;
        }
        if (endpoint.getHost() == null) {
            // Match the SDK's URL fallback for hosts that URI does not recognize.
            try {
                if (endpoint.toURL().getHost().isEmpty()) {
                    errors.fatal(field + " must specify a host");
                }
            } catch (MalformedURLException _) {
                errors.fatal(field + " must specify a valid host");
            }
        }
    }

    private static void validateRetryPolicy(Config config, String field, Errors.Collector errors) {
        var attempts = read(config.get("max-attempts")::asInt, field + ".max-attempts", "must be an integer", errors);
        if (attempts.filter(value -> value < 2 || value > 5).isPresent()) {
            errors.fatal(field + ".max-attempts must be between 2 and 5 inclusive");
        }
        for (var key : List.of("initial-backoff", "max-backoff")) {
            var duration = validateDuration(config.get(key), field + "." + key, errors);
            if (duration.filter(value -> value.isNegative() || value.isZero()).isPresent()) {
                errors.fatal(field + "." + key + " must be greater than zero");
            }
        }
        var multiplier = read(config.get("max-backoff-multiplier")::asDouble,
                              field + ".max-backoff-multiplier", "must be a number", errors);
        if (multiplier.filter(value -> !(value > 0)).isPresent()) {
            errors.fatal(field + ".max-backoff-multiplier must be greater than zero");
        }
    }

    private static void validateCertificateResource(Config config, String field, Errors.Collector errors) {
        if (!config.exists()) {
            return;
        }
        // Match Resource's source precedence. Only the selected inline binary source is decoded.
        var sources = List.of("path", "resource-path", "uri", "content-plain", "content");
        var selected = sources.stream().filter(key -> config.get(key).hasValue()).findFirst();
        if (selected.isEmpty()) {
            errors.fatal(field + " must specify path, resource-path, uri, content-plain, or content");
        }
        read(() -> config.get("path").as(Path.class), field + ".path", "must be a file path", errors);
        read(() -> config.get("uri").as(URI.class), field + ".uri", "must be a URI", errors);
        for (var key : List.of("resource-path", "content-plain", "description")) {
            read(config.get(key)::asString, field + "." + key, "must be a string", errors);
        }
        var content = read(config.get("content")::asString, field + ".content", "must be a string", errors);
        if (selected.filter("content"::equals).isPresent()) {
            content.ifPresent(value -> validateCertificateContent(value, field + ".content", errors));
        }
        var proxyHost = read(config.get("proxy-host")::asString, field + ".proxy-host", "must be a string", errors);
        var proxyPort = read(config.get("proxy-port")::asInt, field + ".proxy-port", "must be an integer", errors);
        var useProxyNode = config.get("use-proxy");
        var useProxy = read(useProxyNode::asBoolean, field + ".use-proxy", "must be a boolean", errors);
        // ResourceConfig enables proxying by default and creates a proxy address when a host is set.
        boolean proxyEnabled = useProxy.orElse(!useProxyNode.hasValue());
        if (proxyEnabled && proxyHost.isPresent() && proxyPort.filter(value -> value < 0 || value > 65535).isPresent()) {
            errors.fatal(field + ".proxy-port must be between 0 and 65535 inclusive when proxying is enabled with a proxy host");
        }
    }

    private static void validateCertificateContent(String content, String field, Errors.Collector errors) {
        try {
            // Use the same decoder as resource mapping without opening external resources.
            Resource.create(builder -> builder.content(content));
        } catch (IllegalArgumentException _) {
            errors.fatal(field + " must be valid Base64");
        }
    }

    private static void validateProcessors(Config config, String field, Optional<Set<String>> names, Errors.Collector errors) {
        var processors = nodes(config, field, errors);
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
                    var duration = validateDuration(processor.get(key), entry + "." + key, errors);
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

    private static void validateReaders(Config config, String field, Optional<Set<String>> names, Errors.Collector errors) {
        var readers = nodes(config, field, errors);
        for (int i = 0; i < readers.size(); i++) {
            String entry = field + "[" + i + "]";
            var reader = readers.get(i);
            read(() -> reader.get("type").as(MetricReaderType.class), entry + ".type", "must be periodic", errors);
            var interval = validateDuration(reader.get("interval"), entry + ".interval", errors);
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

    private static void validateSampler(Config config, String field, Errors.Collector errors) {
        var type = read(() -> config.get("type").as(SamplerType.class),
                        field + ".type", "must be a supported sampler type", errors);
        var paramNode = config.get("param");
        var param = read(paramNode::asDouble, field + ".param", "must be a number", errors);
        if (type.filter(value -> value == SamplerType.TRACEIDRATIO
                || value == SamplerType.PARENTBASED_TRACEIDRATIO).isPresent()) {
            if (!paramNode.exists()) {
                errors.fatal(field + ".param is required for ratio-based sampling");
            }
            if (param.filter(value -> !(value >= 0 && value <= 1)).isPresent()) {
                errors.fatal(field + ".param must be between 0 and 1 inclusive");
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

    private static void validateViews(Config config, String field, Errors.Collector errors) {
        var views = nodes(config, field, errors);
        for (int i = 0; i < views.size(); i++) {
            var view = views.get(i);
            String entry = field + "[" + i + "]";
            String limitField = entry + ".cardinality-limit";
            var limit = read(view.get("cardinality-limit")::asInt, limitField, "must be an integer", errors);
            if (limit.isPresent() && limit.get() <= 0) {
                errors.fatal(limitField + " must be greater than zero");
            }
            for (var key : List.of("name", "description")) {
                read(view.get(key)::asString, entry + "." + key, "must be a string", errors);
            }
            read(() -> view.get("attribute-filter").as(node -> Pattern.compile(node.asString().get())),
                 entry + ".attribute-filter", "must be a regular expression", errors);
            validateInstrumentSelector(view.get("instrument-selector"), entry + ".instrument-selector", errors);
            validateAggregation(view.get("aggregation"), entry + ".aggregation", AggregationType.class, errors);
        }
    }

    private static void validateInstrumentSelector(Config config, String field, Errors.Collector errors) {
        if (!config.exists()) {
            errors.fatal(field + " is required");
            return;
        }
        var type = config.get("type");
        var stringCriteria = List.of("name", "unit", "meter-name", "meter-version", "meter-schema-url");
        if (!type.hasValue() && stringCriteria.stream().map(config::get).noneMatch(Config::hasValue)) {
            errors.fatal(field + " must specify at least one selection criterion "
                                 + "(type, name, unit, meter-name, meter-version, or meter-schema-url)");
        }
        read(() -> type.as(InstrumentType.class), field + ".type", "must be a supported instrument type", errors);
        for (var key : stringCriteria) {
            read(config.get(key)::asString, field + "." + key, "must be a string", errors);
        }
    }

    private static void validateAttributes(Config config, String field, Errors.Collector errors) {
        read(config.get("strings").detach()::asMap, field + ".strings", "must contain string values", errors);
        validateAttributeValues(config.get("booleans"), field + ".booleans", Boolean.class, "a boolean", errors);
        validateAttributeValues(config.get("longs"), field + ".longs", Long.class, "a long", errors);
        validateAttributeValues(config.get("doubles"), field + ".doubles", Double.class, "a double", errors);
    }

    private static <T> void validateAttributeValues(Config config,
                                                     String field,
                                                     Class<T> type,
                                                     String expectedType,
                                                     Errors.Collector errors) {
        config.detach().traverse().filter(Config::hasValue)
                .forEach(node -> read(() -> node.as(type), field + "." + node.key(), "must be " + expectedType, errors));
    }

    private static String fieldPrefix(Config config) {
        return config.key().isRoot() ? "" : config.key() + ".";
    }

    private static Optional<Duration> validateDuration(Config config, String field, Errors.Collector errors) {
        var duration = read(() -> config.as(Duration.class), field, "must be a duration", errors);
        duration.ifPresent(value -> {
            try {
                value.toNanos();
            } catch (ArithmeticException _) {
                errors.fatal(field + " must fit in a signed 64-bit count of nanoseconds");
            }
        });
        return duration;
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
            case "BASE2_EXPONENTIAL_BUCKET_HISTOGRAM" -> validateExponentialBounds(config, field, errors);
            default -> {
                // Other aggregation types do not have bucket settings.
            }
        }
    }

    private static void validateExponentialBounds(Config config, String field, Errors.Collector errors) {
        read(config.get("record-min-max")::asBoolean, field + ".record-min-max", "must be a boolean", errors);
        var buckets = read(config.get("max-buckets")::asInt, field + ".max-buckets", "must be an integer", errors);
        if (buckets.filter(value -> value < 2).isPresent()) {
            errors.fatal(field + ".max-buckets must be at least 2");
        }
        var scale = read(config.get("max-scale")::asInt, field + ".max-scale", "must be an integer", errors);
        if (scale.filter(value -> value < -10 || value > 20).isPresent()) {
            errors.fatal(field + ".max-scale must be between -10 and 20 inclusive");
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

    static final class Pending {
        private Optional<Config> config;

        Pending(Config config) {
            this.config = Optional.of(config);
        }

        void validate(Consumer<Config> validator) {
            // A copied builder can retain this option. Validate only the input to the original mapping.
            var pending = config;
            config = Optional.empty();
            pending.ifPresent(validator);
        }
    }
}
