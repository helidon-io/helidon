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
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import io.helidon.common.Errors;
import io.helidon.common.media.type.MediaTypes;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor;
import io.opentelemetry.sdk.metrics.Aggregation;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.export.CollectionRegistration;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import io.opentelemetry.sdk.metrics.export.MetricReader;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.semconv.ContainerAttributes;
import io.opentelemetry.semconv.DeploymentAttributes;
import io.opentelemetry.semconv.ServiceAttributes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.arrayContaining;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TestResourceConfig {

    private static final String IMAGE_DIGEST = "sha256:"
            + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String CHECKOUT_REPO_DIGEST = "registry.example.com/retail/checkout@" + IMAGE_DIGEST;
    private static final String CHECKOUT_MIRROR_REPO_DIGEST = "mirror.example.com/retail/checkout@" + IMAGE_DIGEST;
    private static final String PROGRAMMATIC_REPO_DIGEST = "registry.example.com/programmatic@" + IMAGE_DIGEST;
    private static final String PROGRAMMATIC_MIRROR_REPO_DIGEST = "mirror.example.com/programmatic@" + IMAGE_DIGEST;
    private static final AttributeKey<String> CUSTOM_STRING = AttributeKey.stringKey("custom.string");
    private static final AttributeKey<Long> CUSTOM_LONG = AttributeKey.longKey("custom.long");
    private static final AttributeKey<Double> CUSTOM_DOUBLE = AttributeKey.doubleKey("custom.double");
    private static final AttributeKey<Boolean> CUSTOM_BOOLEAN = AttributeKey.booleanKey("custom.boolean");
    private static final AttributeKey<String> PRECEDENCE = AttributeKey.stringKey("custom.precedence");

    @Test
    void testDeclarativeResourceAttributesOnAllSignals() {
        var config = Config.just(ConfigSources.create(
                """
                        telemetry:
                          service: checkout
                          global: false
                          resource:
                            service-namespace: retail
                            service-instance-id: checkout-7f3a
                            deployment-environment-name: production
                            container-id: container-123
                            container-image-name: registry.example.com/retail/checkout
                            container-image-tags: [latest, "2.1"]
                            container-image-repo-digests:
                              - "%s"
                              - "%s"
                            attributes:
                              strings:
                                custom.string: common
                                custom.precedence: common
                                service.name: common-service
                                service.namespace: common-namespace
                              longs:
                                custom.long: 3
                              doubles:
                                custom.double: 4.5
                              booleans:
                                custom.boolean: true
                          signals:
                            tracing:
                              attributes:
                                strings:
                                  custom.precedence: tracing
                                  service.name: tracing-service
                                  service.namespace: tracing-namespace
                            metrics:
                              attributes:
                                strings:
                                  custom.precedence: metrics
                                  service.name: metrics-service
                                  service.namespace: metrics-namespace
                            logging:
                              attributes:
                                strings:
                                  custom.precedence: logging
                                  service.name: logging-service
                                  service.namespace: logging-namespace
                        """.formatted(CHECKOUT_REPO_DIGEST, CHECKOUT_MIRROR_REPO_DIGEST),
                MediaTypes.APPLICATION_YAML));

        var spanExporter = new CapturingSpanExporter();
        var metricExporter = new CapturingMetricExporter();
        var logExporter = new CapturingLogRecordExporter();
        var builder = OpenTelemetryConfig.builder().config(config.get("telemetry"));

        builder.tracing(OpenTelemetryTracingConfig.builder(builder.tracing().orElseThrow())
                                .addProcessor(SimpleSpanProcessor.create(spanExporter))
                                .build());
        builder.metrics(OpenTelemetryMetricsConfig.builder(builder.metrics().orElseThrow())
                                .addReader(PeriodicMetricReader.create(metricExporter))
                                .build());
        builder.logging(OpenTelemetryLoggingConfig.builder(builder.logging().orElseThrow())
                                .addProcessor(SimpleLogRecordProcessor.create(logExporter))
                                .build());

        var telemetryConfig = builder.buildPrototype();
        var resourceConfig = telemetryConfig.resource().orElseThrow();
        assertThat(resourceConfig.serviceNamespace().orElseThrow(), is("retail"));
        assertThat(resourceConfig.serviceInstanceId().orElseThrow(), is("checkout-7f3a"));
        assertThat(resourceConfig.deploymentEnvironmentName().orElseThrow(), is("production"));
        assertThat(resourceConfig.containerId().orElseThrow(), is("container-123"));
        assertThat(resourceConfig.containerImageName().orElseThrow(),
                   is("registry.example.com/retail/checkout"));
        assertThat(resourceConfig.containerImageTags(), is(List.of("latest", "2.1")));
        assertThat(resourceConfig.containerImageRepoDigests(),
                   is(List.of(CHECKOUT_REPO_DIGEST, CHECKOUT_MIRROR_REPO_DIGEST)));

        try (var sdk = telemetryConfig.openTelemetrySdk()) {
            sdk.getTracer("resource-test").spanBuilder("test-span").startSpan().end();
            sdk.getMeter("resource-test").counterBuilder("test-counter").build().add(1);
            assertThat(sdk.getSdkMeterProvider().forceFlush().join(5, TimeUnit.SECONDS).isSuccess(), is(true));
            sdk.getLogsBridge().get("resource-test").logRecordBuilder().setBody("test-log").emit();

            assertResource(spanExporter.resource(), "tracing");
            assertResource(metricExporter.resource(), "metrics");
            assertResource(logExporter.resource(), "logging");
        }
    }

    @Test
    void testProgrammaticResourceAttributes() {
        var spanExporter = new CapturingSpanExporter();
        var resourceConfig = OpenTelemetryResourceConfig.builder()
                .serviceNamespace("programmatic-namespace")
                .serviceInstanceId("programmatic-instance")
                .deploymentEnvironmentName("programmatic-environment")
                .containerId("programmatic-container")
                .containerImageName("registry.example.com/programmatic")
                .containerImageTags(List.of("latest", "3.0"))
                .containerImageRepoDigests(List.of(PROGRAMMATIC_REPO_DIGEST, PROGRAMMATIC_MIRROR_REPO_DIGEST))
                .attributes(Attributes.builder()
                                    .put(CUSTOM_STRING, "programmatic-string")
                                    .put(CUSTOM_LONG, 7L)
                                    .put(CUSTOM_DOUBLE, 8.5)
                                    .put(CUSTOM_BOOLEAN, true))
                .build();
        var telemetryConfig = OpenTelemetryConfig.builder()
                .service("programmatic-service")
                .global(false)
                .resource(resourceConfig)
                .tracing(OpenTelemetryTracingConfig.builder()
                                 .addProcessor(SimpleSpanProcessor.create(spanExporter))
                                 .build())
                .buildPrototype();

        try (var sdk = telemetryConfig.openTelemetrySdk()) {
            sdk.getTracer("resource-test").spanBuilder("test-span").startSpan().end();
            var resource = spanExporter.resource();
            assertThat(resource.getAttribute(ServiceAttributes.SERVICE_NAME), is("programmatic-service"));
            assertThat(resource.getAttribute(ServiceAttributes.SERVICE_NAMESPACE), is("programmatic-namespace"));
            assertThat(resource.getAttribute(ServiceAttributes.SERVICE_INSTANCE_ID), is("programmatic-instance"));
            assertThat(resource.getAttribute(DeploymentAttributes.DEPLOYMENT_ENVIRONMENT_NAME),
                       is("programmatic-environment"));
            assertThat(resource.getAttribute(ContainerAttributes.CONTAINER_ID), is("programmatic-container"));
            assertThat(resource.getAttribute(ContainerAttributes.CONTAINER_IMAGE_NAME),
                       is("registry.example.com/programmatic"));
            assertThat(resource.getAttribute(ContainerAttributes.CONTAINER_IMAGE_TAGS), is(List.of("latest", "3.0")));
            assertThat(resource.getAttribute(ContainerAttributes.CONTAINER_IMAGE_REPO_DIGESTS),
                       is(List.of(PROGRAMMATIC_REPO_DIGEST, PROGRAMMATIC_MIRROR_REPO_DIGEST)));
            assertThat(resource.getAttribute(CUSTOM_STRING), is("programmatic-string"));
            assertThat(resource.getAttribute(CUSTOM_LONG), is(7L));
            assertThat(resource.getAttribute(CUSTOM_DOUBLE), is(8.5));
            assertThat(resource.getAttribute(CUSTOM_BOOLEAN), is(true));
        }
    }

    @Test
    void testExporterDefinitionsAloneDoNotStartExporting() {
        var spanExporter = new CapturingSpanExporter();
        var metricExporter = new CapturingMetricExporter();
        var secondMetricExporter = new CapturingMetricExporter();
        var logExporter = new CapturingLogRecordExporter();
        var telemetryConfig = OpenTelemetryConfig.builder()
                .service("test-otel")
                .global(false)
                .tracing(OpenTelemetryTracingConfig.builder().putExporterConfig("spans", spanExporter).build())
                .metrics(OpenTelemetryMetricsConfig.builder()
                                 .putExporter("metrics", metricExporter)
                                 .putExporter("other-metrics", secondMetricExporter)
                                 .build())
                .logging(OpenTelemetryLoggingConfig.builder().putExporterConfig("logs", logExporter).build())
                .buildPrototype();

        try (var sdk = telemetryConfig.openTelemetrySdk()) {
            sdk.getTracer("test").spanBuilder("test-span").startSpan().end();
            sdk.getMeter("test").counterBuilder("test-counter").build().add(1);
            sdk.getLogsBridge().get("test").logRecordBuilder().setBody("test-log").emit();
            sdk.getSdkTracerProvider().forceFlush().join(5, TimeUnit.SECONDS);
            sdk.getSdkMeterProvider().forceFlush().join(5, TimeUnit.SECONDS);
            sdk.getSdkLoggerProvider().forceFlush().join(5, TimeUnit.SECONDS);
        }

        assertAll(
                () -> assertThat("Exported span resource", spanExporter.resource(), is(nullValue())),
                () -> assertThat("Exported metric resource", metricExporter.resource(), is(nullValue())),
                () -> assertThat("Second exported metric resource", secondMetricExporter.resource(), is(nullValue())),
                () -> assertThat("Exported log resource", logExporter.resource(), is(nullValue())),
                () -> assertThat("Unused span exporter shutdowns", spanExporter.shutdowns(), is(0)),
                () -> assertThat("Unused log exporter shutdowns", logExporter.shutdowns(), is(0)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testReaderRegistrationFailureShutsDownPipelineComponents(boolean throwDuringShutdown) {
        var spanExporter = new CapturingSpanExporter();
        var logExporter = new CapturingLogRecordExporter();
        var registrationFailure = new IllegalStateException("Reader failed during registration");
        var shutdownFailure = new IllegalStateException("Reader failed during shutdown");
        var reader = new FailingMetricReader(registrationFailure, shutdownFailure, throwDuringShutdown);
        var builder = OpenTelemetryConfig.builder()
                .service("test-otel")
                .global(false)
                .tracing(OpenTelemetryTracingConfig.builder()
                                 .addProcessor(SimpleSpanProcessor.create(spanExporter))
                                 .build())
                .metrics(OpenTelemetryMetricsConfig.builder().addReader(reader).build())
                .logging(OpenTelemetryLoggingConfig.builder()
                                 .addProcessor(SimpleLogRecordProcessor.create(logExporter))
                                 .build());

        var failure = assertThrows(IllegalStateException.class, builder::buildPrototype);
        assertAll(
                () -> assertThat("Original startup failure", failure, sameInstance(registrationFailure)),
                () -> assertThat("Cleanup failure", failure.getSuppressed(), arrayContaining(sameInstance(shutdownFailure))),
                () -> assertThat("Reader shutdowns", reader.shutdowns(), is(1)),
                () -> assertThat("Trace exporter shutdowns", spanExporter.shutdowns(), is(1)),
                () -> assertThat("Log exporter shutdowns", logExporter.shutdowns(), is(1)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "metrics: {readers: [{exporter: missing}]} | must reference a configured exporter",
            "logging: {processors: [{type: simple, exporters: [missing]}]} | must reference a configured exporter",
            "metrics: {views: [{instrument-selector: {invalid-key: value}, aggregation: {type: default}}]}"
                    + " | signals.metrics.views[0].instrument-selector must specify at least one selection criterion",
            "metrics: {exporters: [{timeout: -PT1S}]} | signals.metrics.exporters[0].timeout must be non-negative",
            "logging: {exporters: [{connect-timeout: -PT1S}]} | signals.logging.exporters[0].connect-timeout must be non-negative"
    })
    void testLaterSignalConfigurationFailureDoesNotStartBatchWorkers(String invalidSignal, String message) {
        var config = Config.just(ConfigSources.create(
                """
                        service: test-otel
                        global: false
                        signals:
                          tracing:
                            exporters:
                              - type: console
                            processors:
                              - type: batch
                          %s
                        """.formatted(invalidSignal),
                MediaTypes.APPLICATION_YAML));

        var existingWorkers = batchWorkers();
        var failure = assertThrows(Errors.ErrorMessagesException.class, () -> OpenTelemetryConfig.create(config));
        var newWorkers = batchWorkers();
        newWorkers.removeAll(existingWorkers);
        assertAll(
                () -> assertThat(failure.getMessage(), containsString(message)),
                () -> assertThat("Batch workers started by failed configuration", newWorkers, empty()));
    }

    @Test
    void testAllowsZeroOtlpTimeouts() {
        var config = Config.just(ConfigSources.create(
                """
                        exporters:
                          - name: collector
                            timeout: PT0S
                            connect-timeout: PT0S
                        """,
                MediaTypes.APPLICATION_YAML));

        try (var exporter = OpenTelemetryMetricsConfig.create(config).exporters().get("collector")) {
            assertThat(exporter, is(notNullValue()));
        }
    }

    @Test
    void testReportsInvalidActiveCertificateProxyPortsAcrossSignals() {
        var config = Config.just(ConfigSources.create(
                """
                        service: test-otel
                        global: false
                        signals:
                          tracing:
                            exporters:
                              - type: console
                            processors:
                              - type: batch
                          metrics:
                            exporters:
                              - certificate:
                                  content-plain: placeholder
                                  proxy-host: 127.0.0.1
                                  proxy-port: 65536
                              - certificate:
                                  content-plain: placeholder
                                  proxy-host: 127.0.0.1
                                  proxy-port: 65536
                                  use-proxy: false
                          logging:
                            exporters:
                              - certificate:
                                  content-plain: placeholder
                                  proxy-host: 127.0.0.1
                                  proxy-port: -1
                                  use-proxy: true
                              - certificate:
                                  content-plain: placeholder
                                  proxy-port: -1
                        """,
                MediaTypes.APPLICATION_YAML));

        var existingWorkers = batchWorkers();
        var failure = assertThrows(Errors.ErrorMessagesException.class, () -> OpenTelemetryConfig.create(config));
        var newWorkers = batchWorkers();
        newWorkers.removeAll(existingWorkers);
        assertAll(
                () -> assertThat(failure.getMessages(), hasSize(2)),
                () -> assertThat(failure.getMessage(),
                                 containsString("signals.metrics.exporters[0].certificate.proxy-port"
                                                        + " must be between 0 and 65535")),
                () -> assertThat(failure.getMessage(),
                                 containsString("signals.logging.exporters[0].certificate.proxy-port"
                                                        + " must be between 0 and 65535")),
                () -> assertThat("Batch workers started by failed configuration", newWorkers, empty()));
    }

    @Test
    void testReportsMalformedSelectedCertificateContentAcrossSignals() {
        var config = Config.just(ConfigSources.create(
                """
                        service: test-otel
                        global: false
                        signals:
                          tracing:
                            exporters:
                              - type: console
                            processors:
                              - type: batch
                          metrics:
                            exporters:
                              - certificate:
                                  content: '???'
                              - certificate:
                                  content-plain: placeholder
                                  content: '???'
                          logging:
                            exporters:
                              - certificate:
                                  content: '!!!'
                        """,
                MediaTypes.APPLICATION_YAML));

        var existingWorkers = batchWorkers();
        var failure = assertThrows(Errors.ErrorMessagesException.class, () -> OpenTelemetryConfig.create(config));
        var newWorkers = batchWorkers();
        newWorkers.removeAll(existingWorkers);
        assertAll(
                () -> assertThat(failure.getMessages(), hasSize(2)),
                () -> assertThat(failure.getMessage(),
                                 containsString("signals.metrics.exporters[0].certificate.content must be valid Base64")),
                () -> assertThat(failure.getMessage(),
                                 containsString("signals.logging.exporters[0].certificate.content must be valid Base64")),
                () -> assertThat("Batch workers started by failed configuration", newWorkers, empty()));
    }

    @Test
    void testReportsConfigurationErrorsAcrossSignalsTogether() {
        var config = Config.just(ConfigSources.create(
                """
                        service: test-otel
                        global: false
                        propagators: [tracecontext, unknown, missing]
                        signals:
                          tracing:
                            span-limits:
                              max-attributes-per-event: -1
                              max-attributes-per-link: -2
                            exporters:
                              - type: console
                            processors:
                              - type: batch
                          metrics:
                            exporters:
                              - name: remote
                                client:
                                  key:
                                    resource-path: missing-key.pem
                              - name: local
                                type: console
                            readers:
                              - exporter: unknown
                              - interval: PT0S
                          logging:
                            exporters:
                              - protocol: unsupported
                            log-limits:
                              max-number-of-attributes: -1
                            processors:
                              - type: simple
                                exporters: [unknown]
                        """,
                MediaTypes.APPLICATION_YAML));

        var failure = assertThrows(Errors.ErrorMessagesException.class, () -> OpenTelemetryConfig.create(config));
        assertAll(
                () -> assertThat(failure.getMessages(), hasSize(11)),
                () -> assertThat(failure.getMessage(), containsString("propagators[1] must be a supported propagator")),
                () -> assertThat(failure.getMessage(), containsString("propagators[2] must be a supported propagator")),
                () -> assertThat(failure.getMessage(), containsString("signals.tracing.span-limits.max-attributes-per-event")),
                () -> assertThat(failure.getMessage(), containsString("signals.tracing.span-limits.max-attributes-per-link")),
                () -> assertThat(failure.getMessage(), containsString("signals.metrics.readers[0].exporter must reference")),
                () -> assertThat(failure.getMessage(), containsString("signals.metrics.readers[1].exporter is required")),
                () -> assertThat(failure.getMessage(), containsString("signals.metrics.readers[1].interval must be greater than zero")),
                () -> assertThat(failure.getMessage(), containsString("signals.metrics.exporters[0].client.certificate is required")),
                () -> assertThat(failure.getMessage(), containsString("signals.logging.exporters[0].protocol must be http/proto or grpc")),
                () -> assertThat(failure.getMessage(), containsString("signals.logging.log-limits.max-number-of-attributes")),
                () -> assertThat(failure.getMessage(), containsString("signals.logging.processors[0].exporters[0] must reference")));
    }

    @Test
    void testReportsDuplicateExporterNamesTogether() {
        var config = Config.just(ConfigSources.create(
                """
                        service: test-otel
                        global: false
                        signals:
                          tracing:
                            exporters:
                              - name: collector
                                type: console
                              - name: collector
                                type: console
                          metrics:
                            exporters:
                              - name: collector
                                type: console
                              - name: collector
                                type: console
                              - name: collector
                                type: console
                          logging:
                            exporters:
                              - type: console
                              - name: "0"
                                type: console
                        """,
                MediaTypes.APPLICATION_YAML));

        var failure = assertThrows(Errors.ErrorMessagesException.class, () -> OpenTelemetryConfig.create(config));
        assertAll(
                () -> assertThat(failure.getMessages(), hasSize(4)),
                () -> assertThat(failure.getMessage(), containsString("signals.tracing.exporters[1].name must be unique")),
                () -> assertThat(failure.getMessage(), containsString("signals.metrics.exporters[1].name must be unique")),
                () -> assertThat(failure.getMessage(), containsString("signals.metrics.exporters[2].name must be unique")),
                () -> assertThat(failure.getMessage(), containsString("signals.logging.exporters[1].name must be unique")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"tracing", "metrics", "logging"})
    void testSignalConfigRejectsDuplicateExporterNamesBeforeLoadingResources(String signal) {
        var config = Config.just(ConfigSources.create(
                """
                        exporters:
                          - name: remote
                            certificate:
                              resource-path: missing-certificate-for-duplicate-exporter-test.pem
                          - name: collector
                            type: console
                          - name: collector
                            type: console
                        """,
                MediaTypes.APPLICATION_YAML));

        var failure = assertThrows(Errors.ErrorMessagesException.class, () -> {
            switch (signal) {
                case "tracing" -> OpenTelemetryTracingConfig.create(config);
                case "metrics" -> OpenTelemetryMetricsConfig.create(config);
                case "logging" -> OpenTelemetryLoggingConfig.create(config);
                default -> throw new IllegalArgumentException("Unexpected signal");
            }
        });
        assertThat(failure.getMessage(), containsString("exporters[2].name must be unique"));
    }

    @Test
    void testStandaloneLoggingReportsErrorsBeforeMapping() {
        var config = Config.just(ConfigSources.create(
                """
                        minimum-severity: invalid
                        log-limits:
                          max-number-of-attributes: -1
                        exporters:
                          - endpoint: https:/missing-host
                            retry-policy:
                              max-attempts: 1
                              max-backoff: PT0S
                        processors:
                          - type: simple
                            exporters: [first, second]
                        attributes:
                          longs:
                            requests: invalid
                        """,
                MediaTypes.APPLICATION_YAML));

        var failure = assertThrows(Errors.ErrorMessagesException.class,
                                   () -> OpenTelemetryLoggingConfig.builder().config(config));
        assertAll(
                () -> assertThat(failure.getMessages(), hasSize(8)),
                () -> assertThat(failure.getMessage(), containsString("minimum-severity must be a severity")),
                () -> assertThat(failure.getMessage(), containsString("log-limits.max-number-of-attributes")),
                () -> assertThat(failure.getMessage(), containsString("exporters[0].endpoint must specify a host")),
                () -> assertThat(failure.getMessage(), containsString("exporters[0].retry-policy.max-attempts")),
                () -> assertThat(failure.getMessage(), containsString("exporters[0].retry-policy.max-backoff")),
                () -> assertThat(failure.getMessage(), containsString("processors[0].exporters[0] must reference")),
                () -> assertThat(failure.getMessage(), containsString("processors[0].exporters[1] must reference")),
                () -> assertThat(failure.getMessage(), containsString("attributes.longs.requests must be a long")));
    }

    @Test
    void testStandaloneTracingReportsErrorsBeforeMapping() {
        var config = Config.just(ConfigSources.create(
                """
                        sampler:
                          type: invalid
                        span-limits:
                          max-attributes-per-event: -1
                        exporters:
                          - name: local
                            type: console
                          - name: local
                            type: console
                        processors:
                          - type: batch
                            exporters: [missing]
                        """,
                MediaTypes.APPLICATION_YAML));

        var failure = assertThrows(Errors.ErrorMessagesException.class, () -> OpenTelemetryTracingConfig.create(config));
        assertAll(
                () -> assertThat(failure.getMessages(), hasSize(4)),
                () -> assertThat(failure.getMessage(), containsString("sampler.type must be a supported sampler type")),
                () -> assertThat(failure.getMessage(), containsString("span-limits.max-attributes-per-event")),
                () -> assertThat(failure.getMessage(), containsString("exporters[1].name must be unique")),
                () -> assertThat(failure.getMessage(), containsString("processors[0].exporters[0] must reference")));
    }

    @Test
    void testStandaloneMetricsReportsErrorsBeforeMapping() {
        var config = Config.just(ConfigSources.create(
                """
                        readers:
                          - exporter: missing
                            interval: invalid
                        exporters:
                          - type: console
                            temporality-preference: invalid
                        views:
                          - aggregation:
                              type: sum
                            attribute-filter: '['
                            cardinality-limit: 0
                        """,
                MediaTypes.APPLICATION_YAML));

        var failure = assertThrows(Errors.ErrorMessagesException.class, () -> OpenTelemetryMetricsConfig.create(config));
        assertAll(
                () -> assertThat(failure.getMessages(), hasSize(6)),
                () -> assertThat(failure.getMessage(), containsString("readers[0].interval must be a duration")),
                () -> assertThat(failure.getMessage(), containsString("readers[0].exporter must reference")),
                () -> assertThat(failure.getMessage(), containsString("exporters[0].temporality-preference")),
                () -> assertThat(failure.getMessage(), containsString("views[0].attribute-filter must be a regular expression")),
                () -> assertThat(failure.getMessage(), containsString("views[0].instrument-selector is required")),
                () -> assertThat(failure.getMessage(), containsString("views[0].cardinality-limit must be greater than zero")));
    }

    @Test
    void testStandaloneMetricsCanCopyBuilderWithProgrammaticExporter() {
        var config = Config.just(ConfigSources.create(
                """
                        readers:
                          - exporter: local
                        """,
                MediaTypes.APPLICATION_YAML));
        var exporter = new CapturingMetricExporter();
        var builder = OpenTelemetryMetricsConfig.builder()
                .putExporter("local", exporter)
                .config(config);
        var metrics = OpenTelemetryMetricsConfig.builder().from(builder).build();
        var telemetry = OpenTelemetryConfig.builder().service("test-otel").metrics(metrics).buildPrototype();

        try (var sdk = telemetry.openTelemetrySdk()) {
            sdk.getMeter("test").counterBuilder("test-counter").build().add(1);
            sdk.getSdkMeterProvider().forceFlush().join(5, TimeUnit.SECONDS);
        }

        assertThat(exporter.resource().getAttribute(ServiceAttributes.SERVICE_NAME), is("test-otel"));
    }

    @Test
    void testOmittedResourceSettingsPreserveDefaults() {
        var spanExporter = new CapturingSpanExporter();
        var telemetryConfig = OpenTelemetryConfig.builder()
                .service("default-resource-service")
                .global(false)
                .tracing(OpenTelemetryTracingConfig.builder()
                                 .addProcessor(SimpleSpanProcessor.create(spanExporter))
                                 .build())
                .buildPrototype();

        try (var sdk = telemetryConfig.openTelemetrySdk()) {
            sdk.getTracer("resource-test").spanBuilder("test-span").startSpan().end();
            var resource = spanExporter.resource();
            var defaultResource = Resource.getDefault();
            assertThat(resource.getAttribute(ServiceAttributes.SERVICE_NAMESPACE),
                       is(defaultResource.getAttribute(ServiceAttributes.SERVICE_NAMESPACE)));
            assertThat(resource.getAttribute(ServiceAttributes.SERVICE_INSTANCE_ID),
                       is(defaultResource.getAttribute(ServiceAttributes.SERVICE_INSTANCE_ID)));
            assertThat(resource.getAttribute(DeploymentAttributes.DEPLOYMENT_ENVIRONMENT_NAME),
                       is(defaultResource.getAttribute(DeploymentAttributes.DEPLOYMENT_ENVIRONMENT_NAME)));
            assertThat(resource.getAttribute(ContainerAttributes.CONTAINER_ID),
                       is(defaultResource.getAttribute(ContainerAttributes.CONTAINER_ID)));
            assertThat(resource.getAttribute(ContainerAttributes.CONTAINER_IMAGE_NAME),
                       is(defaultResource.getAttribute(ContainerAttributes.CONTAINER_IMAGE_NAME)));
            assertThat(resource.getAttribute(ContainerAttributes.CONTAINER_IMAGE_TAGS),
                       is(defaultResource.getAttribute(ContainerAttributes.CONTAINER_IMAGE_TAGS)));
            assertThat(resource.getAttribute(ContainerAttributes.CONTAINER_IMAGE_REPO_DIGESTS),
                       is(defaultResource.getAttribute(ContainerAttributes.CONTAINER_IMAGE_REPO_DIGESTS)));
        }
    }

    @Test
    void testSuppliedOpenTelemetryTakesPrecedence() {
        var supplied = OpenTelemetry.noop();
        var telemetryConfig = OpenTelemetryConfig.builder()
                .service("ignored-service")
                .resource(OpenTelemetryResourceConfig.builder()
                                  .serviceNamespace("ignored-namespace")
                                  .build())
                .openTelemetry(supplied)
                .buildPrototype();

        assertThat(telemetryConfig.openTelemetry(), sameInstance(supplied));
        telemetryConfig.openTelemetrySdk().close();
    }

    private static void assertResource(Resource resource, String expectedPrecedence) {
        assertThat(resource, is(notNullValue()));
        assertThat(resource.getAttribute(ServiceAttributes.SERVICE_NAME), is("checkout"));
        assertThat(resource.getAttribute(ServiceAttributes.SERVICE_NAMESPACE), is("retail"));
        assertThat(resource.getAttribute(ServiceAttributes.SERVICE_INSTANCE_ID), is("checkout-7f3a"));
        assertThat(resource.getAttribute(DeploymentAttributes.DEPLOYMENT_ENVIRONMENT_NAME), is("production"));
        assertThat(resource.getAttribute(ContainerAttributes.CONTAINER_ID), is("container-123"));
        assertThat(resource.getAttribute(ContainerAttributes.CONTAINER_IMAGE_NAME),
                   is("registry.example.com/retail/checkout"));
        assertThat(resource.getAttribute(ContainerAttributes.CONTAINER_IMAGE_TAGS), is(List.of("latest", "2.1")));
        assertThat(resource.getAttribute(ContainerAttributes.CONTAINER_IMAGE_REPO_DIGESTS),
                   is(List.of(CHECKOUT_REPO_DIGEST, CHECKOUT_MIRROR_REPO_DIGEST)));
        assertThat(resource.getAttribute(CUSTOM_STRING), is("common"));
        assertThat(resource.getAttribute(CUSTOM_LONG), is(3L));
        assertThat(resource.getAttribute(CUSTOM_DOUBLE), is(4.5));
        assertThat(resource.getAttribute(CUSTOM_BOOLEAN), is(true));
        assertThat(resource.getAttribute(PRECEDENCE), is(expectedPrecedence));
    }

    private static CompletableResultCode success() {
        return CompletableResultCode.ofSuccess();
    }

    private static Set<Thread> batchWorkers() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.getName().startsWith("BatchSpanProcessor_WorkerThread")
                        || thread.getName().startsWith("BatchLogRecordProcessor_WorkerThread"))
                .collect(Collectors.toSet());
    }

    private static final class CapturingSpanExporter implements SpanExporter {
        private final AtomicReference<Resource> resource = new AtomicReference<>();
        private final AtomicInteger shutdowns = new AtomicInteger();

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            resource.set(spans.iterator().next().getResource());
            return success();
        }

        @Override
        public CompletableResultCode flush() {
            return success();
        }

        @Override
        public CompletableResultCode shutdown() {
            shutdowns.incrementAndGet();
            return success();
        }

        private Resource resource() {
            return resource.get();
        }

        private int shutdowns() {
            return shutdowns.get();
        }
    }

    private static final class CapturingMetricExporter implements MetricExporter {
        private final AtomicReference<Resource> resource = new AtomicReference<>();

        @Override
        public AggregationTemporality getAggregationTemporality(InstrumentType instrumentType) {
            return AggregationTemporality.CUMULATIVE;
        }

        @Override
        public Aggregation getDefaultAggregation(InstrumentType instrumentType) {
            return Aggregation.defaultAggregation();
        }

        @Override
        public CompletableResultCode export(Collection<MetricData> metrics) {
            resource.set(metrics.iterator().next().getResource());
            return success();
        }

        @Override
        public CompletableResultCode flush() {
            return success();
        }

        @Override
        public CompletableResultCode shutdown() {
            return success();
        }

        private Resource resource() {
            return resource.get();
        }
    }

    private static final class CapturingLogRecordExporter implements LogRecordExporter {
        private final AtomicReference<Resource> resource = new AtomicReference<>();
        private final AtomicInteger shutdowns = new AtomicInteger();

        @Override
        public CompletableResultCode export(Collection<LogRecordData> logs) {
            resource.set(logs.iterator().next().getResource());
            return success();
        }

        @Override
        public CompletableResultCode flush() {
            return success();
        }

        @Override
        public CompletableResultCode shutdown() {
            shutdowns.incrementAndGet();
            return success();
        }

        private Resource resource() {
            return resource.get();
        }

        private int shutdowns() {
            return shutdowns.get();
        }
    }

    private static final class FailingMetricReader implements MetricReader {
        private final IllegalStateException registrationFailure;
        private final IllegalStateException shutdownFailure;
        private final boolean throwDuringShutdown;
        private int shutdowns;

        private FailingMetricReader(IllegalStateException registrationFailure,
                                    IllegalStateException shutdownFailure,
                                    boolean throwDuringShutdown) {
            this.registrationFailure = registrationFailure;
            this.shutdownFailure = shutdownFailure;
            this.throwDuringShutdown = throwDuringShutdown;
        }

        @Override
        public void register(CollectionRegistration registration) {
            throw registrationFailure;
        }

        @Override
        public AggregationTemporality getAggregationTemporality(InstrumentType instrumentType) {
            return AggregationTemporality.CUMULATIVE;
        }

        @Override
        public CompletableResultCode forceFlush() {
            return success();
        }

        @Override
        public CompletableResultCode shutdown() {
            shutdowns++;
            if (throwDuringShutdown) {
                throw shutdownFailure;
            }
            return CompletableResultCode.ofExceptionalFailure(shutdownFailure);
        }

        private int shutdowns() {
            return shutdowns;
        }
    }
}
