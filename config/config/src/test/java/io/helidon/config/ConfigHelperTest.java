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

import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import io.helidon.config.spi.ConfigNode;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SuppressWarnings("removal")
class ConfigHelperTest {
    @Test
    void testFlattenNodes() {
        ConfigNode.ObjectNode node = ConfigNode.ObjectNode.builder()
                .addValue("simple", "value")
                .addList("list", ConfigNode.ListNode.builder()
                        .addValue("first")
                        .addValue("second")
                        .build())
                .addObject("object", ConfigNode.ObjectNode.builder()
                        .addValue("value", "value2")
                        .build())
                .build();

        Map<String, String> map = ConfigHelper.flattenNodes(node);
        Map<String, String> expected = Map.of(
                "simple", "value",
                "list.0", "first",
                "list.1", "second",
                "object.value", "value2"
        );
        assertThat(map, is(expected));
    }

    @Test
    void flattenNodesHandlesWideTrees() {
        ConfigNode.ObjectNode.Builder settings = ConfigNode.ObjectNode.builder();
        for (int i = 0; i < 10_000; i++) {
            settings.addObject("setting-" + i, ConfigNode.ObjectNode.simple("value", "value-" + i));
        }
        ConfigNode.ObjectNode root = ConfigNode.ObjectNode.builder().addObject("settings", settings.build()).build();

        Map<String, String> map = ConfigHelper.flattenNodes(root);

        assertThat(map.size(), is(10_000));
        assertThat(map.get("settings.setting-0.value"), is("value-0"));
        assertThat(map.get("settings.setting-9999.value"), is("value-9999"));
    }

    @Test
    void fullMapRetainsContainersAndTheirValues() {
        ConfigNode.ObjectNode object = ConfigNode.ObjectNode.builder().value("object-value").build();
        ConfigNode.ListNode list = ConfigNode.ListNode.builder().value("list-value").addObject(object).build();
        ConfigNode.ObjectNode root = ConfigNode.ObjectNode.builder().value("root-value").addList("list", list).build();

        Map<ConfigKeyImpl, ConfigNode> map = ConfigHelper.createFullKeyToNodeMap(root);

        assertThat(map, is(Map.of(ConfigKeyImpl.of(), root,
                                 ConfigKeyImpl.of("list"), root.get("list"),
                                 ConfigKeyImpl.of("list.0"), ((ConfigNode.ListNode) root.get("list")).getFirst())));
        assertThat(map.get(ConfigKeyImpl.of()).value(), is(Optional.of("root-value")));
        assertThat(map.get(ConfigKeyImpl.of("list")).value(), is(Optional.of("list-value")));
        assertThat(map.get(ConfigKeyImpl.of("list.0")).value(), is(Optional.of("object-value")));
        assertThat(ConfigHelper.flattenNodes(root), is(Map.of()));
    }

    @Test
    void customValueNodesAreIndexedWithoutEnteringTheStringValueMap() {
        ConfigNode.ValueNode custom = new CustomValue("custom");
        ConfigNode.ObjectNode root = new ObjectNodeImpl(Map.of("custom", custom), Function.identity());

        assertThat(ConfigHelper.createFullKeyToNodeMap(root).get(ConfigKeyImpl.of("custom")), sameInstance(custom));
        assertThat(ConfigHelper.flattenNodes(root), is(Map.of()));
    }

    @Test
    void duplicateNormalizedKeysAreRejected() {
        ConfigNode.ValueNode value = ConfigNode.ValueNode.create("value");
        ConfigNode.ObjectNode root = new ObjectNodeImpl(Map.of("key", value, ".key", value), Function.identity());

        assertThrows(IllegalStateException.class, () -> ConfigHelper.createFullKeyToNodeMap(root));
        assertThrows(IllegalStateException.class, () -> ConfigHelper.flattenNodes(root));
    }

    @Test
    void rootMappingReplacesAnEmptyNamedMember() {
        ConfigNode.ValueNode value = ConfigNode.ValueNode.create("value");
        ConfigNode.ObjectNode root = new ObjectNodeImpl(Map.of("", value), Function.identity());

        assertThat(ConfigHelper.createFullKeyToNodeMap(root), is(Map.of(ConfigKeyImpl.of(), root)));
        assertThat(ConfigHelper.flattenNodes(root), is(Map.of("", "value")));
    }

    private record CustomValue(String get) implements ConfigNode.ValueNode {
        @Override
        public Optional<String> value() {
            return Optional.of(get);
        }
    }
}
