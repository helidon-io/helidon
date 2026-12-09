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

package io.helidon.tests.benchmark.jmh.config;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

import io.helidon.config.Config;
import io.helidon.config.spi.ConfigContent.NodeContent;
import io.helidon.config.spi.ConfigNode;
import io.helidon.config.spi.ConfigNode.ObjectNode;
import io.helidon.config.spi.ConfigSource;
import io.helidon.config.spi.EventConfigSource;
import io.helidon.config.spi.LazyConfigSource;
import io.helidon.config.spi.NodeConfigSource;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Builds configurations and processes complete source replacement events from prebuilt trees.
 * Key resolution retains its default enabled setting. The optional lazy source overrides one known leaf.
 * Reload alternates one changed leaf and includes rebuilding the configuration, calculating its diff,
 * and delivering a root listener notification through a direct executor.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(1)
@State(Scope.Thread)
public class ConfigTreeProcessingJmhBenchmark {
    @Param({"100", "1000"})
    public int keyCount;

    @Param({"FLAT", "NESTED"})
    public String shape;

    @Param({"false", "true"})
    public boolean lazy;

    private List<Supplier<? extends ConfigSource>> startupSources;
    private ObjectNode firstTree;
    private ObjectNode secondTree;
    private ChangingSource changingSource;
    private Config reloadConfig;
    private Config observedConfig;
    private long notifications;
    private boolean second;

    /**
     * Builds and validates fixtures outside measurement, including a complete reload in each direction.
     */
    @Setup(Level.Trial)
    public void setup() {
        if (keyCount < 2) {
            throw new IllegalArgumentException("At least two leaves are required");
        }
        if (!shape.equals("FLAT") && !shape.equals("NESTED")) {
            throw new IllegalArgumentException("Unsupported shape: " + shape);
        }
        firstTree = tree("revision-0");
        secondTree = tree("revision-1");
        startupSources = sources(new TreeSource(firstTree));
        Config startup = startup();
        verify(startup, "revision-0");
        startup.context().stopChangeSupport();

        changingSource = new ChangingSource(firstTree);
        reloadConfig = builder(sources(changingSource)).build();
        observedConfig = reloadConfig;
        reloadConfig.onChange(config -> {
            observedConfig = config;
            notifications++;
        });
        verify(reload(), "revision-1");
        verify(reload(), "revision-0");

    }

    /**
     * Builds a configuration from immutable in-memory source data.
     *
     * @return newly built configuration
     */
    @Benchmark
    public Config startup() {
        return builder(startupSources).build();
    }

    /**
     * Replaces the complete source tree and observes the resulting root change notification.
     *
     * @return newly delivered configuration
     */
    @Benchmark
    public Config reload() {
        second = !second;
        long previousNotifications = notifications;
        changingSource.replace(second ? secondTree : firstTree);
        if (notifications != previousNotifications + 1) {
            throw new IllegalStateException("Expected exactly one synchronous change notification");
        }
        String expected = second ? "revision-1" : "revision-0";
        if (!observedConfig.get(key(0)).asString().get().equals(expected)) {
            throw new IllegalStateException("Reload did not deliver " + expected);
        }
        return observedConfig;
    }

    /**
     * Releases the configuration's change subscription.
     */
    @TearDown(Level.Trial)
    public void tearDown() {
        if (reloadConfig != null) {
            reloadConfig.context().stopChangeSupport();
        }
    }

    private static Config.Builder builder(List<Supplier<? extends ConfigSource>> sources) {
        return Config.builder()
                .sources(sources)
                .disableEnvironmentVariablesSource()
                .disableSystemPropertiesSource()
                .changesExecutor(Runnable::run);
    }

    private List<Supplier<? extends ConfigSource>> sources(ConfigSource eager) {
        if (lazy) {
            ConfigNode value = ConfigNode.ValueNode.create("lazy-value");
            return List.of(new LazySource(Map.of(key(keyCount - 1), value)), eager);
        }
        return List.of(eager);
    }

    private ObjectNode tree(String revision) {
        ObjectNode.Builder builder = ObjectNode.builder();
        for (int key = 0; key < keyCount; key++) {
            builder.addValue(key(key), key == 0 ? revision : "value-" + key);
        }
        return builder.build();
    }

    private String key(int index) {
        return switch (shape) {
        case "FLAT" -> "key-" + index;
        case "NESTED" -> "services.service-" + index / 10 + ".settings.key-" + index;
        default -> throw new IllegalArgumentException("Unsupported shape: " + shape);
        };
    }

    private void verify(Config config, String revision) {
        long leaves = config.traverse().filter(node -> node.type() == Config.Type.VALUE).count();
        if (leaves != keyCount) {
            throw new IllegalStateException("Expected " + keyCount + " leaves, got " + leaves);
        }
        for (int index = 0; index < keyCount; index++) {
            String expected = index == 0 ? revision : "value-" + index;
            if (lazy && index == keyCount - 1) {
                expected = "lazy-value";
            }
            String actual = config.get(key(index)).asString().get();
            if (!actual.equals(expected)) {
                throw new IllegalStateException("Expected " + key(index) + "=" + expected + ", got " + actual);
            }
        }
    }

    private static class TreeSource implements NodeConfigSource {
        private final ObjectNode tree;

        private TreeSource(ObjectNode tree) {
            this.tree = tree;
        }

        @Override
        public Optional<NodeContent> load() {
            return Optional.of(NodeContent.builder().node(tree).build());
        }
    }

    private static final class ChangingSource extends TreeSource implements EventConfigSource {
        private BiConsumer<String, ConfigNode> listener;

        private ChangingSource(ObjectNode tree) {
            super(tree);
        }

        @Override
        public void onChange(BiConsumer<String, ConfigNode> listener) {
            this.listener = listener;
        }

        @Override
        public void stopChangeSupport() {
            listener = null;
        }

        private void replace(ObjectNode tree) {
            if (listener == null) {
                throw new IllegalStateException("Source change listener has not been registered");
            }
            listener.accept("", tree);
        }
    }

    private static final class LazySource implements ConfigSource, LazyConfigSource {
        private final Map<String, ConfigNode> values;

        private LazySource(Map<String, ConfigNode> values) {
            this.values = values;
        }

        @Override
        public Optional<ConfigNode> node(String key) {
            return Optional.ofNullable(values.get(key));
        }
    }
}
