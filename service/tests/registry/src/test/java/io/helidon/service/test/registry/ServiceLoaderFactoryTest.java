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

package io.helidon.service.test.registry;

import java.util.List;
import java.util.Optional;

import io.helidon.service.registry.Service;
import io.helidon.service.registry.ServiceRegistryConfig;
import io.helidon.service.registry.ServiceRegistryManager;
import io.helidon.service.registry.Services;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasSize;

@Isolated("Counts calls to the JPMS factories")
class ServiceLoaderFactoryTest {
    @Test
    void factoriesWithTheSameReturnType() {
        int before = FactoryService.CALLS.get();
        var manager = ServiceRegistryManager.create();
        try {
            var registry = manager.registry();
            var descriptors = registry.allServices(FactoryService.class);
            assertThat(descriptors, hasSize(2));
            assertThat("Discovery", FactoryService.CALLS.get() - before, is(0));
            var first = registry.get(FactoryService.class);
            assertThat("Single lookup", FactoryService.CALLS.get() - before, is(1));

            var services = registry.get(Consumer.class).services;
            assertThat(services.stream().map(FactoryService::name).toList(), containsInAnyOrder("first", "second"));
            assertThat(services.getFirst(), sameInstance(first));
            assertThat(registry.all(FactoryService.class), is(services));
            assertThat("List injection and repeated lookup", FactoryService.CALLS.get() - before, is(2));
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void explicitReplacementSuppressesBothFactories() {
        int before = FactoryService.CALLS.get();
        var config = ServiceRegistryConfig.builder().lookupCacheEnabled(true).build();
        var manager = ServiceRegistryManager.create(config);
        try {
            var registry = manager.registry();
            Services.registry(registry);
            var descriptors = registry.allServices(FactoryService.class);
            assertThat(descriptors, hasSize(2));
            FactoryService replacement = new FactoryService.Value("replacement");
            Services.set(FactoryService.class, replacement);
            assertThat(registry.all(FactoryService.class), contains(sameInstance(replacement)));
            assertThat(registry.get(Consumer.class).services, contains(sameInstance(replacement)));
            assertThat(registry.get(descriptors.getLast()), is(Optional.empty()));
            assertThat("Replaced factories", FactoryService.CALLS.get() - before, is(0));
        } finally {
            manager.shutdown();
        }
    }

    @Service.Singleton
    static class Consumer {
        private final List<FactoryService> services;

        @Service.Inject
        Consumer(List<FactoryService> services) {
            this.services = services;
        }
    }
}
