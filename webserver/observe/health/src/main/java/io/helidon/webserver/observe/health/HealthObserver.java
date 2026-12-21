/*
 * Copyright (c) 2023, 2026 Oracle and/or its affiliates.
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

package io.helidon.webserver.observe.health;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.helidon.builder.api.RuntimeType;
import io.helidon.common.Api;
import io.helidon.common.HelidonServiceLoader;
import io.helidon.config.Config;
import io.helidon.health.HealthCheck;
import io.helidon.health.spi.HealthCheckProvider;
import io.helidon.service.registry.GlobalServiceRegistry;
import io.helidon.service.registry.ServiceLoader__ServiceDescriptor;
import io.helidon.service.registry.Services;
import io.helidon.webserver.http.HttpFeature;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.observe.DisabledObserverFeature;
import io.helidon.webserver.observe.spi.Observer;
import io.helidon.webserver.spi.ServerFeature;

/**
 * Observer that registers health endpoint, and collects all health checks.
 */
@Api.Stable
public class HealthObserver implements Observer, RuntimeType.Api<HealthObserverConfig> {
    private final HealthObserverConfig config;
    private final List<HealthCheck> all;

    private HealthObserver(HealthObserverConfig config) {
        this(config, () -> loadProviderChecks(config), () -> Services.all(HealthCheck.class));
    }

    HealthObserver(HealthObserverConfig config,
                   Supplier<Config> rootConfig,
                   Supplier<List<HealthCheckProvider>> healthCheckProviders,
                   Supplier<List<HealthCheck>> healthChecks) {
        this(config, () -> providerChecks(healthCheckProviders.get(), rootConfig), healthChecks);
    }

    private HealthObserver(HealthObserverConfig config,
                           Supplier<Stream<HealthCheck>> providerChecks,
                           Supplier<List<HealthCheck>> healthChecks) {
        this.config = config;

        List<HealthCheck> checks = new ArrayList<>(config.healthChecks());
        if (config.useSystemServices()) {
            providerChecks.get().forEach(checks::add);
            checks.addAll(healthChecks.get());
        }
        // Omit any checks requested to be excluded by name.
        this.all = checks.stream()
                .filter(c -> !config.exclude().contains(c.name()))
                .collect(Collectors.toList());
    }

    /**
     * Create a health observer using only the provided checks.
     *
     * @param healthChecks health checks to add
     * @return a new observer to register with {@link io.helidon.webserver.observe.ObserveFeature}
     */
    public static HealthObserver create(HealthCheck... healthChecks) {
        return builder()
                .useSystemServices(false)
                .addHealthChecks(Arrays.asList(healthChecks))
                .build();
    }

    /**
     * Create a new builder to configure Health observer.
     *
     * @return a new builder
     */
    public static HealthObserverConfig.Builder builder() {
        return HealthObserverConfig.builder();
    }

    /**
     * Create a new Health observer using the provided configuration.
     *
     * @param config configuration
     * @return a new observer
     */
    public static HealthObserver create(HealthObserverConfig config) {
        return new HealthObserver(config);
    }

    /**
     * Create a new Health observer customizing its configuration.
     *
     * @param consumer configuration consumer
     * @return a new observer
     */
    public static HealthObserver create(Consumer<HealthObserverConfig.Builder> consumer) {
        return builder()
                .update(consumer)
                .build();
    }

    @Override
    public void register(ServerFeature.ServerFeatureContext featureContext,
                         List<HttpRouting.Builder> observeEndpointRouting,
                         UnaryOperator<String> endpointFunction) {

        String endpoint = endpointFunction.apply(config.endpoint());
        if (config.enabled()) {
            for (HttpRouting.Builder builder : observeEndpointRouting) {
                // we must use a feature to honor weight of the observer feature itself
                builder.addFeature(new HealthHttpFeature(endpoint, config, all));
            }
        } else {
            for (HttpRouting.Builder builder : observeEndpointRouting) {
                builder.addFeature(DisabledObserverFeature.create("Health", endpoint + "/*"));
            }
        }
    }

    @Override
    public String type() {
        return "health";
    }

    @Override
    public HealthObserverConfig prototype() {
        return config;
    }

    // primarily for testing
    List<HealthCheck> all() {
        return Collections.unmodifiableList(all);
    }

    private static Stream<HealthCheck> providerChecks(List<HealthCheckProvider> providers, Supplier<Config> config) {
        if (providers.isEmpty()) {
            return Stream.empty();
        }
        Config providerConfig = config.get();
        return providers.stream().flatMap(provider -> provider.healthChecks(providerConfig).stream());
    }

    private static Stream<HealthCheck> loadProviderChecks(HealthObserverConfig config) {
        var registry = GlobalServiceRegistry.registry();
        var providers = registry.all(HealthCheckProvider.class);
        if (providers.isEmpty()) {
            return Stream.empty();
        }
        Supplier<Config> rootConfig = () -> registry.first(Config.class)
                .or(config::config)
                .map(Config::root)
                .orElseGet(Config::empty);

        // The bridge descriptors resolve to the same singletons. Native factories can supply multiple
        // providers, so keep the full registry result for those.
        var bridged = registry.allServices(HealthCheckProvider.class).stream()
                .filter(ServiceLoader__ServiceDescriptor.class::isInstance)
                .flatMap(info -> registry.<HealthCheckProvider>get(info).stream())
                .toList();
        if (bridged.isEmpty()) {
            return providerChecks(providers, rootConfig);
        }

        // Apply the original exclusions and runtime weights without running discovery a second time.
        var loader = HelidonServiceLoader.builder(ServiceLoader.load(HealthCheckProvider.class))
                .useSystemServiceLoader(false);
        bridged.forEach(loader::addService);
        var ordered = loader.build().asList();
        if (bridged.size() == providers.size()) {
            return providerChecks(ordered, () -> config.config().orElseGet(rootConfig));
        }
        return providerChecks(mergeProviders(providers, bridged, ordered, config), rootConfig);
    }

    private static List<HealthCheckProvider> withObserverConfig(List<HealthCheckProvider> providers,
                                                                HealthObserverConfig config) {
        // Java providers historically received the exact node supplied to the observer builder.
        // Adapt them only after exclusions and ordering have used the original instances.
        if (config.config().isEmpty()) {
            return providers;
        }
        Config supplied = config.config().get();
        return providers.stream()
                .<HealthCheckProvider>map(provider -> _ -> provider.healthChecks(supplied))
                .toList();
    }

    private static List<HealthCheckProvider> mergeProviders(List<HealthCheckProvider> providers,
                                                            List<HealthCheckProvider> bridged,
                                                            List<HealthCheckProvider> ordered,
                                                            HealthObserverConfig config) {
        // Count registrations by identity. A native provider can have the same class as a bridged one,
        // and several factories can return the same instance.
        var remaining = new IdentityHashMap<HealthCheckProvider, Integer>();
        bridged.forEach(provider -> remaining.merge(provider, 1, Integer::sum));
        Set<HealthCheckProvider> enabled = Collections.newSetFromMap(new IdentityHashMap<>());
        enabled.addAll(ordered);
        var orderedProviders = withObserverConfig(ordered, config).iterator();
        List<HealthCheckProvider> result = new ArrayList<>(providers.size());
        for (var provider : providers) {
            int count = remaining.getOrDefault(provider, 0);
            if (count == 0) {
                result.add(provider);
            } else {
                remaining.put(provider, count - 1);
                if (enabled.contains(provider)) {
                    result.add(orderedProviders.next());
                }
            }
        }
        return result;
    }

    private static class HealthHttpFeature implements HttpFeature {
        private final String endpoint;
        private final HealthObserverConfig config;
        private final List<HealthCheck> all;

        private HealthHttpFeature(String endpoint, HealthObserverConfig config, List<HealthCheck> all) {
            this.endpoint = endpoint;
            this.config = config;
            this.all = all;
        }

        @Override
        public void setup(HttpRouting.Builder routing) {
            routing.register(endpoint, new HealthService(config, all));
        }
    }
}
