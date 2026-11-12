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

package io.helidon.security.integration.webserver;

import java.util.concurrent.TimeUnit;

import io.helidon.common.http.Http;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.security.Security;
import io.helidon.webclient.WebClient;
import io.helidon.webclient.WebClientResponse;
import io.helidon.webserver.Routing;
import io.helidon.webserver.WebServer;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

class SharedSecurityHandlerTest {
    private static final long TIMEOUT_SECONDS = 10;

    @Test
    void sharedHandlerUsesDefaultsFromEachListener() throws Exception {
        Config config = Config.just(ConfigSources.classpath("application.yaml"));
        Security security = Security.builder(config.get("security"))
                .tracingEnabled(false)
                .build();
        SecurityHandler sharedHandler = WebSecurity.enforce();

        WebServer publicServer = serverWithDefaults(security, WebSecurity.enforce(), sharedHandler);
        try {
            publicServer.start().toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            WebServer adminServer = serverWithDefaults(security, WebSecurity.rolesAllowed("admin"), sharedHandler);
            try {
                adminServer.start().toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                WebClient publicClient = clientFor(publicServer);
                WebClient adminClient = clientFor(adminServer);

                assertStatus(adminClient, "/control", Http.Status.UNAUTHORIZED_401);
                assertStatus(publicClient, "/shared", Http.Status.OK_200);
                assertStatus(adminClient, "/shared", Http.Status.UNAUTHORIZED_401);
                assertStatus(publicClient, "/shared", Http.Status.OK_200);
            } finally {
                adminServer.shutdown().toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            }
        } finally {
            publicServer.shutdown().toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
    }

    private static WebServer serverWithDefaults(Security security, SecurityHandler defaults, SecurityHandler sharedHandler) {
        // Rule 0.1 exception to Rule 1.5: Java 17 requires named unused request parameters.
        Routing routing = Routing.builder()
                .register(WebSecurity.create(security).securityDefaults(defaults))
                .get("/control", SecurityHandler.create(Config.empty(), WebSecurity.enforce()), (req, res) -> res.send())
                .get("/shared", sharedHandler, (req, res) -> res.send())
                .build();
        return WebServer.builder(routing)
                .host("127.0.0.1")
                .port(0)
                .build();
    }

    private static WebClient clientFor(WebServer server) {
        return WebClient.builder()
                .baseUri("http://127.0.0.1:" + server.port())
                .useSystemServiceLoader(false)
                .keepAlive(false)
                .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build();
    }

    private static void assertStatus(WebClient client, String path, Http.Status expected) throws Exception {
        WebClientResponse response = client.get()
                .path(path)
                .request()
                .toCompletableFuture()
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        try {
            assertThat(path, response.status(), is(expected));
        } finally {
            response.close().toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
    }
}
