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

package io.helidon.config;

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;

import io.helidon.config.spi.ConfigContent.NodeContent;
import io.helidon.config.spi.ConfigNode;
import io.helidon.config.spi.ConfigNode.ObjectNode;
import io.helidon.config.spi.ConfigSource;
import io.helidon.config.spi.LazyConfigSource;
import io.helidon.config.spi.MergingStrategy;
import io.helidon.config.spi.NodeConfigSource;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

class ConfigSourcesRuntimeTest {
    @Test
    void missingEagerDataRemainsAbsent() {
        assertThat(runtime(ConfigSources.empty()).load(), is(Optional.empty()));
    }

    @Test
    void presentEmptyEagerTreeRemainsPresent() {
        NodeConfigSource source = () -> Optional.of(NodeContent.builder().node(ObjectNode.empty()).build());

        assertThat(runtime(source).load().orElseThrow(), is(Map.of()));
    }

    @Test
    void emptyEagerTreeStillDiscoversLazyRoot() {
        NodeConfigSource source = () -> Optional.of(NodeContent.builder().node(ObjectNode.empty()).build());
        LazySource lazy = new LazySource(Map.of("", ConfigNode.ValueNode.create("lazy-root")));

        ObjectNode loaded = runtime(lazy, source).load().orElseThrow();

        assertThat(loaded.get("").value(), is(Optional.of("lazy-root")));
    }

    @Test
    void missingEagerDataDoesNotDiscoverLazyRoot() {
        LazySource lazy = new LazySource(Map.of("", ObjectNode.simple("lazy", "value")));

        assertThat(runtime(lazy, ConfigSources.empty()).load(), is(Optional.empty()));
    }

    private static ConfigSourcesRuntime runtime(ConfigSource... sources) {
        return new ConfigSourcesRuntime(Arrays.stream(sources)
                                                .map(source -> new ConfigSourceRuntimeImpl(null, source))
                                                .toList(),
                                        MergingStrategy.fallback());
    }

    private record LazySource(Map<String, ConfigNode> nodes) implements ConfigSource, LazyConfigSource {
        @Override
        public Optional<ConfigNode> node(String key) {
            return Optional.ofNullable(nodes.get(key));
        }
    }
}
