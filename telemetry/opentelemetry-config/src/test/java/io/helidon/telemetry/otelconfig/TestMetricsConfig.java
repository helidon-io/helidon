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

import io.helidon.common.Errors;
import io.helidon.common.media.type.MediaTypes;
import io.helidon.common.testing.junit5.OptionalMatcher;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.metrics.Aggregation;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.data.MetricDataType;
import io.opentelemetry.sdk.metrics.export.CollectionRegistration;
import io.opentelemetry.sdk.metrics.export.DefaultAggregationSelector;
import io.opentelemetry.sdk.metrics.export.MetricReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TestMetricsConfig {

    @Test
    void testExporter() {
        Config config = Config.just(ConfigSources.create(
                """
                        telemetry:
                          service: "test-telemetry"
                          global: false
                          signals:
                            metrics:
                              exporters:
                                - name: exp-1
                                  endpoint: "http://host:1234"
                                  default-histogram-aggregation:
                                    type: base2-exponential-bucket-histogram
                                    max-buckets: 152
                                    max-scale: 19
                                - name: exp-2
                                  protocol: grpc
                                  temporality-preference: lowmemory
                                  default-histogram-aggregation:
                                    type: explicit-bucket-histogram
                                    bucket-boundaries: [3,5,7]
                              readers:
                                - exporter: exp-1
                                  interval: PT6S
                              views:
                                - name: sum-view
                                  aggregation:
                                    type: sum
                                  description: "Sum view"
                                  instrument-selector:
                                    name: counter-selector
                                    type: counter
                                    meter-name: my-counter
                        """,
                MediaTypes.APPLICATION_YAML));

        OpenTelemetryConfig otelConfig = OpenTelemetryConfig.create(config.get("telemetry"));

        assertThat("Metrics config in OTel config", otelConfig.metrics(), OptionalMatcher.optionalPresent());

        OpenTelemetryMetricsConfig metricsConfig = otelConfig.metrics().get();

        assertThat("Metric readers", metricsConfig.readers(), hasSize(1));

        assertThat("Metric reader", metricsConfig.readers().getFirst().toString(),
                   allOf(containsString("intervalNanos=6000000000"),
                         containsString("endpoint=http://host:1234"),
                         containsString("PeriodicMetricReader{")));

        assertThat("Default aggregation in reader",
                   metricsConfig.exporters()
                           .get("exp-1")
                           .getDefaultAggregation(InstrumentType.HISTOGRAM).toString(),
                   allOf(containsString("maxBuckets=152"),
                         containsString("maxScale=19")));

        assertThat("Other exporter", metricsConfig.exporters().get("exp-2").toString(),
                   allOf(containsString("OtlpGrpcMetricExporter{"),
                         containsString("endpoint=http://localhost:4317")));

        assertThat("Views", metricsConfig.viewRegistrations(), hasSize(1));
        assertThat("View", metricsConfig.viewRegistrations().getFirst().view().toString(),
                   allOf(containsString("name=sum-view"),
                         containsString("description=Sum view"),
                         containsString("aggregation=SumAggregation")));
        assertThat("Instrument selector", metricsConfig.viewRegistrations().getFirst().instrumentSelector().toString(),
                   allOf(containsString("instrumentType=COUNTER"),
                         containsString("instrumentName=counter-selector"),
                         containsString("meterName=my-counter")));

    }

    @Test
    void testConfiguredViewCardinalityLimit() {
        Config config = Config.just(ConfigSources.create(
                """
                        views:
                          - instrument-selector:
                              name: http.server.request.duration
                            cardinality-limit: 8
                            aggregation:
                              type: default
                        """,
                MediaTypes.APPLICATION_YAML));

        var reader = new CumulativeMetricReader(DefaultAggregationSelector.getDefault());
        var metricsConfig = OpenTelemetryMetricsConfig.builder()
                .config(config)
                .registerMetricReader(reader)
                .build();
        try (var sdk = sdk(metricsConfig)) {
            var histogram = sdk.getMeter("test-meter").histogramBuilder("http.server.request.duration").build();
            var route = AttributeKey.stringKey("http.route");
            for (int i = 0; i < 24; i++) {
                histogram.record(0.1, Attributes.of(route, "/route-" + i));
            }

            var metrics = List.copyOf(reader.collect());
            assertThat("Collected metrics", metrics, hasSize(1));
            var points = metrics.getFirst().getHistogramData().getPoints();
            assertThat("Histogram points", points, hasSize(8));

            var overflow = Attributes.of(AttributeKey.booleanKey("otel.metric.overflow"), true);
            var overflowCounts = points.stream()
                    .filter(point -> point.getAttributes().equals(overflow))
                    .map(HistogramPointData::getCount)
                    .toList();
            assertThat("Overflow point counts", overflowCounts, contains(17L));
            assertThat("Total recorded measurements", points.stream().mapToLong(HistogramPointData::getCount).sum(), is(24L));
        }
    }

    @ParameterizedTest
    @CsvSource({
            "explicit-bucket-histogram, HISTOGRAM",
            "base2-exponential-bucket-histogram, EXPONENTIAL_HISTOGRAM"
    })
    void testConfiguredViewDisablesHistogramMinMax(String aggregation, MetricDataType dataType) {
        var config = Config.just(ConfigSources.create(
                """
                        views:
                          - instrument-selector:
                              name: test-histogram
                            aggregation:
                              type: %s
                              record-min-max: false
                        """.formatted(aggregation),
                MediaTypes.APPLICATION_YAML));

        var reader = new CumulativeMetricReader(DefaultAggregationSelector.getDefault());
        var metricsConfig = OpenTelemetryMetricsConfig.builder()
                .config(config)
                .registerMetricReader(reader)
                .build();
        try (var sdk = sdk(metricsConfig)) {
            assertHistogramWithoutMinMax(sdk, reader, dataType);
        }
    }

    @ParameterizedTest
    @CsvSource({
            "max-buckets, 2",
            "max-scale, 0"
    })
    void testExponentialHistogramBoundsCanBeConfiguredIndependently(String setting, int value) {
        var config = Config.just(ConfigSources.create(
                """
                        views:
                          - instrument-selector:
                              name: test-histogram
                            aggregation:
                              type: base2-exponential-bucket-histogram
                              %s: %d
                        """.formatted(setting, value),
                MediaTypes.APPLICATION_YAML));
        var reader = new CumulativeMetricReader(DefaultAggregationSelector.getDefault());
        var metricsConfig = OpenTelemetryMetricsConfig.builder().config(config).registerMetricReader(reader).build();

        try (var sdk = sdk(metricsConfig)) {
            var histogram = sdk.getMeter("test-meter").histogramBuilder("test-histogram").build();
            histogram.record(1);
            histogram.record(2);
            var point = reader.collect().iterator().next().getExponentialHistogramData().getPoints().iterator().next();
            assertAll(
                    () -> assertThat(point.getScale(), is(0)),
                    () -> assertThat(point.getPositiveBuckets().getBucketCounts(), contains(1L, 1L)),
                    () -> assertThat(point.hasMin(), is(true)),
                    () -> assertThat(point.hasMax(), is(true)));
        }
    }

    @Test
    void testReportsInvalidExponentialHistogramOptionsTogether() {
        var config = Config.just(ConfigSources.create(
                """
                        views:
                          - instrument-selector:
                              name: test-histogram
                            aggregation:
                              type: base2-exponential-bucket-histogram
                              max-buckets: 1
                              max-scale: 21
                        """,
                MediaTypes.APPLICATION_YAML));

        var failure = assertThrows(Errors.ErrorMessagesException.class, () -> OpenTelemetryMetricsConfig.create(config));
        assertAll(
                () -> assertThat(failure.getMessages(), hasSize(2)),
                () -> assertThat(failure.getMessage(), containsString("views[0].aggregation.max-buckets must be at least 2")),
                () -> assertThat(failure.getMessage(),
                                 containsString("views[0].aggregation.max-scale must be between -10 and 20 inclusive")));
    }

    @ParameterizedTest
    @CsvSource({
            "otlp, explicit-bucket-histogram, HISTOGRAM",
            "otlp, base2-exponential-bucket-histogram, EXPONENTIAL_HISTOGRAM",
            "console, explicit-bucket-histogram, HISTOGRAM",
            "logging_otlp, base2-exponential-bucket-histogram, EXPONENTIAL_HISTOGRAM"
    })
    void testConfiguredExporterHistogramPreferences(String exporterType, String aggregation, MetricDataType dataType) {
        var config = Config.just(ConfigSources.create(
                """
                        type: %s
                        temporality-preference: delta
                        default-histogram-aggregation:
                          type: %s
                          record-min-max: false
                        """.formatted(exporterType, aggregation),
                MediaTypes.APPLICATION_YAML));

        try (var exporter = OpenTelemetryMetricsConfigSupport.CustomMethods.createExporter(config)) {
            var reader = new CumulativeMetricReader(exporter);
            try (var sdk = sdk(OpenTelemetryMetricsConfig.builder().registerMetricReader(reader).build())) {
                assertAll(
                        () -> assertThat("Exporter histogram temporality",
                                         exporter.getAggregationTemporality(InstrumentType.HISTOGRAM),
                                         is(AggregationTemporality.DELTA)),
                        () -> assertThat("Exporter counter aggregation",
                                         exporter.getDefaultAggregation(InstrumentType.COUNTER),
                                         is(Aggregation.defaultAggregation())),
                        () -> assertHistogramWithoutMinMax(sdk, reader, dataType));
            }
        }
    }

    @Test
    void testConfiguredReaderWithoutExporterUsesDefault() {
        var config = Config.just(ConfigSources.create(
                """
                        readers:
                          - interval: PT2H
                        """,
                MediaTypes.APPLICATION_YAML));

        var metricsConfig = OpenTelemetryMetricsConfig.create(config);
        try (var sdk = sdk(metricsConfig)) {
            assertThat("Configured readers", metricsConfig.readers(), hasSize(1));
            assertThat("Default exporter temporality",
                       metricsConfig.readers().getFirst().getAggregationTemporality(InstrumentType.HISTOGRAM),
                       is(AggregationTemporality.CUMULATIVE));
        }
    }

    @Test
    void testRejectsUnknownAndAmbiguousReaderExporters() {
        var config = Config.just(ConfigSources.create(
                """
                        exporters:
                          - name: first
                            type: console
                          - name: second
                            type: console
                        readers:
                          - exporter: missing
                          - interval: PT2H
                        """,
                MediaTypes.APPLICATION_YAML));

        var failure = assertThrows(Errors.ErrorMessagesException.class, () -> OpenTelemetryMetricsConfig.create(config));
        assertThat(failure.getMessage(),
                   allOf(containsString("readers[0].exporter must reference a configured exporter"),
                         containsString("readers[1].exporter is required when multiple exporters are configured")));
    }

    private static OpenTelemetrySdk sdk(OpenTelemetryMetricsConfig metricsConfig) {
        return OpenTelemetryConfig.builder()
                .service("test-telemetry")
                .global(false)
                .metrics(metricsConfig)
                .buildPrototype()
                .openTelemetrySdk();
    }

    private static void assertHistogramWithoutMinMax(OpenTelemetrySdk sdk,
                                                     CumulativeMetricReader reader,
                                                     MetricDataType dataType) {
        sdk.getMeter("test-meter").histogramBuilder("test-histogram").build().record(12);
        var metrics = List.copyOf(reader.collect());
        assertThat("Collected metrics", metrics, hasSize(1));
        var metric = metrics.getFirst();
        assertThat("Histogram data type", metric.getType(), is(dataType));

        if (dataType == MetricDataType.HISTOGRAM) {
            var point = metric.getHistogramData().getPoints().iterator().next();
            assertThat("Histogram min and max", List.of(point.hasMin(), point.hasMax()), contains(false, false));
        } else {
            var point = metric.getExponentialHistogramData().getPoints().iterator().next();
            assertThat("Exponential histogram min and max", List.of(point.hasMin(), point.hasMax()), contains(false, false));
        }
    }

    private static final class CumulativeMetricReader implements MetricReader {
        private final DefaultAggregationSelector aggregationSelector;
        private CollectionRegistration registration = CollectionRegistration.noop();

        private CumulativeMetricReader(DefaultAggregationSelector aggregationSelector) {
            this.aggregationSelector = aggregationSelector;
        }

        @Override
        public void register(CollectionRegistration registration) {
            this.registration = registration;
        }

        @Override
        public AggregationTemporality getAggregationTemporality(InstrumentType instrumentType) {
            return AggregationTemporality.CUMULATIVE;
        }

        @Override
        public Aggregation getDefaultAggregation(InstrumentType instrumentType) {
            return aggregationSelector.getDefaultAggregation(instrumentType);
        }

        @Override
        public CompletableResultCode forceFlush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }

        private Collection<MetricData> collect() {
            return registration.collectAllMetrics();
        }
    }
}
