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
import java.util.Optional;

import io.helidon.builder.api.Option;
import io.helidon.builder.api.Prototype;
import io.helidon.common.Api;

import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.sdk.OpenTelemetrySdk;

/**
 * OpenTelemetry settings.
 */
@Api.Preview
@Prototype.Blueprint(decorator = OpenTelemetryConfigSupport.BuildDecorator.class)
@Prototype.Configured("telemetry")
@Prototype.CustomMethods(OpenTelemetryConfigSupport.CustomMethods.class)
@Prototype.IncludeDefaultMethods("resource")
interface OpenTelemetryConfigBlueprint extends Prototype.Factory<HelidonOpenTelemetry> {

    /**
     * Records validation of the configuration node before the generated builder reads individual settings.
     *
     * @hidden internal use only
     * @return whether configuration validation completed
     */
    @Option.Configured(merge = true, metadata = false)
    @Option.Access("")
    @Option.Redundant
    boolean configValidated();

    /**
     * Service name used in sending telemetry data to the collector.
     *
     * @return service name
     */
    @Option.Configured
    @Option.Required
    String service();

    /**
     * Resource settings shared by all configured signals.
     *
     * @return resource settings
     */
    @Option.Configured
    default Optional<OpenTelemetryResourceConfig> resource() {
        return Optional.empty();
    }

    /**
     * Whether the OpenTelemetry support is enabled.
     *
     * @return true if enabled; false otherwise
     */
    @Option.Configured
    @Option.DefaultBoolean(true)
    boolean enabled();

    /**
     * Whether this configuration should contribute the application-wide {@link io.opentelemetry.api.OpenTelemetry} instance
     * through Helidon's service registry ownership path.
     *
     * @return true if the configured instance should be application-wide when resolved by the service registry; false otherwise
     */
    @Option.Configured
    @Option.DefaultBoolean(true)
    boolean registered();

    /**
     * Whether the {@link io.opentelemetry.api.OpenTelemetry} instance created from this configuration should be published
     * as the OpenTelemetry global instance before any other code initializes
     * {@link io.opentelemetry.api.GlobalOpenTelemetry}, because OpenTelemetry globals are JVM-wide and can be assigned only
     * once; if an OpenTelemetry global already exists, Helidon leaves it unchanged and uses the existing global as the
     * application OpenTelemetry instance.
     *
     * @return true if the configured instance should be published to OpenTelemetry global; false otherwise
     */
    @Option.Configured
    @Option.DefaultBoolean(true)
    boolean global();

    /**
     * OpenTelemetry {@link io.opentelemetry.context.propagation.TextMapPropagator} instances added explicitly by the app.
     * <p>
     * Default: {@value ContextPropagationType#DEFAULT_NAMES}.
     * @see io.helidon.telemetry.otelconfig.ContextPropagationType
     * @return propagators
     */
    @Option.Configured
    @Option.Singular
    @Option.DefaultCode("new java.util.ArrayList<>(io.helidon.telemetry.otelconfig.ContextPropagationType.DEFAULT_PROPAGATORS)")
    List<TextMapPropagator> propagators();

    /**
     * OpenTelemetry tracing settings.
     *
     * @return tracing settings
     */
    @Option.Configured("signals.tracing")
    Optional<OpenTelemetryTracingConfig> tracing();

    /**
     * OpenTelemetry metrics settings.
     *
     * @return metrics settings
     */
    @Option.Configured("signals.metrics")
    Optional<OpenTelemetryMetricsConfig> metrics();

    /**
     * OpenTelemetry logging settings.
     *
     * @return logging settings
     */
    @Option.Configured("signals.logging")
    Optional<OpenTelemetryLoggingConfig> logging();

    /**
     * The {@link io.opentelemetry.api.OpenTelemetry} instance to use for telemetry.
     * <p>
     * Typically, this value will be the OpenTelemetry SDK instance created using this configuration, unless application
     * code has set the instance explicitly on the builder.
     *
     * @return the OpenTelemetry instance
     */
    io.opentelemetry.api.OpenTelemetry openTelemetry();

    /**
     * Share the prepared OpenTelemetry SDK.
      * <p>
     * The {@link io.opentelemetry.sdk.OpenTelemetrySdk} to use (restricted visibility).
     *
     * @hidden internal use only
     * @return the SDK
     */
    @Option.Access("")
    OpenTelemetrySdk openTelemetrySdk();

}
