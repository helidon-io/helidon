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

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import io.helidon.builder.api.Prototype;
import io.helidon.common.Errors;
import io.helidon.config.Config;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.exporter.logging.LoggingMetricExporter;
import io.opentelemetry.exporter.logging.otlp.OtlpJsonLoggingMetricExporter;
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter;
import io.opentelemetry.exporter.otlp.metrics.OtlpGrpcMetricExporter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.common.export.MemoryMode;
import io.opentelemetry.sdk.metrics.Aggregation;
import io.opentelemetry.sdk.metrics.InstrumentSelector;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.View;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.export.AggregationTemporalitySelector;
import io.opentelemetry.sdk.metrics.export.DefaultAggregationSelector;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import io.opentelemetry.sdk.metrics.export.MetricReader;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;

class OpenTelemetryMetricsConfigSupport {

    private OpenTelemetryMetricsConfigSupport() {
    }

    static void validateReaderExporter(Optional<String> reference, Set<String> exporters, String field, Errors.Collector errors) {
        if (reference.isPresent() && !exporters.contains(reference.get())) {
            errors.fatal(field + " must reference a configured exporter");
        }
        if (reference.isEmpty() && exporters.size() > 1) {
            errors.fatal(field + " is required when multiple exporters are configured");
        }
    }

    private static MetricReader createMetricReader(MetricReaderConfig config, Map<String, MetricExporter> exporters) {
        var exporter = config.exporter().map(exporters::get)
                .orElseGet(() -> exporters.isEmpty()
                        ? OtlpHttpMetricExporter.getDefault()
                        : exporters.values().iterator().next());
        return switch (config.type()) {
            /*
            New reader types appear in later releases of OpenTelemetry.
             */
            case PERIODIC -> {
                var periodicReaderConfig = (PeriodicMetricReaderConfig) config;
                var builder = PeriodicMetricReader.builder(exporter);
                periodicReaderConfig.executor().ifPresent(builder::setExecutor);
                periodicReaderConfig.interval().ifPresent(builder::setInterval);
                yield builder.build();
            }
        };
    }

    private static void validateReaderExporters(List<MetricReaderConfig> readers, Set<String> exporters) {
        var errors = Errors.collector();
        for (int i = 0; i < readers.size(); i++) {
            validateReaderExporter(readers.get(i).exporter(), exporters, "readers[" + i + "].exporter", errors);
        }
        errors.collect().checkValid();
    }

    private static MetricExporter createOtlpMetricExporter(MetricExporterConfig config) {
        var protocolType = config.protocol().orElse(OtlpExporterProtocolType.DEFAULT);
        return switch (protocolType) {
            case HTTP_PROTO -> createHttpProtobufMetricExporter(config);
            case GRPC -> createGrpcMetricExporter(config);
        };
    }

    private static MetricExporter createHttpProtobufMetricExporter(MetricExporterConfig exporterConfig) {
        var builder = OtlpHttpMetricExporter.builder();

        OtlpExporterConfigSupport.CustomMethods.apply(exporterConfig,
                                                      builder::setEndpoint,
                                                      builder::setCompression,
                                                      builder::setTimeout,
                                                      builder::setConnectTimeout,
                                                      builder::addHeader,
                                                      builder::setRetryPolicy,
                                                      builder::setClientTls,
                                                      builder::setTrustedCertificates,
                                                      builder::setSslContext,
                                                      builder::setMemoryMode,
                                                      builder::setInternalTelemetryVersion,
                                                      builder::setMeterProvider);
        exporterConfig.temporalityPreference().ifPresent(builder::setAggregationTemporalitySelector);
        exporterConfig.defaultHistogramAggregation().ifPresent(builder::setDefaultAggregationSelector);

        return builder.build();
    }

    private static MetricExporter createGrpcMetricExporter(MetricExporterConfig exporterConfig) {
        var builder = OtlpGrpcMetricExporter.builder();
        OtlpExporterConfigSupport.CustomMethods.apply(exporterConfig,
                                                      builder::setEndpoint,
                                                      builder::setCompression,
                                                      builder::setTimeout,
                                                      builder::setConnectTimeout,
                                                      builder::addHeader,
                                                      builder::setRetryPolicy,
                                                      builder::setClientTls,
                                                      builder::setTrustedCertificates,
                                                      builder::setSslContext,
                                                      builder::setMemoryMode,
                                                      builder::setInternalTelemetryVersion,
                                                      builder::setMeterProvider);
        exporterConfig.temporalityPreference().ifPresent(builder::setAggregationTemporalitySelector);
        exporterConfig.defaultHistogramAggregation().ifPresent(builder::setDefaultAggregationSelector);

        return builder.build();
    }

    static class ConfigValidator
            implements Prototype.OptionDecorator<OpenTelemetryMetricsConfig.BuilderBase<?, ?>, MetricsBuilderInfo> {

        @Override
        public void decorate(OpenTelemetryMetricsConfig.BuilderBase<?, ?> target, MetricsBuilderInfo info) {
            if (info instanceof MetricsBuilderInfo.BeforeMapping beforeMapping) {
                beforeMapping.pending().validate(config -> TelemetryConfigValidation.validateMetrics(
                        config, target.exporters().keySet()));
            }
        }
    }

    static class BuilderDecorator implements Prototype.BuilderDecorator<OpenTelemetryMetricsConfig.BuilderBase<?, ?>> {

        @Override
        public void decorate(OpenTelemetryMetricsConfig.BuilderBase<?, ?> target) {
            validateReaderExporters(target.readerConfigs(), target.exporters().keySet());

            var sdkMetricsProviderBuilder = SdkMeterProvider.builder();

            /*
            Defer creation of the readers until here (rather than using a config factory method) because we need the
            exporters to be fully populated first, before preparing the readers, and we cannot be sure that would be
            the case in a config factory method for metric readers.
             */
            target.readerConfigs().stream()
                    .map(readerConfig -> createMetricReader(readerConfig, target.exporters()))
                    .forEach(target::addReader);
            /*
            Register configured and programmatically-added readers.
             */
            target.readers().forEach(sdkMetricsProviderBuilder::registerMetricReader);

            target.viewRegistrations()
                    .forEach(viewRegistration -> sdkMetricsProviderBuilder.registerView(viewRegistration.instrumentSelector,
                                                                                        viewRegistration.view));

            var attributes = target.attributes().orElseGet(Attributes::builder);
            target.metricsBuilderInfo(new MetricsBuilderInfo.Prepared(sdkMetricsProviderBuilder, attributes));
        }
    }

    static class CustomMethods {

        private CustomMethods() {
        }

        @Prototype.ConfigFactoryMethod("metricsBuilderInfo")
        static MetricsBuilderInfo prepareValidation(Config config) {
            return new MetricsBuilderInfo.BeforeMapping(new TelemetryConfigValidation.Pending(config));
        }

        /**
         * Convenience method so developers can add OpenTelemetry metric views to the builder--using the "registerView" method
         * familiar from the OpenTelemetry API--which Helidon then adds to OpenTelemetry.
         *
         * @param builder            builder
         * @param instrumentSelector OpenTelemetry {@link io.opentelemetry.sdk.metrics.InstrumentSelector} for the view
         * @param view               OpenTelemetry {@link io.opentelemetry.sdk.metrics.View} for the view
         */
        @Prototype.BuilderMethod
        static void registerView(OpenTelemetryMetricsConfig.BuilderBase<?, ?> builder,
                                 InstrumentSelector instrumentSelector,
                                 View view) {

            builder.viewRegistrations().add(new ViewRegistration(instrumentSelector, view));
        }

        /**
         * Convenience method so developers can add OpenTelemetry metric readers to the builder--using the "register" method
         * familiar from the OpenTelemetry API--which Helidon then adds to OpenTelemetry.
         *
         * @param builder      builder
         * @param metricReader OpenTelemetry {@link io.opentelemetry.sdk.metrics.export.MetricReader} to register
         */
        @Prototype.BuilderMethod
        static void registerMetricReader(OpenTelemetryMetricsConfig.BuilderBase<?, ?> builder,
                                         MetricReader metricReader) {
            builder.addReader(metricReader);
        }

        @Prototype.ConfigFactoryMethod
        public static MetricExporter createExporter(Config config) {
            var type = config.get("type").as(MetricExporterType.class).orElse(MetricExporterType.OTLP);
            if (type == MetricExporterType.OTLP) {
                OtlpExporterConfigSupport.CustomMethods.validateClientTls(config);
            }
            var exporterConfig = MetricExporterConfig.create(config);

            return switch (exporterConfig.type()) {
                case OTLP -> createOtlpMetricExporter(exporterConfig);
                case CONSOLE -> withMetricPreferences(LoggingMetricExporter.create(), exporterConfig);
                case LOGGING_OTLP -> withMetricPreferences(OtlpJsonLoggingMetricExporter.create(), exporterConfig);
            };
        }

        @Prototype.ConfigFactoryMethod
        static MetricReaderConfig createMetricReaderConfig(Config config) {
            var readerConfig = MetricReaderConfig.create(config);
            return switch (readerConfig.type()) {
                case PERIODIC -> PeriodicMetricReaderConfig.create(config);
            };
        }


        @Prototype.ConfigFactoryMethod
        static ViewRegistration createViewRegistration(Config config) {
            var viewRegistrationConfig = ViewRegistrationConfig.create(config);
            return new ViewRegistration(viewRegistrationConfig.instrumentSelector(), viewRegistrationConfig.view());
        }

        @Prototype.ConfigFactoryMethod("attributes")
        static AttributesBuilder createAttributesBuilder(Config config) {
            return OtelConfigSupport.createAttributesBuilder(config);
        }

        private static MetricExporter withMetricPreferences(MetricExporter exporter, MetricExporterConfig config) {
            if (config.temporalityPreference().isEmpty() && config.defaultHistogramAggregation().isEmpty()) {
                return exporter;
            }
            return new MetricExporterWithPreferences(exporter,
                                                     config.temporalityPreference().orElse(exporter),
                                                     config.defaultHistogramAggregation().orElse(exporter));
        }
    }

    /**
     * Combines the instrument selector and the view of a view registration.
     *
     * @param instrumentSelector instrument selector
     * @param view               view
     */
    record ViewRegistration(InstrumentSelector instrumentSelector, View view) { }

    private record MetricExporterWithPreferences(MetricExporter delegate,
                                                 AggregationTemporalitySelector temporalitySelector,
                                                 DefaultAggregationSelector aggregationSelector) implements MetricExporter {
        @Override
        public AggregationTemporality getAggregationTemporality(InstrumentType instrumentType) {
            return temporalitySelector.getAggregationTemporality(instrumentType);
        }

        @Override
        public Aggregation getDefaultAggregation(InstrumentType instrumentType) {
            return aggregationSelector.getDefaultAggregation(instrumentType);
        }

        @Override
        public MemoryMode getMemoryMode() {
            return delegate.getMemoryMode();
        }

        @Override
        public CompletableResultCode export(Collection<MetricData> metrics) {
            return delegate.export(metrics);
        }

        @Override
        public CompletableResultCode flush() {
            return delegate.flush();
        }

        @Override
        public CompletableResultCode shutdown() {
            return delegate.shutdown();
        }
    }
}
