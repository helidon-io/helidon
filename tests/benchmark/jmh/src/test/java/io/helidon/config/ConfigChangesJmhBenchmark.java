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

import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import io.helidon.config.spi.ConfigContent.NodeContent;
import io.helidon.config.spi.ConfigNode;
import io.helidon.config.spi.ConfigNode.ObjectNode;
import io.helidon.config.spi.ConfigNode.ValueNode;
import io.helidon.config.spi.ConfigSource;
import io.helidon.config.spi.EventConfigSource;
import io.helidon.config.spi.NodeConfigSource;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Group;
import org.openjdk.jmh.annotations.GroupThreads;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class ConfigChangesJmhBenchmark {
    @Benchmark
    @Group("partialUpdates")
    @GroupThreads(1)
    public Config firstPublisher(ChangesState state) {
        state.firstValue = !state.firstValue;
        state.source.listener.accept("first", state.firstValue ? state.updated : state.original);
        return state.config.context().last();
    }

    @Benchmark
    @Group("partialUpdates")
    @GroupThreads(1)
    public Config secondPublisher(ChangesState state) {
        state.secondValue = !state.secondValue;
        state.source.listener.accept("second", state.secondValue ? state.updated : state.original);
        return state.config.context().last();
    }

    @State(Scope.Group)
    public static class ChangesState {
        private final ValueNode original = ValueNode.create("original");
        private final ValueNode updated = ValueNode.create("updated");

        @Param({"16", "256", "4096"})
        public int propertyCount;

        private EventSource source;
        private Config config;
        private boolean firstValue;
        private boolean secondValue;

        @Setup
        public void setup() {
            var root = ObjectNode.builder()
                    .addValue("first", "original")
                    .addValue("second", "original");
            for (int i = 0; i < propertyCount - 2; i++) {
                root.addValue("property-" + i, "value-" + i);
            }
            source = new EventSource(root.build());
            config = Config.builder()
                    .sources(source)
                    .disableEnvironmentVariablesSource()
                    .disableSystemPropertiesSource()
                    .changesExecutor(Runnable::run)
                    .build();
        }

        @TearDown
        public void tearDown() {
            config.context().stopChangeSupport();
        }
    }

    private static final class EventSource implements ConfigSource, NodeConfigSource, EventConfigSource {
        private final NodeContent content;
        private BiConsumer<String, ConfigNode> listener;

        private EventSource(ObjectNode root) {
            content = NodeContent.builder().node(root).build();
        }

        @Override
        public Optional<NodeContent> load() {
            return Optional.of(content);
        }

        @Override
        public void onChange(BiConsumer<String, ConfigNode> changedNode) {
            listener = changedNode;
        }
    }
}
