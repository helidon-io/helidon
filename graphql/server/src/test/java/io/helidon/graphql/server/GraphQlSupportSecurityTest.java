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

package io.helidon.graphql.server;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.security.Security;
import io.helidon.security.integration.webserver.WebSecurity;
import io.helidon.security.providers.httpauth.HttpBasicAuthProvider;
import io.helidon.security.providers.httpauth.SecureUserStore;
import io.helidon.webclient.WebClient;
import io.helidon.webclient.WebClientResponse;
import io.helidon.webserver.Routing;
import io.helidon.webserver.WebServer;

import graphql.schema.idl.RuntimeWiring;
import graphql.schema.idl.SchemaGenerator;
import graphql.schema.idl.SchemaParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;

class GraphQlSupportSecurityTest {
    private static final String ROLE = "graphql-user";
    private static final char[] PASSWORD = "password".toCharArray();
    private static final Map<String, TestUser> USERS = Map.of(
            "alice", new TestUser("alice", Set.of(ROLE)),
            "bob", new TestUser("bob", Set.of("other-role")));

    private final AtomicInteger mutations = new AtomicInteger();

    private ExecutorService executor;
    private WebServer server;

    @AfterEach
    void stopServer() throws InterruptedException {
        try {
            if (server != null) {
                server.shutdown().await(10, TimeUnit.SECONDS);
            }
        } finally {
            if (executor != null) {
                executor.shutdownNow();
                assertThat(executor.awaitTermination(10, TimeUnit.SECONDS), is(true));
            }
        }
    }

    @Test
    void anonymousRequestsAreRejectedByDefault() {
        startServer(Routing.builder(), GraphQlSupport.builder());

        assertRequests("", 401);
        assertThat(mutations.get(), is(0));
    }

    @Test
    void registeredSecurityDoesNotAuthenticateRequestsByItself() {
        startServer(Routing.builder().register(WebSecurity.create(security())), GraphQlSupport.builder());

        assertRequests("alice", 401);
        assertThat(mutations.get(), is(0));
    }

    @Test
    void authenticatedRequestsAreAccepted() {
        startServer(Routing.builder()
                            .register(WebSecurity.create(security()))
                            .any("/graphql[/{*}]", WebSecurity.authenticate()),
                    GraphQlSupport.builder());

        assertRequests("", 401);
        assertThat(mutations.get(), is(0));
        assertRequests("alice", 200);
        assertThat(mutations.get(), is(1));
    }

    @Test
    void optionalAuthenticationDoesNotMakeGraphQlPublic() {
        startServer(Routing.builder()
                            .register(WebSecurity.create(security()))
                            .any("/graphql[/{*}]", WebSecurity.allowAnonymous()),
                    GraphQlSupport.builder());

        assertRequests("", 401);
        assertThat(mutations.get(), is(0));
        assertRequests("alice", 200);
        assertThat(mutations.get(), is(1));
    }

    @Test
    void explicitRolesRemainEnforced() {
        startServer(Routing.builder()
                            .register(WebSecurity.create(security()))
                            .any("/graphql[/{*}]", WebSecurity.rolesAllowed(ROLE)),
                    GraphQlSupport.builder());

        assertRequests("bob", 403);
        assertThat(mutations.get(), is(0));
        assertRequests("alice", 200);
        assertThat(mutations.get(), is(1));
    }

    @Test
    void permitAllDoesNotBypassApplicationSecurity() {
        startServer(Routing.builder()
                            .register(WebSecurity.create(security()))
                            .any("/graphql[/{*}]", WebSecurity.rolesAllowed(ROLE)),
                    GraphQlSupport.builder().permitAll(true));

        assertRequests("", 401);
        assertRequests("bob", 403);
        assertThat(mutations.get(), is(0));
        assertRequests("alice", 200);
        assertThat(mutations.get(), is(1));
    }

    @Test
    void permitAllAllowsAnonymousAccess() {
        startServer(Routing.builder(), GraphQlSupport.builder().permitAll(true));

        assertRequests("", 200);
        assertThat(mutations.get(), is(1));
    }

    @Test
    void configurationAllowsAnonymousAccess() {
        Config config = Config.create(ConfigSources.create(Map.of("graphql.permit-all", "true")));
        startServer(Routing.builder(), GraphQlSupport.builder().config(config.get("graphql")));

        assertRequests("", 200);
        assertThat(mutations.get(), is(1));
    }

    @Test
    void configurationCanRequireAuthentication() {
        Config config = Config.create(ConfigSources.create(Map.of("graphql.permit-all", "false")));
        startServer(Routing.builder(), GraphQlSupport.builder().permitAll(true).config(config.get("graphql")));

        assertRequests("", 401);
        assertThat(mutations.get(), is(0));
    }

    private static Security security() {
        HttpBasicAuthProvider provider = HttpBasicAuthProvider.builder()
                .realm("graphql")
                .userStore(login -> Optional.ofNullable(USERS.get(login)))
                .build();
        return Security.builder().addAuthenticationProvider(provider).build();
    }

    private void startServer(Routing.Builder routing, GraphQlSupport.Builder support) {
        executor = Executors.newSingleThreadExecutor();
        RuntimeWiring wiring = RuntimeWiring.newRuntimeWiring()
                // Rules 0.1 and 1.5: Java 17 requires names for unused data-fetcher parameters.
                .type("Query", type -> type.dataFetcher("count", env -> mutations.get()))
                .type("Mutation", type -> type.dataFetcher("increment", env -> mutations.incrementAndGet()))
                .build();
        InvocationHandler handler = InvocationHandler.create(new SchemaGenerator().makeExecutableSchema(
                new SchemaParser().parse("type Query { count: Int! } type Mutation { increment: Int! }"), wiring));
        server = WebServer.builder()
                .host("127.0.0.1")
                .port(0)
                .routing(routing.register(support.executor(executor).invocationHandler(handler).build()))
                .build();
        server.start().await(10, TimeUnit.SECONDS);
    }

    private void assertRequests(String username, int status) {
        WebClient.Builder builder = WebClient.builder().baseUri("http://127.0.0.1:" + server.port());
        if (!username.isEmpty()) {
            String credentials = username + ":password";
            builder.addHeader("Authorization", "Basic " + Base64.getEncoder()
                    .encodeToString(credentials.getBytes(StandardCharsets.UTF_8)));
        }
        WebClient client = builder.build();
        assertResponse(client.get().path("/graphql").queryParam("query", "{ count }")
                               .request().await(10, TimeUnit.SECONDS), status, "count");
        assertResponse(client.post().path("/graphql")
                               .submit("{\"query\":\"mutation { increment }\"}").await(10, TimeUnit.SECONDS),
                       status, "increment");
        assertResponse(client.get().path("/graphql/schema.graphql").request().await(10, TimeUnit.SECONDS),
                       status, "type Mutation");
    }

    private void assertResponse(WebClientResponse response, int status, String expectedContent) {
        try {
            String content = response.content().as(String.class).await(10, TimeUnit.SECONDS);
            assertThat(response.lastEndpointURI().toString(), response.status().code(), is(status));
            if (status == 200) {
                assertThat(content, containsString(expectedContent));
            }
        } finally {
            response.close().await(10, TimeUnit.SECONDS);
        }
    }

    private record TestUser(String login, Set<String> roles) implements SecureUserStore.User {
        @Override
        public boolean isPasswordValid(char[] password) {
            return Arrays.equals(password, PASSWORD);
        }
    }
}
