/*
 * Copyright (c) 2025, 2026 Oracle and/or its affiliates.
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

import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.helidon.builder.api.Option;
import io.helidon.builder.api.Prototype;
import io.helidon.common.Api;

import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.sdk.trace.SpanLimits;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.trace.samplers.Sampler;

/**
 * OpenTelemetry tracer settings. Optional values left unspecified in the configuration defer to the OpenTelemetry defaults.
 */
@Api.Preview
@Prototype.Configured
@Prototype.Blueprint(decorator = OpenTelemetryTracingConfigSupport.BuilderDecorator.class)
@Prototype.CustomMethods(OpenTelemetryTracingConfigSupport.CustomMethods.class)
interface OpenTelemetryTracingConfigBlueprint {

    // Keep this option first so validation runs before the generated builder maps the other settings.
    /**
     * Information shared with the parent prototype.
     *
     * @hidden internal use only
     * @return shared tracer builder information
     */
    @Option.Configured(merge = true, metadata = false)
    @Option.Decorator(OpenTelemetryTracingConfigSupport.ConfigValidator.class)
    @Option.Access("")
    TracingBuilderInfo tracingBuilderInfo();

    /**
     * Tracing sampler.
     *
     * @return tracing sampler
     */
    @Option.Configured()
    Optional<Sampler> sampler();

    /**
     * Tracing span limits.
     *
     * @return tracing span limits
     */
    @Option.Configured
    Optional<SpanLimits> spanLimits();

    /**
     * Settings for span processors.
     *
     * @return span processors
     */
    @Option.Access("")
    @Option.Configured("processors")
    @Option.Singular
    List<ProcessorConfig> processorConfigs();

    /**
     * Constructed span processors.
     *
     * @return span processors
     */
    @Option.Singular
    List<SpanProcessor> processors();

    /**
     * Name/value pairs passed to OpenTelemetry.
     *
     * @return typed attribute settings
     */
    @Option.Configured
    Optional<AttributesBuilder> attributes();

    /**
     * Span exporters.
     * <p>
     * The key in the map is a unique name--of the user's choice--for the exporter config settings.
     * The {@link ProcessorConfig#exporters()} config setting for a processor config specifies zero
     * or more of these names to associate the exporters built from the exporter configs with the processor
     * built from the processor config.
     *
     * @return span exporters
     */
    @Option.Access("")
    @Option.Configured("exporters")
    @Option.Singular
    Map<String, SpanExporter> exporterConfigs();

}
