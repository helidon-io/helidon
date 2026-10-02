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
import io.helidon.config.spi.ConfigNode.ListNode;
import io.helidon.config.spi.ConfigNode.ObjectNode;
import io.helidon.config.spi.ConfigNode.ValueNode;
import io.helidon.config.spi.ConfigSource;
import io.helidon.config.spi.EventConfigSource;
import io.helidon.config.spi.LazyConfigSource;
import io.helidon.config.spi.MergingStrategy;
import io.helidon.config.spi.NodeConfigSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;

class ConfigRuntimeChangesTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testLazyLookupDuringListShrinkCompletes(boolean changeMarker) {
        ListNode initialItems = ListNode.builder().addValue("one").addValue("two").build();
        ObjectNode initialRoot = ObjectNode.builder()
                .addList("items", initialItems)
                .addValue("marker", "initial")
                .build();
        var higher = new EventSource(initialRoot);
        var lower = new LazyListEventSource(initialRoot, initialItems);
        Config config = Config.builder()
                .sources(higher, lower)
                .disableEnvironmentVariablesSource()
                .disableSystemPropertiesSource()
                .disableFilterServices()
                .changesExecutor(Runnable::run)
                .build();
        List<List<String>> delivered = new ArrayList<>();
        config.onChange(updated -> delivered.add(updated.get("items").asList(String.class).get()));

        try {
            assertThat(config.get("items").asList(String.class).get(), is(List.of("one", "two")));
            lower.listener.accept("", initialRoot);
            delivered.clear();
            lower.lazyReads = 0;
            String marker = changeMarker ? "updated" : "initial";
            higher.listener.accept("", ObjectNode.builder()
                    .addList("items", ListNode.builder().addValue("one").build())
                    .addValue("marker", marker)
                    .build());

            assertThat("Diff read the removed list element lazily", lower.lazyReads, greaterThan(0));
            assertThat(config.context().last().get("marker").asString().get(), is(marker));
            if (changeMarker) {
                assertThat(delivered, is(List.of(List.of("one"))));
            }
            // A forced reload must also finish when lazy fallback makes the diff empty.
            assertThat(config.context().reload().get("items").asList(String.class).get(), is(List.of("one")));
        } finally {
            config.context().stopChangeSupport();
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void testLazyMergerCanReadContextDuringRebuild(boolean cacheSetting, boolean reload) throws Exception {
        var source = new LazyNodeEventSource();
        var configReference = new AtomicReference<Config>();
        var pauseLazyMerge = new AtomicBoolean(true);
        var lazyMergeEntered = new CountDownLatch(1);
        var rootMergeEntered = new CountDownLatch(1);
        var mergingStrategy = MergingStrategy.fallback();
        Config config = Config.builder()
                .sources(source)
                .disableEnvironmentVariablesSource()
                .disableSystemPropertiesSource()
                .disableFilterServices()
                .changesExecutor(Runnable::run)
                .mergingStrategy(nodes -> {
                    if (configReference.get() != null) {
                        if (nodes.size() == 2 && nodes.getFirst().containsKey("lazy")
                                && pauseLazyMerge.compareAndSet(true, false)) {
                            lazyMergeEntered.countDown();
                            await(rootMergeEntered, "Rebuild reached merging");
                        } else if (nodes.size() == 1) {
                            rootMergeEntered.countDown();
                        }
                        configReference.get().context().last().get("setting").asString().get();
                    }
                    return mergingStrategy.merge(nodes);
                })
                .build();
        configReference.set(config);
        if (cacheSetting) {
            assertThat(config.get("setting").asString().get(), is("initial"));
        }
        var lookup = new FutureTask<>(() -> config.get("lazy").asString().get());
        var change = new FutureTask<>(() -> {
            if (reload) {
                config.context().reload();
            } else {
                source.listener.accept("", ObjectNode.builder()
                        .addValue("setting", "updated")
                        .addValue("replacement", "new")
                        .build());
            }
        }, null);

        try {
            // A deadlock must fail the bounded waits without keeping the test JVM alive.
            Thread.ofVirtual().start(lookup);
            assertThat("Lazy lookup reached merging", lazyMergeEntered.await(10, TimeUnit.SECONDS), is(true));
            Thread.ofVirtual().start(change);
            assertThat(lookup.get(10, TimeUnit.SECONDS), is("lazy-value"));
            change.get(10, TimeUnit.SECONDS);

            Map<String, String> expected = reload
                    ? Map.of("setting", "initial", "lazy", "lazy-value")
                    : Map.of("setting", "updated", "replacement", "new", "lazy", "lazy-value");
            assertThat(config.context().last().asMap().get(), is(expected));
            assertThat(config.context().reload().asMap().get(), is(expected));
        } finally {
            rootMergeEntered.countDown();
            lookup.cancel(true);
            change.cancel(true);
            config.context().stopChangeSupport();
        }
    }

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
                    if (nodes.size() == 1 && nodes.getFirst().containsKey("delayed")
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
            Thread.ofVirtual().start(delayedChange);
            assertThat("First root event reached merging", mergeEntered.await(10, TimeUnit.SECONDS), is(true));
            Thread.ofVirtual().start(latestChange);
            latestChange.get(10, TimeUnit.SECONDS);
            releaseMerge.countDown();
            delayedChange.get(10, TimeUnit.SECONDS);

            assertThat(config.context().last().asMap().get(), is(Map.of("initial", latest)));
            assertThat(delivered, is(revertToInitial ? List.of() : List.of(Map.of("initial", latest))));
        } finally {
            releaseMerge.countDown();
            delayedChange.cancel(true);
            latestChange.cancel(true);
            config.context().stopChangeSupport();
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
            // Virtual threads let a deadlock fail the bounded waits without keeping the test JVM alive.
            Thread.ofVirtual().start(reload);
            assertThat("Reload reached filter initialization", filterEntered.await(10, TimeUnit.SECONDS), is(true));
            Thread.ofVirtual().start(change);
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
            config.context().stopChangeSupport();
        }
    }

    @Test
    void testLazyMergeRetainsRootReplacement() {
        var source = new LazyEventSource();
        var replaceRoot = new AtomicBoolean(true);
        var mergingStrategy = MergingStrategy.fallback();
        Config config = Config.builder()
                .sources(source)
                .disableEnvironmentVariablesSource()
                .disableSystemPropertiesSource()
                .disableFilterServices()
                .changesExecutor(Runnable::run)
                .mergingStrategy(nodes -> {
                    if (nodes.size() == 2 && nodes.getFirst().containsKey("lazy") && replaceRoot.compareAndSet(true, false)) {
                        source.listener.accept("", ObjectNode.builder().addValue("replacement", "new").build());
                    }
                    return mergingStrategy.merge(nodes);
                })
                .build();
        try {
            assertThat(config.get("seed").asString().get(), is("value"));
            assertThat(config.get("lazy").asString().get(), is("updated"));
            assertThat(config.context().reload().asMap().get(), is(Map.of("replacement", "new", "lazy", "updated")));
        } finally {
            config.context().stopChangeSupport();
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

        var executor = Executors.newVirtualThreadPerTaskExecutor();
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
            config.context().stopChangeSupport();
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
        config.onChange(_ -> {
            delivered.add("first");
            if (registered.compareAndSet(false, true)) {
                config.onChange(_ -> delivered.add("late"));
            }
        });
        config.onChange(_ -> delivered.add("second"));

        try {
            source.listener.accept("initial", ValueNode.create("updated"));
            assertThat(delivered, is(List.of("first", "second")));
            delivered.clear();

            source.listener.accept("initial", ValueNode.create("updated-again"));
            assertThat(delivered, is(List.of("first", "second", "late")));
        } finally {
            config.context().stopChangeSupport();
        }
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

    private static final class LazyListEventSource implements NodeConfigSource, LazyConfigSource, EventConfigSource {
        private final ObjectNode initialRoot;
        private final ListNode items;
        private BiConsumer<String, ConfigNode> listener;
        private int lazyReads;

        private LazyListEventSource(ObjectNode initialRoot, ListNode items) {
            this.initialRoot = initialRoot;
            this.items = items;
        }

        @Override
        public Optional<NodeContent> load() {
            return Optional.of(NodeContent.builder().node(initialRoot).build());
        }

        @Override
        public Optional<ConfigNode> node(String key) {
            if (key.equals("items.1") && ++lazyReads > 32) {
                // Fail the retry loop deterministically, without leaving a spinning background thread.
                throw new AssertionError("List shrink repeatedly reread the same lazy value");
            }
            return switch (key) {
                case "items" -> Optional.of(items);
                case "items.0" -> Optional.of(ValueNode.create("one"));
                case "items.1" -> Optional.of(ValueNode.create("two"));
                case "marker" -> Optional.of(ValueNode.create("initial"));
                default -> Optional.empty();
            };
        }

        @Override
        public void onChange(BiConsumer<String, ConfigNode> changedNode) {
            listener = changedNode;
        }
    }

    private static final class LazyNodeEventSource implements ConfigSource, NodeConfigSource, LazyConfigSource, EventConfigSource {
        private BiConsumer<String, ConfigNode> listener;

        @Override
        public Optional<NodeContent> load() {
            return Optional.of(NodeContent.builder()
                    .node(ObjectNode.builder().addValue("setting", "initial").build())
                    .build());
        }

        @Override
        public Optional<ConfigNode> node(String key) {
            return switch (key) {
                case "setting" -> Optional.of(ValueNode.create("initial"));
                case "lazy" -> Optional.of(ValueNode.create("lazy-value"));
                default -> Optional.empty();
            };
        }

        @Override
        public void onChange(BiConsumer<String, ConfigNode> changedNode) {
            listener = changedNode;
        }
    }

    private static final class LazyEventSource implements ConfigSource, EventConfigSource, LazyConfigSource {
        private BiConsumer<String, ConfigNode> listener;

        @Override
        public void onChange(BiConsumer<String, ConfigNode> changedNode) {
            listener = changedNode;
        }

        @Override
        public Optional<ConfigNode> node(String key) {
            return switch (key) {
                case "seed" -> Optional.of(ValueNode.create("value"));
                case "lazy" -> Optional.of(ValueNode.create("updated"));
                default -> Optional.empty();
            };
        }
    }
}
