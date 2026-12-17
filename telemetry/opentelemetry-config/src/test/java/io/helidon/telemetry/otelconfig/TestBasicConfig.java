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

import java.time.Duration;

import io.helidon.common.Errors;
import io.helidon.common.media.type.MediaTypes;
import io.helidon.common.testing.junit5.OptionalMatcher;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.exporter.logging.LoggingSpanExporter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.iterableWithSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TestBasicConfig {

    static final Config config = Config.just(ConfigSources.create(
            """
                    telemetry:
                      service: "test-otel"
                      global: false
                      signals:
                        tracing:
                          attributes:
                            strings:
                              attr1: 12
                              attr5: anything
                            longs:
                              attr2: 12
                            doubles:
                              attr3: 24.5
                            booleans:
                              attr4: true
                          sampler:
                            type: "always_off"
                          exporters:
                            - type: otlp
                              protocol: http/proto
                              retry-policy:
                                max-attempts: 4
                                max-backoff: "PT1m"
                              name: my-otlp
                            - type: console
                          processors:
                            - max-queue-size: 21
                              type: batch
                            - max-queue-size: 22
                              type: simple
                              exporters: ["my-otlp"]
                    """,
            MediaTypes.APPLICATION_YAML));

    @Test
    void testTelemetryWithTracer() {

        OpenTelemetryConfig openTelemetryConfig = OpenTelemetryConfig.create(config.get("telemetry"));

        RetryPolicyConfig retryPolicyConfig = RetryPolicyConfig.create(config.get(
                "telemetry.signals.tracing.exporters.0.retry-policy"));
        assertThat("Retry policy config max-attempts",
                   retryPolicyConfig.maxAttempts(),
                   OptionalMatcher.optionalValue(is(4)));
        assertThat("Retry policy config max-backoff",
                   retryPolicyConfig.maxBackoff(),
                   OptionalMatcher.optionalValue(is(Duration.ofMinutes(1))));

        OpenTelemetryTracingConfig openTelemetryTracingConfig = openTelemetryConfig.tracing().orElseThrow();
        assertThat("Helidon OTel tracing", openTelemetryTracingConfig, is(notNullValue()));

        assertThat("Exporters",
                   openTelemetryTracingConfig.exporterConfigs().values(),
                   allOf(hasItems(instanceOf(OtlpHttpSpanExporter.class),
                                  instanceOf(LoggingSpanExporter.class)),
                         iterableWithSize(2)));

        assertThat("Sampler",
                   openTelemetryConfig.openTelemetrySdk().getSdkTracerProvider().getSampler().toString(),
                   is("AlwaysOffSampler"));

    }

    @Test
    void testTelemetryDefaults() {
        var config = Config.just(ConfigSources.create(
                """
                        telemetry:
                          service: "test-otel"
                        """,
                MediaTypes.APPLICATION_YAML));

        OpenTelemetryConfig openTelemetry = OpenTelemetryConfig.create(config.get("telemetry"));

        assertThat("Global", openTelemetry.global(), is(true));
        assertThat("Registered", openTelemetry.registered(), is(true));
        assertThat("Enabled", openTelemetry.enabled(), is(true));
    }

    @Test
    void testConfiguredSpanLimits() {
        var config = Config.just(ConfigSources.create(
                """
                        service: test-otel
                        global: false
                        signals:
                          tracing:
                            span-limits:
                              max-attributes: 10
                              max-events: 11
                              max-links: 12
                              max-attributes-per-event: 13
                              max-attributes-per-link: 14
                              max-attribute-value-length: 15
                        """,
                MediaTypes.APPLICATION_YAML));

        try (var sdk = OpenTelemetryConfig.create(config).openTelemetrySdk()) {
            var limits = sdk.getSdkTracerProvider().getSpanLimits();
            assertAll(
                    () -> assertThat("Span attributes", limits.getMaxNumberOfAttributes(), is(10)),
                    () -> assertThat("Span events", limits.getMaxNumberOfEvents(), is(11)),
                    () -> assertThat("Span links", limits.getMaxNumberOfLinks(), is(12)),
                    () -> assertThat("Event attributes", limits.getMaxNumberOfAttributesPerEvent(), is(13)),
                    () -> assertThat("Link attributes", limits.getMaxNumberOfAttributesPerLink(), is(14)),
                    () -> assertThat("Attribute value length", limits.getMaxAttributeValueLength(), is(15)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"tracing", "logging"})
    void testRejectsUnconfiguredProcessorExporters(String signal) {
        var config = Config.just(ConfigSources.create(
                """
                        service: test-otel
                        global: false
                        signals:
                          %s:
                            processors:
                              - type: simple
                                exporters: [first, second]
                        """.formatted(signal),
                MediaTypes.APPLICATION_YAML));

        var failure = assertThrows(Errors.ErrorMessagesException.class,
                                   () -> OpenTelemetryConfig.create(config).openTelemetrySdk().close());
        assertThat(failure.getMessage(),
                   allOf(containsString("processors[0].exporters[0]"),
                         containsString("processors[0].exporters[1]"),
                         containsString("must reference a configured exporter")));
    }

    @Test
    void testDisabled() {
        /*
        The main point of this test is to make sure that we can build the OpenTelemetryConfig object without errors when
        telemetry is disabled.
         */
        var config = Config.just(ConfigSources.create(
                """
                        telemetry:
                          service: test
                          enabled: false
                        """,
                MediaTypes.APPLICATION_YAML));

        OpenTelemetryConfig openTelemetry = OpenTelemetryConfig.create(config.get("telemetry"));
        assertThat("OpenTelemetry with config disabled", openTelemetry.openTelemetry(), is(equalTo(OpenTelemetry.noop())));
        assertThat("OpenTelemetry SDK with config disabled", openTelemetry.openTelemetrySdk(), is(notNullValue()));
        assertThat("OpenTelemetry SDK propagators with config disabled",
                   openTelemetry.openTelemetrySdk().getPropagators(),
                   is(equalTo(ContextPropagators.noop())));

    }

    @Test
    void testBase2ExponentialHistogramRecordMinMaxDefault() {
        var config = Config.just(ConfigSources.create(
                """
                        aggregation:
                          max-buckets: 152
                          max-scale: 19
                        """,
                MediaTypes.APPLICATION_YAML));

        var aggregationConfig = Base2ExponentialHistogramAggregationConfig.create(config.get("aggregation"));

        assertThat("Record min/max default",
                   aggregationConfig.recordMinMax(),
                   is(true));
    }

    @Test
    void testExplicitBucketHistogramRecordMinMaxDefault() {
        var config = Config.just(ConfigSources.create(
                """
                        aggregation:
                          bucket-boundaries: [3, 5, 7]
                        """,
                MediaTypes.APPLICATION_YAML));

        var aggregationConfig = ExplicitBucketHistogramAggregationConfig.create(config.get("aggregation"));

        assertThat("Record min/max default",
                   aggregationConfig.recordMinMax(),
                   is(true));
    }
}
