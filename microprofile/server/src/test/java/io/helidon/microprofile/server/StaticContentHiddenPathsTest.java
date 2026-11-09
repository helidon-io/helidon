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

package io.helidon.microprofile.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import io.helidon.config.mp.MpConfigSources;
import io.helidon.microprofile.config.ConfigCdiExtension;

import jakarta.enterprise.inject.se.SeContainer;
import jakarta.enterprise.inject.se.SeContainerInitializer;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.spi.ConfigProviderResolver;
import org.glassfish.jersey.ext.cdi1x.internal.CdiComponentProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class StaticContentHiddenPathsTest {
    @TempDir
    Path directory;

    @Test
    void defaultPermitsWellKnownDirectory() throws Exception {
        content(".well-known", "public.txt");
        content(".public", "public.txt");
        assertResponses(Map.of(), Map.of(".well-known/public.txt", 200, ".public/public.txt", 403));
    }

    @Test
    void configuredPrefixReplacesDefaultAndDenyOverridesAllow() throws Exception {
        content(".well-known", "public.txt");
        content(".public", "public.txt");
        content(".public/.denied", "public.txt");
        assertResponses(Map.of("hidden-paths.allow.prefix.0", ".public/",
                               "hidden-paths.deny.exact.0", ".public/.denied/"),
                        Map.of(".well-known/public.txt", 403, ".public/public.txt", 200,
                               ".public/.denied/public.txt", 403));
    }

    @Test
    void emptyConfiguredPolicyDeniesDefault() throws Exception {
        content(".well-known", "public.txt");
        assertResponses(Map.of("hidden-paths.allow.all", "false"), Map.of(".well-known/public.txt", 403));
    }

    private void content(String parent, String name) throws IOException {
        Path folder = Files.createDirectories(directory.resolve(parent));
        Path current = folder;
        while (!current.equals(directory)) {
            if (current.getFileName().toString().startsWith(".")) {
                if (!Files.isHidden(current)) {
                    assumeTrue(Files.getFileStore(current).supportsFileAttributeView("dos"),
                               "The filesystem does not support hidden-file fixtures");
                    Files.setAttribute(current, "dos:hidden", true);
                }
                assertThat(Files.isHidden(current), is(true));
            }
            current = current.getParent();
        }
        Files.writeString(folder.resolve(name), "static content");
    }

    private void assertResponses(Map<String, String> policy, Map<String, Integer> expected) {
        ConfigProviderResolver resolver = ConfigProviderResolver.instance();
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        Config original = resolver.getConfig(loader);
        Map<String, String> settings = new HashMap<>();
        settings.put("server.port", "0");
        settings.put("mp.initializer.allow", "true");
        settings.put("server.static.path.location", directory.toString());
        settings.put("server.static.path.context", "/static");
        policy.forEach((key, value) -> settings.put("server.static.path." + key, value));
        Config config = resolver.getBuilder().withSources(MpConfigSources.create(settings)).build();
        resolver.registerConfig(config, loader);
        Client client = ClientBuilder.newClient();
        try (SeContainer container = SeContainerInitializer.newInstance()
                .disableDiscovery()
                .addExtensions(ServerCdiExtension.class, JaxRsCdiExtension.class,
                               CdiComponentProvider.class, ConfigCdiExtension.class)
                .initialize()) {
            int port = container.getBeanManager().getExtension(ServerCdiExtension.class).port();
            expected.forEach((path, status) -> {
                try (Response response = client.target("http://localhost:" + port).path("static/" + path).request().get()) {
                    assertThat(path, response.getStatus(), is(status));
                    if (status == 200) {
                        assertThat(response.readEntity(String.class), is("static content"));
                    }
                }
            });
        } finally {
            client.close();
            resolver.registerConfig(original, loader);
            resolver.releaseConfig(config);
        }
    }
}
