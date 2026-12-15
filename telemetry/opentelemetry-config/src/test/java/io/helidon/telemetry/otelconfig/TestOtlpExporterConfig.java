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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import io.helidon.config.Config;
import io.helidon.config.ConfigSources;

import io.opentelemetry.api.metrics.MeterProvider;
import io.opentelemetry.sdk.common.export.MemoryMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;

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
