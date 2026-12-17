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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.common.Errors;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.HttpRouting;

import io.opentelemetry.api.metrics.MeterProvider;
import io.opentelemetry.sdk.common.export.MemoryMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TestOtlpExporterConfig {
    @ParameterizedTest
    @EnumSource(OtlpExporterProtocolType.class)
    void testSpanExporter(OtlpExporterProtocolType protocol) {
        try (var exporter = OtlpExporterConfigSupport.CustomMethods.createSpanExporter(exporterConfig(protocol))) {
            assertThat(exporter.toString(), containsString("memoryMode=IMMUTABLE_DATA"));
            assertThat(exporter.toString(), containsString("internalTelemetrySchemaVersion=LATEST"));
        }
    }

    @ParameterizedTest
    @EnumSource(OtlpExporterProtocolType.class)
    void testLogRecordExporter(OtlpExporterProtocolType protocol) {
        try (var exporter = OtlpExporterConfigSupport.CustomMethods.createLogRecordExporter(exporterConfig(protocol))) {
            assertThat(exporter.toString(), containsString("memoryMode=IMMUTABLE_DATA"));
            assertThat(exporter.toString(), containsString("internalTelemetrySchemaVersion=LATEST"));
        }
    }

    @ParameterizedTest
    @EnumSource(OtlpExporterProtocolType.class)
    void testMetricExporter(OtlpExporterProtocolType protocol) {
        try (var exporter = OpenTelemetryMetricsConfigSupport.CustomMethods.createExporter(exporterConfig(protocol))) {
            assertThat(exporter.getMemoryMode(), is(MemoryMode.IMMUTABLE_DATA));
            assertThat(exporter.toString(), containsString("internalTelemetrySchemaVersion=LATEST"));
        }
    }

    @Test
    void testMeterProvider() {
        MeterProvider meterProvider = MeterProvider.noop()::meterBuilder;
        List<MeterProvider> applied = new ArrayList<>();

        applyMeterProvider(OtlpExporterConfig.create(), applied);
        assertThat(applied, is(empty()));

        applyMeterProvider(OtlpExporterConfig.builder().meterProvider(meterProvider).build(), applied);
        assertThat(applied, contains(sameInstance(meterProvider)));
    }

    @Test
    void testConfiguredClientTlsArgumentOrder() {
        var config = OtlpExporterConfig.create(Config.just(ConfigSources.create(Map.of(
                "client.key.content-plain", "test key marker",
                "client.certificate.content-plain", "test certificate marker"))));
        List<String> applied = new ArrayList<>();

        OtlpExporterConfigSupport.CustomMethods.apply(config,
                                                      _ -> { },
                                                      _ -> { },
                                                      _ -> { },
                                                      _ -> { },
                                                      (_, _) -> { },
                                                      _ -> { },
                                                      (key, certificate) -> {
                                                          applied.add(new String(key, StandardCharsets.UTF_8));
                                                          applied.add(new String(certificate, StandardCharsets.UTF_8));
                                                      },
                                                      _ -> { },
                                                      (_, _) -> { },
                                                      _ -> { },
                                                      _ -> { },
                                                      _ -> { });

        assertThat(applied, contains("test key marker", "test certificate marker"));
    }

    @ParameterizedTest
    @CsvSource({"key, certificate", "certificate, key"})
    void testClientTlsRequiresBothParts(String configured, String missing) {
        var config = Config.just(ConfigSources.create(Map.of(
                "client." + configured + ".resource-path", "missing-tls-resource.pem")));
        var failure = assertThrows(Errors.ErrorMessagesException.class,
                                   () -> OtlpExporterConfigSupport.CustomMethods.createSpanExporter(config).close());
        assertThat(failure.getMessage(),
                   containsString("client." + missing + " is required when client." + configured + " is set"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"tracing", "metrics", "logging"})
    void testLoadsCertificateResourceOnce(String signal) {
        var requests = new AtomicInteger();
        var server = WebServer.builder()
                .host("127.0.0.1")
                .port(0)
                .routing(HttpRouting.builder().get("/certificate", (_, response) -> {
                    requests.incrementAndGet();
                    response.send("intentionally invalid certificate");
                }))
                .build()
                .start();
        try {
            var config = Config.just(ConfigSources.create(Map.of(
                    "certificate.uri", "http://127.0.0.1:" + server.port() + "/certificate")));
            var failure = assertThrows(IllegalStateException.class, () -> {
                var exporter = switch (signal) {
                    case "tracing" -> OtlpExporterConfigSupport.CustomMethods.createSpanExporter(config);
                    case "metrics" -> OpenTelemetryMetricsConfigSupport.CustomMethods.createExporter(config);
                    case "logging" -> OtlpExporterConfigSupport.CustomMethods.createLogRecordExporter(config);
                    default -> throw new IllegalArgumentException("Unexpected signal");
                };
                exporter.close();
            });
            assertThat(failure.getMessage(), containsString("X509TrustManager"));
            assertThat("Certificate resource requests", requests.get(), is(1));
        } finally {
            server.stop();
        }
    }

    private static Config exporterConfig(OtlpExporterProtocolType protocol) {
        return Config.just(ConfigSources.create(Map.of("type", "otlp",
                                                       "protocol", protocol.name(),
                                                       "memory-mode", "IMMUTABLE_DATA",
                                                       "internal-telemetry-version", "LATEST")));
    }

    private static void applyMeterProvider(OtlpExporterConfig config, List<MeterProvider> applied) {
        OtlpExporterConfigSupport.CustomMethods.apply(config,
                                                      _ -> { },
                                                      _ -> { },
                                                      _ -> { },
                                                      _ -> { },
                                                      (_, _) -> { },
                                                      _ -> { },
                                                      (_, _) -> { },
                                                      _ -> { },
                                                      (_, _) -> { },
                                                      _ -> { },
                                                      _ -> { },
                                                      applied::add);
    }
}
