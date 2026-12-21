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

package io.helidon.webserver.observe.health;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import io.helidon.common.types.ResolvedType;
import io.helidon.common.types.TypeName;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.health.HealthCheck;
import io.helidon.health.HealthCheckResponse;
import io.helidon.health.checks.HeapMemoryHealthCheck;
import io.helidon.health.spi.HealthCheckProvider;
import io.helidon.service.registry.FactoryType;
import io.helidon.service.registry.Lookup;
import io.helidon.service.registry.Service;
import io.helidon.service.registry.ServiceDescriptor;
import io.helidon.service.registry.ServiceRegistryConfig;
import io.helidon.service.registry.ServiceRegistryManager;
import io.helidon.service.registry.Services;
import io.helidon.testing.junit5.Testing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import static org.hamcrest.CoreMatchers.hasItem;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;

@Testing.Test(perMethod = true)
@Execution(ExecutionMode.SAME_THREAD)
class HealthObserveProviderRegistryTest {
    @Test
    void injectedProviderUsesItsOwnerWithAnIndependentApplicationRegistry() {
        Services.set(HealthCheckProvider.class, _ -> List.of(healthCheck("global")));
        Config ownerConfig = Config.just(ConfigSources.create(Map.of("check-name", "owner-provider")));
        HealthCheckProvider ownerProvider = config -> List.of(healthCheck(config.get("check-name").asString().orElseThrow()));
        ServiceRegistryManager owner = ServiceRegistryManager.create(ServiceRegistryConfig.builder()
                .discoverServices(false)
                .discoverServicesFromServiceLoader(false)
                .addServiceDescriptor(HealthObserveProvider__ServiceDescriptor.INSTANCE)
                .putContractInstance(Config.class, ownerConfig)
                .putContractInstance(HealthCheck.class, healthCheck("owner-check"))
                .putContractInstance(HealthCheckProvider.class, ownerProvider)
                .build());
        try {
            var provider = owner.registry().get(HealthObserveProvider.class);
            HealthObserver observer = (HealthObserver) provider.create(Config.empty(), "owned");
            assertThat(observer.all().stream().map(HealthCheck::name).toList(), contains("owner-provider", "owner-check"));
        } finally {
            owner.shutdown();
        }
    }

    @Test
    void managedObserversUseCurrentFactoryConfig() {
        var factory = new ConfigFactory();
        HealthCheckProvider checks = config -> List.of(healthCheck(config.get("check-name").asString().orElseThrow()));
        var manager = ServiceRegistryManager.create(ServiceRegistryConfig.builder()
                .discoverServices(false)
                .discoverServicesFromServiceLoader(false)
                .addServiceDescriptor(HealthObserveProvider__ServiceDescriptor.INSTANCE)
                .putServiceInstance(new ConfigFactoryDescriptor(), factory)
                .putContractInstance(HealthCheckProvider.class, checks)
                .build());
        try {
            var provider = manager.registry().get(HealthObserveProvider.class);
            var first = (HealthObserver) provider.create(Config.empty(), "first");
            factory.checkName = "updated";
            var second = (HealthObserver) provider.create(Config.empty(), "second", manager.registry());

            assertThat(first.all().stream().map(HealthCheck::name).toList(), contains("original"));
            assertThat(second.all().stream().map(HealthCheck::name).toList(), contains("updated"));
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void managedObserverUsesProviderReplacedAfterInjection() {
        var manager = ServiceRegistryManager.create(ServiceRegistryConfig.builder()
                .discoverServices(false)
                .addServiceDescriptor(HealthObserveProvider__ServiceDescriptor.INSTANCE)
                .putContractInstance(Config.class, Config.empty())
                .build());
        try {
            var registry = manager.registry();
            Services.registry(registry);
            var provider = registry.get(HealthObserveProvider.class);
            HealthCheck replacement = healthCheck("replacement");
            Services.set(HealthCheckProvider.class, _ -> List.of(replacement));

            var explicit = (HealthObserver) provider.create(Config.empty(), "explicit", registry);
            var owned = (HealthObserver) provider.create(Config.empty(), "owned");
            assertThat(explicit.all(), contains(replacement));
            assertThat(owned.all(), contains(replacement));
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void directObserverPassesApplicationConfigToProviders() {
        Config root = Config.just(ConfigSources.create(Map.of("check-name", "application-provider")));
        Services.set(Config.class, root);
        HealthCheckProvider provider = config -> List.of(healthCheck(config.get("check-name").asString().orElseThrow()));
        Services.set(HealthCheckProvider.class, provider);

        var observer = HealthObserver.builder().build();
        assertThat(observer.all().stream().map(HealthCheck::name).toList(), contains("application-provider"));

        var configured = HealthObserver.builder().config(Config.empty()).build();
        assertThat(configured.all().stream().map(HealthCheck::name).toList(), contains("application-provider"));
    }

    @Test
    void explicitConfigForJavaProvidersLeavesApplicationConfigUnresolved() {
        Config supplied = Config.just(ConfigSources.create(Map.of("details", "true")));
        var observer = HealthObserver.builder().config(supplied).build();
        assertThat(observer.all().stream().map(HealthCheck::name).toList(), hasItem("heapMemory"));

        // A lookup of the application config would prevent this late binding.
        Services.set(Config.class, Config.empty());
    }

    @Test
    void individualChecksDoNotRequireProviderConfig() {
        var manager = ServiceRegistryManager.create(ServiceRegistryConfig.builder()
                .discoverServicesFromServiceLoader(false)
                .putContractInstance(HealthCheck.class, healthCheck("individual"))
                .build());
        try {
            Services.registry(manager.registry());
            var observer = HealthObserver.builder().build();
            assertThat(observer.all().stream().map(HealthCheck::name).toList(), contains("individual"));
            var managed = (HealthObserver) new HealthObserveProvider().create(Config.empty(), "test", manager.registry());
            assertThat(managed.all().stream().map(HealthCheck::name).toList(), contains("individual"));
            Services.set(Config.class, Config.empty());
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void directObserverPreservesExplicitConfigForBuiltInChecks() {
        String threshold = HeapMemoryHealthCheck.CONFIG_KEY_THRESHOLD_PERCENT;
        Config supplied = Config.just(ConfigSources.create(Map.of(threshold, "100")));
        Services.set(Config.class, Config.just(ConfigSources.create(Map.of(threshold, "0"))));

        assertThat(heapStatus(HealthObserver.builder().config(supplied).build()), is(HealthCheckResponse.Status.UP));
        assertThat(heapStatus(HealthObserver.builder().build()), is(HealthCheckResponse.Status.DOWN));
    }

    @Test
    void directObserverUsesSeparateConfigForJavaAndRegistryProviders() {
        String threshold = HeapMemoryHealthCheck.CONFIG_KEY_THRESHOLD_PERCENT;
        Config root = Config.just(ConfigSources.create(Map.of("check-name", "registry-check", threshold, "100")));
        Config supplied = Config.just(ConfigSources.create(Map.of(threshold, "100", "health." + threshold, "0")));
        HealthCheckProvider provider = config -> List.of(healthCheck(config.get("check-name").asString().orElseThrow()));
        var manager = ServiceRegistryManager.create(ServiceRegistryConfig.builder()
                .discoverServices(false)
                .putContractInstance(Config.class, root)
                .putContractInstance(HealthCheckProvider.class, provider)
                .build());
        try {
            Services.registry(manager.registry());
            var observer = HealthObserver.builder().config(supplied.get("health")).build();
            assertThat(observer.all().stream().map(HealthCheck::name).toList(), hasItem("registry-check"));
            assertThat(heapStatus(observer), is(HealthCheckResponse.Status.DOWN));
            assertThat(heapStatus(HealthObserver.builder().build()), is(HealthCheckResponse.Status.UP));
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void directObserverUsesBuilderConfigRootWhenRegistryHasNoConfig() {
        Config root = Config.just(ConfigSources.create(Map.of("check-name", "root-check", "health.details", "true")));
        HealthCheckProvider provider = config -> List.of(healthCheck(config.get("check-name").asString().orElseThrow()));
        var manager = ServiceRegistryManager.create(ServiceRegistryConfig.builder()
                .discoverServices(false)
                .discoverServicesFromServiceLoader(false)
                .putContractInstance(HealthCheckProvider.class, provider)
                .build());
        try {
            Services.registry(manager.registry());
            var observer = HealthObserver.builder().config(root.get("health")).build();
            assertThat(observer.all().stream().map(HealthCheck::name).toList(), contains("root-check"));
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void directObserverFindsLegacyChecksOnce() {
        var names = HealthObserver.builder().build().all().stream().map(HealthCheck::name).toList();
        assertThat(names.stream().filter("heapMemory"::equals).toList(), contains("heapMemory"));
    }

    @Test
    void directObserverHonorsDisabledServiceLoaderBridge() {
        HealthCheckProvider applicationProvider = _ -> List.of(healthCheck("application-provider"));
        var manager = ServiceRegistryManager.create(ServiceRegistryConfig.builder()
                .discoverServices(false)
                .discoverServicesFromServiceLoader(false)
                .putContractInstance(HealthCheckProvider.class, applicationProvider)
                .build());
        try {
            Services.registry(manager.registry());
            var names = HealthObserver.builder().build().all().stream().map(HealthCheck::name).toList();
            assertThat(names, contains("application-provider"));
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void providerUsesServicesFromOwningRegistryWhenDiscoveryIsDisabled() {
        Config rootConfig = Config.just(ConfigSources.create(Map.of("health-check-name", "provider-check")));
        HealthCheckProvider healthCheckProvider = config -> List.of(healthCheck(config.get("health-check-name")
                                                                                       .asString()
                                                                                       .orElseThrow()));
        HealthCheck healthCheck = healthCheck("registry-check");
        var registryConfig = ServiceRegistryConfig.builder()
                .discoverServices(false)
                .discoverServicesFromServiceLoader(false)
                .putContractInstance(Config.class, rootConfig)
                .putContractInstance(HealthCheckProvider.class, healthCheckProvider)
                .putContractInstance(HealthCheck.class, healthCheck)
                .build();
        ServiceRegistryManager manager = ServiceRegistryManager.create(registryConfig);
        try {
            HealthObserver observer = (HealthObserver) new HealthObserveProvider()
                    .create(Config.empty(), "test", manager.registry());

            assertThat(observer.all().stream().map(HealthCheck::name).toList(),
                       contains("provider-check", "registry-check"));
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void managedObserverPreservesDiscoveryOrder() {
        HealthObserverConfig config = HealthObserverConfig.builder()
                .addCheck(healthCheck("explicit-check"))
                .buildPrototype();
        HealthObserver observer = new HealthObserver(config,
                                                     Config::empty,
                                                     () -> List.of(_ -> List.of(healthCheck("provider-check"))),
                                                     () -> List.of(healthCheck("registry-check")));

        assertThat(observer.all().stream().map(HealthCheck::name).toList(),
                   contains("explicit-check", "provider-check", "registry-check"));
    }

    @Test
    void systemServiceDiscoveryCanBeDisabledPerObserver() {
        HealthObserverConfig config = HealthObserverConfig.builder()
                .useSystemServices(false)
                .addCheck(healthCheck("explicit-check"))
                .buildPrototype();
        HealthObserver observer = new HealthObserver(config,
                                                     () -> {
                                                         throw new AssertionError("Root config must not be resolved");
                                                     },
                                                     () -> {
                                                         throw new AssertionError("Providers must not be resolved");
                                                     },
                                                     () -> {
                                                         throw new AssertionError("Checks must not be resolved");
                                                     });

        assertThat(observer.all().stream().map(HealthCheck::name).toList(), contains("explicit-check"));
    }

    @Test
    void legacyHealthCheckProviderIsBridgedIntoRegistry() {
        var registryConfig = ServiceRegistryConfig.builder()
                .discoverServices(false)
                .build();
        ServiceRegistryManager manager = ServiceRegistryManager.create(registryConfig);
        try {
            assertThat(manager.registry()
                               .all(HealthCheckProvider.class)
                               .stream()
                               .map(provider -> provider.getClass().getName())
                               .toList(),
                       hasItem("io.helidon.health.checks.BuiltInHealthCheckProvider"));
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void legacyHealthCheckProviderDiscoveryCanBeDisabled() {
        var registryConfig = ServiceRegistryConfig.builder()
                .discoverServices(false)
                .discoverServicesFromServiceLoader(false)
                .build();
        ServiceRegistryManager manager = ServiceRegistryManager.create(registryConfig);
        try {
            assertThat(manager.registry().all(HealthCheckProvider.class), empty());
        } finally {
            manager.shutdown();
        }
    }

    private static HealthCheckResponse.Status heapStatus(HealthObserver observer) {
        return observer.all().stream()
                .filter(HeapMemoryHealthCheck.class::isInstance)
                .findFirst()
                .orElseThrow()
                .call()
                .status();
    }

    private static HealthCheck healthCheck(String name) {
        return new HealthCheck() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public HealthCheckResponse call() {
                return HealthCheckResponse.builder().status(HealthCheckResponse.Status.UP).build();
            }
        };
    }

    private static class ConfigFactory implements Service.InjectionPointFactory<Config> {
        private String checkName = "original";

        @Override
        public Optional<Service.QualifiedInstance<Config>> first(Lookup lookup) {
            Config config = Config.just(ConfigSources.create(Map.of("check-name", checkName)));
            return Optional.of(Service.QualifiedInstance.create(config));
        }
    }

    private static class ConfigFactoryDescriptor implements ServiceDescriptor<ConfigFactory> {
        @Override
        public TypeName serviceType() {
            return TypeName.create(ConfigFactory.class);
        }

        @Override
        public TypeName descriptorType() {
            return TypeName.create(ConfigFactoryDescriptor.class);
        }

        @Override
        public TypeName providedType() {
            return TypeName.create(Config.class);
        }

        @Override
        public Set<ResolvedType> contracts() {
            return Set.of(ResolvedType.create(Config.class));
        }

        @Override
        public FactoryType factoryType() {
            return FactoryType.INJECTION_POINT;
        }
    }
}
