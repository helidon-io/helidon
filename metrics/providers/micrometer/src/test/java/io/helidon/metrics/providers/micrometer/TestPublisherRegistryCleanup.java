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
package io.helidon.metrics.providers.micrometer;

import java.time.Duration;

import io.helidon.metrics.api.MeterRegistry;
import io.helidon.metrics.api.MetricsConfig;
import io.helidon.metrics.api.MetricsFactory;
import io.helidon.metrics.api.Timer;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;

/**
 * Micrometer keeps child registries inside its static global registry until they are removed.
 * Closing a Helidon metrics factory must drop the publisher registries Helidon added.
 */
class TestPublisherRegistryCleanup {

    @AfterEach
    void tearDown() {
        MetricsFactory.closeAll();
    }

    @Test
    @SuppressWarnings("removal")
    void closeRemovesPublisherRegistriesAcrossRestarts() {
        int baseline = Metrics.globalRegistry.getRegistries().size();

        for (int start = 1; start <= 5; start++) {
            MeterRegistry registry = MetricsFactory.getInstance().globalRegistry(MetricsConfig.create());
            registry.getOrCreate(Timer.builder("requests" + start))
                    .record(Duration.ofMillis(5));

            MetricsFactory.closeAll();

            assertThat("publisher registries after stop " + start,
                       Metrics.globalRegistry.getRegistries(),
                       hasSize(baseline));
        }
    }

    @Test
    @SuppressWarnings("removal")
    void closeLeavesRegistriesHelidonDidNotAdd() {
        SimpleMeterRegistry external = new SimpleMeterRegistry();
        Metrics.globalRegistry.add(external);
        int expected = Metrics.globalRegistry.getRegistries().size();
        try {
            MetricsFactory.getInstance().globalRegistry(MetricsConfig.create());
            MetricsFactory.closeAll();

            assertThat("external registry survives close",
                       Metrics.globalRegistry.getRegistries(),
                       hasItem(external));
            assertThat("only registries Helidon did not add remain",
                       Metrics.globalRegistry.getRegistries(),
                       hasSize(expected));
        } finally {
            Metrics.globalRegistry.remove(external);
            external.close();
        }
    }

    @Test
    @SuppressWarnings("removal")
    void replacingGlobalRegistryDoesNotAccumulatePublisherRegistries() {
        MetricsConfig first = MetricsConfig.create();
        MetricsConfig second = MetricsConfig.builder()
                .permitAll(false)
                .build();
        assertThat("replacement config differs", second, not(equalTo(first)));

        int baseline = Metrics.globalRegistry.getRegistries().size();
        MetricsFactory factory = MetricsFactory.getInstance();
        factory.globalRegistry(first);
        int afterFirst = Metrics.globalRegistry.getRegistries().size();
        assertThat("first global registry enrolls publishers", afterFirst, greaterThan(baseline));

        factory.globalRegistry(second);

        assertThat("replacement drops the previous publishers",
                   Metrics.globalRegistry.getRegistries(),
                   hasSize(afterFirst));
    }
}
