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
import java.util.Collections;
import java.util.Set;

import io.helidon.common.http.Http;
import io.helidon.microprofile.server.Server;

import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

class ApplicationRoleSecurityTest {
    private static Server server;
    private static Client client;
    private static String baseUri;

    @BeforeAll
    static void startServer() {
        server = Server.builder()
                .addApplication(ProtectedApplication.class)
                .build()
                .start();
        client = ClientBuilder.newClient();
        baseUri = "http://localhost:" + server.port();
    }

    @AfterAll
    static void stopServer() {
        if (server != null) {
            server.stop();
        }
        if (client != null) {
            client.close();
        }
    }

    @Test
    void requiresAuthenticationWithoutApplyingApplicationRolesToResource() {
        assertStatus(null, Http.Status.UNAUTHORIZED_401);
        assertStatus("fail", Http.Status.OK_200);
        assertStatus("success", Http.Status.OK_200);
    }

    private static void assertStatus(String user, Http.Status expected) {
        Invocation.Builder request = client.target(baseUri + "/greet").request();
        if (user != null) {
            String credentials = Base64.getEncoder().encodeToString((user + ":password").getBytes(StandardCharsets.UTF_8));
            request.header("Authorization", "basic " + credentials);
        }
        try (Response response = request.get()) {
            assertThat(response.getStatus(), is(expected.code()));
        }
    }

    @RolesAllowed("admin")
    public static class ProtectedApplication extends Application {
        @Override
        public Set<Class<?>> getClasses() {
            return Collections.singleton(GreetResource.class);
        }
    }
}
