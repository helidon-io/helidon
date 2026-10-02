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

package io.helidon.config.spi;

import java.util.Map;

import io.helidon.config.ConfigException;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ConfigContentTest {
    @Test
    void testNodeContentRequiresNode() {
        var exception = assertThrows(ConfigException.class, () -> ConfigContent.NodeContent.builder().build());

        assertThat(exception.getMessage(), containsString("root node"));
    }

    @Test
    void testNodeContentRejectsNullNode() {
        assertThrows(NullPointerException.class, () -> ConfigContent.NodeContent.builder().node(null));
    }

    @Test
    void testNodeContentAcceptsEmptyNode() {
        var content = ConfigContent.NodeContent.builder()
                .node(ConfigNode.ObjectNode.empty())
                .build();

        assertThat(content.data(), is(Map.of()));
    }

    @Test
    void testOverrideContentRequiresData() {
        var exception = assertThrows(ConfigException.class, () -> ConfigContent.OverrideContent.builder().build());

        assertThat(exception.getMessage(), containsString("override data"));
    }

    @Test
    void testOverrideContentRejectsNullData() {
        assertThrows(NullPointerException.class, () -> ConfigContent.OverrideContent.builder().data(null));
    }

    @Test
    void testOverrideContentAcceptsEmptyData() {
        var content = ConfigContent.OverrideContent.builder()
                .data(OverrideSource.OverrideData.empty())
                .build();

        assertThat(content.data().data(), empty());
    }
}
