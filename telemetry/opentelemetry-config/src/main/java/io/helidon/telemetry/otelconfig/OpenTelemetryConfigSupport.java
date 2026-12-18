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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Stream;

import io.helidon.builder.api.Prototype;
import io.helidon.config.Config;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.semconv.ContainerAttributes;
import io.opentelemetry.semconv.DeploymentAttributes;
import io.opentelemetry.semconv.ServiceAttributes;

final class OpenTelemetryConfigSupport {

    private OpenTelemetryConfigSupport() {
    }

    private static OpenTelemetrySdk noopOpenTelemetrySdk() {
        return OpenTelemetrySdk.builder().build();
    }

    private static OpenTelemetrySdk buildSdk(OpenTelemetryConfig.BuilderBase<?, ?> target) {
        var openTelemetrySdkBuilder = OpenTelemetrySdk.builder();

        if (!target.propagators().isEmpty()) {
            openTelemetrySdkBuilder.setPropagators(ContextPropagators.create(
                    TextMapPropagator.composite(target.propagators())));
        }

        if (target.tracing().isPresent()) {
            var tracingConfig = target.tracing().get();
            var tracingBuilderInfo = (TracingBuilderInfo.Prepared) tracingConfig.tracingBuilderInfo();
            var sdkTracerProviderBuilder = tracingBuilderInfo.sdkTracerProviderBuilder();

            var resource = resource(target, tracingBuilderInfo.attributesBuilder());
            sdkTracerProviderBuilder.setResource(resource);

            openTelemetrySdkBuilder.setTracerProvider(sdkTracerProviderBuilder.build());
        }

        if (target.metrics().isPresent()) {
            var metricsConfig = target.metrics().get();
            var metricsBuilderInfo = (MetricsBuilderInfo.Prepared) metricsConfig.metricsBuilderInfo();
            var sdkMeterProviderBuilder = metricsBuilderInfo.sdkMeterProviderBuilder();

            var resource = resource(target, metricsBuilderInfo.attributesBuilder());
            sdkMeterProviderBuilder.setResource(resource);

            openTelemetrySdkBuilder.setMeterProvider(sdkMeterProviderBuilder.build());
        }

        if (target.logging().isPresent()) {
            var loggingConfig = target.logging().get();
            var loggingBuilderInfo = (LoggingBuilderInfo.Prepared) loggingConfig.loggingBuilderInfo();
            var sdkLoggerProviderBuilder = loggingBuilderInfo.sdkLoggerProviderBuilder();

            var resource = resource(target, loggingBuilderInfo.attributesBuilder());
            sdkLoggerProviderBuilder.setResource(resource);

            openTelemetrySdkBuilder.setLoggerProvider(sdkLoggerProviderBuilder.build());
        }

        return openTelemetrySdkBuilder.build();
    }

    private static void shutDownAfterFailedStartup(OpenTelemetryConfig.BuilderBase<?, ?> target, Throwable startupFailure) {
        // A provider constructor can fail after starting some of its components, without returning a provider to close.
        Set<Object> closing = Collections.newSetFromMap(new IdentityHashMap<>());
        List<CompletableResultCode> pending = new ArrayList<>();
        target.logging().ifPresent(config -> config.processors()
                .forEach(processor -> shutDown(processor, processor::shutdown, closing, pending, startupFailure)));
        target.metrics().ifPresent(config -> config.readers()
                .forEach(reader -> shutDown(reader, reader::shutdown, closing, pending, startupFailure)));
        target.tracing().ifPresent(config -> config.processors()
                .forEach(processor -> shutDown(processor, processor::shutdown, closing, pending, startupFailure)));

        CompletableResultCode.ofAll(pending).join(10, TimeUnit.SECONDS);
        for (var result : pending) {
            if (result.isSuccess()) {
                continue;
            }
            var failure = result.getFailureThrowable();
            if (failure == null) {
                failure = new IllegalStateException(result.isDone()
                                                            ? "OpenTelemetry component shutdown failed"
                                                            : "OpenTelemetry component shutdown did not complete");
            }
            if (failure != startupFailure) {
                startupFailure.addSuppressed(failure);
            }
        }
    }

    private static void shutDown(Object component,
                                 Supplier<CompletableResultCode> shutdown,
                                 Set<Object> closing,
                                 List<CompletableResultCode> pending,
                                 Throwable startupFailure) {
        if (closing.add(component)) {
            try {
                pending.add(Objects.requireNonNull(shutdown.get(), "OpenTelemetry component shutdown result is required"));
            } catch (RuntimeException | Error failure) {
                if (failure != startupFailure) {
                    startupFailure.addSuppressed(failure);
                }
            }
        }
    }

    private static Resource resource(OpenTelemetryConfig.BuilderBase<?, ?> target,
                                     AttributesBuilder signalAttributesBuilder) {
        var resourceConfig = target.resource();
        var commonAttributes = resourceConfig
                .flatMap(OpenTelemetryResourceConfig::attributes)
                .map(AttributesBuilder::build)
                .orElseGet(Attributes::empty);

        var semanticAttributesBuilder = Attributes.builder()
                .put(ServiceAttributes.SERVICE_NAME, target.service().orElseThrow());
        resourceConfig.ifPresent(config -> {
            config.serviceNamespace().ifPresent(value -> semanticAttributesBuilder.put(ServiceAttributes.SERVICE_NAMESPACE,
                                                                                        value));
            config.serviceInstanceId().ifPresent(value -> semanticAttributesBuilder.put(ServiceAttributes.SERVICE_INSTANCE_ID,
                                                                                         value));
            config.deploymentEnvironmentName()
                    .ifPresent(value -> semanticAttributesBuilder.put(DeploymentAttributes.DEPLOYMENT_ENVIRONMENT_NAME,
                                                                      value));
            config.containerId().ifPresent(value -> semanticAttributesBuilder.put(ContainerAttributes.CONTAINER_ID,
                                                                                  value));
            config.containerImageName()
                    .ifPresent(value -> semanticAttributesBuilder.put(ContainerAttributes.CONTAINER_IMAGE_NAME, value));
            if (!config.containerImageTags().isEmpty()) {
                semanticAttributesBuilder.put(ContainerAttributes.CONTAINER_IMAGE_TAGS, config.containerImageTags());
            }
            if (!config.containerImageRepoDigests().isEmpty()) {
                semanticAttributesBuilder.put(ContainerAttributes.CONTAINER_IMAGE_REPO_DIGESTS,
                                              config.containerImageRepoDigests());
            }
        });

        return Resource.getDefault()
                .merge(Resource.create(commonAttributes))
                .merge(Resource.create(signalAttributesBuilder.build()))
                .merge(Resource.create(semanticAttributesBuilder.build()));
    }

    static class BuildDecorator implements Prototype.BuilderDecorator<OpenTelemetryConfig.BuilderBase<?, ?>> {

        @Override
        public void decorate(OpenTelemetryConfig.BuilderBase<?, ?> target) {

            /*
            If the app set the OpenTelemetry instance on the builder explicitly then that overrides what we would
            derive from the settings.
             */
            if (target.openTelemetry().isPresent()) {
                if (target.openTelemetrySdk().isEmpty()) {
                    var openTelemetry = target.openTelemetry().get();
                    target.openTelemetrySdk(openTelemetry instanceof OpenTelemetrySdk sdk
                                                    ? sdk
                                                    : noopOpenTelemetrySdk());
                }
                return;
            }

            if (target.enabled()) {
                OpenTelemetrySdk sdk;
                try {
                    sdk = buildSdk(target);
                } catch (RuntimeException | Error failure) {
                    shutDownAfterFailedStartup(target, failure);
                    throw failure;
                }
                target.openTelemetrySdk(sdk).openTelemetry(sdk);
            } else {
                target.openTelemetrySdk(noopOpenTelemetrySdk())
                        .openTelemetry(OpenTelemetry.noop());
            }
        }

    }

    static class CustomMethods {

        private CustomMethods() {
        }

        @Prototype.ConfigFactoryMethod("openTelemetrySdk")
        static OpenTelemetrySdk validateConfiguration(Config config) {
            TelemetryConfigValidation.validate(config);
            // An absent mapping result leaves the SDK option for the build decorator.
            return null;
        }

        /**
         * Converts a config node for propagators into a list of {@link io.opentelemetry.context.propagation.TextMapPropagator}.
         * <p>
         * As a user convenience, the config node can be either a node list (in which case each node's string value will be
         * used for a propagator name) or the node can be a single string containing a comma-separated list of propagator names.
         *
         * @param config config node (node list of string nodes or a single node)
         * @return list of selected propagators
         */
        @Prototype.ConfigFactoryMethod("propagators")
        static List<TextMapPropagator> createPropagators(Config config) {

            Stream<String> propagatorNames = config.isList()
                    ? config.asList(String.class).get().stream()
                    : Arrays.stream(config.asString().get().split(","));

            return propagatorNames
                    .map(ContextPropagationType::from)
                    .map(ContextPropagationType::propagator)
                    .toList();
        }

        @Prototype.ConfigFactoryMethod("tracingConfig")
        static OpenTelemetryTracingConfig createTracingConfig(Config config) {
            return OpenTelemetryTracingConfig.create(config);
        }

        @Prototype.ConfigFactoryMethod("metricsConfig")
        static OpenTelemetryMetricsConfig createMetricsConfig(Config config) {
            return OpenTelemetryMetricsConfig.create(config);
        }
    }

}
