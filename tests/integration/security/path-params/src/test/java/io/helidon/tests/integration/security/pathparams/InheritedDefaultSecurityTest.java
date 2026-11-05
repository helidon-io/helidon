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

package io.helidon.tests.integration.security.pathparams;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import io.helidon.common.http.Http;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.microprofile.server.Server;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.spi.ConfigProviderResolver;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

class InheritedDefaultSecurityTest {
    private static final ConfigProviderResolver CONFIG_RESOLVER = ConfigProviderResolver.instance();
    private static org.eclipse.microprofile.config.Config configuredConfig;
    private static Server server;
    private static Client client;
    private static String baseUri;

    @BeforeAll
    static void startServer() {
        Config config = Config.builder()
                .addSource(ConfigSources.create(Map.of("security.jersey.defaults.authenticate-annotated-only", "false")))
                .addSource(ConfigSources.classpath("application.yaml"))
                .build();
        server = Server.builder()
                .config(config)
                .addResourceClass(InheritedDefaultSecurityResource.class)
                .addResourceClass(InterfaceSecurityResource.class)
                .build();
        configuredConfig = CONFIG_RESOLVER.getConfig();
        server.start();
        client = ClientBuilder.newClient();
        baseUri = "http://localhost:" + server.port();
    }

    @AfterAll
    static void stopServer() {
        try {
            if (server != null) {
                server.stop();
            }
            if (client != null) {
                client.close();
            }
        } finally {
            if (configuredConfig != null) {
                CONFIG_RESOLVER.releaseConfig(configuredConfig);
            }
        }
    }

    @Test
    void respectsExplicitExemptionOnInheritedMethod() {
        assertStatus("public", null, Http.Status.OK_200);
        assertStatus("protected", null, Http.Status.UNAUTHORIZED_401);
        assertStatus("protected", "fail", Http.Status.OK_200);
    }

    @Test
    void respectsInterfaceExemptionOnUnannotatedHandler() {
        assertStatus("/interface-annotations/interface-exempt", null, Http.Status.OK_200);
        assertStatus("/interface-annotations/interface-authenticated", null, Http.Status.UNAUTHORIZED_401);
    }

    private static void assertStatus(String path, String user, Http.Status expected) {
        String resourcePath = path.startsWith("/") ? path : "/inherited-default-security/" + path;
        Invocation.Builder request = client.target(baseUri + resourcePath).request();
        if (user != null) {
            String credentials = Base64.getEncoder().encodeToString((user + ":password").getBytes(StandardCharsets.UTF_8));
            request.header("Authorization", "basic " + credentials);
        }
        try (Response response = request.get()) {
            assertThat(response.getStatus(), is(expected.code()));
        }
    }
}
