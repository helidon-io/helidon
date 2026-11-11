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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import io.helidon.config.spi.ConfigContent.NodeContent;
import io.helidon.config.spi.ConfigFilter;
import io.helidon.config.spi.ConfigNode;
import io.helidon.config.spi.ConfigNode.ObjectNode;
import io.helidon.config.spi.ConfigNode.ValueNode;
import io.helidon.config.spi.ConfigSource;
import io.helidon.config.spi.EventConfigSource;
import io.helidon.config.spi.MergingStrategy;
import io.helidon.config.spi.NodeConfigSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

class ConfigRuntimeChangesTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testDelayedMergeCannotReplaceNewerRoot(boolean revertToInitial) throws Exception {
        var source = new EventSource();
        var pauseMerge = new AtomicBoolean(true);
        var mergeEntered = new CountDownLatch(1);
        var releaseMerge = new CountDownLatch(1);
        var mergingStrategy = MergingStrategy.fallback();
        Config config = Config.builder()
                .sources(source)
                .disableEnvironmentVariablesSource()
                .disableSystemPropertiesSource()
                .disableFilterServices()
                .changesExecutor(Runnable::run)
                .mergingStrategy(nodes -> {
                    if (nodes.size() == 1 && nodes.get(0).containsKey("delayed")
                            && pauseMerge.compareAndSet(true, false)) {
                        mergeEntered.countDown();
                        await(releaseMerge, "Delayed merge was released");
                    }
                    return mergingStrategy.merge(nodes);
                })
                .build();
        List<Map<String, String>> delivered = new CopyOnWriteArrayList<>();
        config.onChange(updated -> delivered.add(updated.asMap().get()));
        String latest = revertToInitial ? "value" : "latest";
        var delayedChange = new FutureTask<>(() -> source.listener.accept("", ObjectNode.builder()
                .addValue("initial", "outdated")
                .addValue("delayed", "true")
                .build()), null);
        var latestChange = new FutureTask<>(() -> source.listener.accept("", ObjectNode.builder()
                .addValue("initial", latest)
                .build()), null);

        try {
            startDaemon(delayedChange);
            assertThat("First root event reached merging", mergeEntered.await(10, TimeUnit.SECONDS), is(true));
            startDaemon(latestChange);
            latestChange.get(10, TimeUnit.SECONDS);
            releaseMerge.countDown();
            delayedChange.get(10, TimeUnit.SECONDS);

            assertThat(config.context().last().asMap().get(), is(Map.of("initial", latest)));
            assertThat(delivered, is(revertToInitial ? List.of() : List.of(Map.of("initial", latest))));
        } finally {
            releaseMerge.countDown();
            delayedChange.cancel(true);
            latestChange.cancel(true);
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "true,true"})
    void testReloadFilterCanPublishDuringConcurrentSourceChange(boolean readContextDuringMerge,
                                                              boolean replaceRoot) throws Exception {
        var source = new EventSource();
        var publishDuringInit = new AtomicBoolean();
        var configReference = new AtomicReference<Config>();
        var filterEntered = new CountDownLatch(1);
        var concurrentChangeMerged = new CountDownLatch(1);
        var mergingStrategy = MergingStrategy.fallback();
        Config config = Config.builder()
                .sources(source)
                .disableEnvironmentVariablesSource()
                .disableSystemPropertiesSource()
                .disableFilterServices()
                .changesExecutor(Runnable::run)
                .mergingStrategy(nodes -> {
                    ObjectNode merged = mergingStrategy.merge(nodes);
                    if (merged.containsKey("concurrent")) {
                        concurrentChangeMerged.countDown();
                        if (readContextDuringMerge) {
                            configReference.get().context().last();
                        }
                    }
                    return merged;
                })
                .addFilter(new ConfigFilter() {
                    @Override
                    public String apply(Config.Key key, String stringValue) {
                        return stringValue;
                    }

                    @Override
                    public void init(Config config) {
                        if (publishDuringInit.compareAndSet(true, false)) {
                            filterEntered.countDown();
                            try {
                                assertThat("Concurrent source change reached merging",
                                           concurrentChangeMerged.await(10, TimeUnit.SECONDS), is(true));
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new AssertionError("Interrupted while waiting for the source change", e);
                            }
                            if (replaceRoot) {
                                source.listener.accept("", ObjectNode.builder().addValue("filter", "updated").build());
                            } else {
                                source.listener.accept("filter", ValueNode.create("updated"));
                            }
                        }
                    }
                })
                .build();
        configReference.set(config);
        var reload = new FutureTask<>(config.context()::reload);
        var change = new FutureTask<>(() -> source.listener.accept("concurrent", ValueNode.create("updated")), null);

        try {
            publishDuringInit.set(true);
            // Daemon threads keep bounded deadlock assertions from holding the test JVM alive.
            startDaemon(reload);
            assertThat("Reload reached filter initialization", filterEntered.await(10, TimeUnit.SECONDS), is(true));
            startDaemon(change);
            reload.get(10, TimeUnit.SECONDS);
            change.get(10, TimeUnit.SECONDS);

            Map<String, String> expected = replaceRoot
                    ? Map.of("concurrent", "updated", "filter", "updated")
                    : Map.of("initial", "value", "concurrent", "updated", "filter", "updated");
            assertThat(config.context().last().asMap().get(), is(expected));
            assertThat(config.context().reload().asMap().get(), is(expected));
        } finally {
            concurrentChangeMerged.countDown();
            reload.cancel(true);
            change.cancel(true);
        }
    }

    @Test
    void testConcurrentPartialChangesRetainEveryKey() throws Exception {
        var source = new EventSource();
        Config config = Config.builder()
                .sources(source)
                .disableEnvironmentVariablesSource()
                .disableSystemPropertiesSource()
                .changesExecutor(Runnable::run)
                .build();
        int workers = 16;
        int changes = 16;
        var ready = new CountDownLatch(workers);
        var start = new CountDownLatch(1);
        Map<String, String> expected = new HashMap<>(Map.of("initial", "value"));

        var executor = Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task);
            thread.setDaemon(true);
            return thread;
        });
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int worker = 0; worker < workers; worker++) {
                String prefix = "worker" + worker + ".";
                for (int change = 0; change < changes; change++) {
                    expected.put(prefix + change, "value" + change);
                }
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    assertThat("Concurrent publishers were released", start.await(10, TimeUnit.SECONDS), is(true));
                    for (int change = 0; change < changes; change++) {
                        source.listener.accept(prefix + change, ValueNode.create("value" + change));
                    }
                    return null;
                }));
            }
            assertThat("All concurrent publishers are ready", ready.await(10, TimeUnit.SECONDS), is(true));
            start.countDown();
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }

            assertThat(config.context().last().asMap().get(), is(expected));
        } finally {
            start.countDown();
            // A stuck publisher must not prevent Future.get from reporting its timeout.
            executor.shutdownNow();
        }
    }

    @Test
    void testListenerCanRegisterAnotherListenerDuringDelivery() {
        var source = new EventSource();
        Config config = Config.builder()
                .sources(source)
                .disableEnvironmentVariablesSource()
                .disableSystemPropertiesSource()
                .changesExecutor(Runnable::run)
                .build();
        var registered = new AtomicBoolean();
        List<String> delivered = new ArrayList<>();
        config.onChange(firstEvent -> {
            delivered.add("first");
            if (registered.compareAndSet(false, true)) {
                config.onChange(lateEvent -> delivered.add("late"));
            }
        });
        config.onChange(ignored -> delivered.add("second"));

        source.listener.accept("", ObjectNode.builder().addValue("initial", "updated").build());
        assertThat(delivered, is(List.of("first", "second")));
        delivered.clear();

        source.listener.accept("", ObjectNode.builder().addValue("initial", "updated-again").build());
        assertThat(delivered, is(List.of("first", "second", "late")));
    }

    private static Thread startDaemon(Runnable task) {
        Thread thread = new Thread(task);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void await(CountDownLatch latch, String message) {
        try {
            assertThat(message, latch.await(10, TimeUnit.SECONDS), is(true));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting: " + message, e);
        }
    }

    private static final class EventSource implements ConfigSource, NodeConfigSource, EventConfigSource {
        private final ObjectNode initialRoot;
        private BiConsumer<String, ConfigNode> listener;

        private EventSource() {
            this(ObjectNode.builder().addValue("initial", "value").build());
        }

        private EventSource(ObjectNode initialRoot) {
            this.initialRoot = initialRoot;
        }

        @Override
        public Optional<NodeContent> load() {
            return Optional.of(NodeContent.builder()
                    .node(initialRoot)
                    .build());
        }

        @Override
        public void onChange(BiConsumer<String, ConfigNode> changedNode) {
            listener = changedNode;
        }
    }

}
