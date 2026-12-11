/*
 * Copyright (c) 2023, 2026 Oracle and/or its affiliates.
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

package io.helidon.builder.test;

import java.util.Map;

import io.helidon.builder.test.testsubjects.ConfigMethod;
import io.helidon.builder.test.testsubjects.ConfigOptionalMethod;
import io.helidon.common.Errors;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.helidon.common.testing.junit5.OptionalMatcher.optionalEmpty;
import static io.helidon.common.testing.junit5.OptionalMatcher.optionalValue;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ConfigMethodTest {
    private static Config config;

    @BeforeAll
    static void beforeAll() {
        config = Config.just(ConfigSources.classpath("config-method-test.yaml"));
    }

    @Test
    void testConfig() {
        ConfigMethod configMethod = ConfigMethod.create(config);
        assertThat(configMethod.config(), is(config));
        assertThat(configMethod.key(), is("value"));
    }
    @Test
    void testOptionalConfig() {
        ConfigOptionalMethod configMethod = ConfigOptionalMethod.create(config);
        assertThat(configMethod.config(), optionalValue(is(config)));
        assertThat(configMethod.key(), is("value"));
    }

    @Test
    void testOptionalConfigMissing() {
        ConfigOptionalMethod configMethod = ConfigOptionalMethod.create();
        assertThat(configMethod.config(), optionalEmpty());
        assertThat(configMethod.key(), is("default-value"));
    }

    @Test
    void testConfigMissing() {
        Errors.ErrorMessagesException fail = assertThrows(Errors.ErrorMessagesException.class,
                                                                            () -> ConfigMethod.builder().build());
        assertThat(fail.getMessages(), hasSize(1));
        assertThat(fail.getMessage(), containsString("\"config\" must not be null"));
    }

    @Test
    void nullUpdatesPreserveConfiguredValues() {
        var builder = ConfigOptionalMethod.builder().config(config).key("retained");
        ConfigOptionalMethod prototype = builder.build();
        var updates = Map.<String, Runnable>of(
                "Creating from configuration", () -> ConfigOptionalMethod.create(null),
                "Creating from a prototype", () -> ConfigOptionalMethod.builder(null),
                "Copying a prototype", () -> builder.from((ConfigOptionalMethod) null),
                "Copying a builder", () -> builder.from((ConfigOptionalMethod.BuilderBase<?, ?>) null),
                "Setting configuration", () -> builder.config(null),
                "Setting the key", () -> builder.key(null));
        for (var update : updates.entrySet()) {
            assertThrows(NullPointerException.class, update.getValue()::run, update.getKey());
            assertThat(update.getKey(), builder.build(), is(prototype));
            assertThat(update.getKey(), builder.config(), optionalValue(sameInstance(config)));
        }
    }

    @Test
    void copiesRetainConfiguredValues() {
        var builder = ConfigOptionalMethod.builder().config(config).key("retained");
        ConfigOptionalMethod prototype = builder.build();
        var copies = Map.of("Copying through the factory", ConfigOptionalMethod.builder(prototype).build(),
                            "Copying a prototype", ConfigOptionalMethod.builder().from(prototype).build(),
                            "Copying a builder", ConfigOptionalMethod.builder().from(builder).build());
        builder.key("changed");
        assertThat(prototype.key(), is("retained"));
        for (var entry : copies.entrySet()) {
            ConfigOptionalMethod copy = entry.getValue();
            assertThat(entry.getKey(), copy, is(prototype));
            assertThat(entry.getKey(), copy.config(), optionalValue(sameInstance(config)));
        }
    }
}
