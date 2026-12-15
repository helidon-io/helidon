/*
 * Copyright (c) 2017, 2026 Oracle and/or its affiliates.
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
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;

import io.helidon.common.Api;
import io.helidon.config.spi.ConfigNode;

/**
 * Common Configuration utilities.
 */
@Api.Internal
public final class ConfigHelper {
    private ConfigHelper() {
        throw new AssertionError("Instantiation not allowed.");
    }

    /**
     * Create a map of keys to string values from an object node.
     *
     * @param objectNode node to flatten
     * @return a map of all nodes
     */
    public static Map<String, String> flattenNodes(ConfigNode.ObjectNode objectNode) {
        Map<String, String> result = new HashMap<>();
        visitNodes(ConfigKeyImpl.of(), objectNode, (key, node) -> {
            if (node instanceof ValueNodeImpl valueNode) {
                putUnique(result, key.toString(), valueNode.get());
            }
        });
        return result;
    }

    static Map<ConfigKeyImpl, ConfigNode> createFullKeyToNodeMap(ConfigNode.ObjectNode objectNode) {
        Map<ConfigKeyImpl, ConfigNode> result = new HashMap<>();
        BiConsumer<ConfigKeyImpl, ConfigNode> addNode = (key, node) -> putUnique(result, key, node);
        for (Map.Entry<String, ConfigNode> entry : objectNode.entrySet()) {
            visitNodes(ConfigKeyImpl.of(entry.getKey()), entry.getValue(), addNode);
        }
        result.put(ConfigKeyImpl.of(), objectNode);
        return result;
    }

    private static void visitNodes(ConfigKeyImpl key, ConfigNode node, BiConsumer<ConfigKeyImpl, ConfigNode> visitor) {
        visitor.accept(key, node);
        switch (node.nodeType()) {
        case OBJECT -> {
            for (Map.Entry<String, ConfigNode> entry : ((ConfigNode.ObjectNode) node).entrySet()) {
                visitNodes(key.child(entry.getKey()), entry.getValue(), visitor);
            }
        }
        case LIST -> {
            ConfigNode.ListNode list = (ConfigNode.ListNode) node;
            for (int i = 0; i < list.size(); i++) {
                visitNodes(key.child(Integer.toString(i)), list.get(i), visitor);
            }
        }
        case VALUE -> { }
        default -> throw new IllegalArgumentException("Invalid node type.");
        }
    }

    private static <K, V> void putUnique(Map<K, V> result, K key, V value) {
        V previous = result.putIfAbsent(key, Objects.requireNonNull(value));
        if (previous != null) {
            throw new IllegalStateException("Duplicate key " + key + " (attempted merging values "
                                                    + previous + " and " + value + ")");
        }
    }
}
