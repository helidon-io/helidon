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

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import java.util.Map;

import io.helidon.common.HelidonServiceLoader;
import io.helidon.common.Weight;
import io.helidon.common.Weighted;
import io.helidon.common.testing.junit5.RestoreSystemPropertiesExt;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.health.HealthCheck;
import io.helidon.health.HealthCheckResponse;
import io.helidon.health.spi.HealthCheckProvider;
import io.helidon.service.registry.ServiceRegistryConfig;
import io.helidon.service.registry.ServiceRegistryManager;
import io.helidon.service.registry.Services;
import io.helidon.testing.junit5.Testing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.Isolated;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;

@Isolated("Changes the service loader exclusion property")
@ExtendWith(RestoreSystemPropertiesExt.class)
@Testing.Test(perMethod = true)
class HealthObserverServiceLoaderTest {
    @Test
    void directObserverPreservesExplicitConfigForJavaProviders() throws IOException {
        Config root = Config.just(ConfigSources.create(Map.of("provider-label", "registry")));
        Config supplied = Config.just(ConfigSources.create(Map.of("provider-label", "builder")));
        var registry = ServiceRegistryConfig.builder()
                .discoverServices(false)
                .putContractInstance(Config.class, root)
                .build();

        var observer = directObserver(registry, HealthObserver.builder().config(supplied));
        assertThat(heapCheckNames(observer), contains("application-builder", "heapMemory"));
        assertThat(heapCheckNames(directObserver(registry)), contains("application-registry", "heapMemory"));
    }

    @Test
    void directObserverUsesSeparateConfigForJavaAndRegistryProviders() throws IOException {
        Config root = Config.just(ConfigSources.create(Map.of("provider-label", "registry")));
        Config supplied = Config.just(ConfigSources.create(Map.of("provider-label", "root",
                                                                 "health.provider-label", "node")));
        var registry = withExplicitProvider().putContractInstance(Config.class, root).build();

        var observer = directObserver(registry, HealthObserver.builder().config(supplied.get("health")));
        assertThat(heapCheckNames(observer), contains("explicit-registry", "application-node", "heapMemory"));
        assertThat(heapCheckNames(directObserver(registry)),
                   contains("explicit-registry", "application-registry", "heapMemory"));
    }

    @Test
    void directObserverExcludesOnlyTheSpecifiedJavaProvider() throws IOException {
        System.setProperty(HelidonServiceLoader.SYSTEM_PROPERTY_EXCLUDE,
                           "io.helidon.health.checks.BuiltInHealthCheckProvider");

        var observer = directObserver(ServiceRegistryConfig.builder().discoverServices(false).build());
        assertThat(observer.all().stream().map(HealthCheck::name).toList(), contains("application"));
    }

    @Test
    void runtimeWeightDeterminesWhichCheckOwnsThePath() throws IOException {
        var observer = directObserver(ServiceRegistryConfig.builder().discoverServices(false).build());
        assertThat(heapCheckNames(observer), contains("application", "heapMemory"));
    }

    @Test
    void runtimeWeightDoesNotReorderAnExplicitProvider() throws IOException {
        var observer = directObserver(withExplicitProvider().build());
        assertThat(heapCheckNames(observer), contains("explicit", "application", "heapMemory"));
    }

    @Test
    void exclusionDoesNotRemoveAnExplicitProviderOfTheSameClass() throws IOException {
        System.setProperty(HelidonServiceLoader.SYSTEM_PROPERTY_EXCLUDE, ApplicationProvider.class.getName());
        var observer = directObserver(withExplicitProvider().build());
        assertThat(observer.all().stream().map(HealthCheck::name).toList(),
                   containsInAnyOrder("explicit", "heapMemory", "diskSpace", "deadlock"));
    }

    private static List<String> heapCheckNames(HealthObserver observer) {
        return observer.all().stream()
                .filter(check -> check.path().equals("heapmemory"))
                .map(HealthCheck::name)
                .toList();
    }

    private static ServiceRegistryConfig.Builder withExplicitProvider() {
        return ServiceRegistryConfig.builder()
                .discoverServices(false)
                .putContractInstance(HealthCheckProvider.class, new ApplicationProvider("explicit", 1));
    }

    private static HealthObserver directObserver(ServiceRegistryConfig config) throws IOException {
        return directObserver(config, HealthObserver.builder());
    }

    private static HealthObserver directObserver(ServiceRegistryConfig config, HealthObserverConfig.Builder builder)
            throws IOException {
        // Keep the deliberately failing health check out of other tests in this module.
        var thread = Thread.currentThread();
        var previous = thread.getContextClassLoader();
        var resource = HealthObserverServiceLoaderTest.class.getResource("/weighted-provider/");
        try (var loader = new URLClassLoader(new URL[] {resource}, previous)) {
            thread.setContextClassLoader(loader);
            var manager = ServiceRegistryManager.create(config);
            try {
                Services.registry(manager.registry());
                return builder.build();
            } finally {
                manager.shutdown();
            }
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    @Weight(1)
    public record ApplicationProvider(String name, double weight) implements HealthCheckProvider, Weighted {
        public ApplicationProvider() {
            this("application", DEFAULT_WEIGHT + 1);
        }

        @Override
        public List<HealthCheck> healthChecks(Config config) {
            String checkName = config.get("provider-label").asString().map(label -> name + "-" + label).orElse(name);
            return List.of(new HealthCheck() {
                @Override
                public String name() {
                    return checkName;
                }

                @Override
                public String path() {
                    return "heapmemory";
                }

                @Override
                public HealthCheckResponse call() {
                    return HealthCheckResponse.builder().status(HealthCheckResponse.Status.DOWN).build();
                }
            });
        }
    }
}
