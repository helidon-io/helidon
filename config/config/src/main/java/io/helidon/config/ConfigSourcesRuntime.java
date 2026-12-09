/*
 * Copyright (c) 2020, 2026 Oracle and/or its affiliates.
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

import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.helidon.config.spi.ConfigNode;
import io.helidon.config.spi.ConfigNode.ObjectNode;
import io.helidon.config.spi.MergingStrategy;

/**
 * Runtime of all configured configuration sources.
 */
@SuppressWarnings("removal")
final class ConfigSourcesRuntime {
    private final List<RuntimeWithData> loadedData = new LinkedList<>();

    private final List<ConfigSourceRuntimeImpl> allSources;
    private final MergingStrategy mergingStrategy;
    private volatile Consumer<Optional<ObjectNode>> changeListener;

    ConfigSourcesRuntime(List<ConfigSourceRuntimeImpl> allSources,
                         MergingStrategy mergingStrategy) {
        this.allSources = allSources;
        this.mergingStrategy = mergingStrategy;
    }

    // for the purpose of tests
    static ConfigSourcesRuntime empty() {
        return new ConfigSourcesRuntime(List.of(new ConfigSourceRuntimeImpl(null, ConfigSources.empty())),
                                        MergingStrategy.fallback());
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        ConfigSourcesRuntime that = (ConfigSourcesRuntime) o;
        return allSources.equals(that.allSources);
    }

    @Override
    public int hashCode() {
        return Objects.hash(allSources);
    }

    @Override
    public String toString() {
        return allSources.toString();
    }

    Optional<ConfigNode> lazyValue(String key) {
        for (RuntimeWithData runtimeWithData : loadedData) {
            var source = runtimeWithData.runtime;
            if (source.isLazy()) {
                Optional<ConfigNode> node = source.node(key)
                        .map(it -> ConfigNodeHelper.fromSource(it, source.description()));
                if (node.isPresent()) {
                    var data = runtimeWithData.data;
                    ObjectNode newNode = toRootNode(key, node.get());
                    data = Optional.of(data.map(objectNode -> mergingStrategy.merge(List.of(newNode, objectNode)))
                            .orElse(newNode));
                    runtimeWithData.data = data;
                    return node;
                }
            }
        }
        return Optional.empty();
    }

    void changeListener(Consumer<Optional<ObjectNode>> changeListener) {
        this.changeListener = changeListener;
    }

    void startChanges() {
        loadedData.stream()
                .filter(loaded -> loaded.runtime().changesSupported())
                .forEach(loaded -> loaded.runtime()
                        .onChange((key, configNode) -> {
                            processChange(loaded, key, configNode);
                            changeListener.accept(latest());
                        }));
    }

    boolean changesSupported() {
        return loadedData.stream().anyMatch(loaded -> loaded.runtime().changesSupported());
    }

    void stopChanges() {
        loadedData.stream()
                .filter(loaded -> loaded.runtime().changesSupported())
                .forEach(loaded -> loaded.runtime().stopChanges());
    }

    // update the runtime with the new data set
    private void processChange(RuntimeWithData runtimeWithData, String changedKey, ConfigNode changeNode) {
        ConfigKeyImpl key = ConfigKeyImpl.of(changedKey);
        ConfigNode describedNode = ConfigNodeHelper.fromSource(changeNode, runtimeWithData.runtime().description());

        if (key.isRoot()) {
            // we have a root, no merging with original data, just set it
            runtimeWithData.data = Optional.of(toObjectNode(describedNode));
            return;
        }

        ObjectNode newRootNode = toRootNode(changedKey, describedNode);

        // old data was empty, this is the only data we have
        if (runtimeWithData.data.isEmpty()) {
            runtimeWithData.data = Optional.of(newRootNode);
            return;
        }

        // we had data, now we have new data (not on root), let's merge
        runtimeWithData.data = Optional.of(mergingStrategy.merge(List.of(newRootNode, runtimeWithData.data.get())));
    }

    private ObjectNode toRootNode(String key, ConfigNode configNode) {
        ConfigKeyImpl configKey = ConfigKeyImpl.of(key);
        if (configKey.isRoot()) {
            return toObjectNode(configNode);
        }

        // config key is now "app.config.greeting", we want to get "greeting,config,app"
        LinkedList<String> path = new LinkedList<>();
        while (!configKey.isRoot()) {
            path.add(configKey.name());
            configKey = configKey.parent();
        }

        /*
        key: app.config.greeting, configNode: valueNode("hello")
        path: greeting,config,app
        what we want to get:
            objectNode(app: objectNode(config: objectNode(greeting: valueNode("hello"))))
         */
        var previousNode = configNode;

        for (String pathElement : path) {
            var currentBuilder = ObjectNodeBuilderImpl.create().description(previousNode.description());
            currentBuilder.addNode(pathElement, previousNode);
            previousNode = currentBuilder.build();
        }


        return (ObjectNode) previousNode;
    }

    private ObjectNode toObjectNode(ConfigNode changeNode) {
        switch (changeNode.nodeType()) {
        case OBJECT:
            return (ObjectNode) changeNode;
        case LIST:
            return ObjectNodeBuilderImpl.create()
                    .description(changeNode.description())
                    .addList("", (ConfigNode.ListNode) changeNode)
                    .build();
        case VALUE:
            return ObjectNodeBuilderImpl.create()
                    .description(changeNode.description())
                    .value(((ConfigNode.ValueNode) changeNode).get())
                    .build();
        default:
            throw new IllegalArgumentException("Unsupported node type: " + changeNode.nodeType());
        }
    }

    synchronized Optional<ObjectNode> latest() {
        List<ObjectNode> objectNodes = loadedData.stream()
                .map(RuntimeWithData::data)
                .flatMap(Optional::stream)
                .collect(Collectors.toList());

        return Optional.of(mergingStrategy.merge(objectNodes));
    }

    synchronized Optional<ObjectNode> load() {

        for (ConfigSourceRuntimeImpl source : allSources) {
            loadedData.add(new RuntimeWithData(source, source.load()
                    .map(objectNode -> (ObjectNode) ConfigNodeHelper.fromSource(objectNode, source.description()))));
        }

        if (loadedData.stream().noneMatch(data -> data.data().isPresent())) {
            return Optional.empty();
        }

        if (loadedData.stream().anyMatch(data -> data.runtime().isLazy())) {
            Set<String> allKeys = loadedData.stream()
                    .map(RuntimeWithData::data)
                    .flatMap(Optional::stream)
                    .flatMap(this::streamKeys)
                    .collect(Collectors.toSet());

            for (RuntimeWithData data : loadedData) {
                if (data.runtime().isLazy()) {
                    data.data(loadLazy(data.runtime(), allKeys));
                }
            }
        }

        List<ObjectNode> objectNodes = loadedData.stream()
                .map(RuntimeWithData::data)
                .flatMap(Optional::stream)
                .collect(Collectors.toList());

        return Optional.of(mergingStrategy.merge(objectNodes));
    }

    private Optional<ObjectNode> loadLazy(ConfigSourceRuntime runtime, Set<String> allKeys) {
        Map<String, ConfigNode> nodes = new HashMap<>();
        for (String key : allKeys) {
            runtime.node(key).ifPresent(it -> nodes.put(key, it));
        }

        if (nodes.isEmpty()) {
            return Optional.empty();
        }

        ObjectNode.Builder builder = ObjectNode.builder();

        nodes.forEach(builder::addNode);

        return Optional.of((ObjectNode) ConfigNodeHelper.fromSource(builder.build(), runtime.description()));
    }

    private Stream<String> streamKeys(ObjectNode objectNode) {
        return ConfigHelper.createFullKeyToNodeMap(objectNode)
                .keySet()
                .stream()
                .map(ConfigKeyImpl::toString);
    }

    private static final class RuntimeWithData {
        private final ConfigSourceRuntimeImpl runtime;
        private Optional<ObjectNode> data;

        private RuntimeWithData(ConfigSourceRuntimeImpl runtime, Optional<ObjectNode> data) {
            this.runtime = runtime;
            this.data = data;
        }

        private void data(Optional<ObjectNode> data) {
            this.data = data;
        }

        private ConfigSourceRuntimeImpl runtime() {
            return runtime;
        }

        private Optional<ObjectNode> data() {
            return data;
        }

        @Override
        public String toString() {
            return runtime.toString();
        }
    }
}
