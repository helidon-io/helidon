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

package io.helidon.security.integration.jersey;

import java.net.InetAddress;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import io.helidon.security.AuthenticationResponse;
import io.helidon.security.Principal;
import io.helidon.security.ProviderRequest;
import io.helidon.security.QueryParamMapping;
import io.helidon.security.Security;
import io.helidon.security.SecurityContext;
import io.helidon.security.Subject;
import io.helidon.security.annotations.Authenticated;
import io.helidon.security.spi.AuthenticationProvider;
import io.helidon.security.util.TokenHandler;
import io.helidon.webserver.Routing;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.jersey.JerseySupport;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

public class QueryParamHeaderIsolationTest {
    private static final TokenHandler TOKEN_HANDLER = TokenHandler.builder()
            .tokenHeader("Authorization")
            .tokenPrefix("bearer ")
            .build();

    private static Client client;
    private static WebServer server;
    private static WebTarget baseTarget;

    @BeforeAll
    public static void startServer() throws Exception {
        Security security = Security.builder().authenticationProvider(new TestAuthProvider()).build();
        server = WebServer.builder(Routing.builder()
                                           .register("/post", application(security, false, true))
                                           .register("/pre", application(security, true, true))
                                           .register("/post-no-query", application(security, false, false))
                                           .register("/pre-no-query", application(security, true, false))
                                           .build())
                .bindAddress(InetAddress.getByName("127.0.0.1"))
                .port(0)
                .build();
        server.start().toCompletableFuture().get(30, TimeUnit.SECONDS);
        client = ClientBuilder.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build();
        baseTarget = client.target(UriBuilder.fromUri("http://127.0.0.1/").port(server.port()).build());
    }

    @AfterAll
    public static void stopServer() throws Exception {
        try {
            if (client != null) {
                client.close();
            }
        } finally {
            if (server != null) {
                server.shutdown().toCompletableFuture().get(30, TimeUnit.SECONDS);
            }
        }
    }

    @TestFactory
    Stream<DynamicTest> queryTokensRespectRequestHeaders() {
        return Stream.of("post", "pre").flatMap(mode -> {
            WebTarget target = baseTarget.path(mode).path("observe");
            return Stream.of(
                    dynamicTest(mode + ": header only", () -> assertIdentity(target.request()
                            .header("Authorization", "bearer header-user"), "header-user", "bearer header-user")),
                    dynamicTest(mode + ": query only stays private", () -> assertIdentity(target
                            .queryParam("accessToken", "bearer query-user").request(), "query-user", "<missing>")),
                    dynamicTest(mode + ": header takes precedence", () -> assertIdentity(target
                            .queryParam("accessToken", "bearer query-user").request()
                            .header("Authorization", "bearer header-user"), "header-user", "bearer header-user")),
                    dynamicTest(mode + ": header matching is case insensitive", () -> assertIdentity(target
                            .queryParam("accessToken", "bearer query-user").request()
                            .header("authorization", "bearer header-user"), "header-user", "bearer header-user")),
                    dynamicTest(mode + ": ignored query is not parsed", () -> assertIdentity(target
                            .queryParam("accessToken", "not-a-bearer-token").request()
                            .header("Authorization", "bearer header-user"), "header-user", "bearer header-user")),
                    dynamicTest(mode + ": malformed header is not rescued", () -> assertUnauthorized(target
                            .queryParam("accessToken", "bearer query-user").request()
                            .header("Authorization", "not-a-bearer-token"))),
                    dynamicTest(mode + ": empty token is not rescued", () -> assertUnauthorized(target
                            .queryParam("accessToken", "bearer query-user").request()
                            .header("Authorization", "bearer "))),
                    dynamicTest(mode + ": unmapped query without header fails", () -> assertUnauthorized(target
                            .queryParam("unmapped", "bearer query-user").request())),
                    dynamicTest(mode + ": unmapped query does not change header", () -> assertIdentity(target
                            .queryParam("unmapped", "bearer query-user").request()
                            .header("Authorization", "bearer header-user"), "header-user", "bearer header-user")),
                    dynamicTest(mode + ": repeated query cannot override header", () -> assertIdentity(target
                            .queryParam("accessToken", "bearer first-user", "bearer query-user").request()
                            .header("Authorization", "bearer header-user"), "header-user", "bearer header-user")),
                    dynamicTest(mode + ": repeated query-only behavior is preserved", () -> assertIdentity(target
                            .queryParam("accessToken", "bearer first-user", "bearer query-user").request(),
                            "query-user", "<missing>")),
                    dynamicTest(mode + ": query-only mappings share case-insensitive headers", () -> assertIdentity(target
                            .queryParam("accessToken", "bearer first-user")
                            .queryParam("secondaryToken", "bearer second-user").request(), "second-user", "<missing>")),
                    dynamicTest(mode + ": incoming header wins over all mappings", () -> assertIdentity(target
                            .queryParam("accessToken", "bearer first-user")
                            .queryParam("secondaryToken", "bearer second-user").request()
                            .header("AUTHORIZATION", "bearer header-user"), "header-user", "bearer header-user")));
        });
    }

    @TestFactory
    Stream<DynamicTest> queryTokensAreIgnoredWithoutMappings() {
        return Stream.of("post-no-query", "pre-no-query").flatMap(mode -> {
            WebTarget target = baseTarget.path(mode).path("observe");
            return Stream.of(
                    dynamicTest(mode + ": header only", () -> assertIdentity(target.request()
                            .header("Authorization", "bearer header-user"), "header-user", "bearer header-user")),
                    dynamicTest(mode + ": query token is ignored", () -> assertUnauthorized(target
                            .queryParam("accessToken", "bearer query-user").request())),
                    dynamicTest(mode + ": query cannot change header", () -> assertIdentity(target
                            .queryParam("accessToken", "bearer query-user").request()
                            .header("Authorization", "bearer header-user"), "header-user", "bearer header-user")),
                    dynamicTest(mode + ": query cannot rescue invalid header", () -> assertUnauthorized(target
                            .queryParam("accessToken", "bearer query-user").request()
                            .header("Authorization", "not-a-bearer-token"))));
        });
    }

    private static JerseySupport application(Security security, boolean prematching, boolean queryMappings) {
        SecurityFeature.Builder builder = SecurityFeature.builder(security)
                .authorizeAnnotatedOnly(true)
                .usePrematchingAuthentication(prematching);
        if (queryMappings) {
            TokenHandler secondary = TokenHandler.builder().tokenHeader("authorization").tokenPrefix("bearer ").build();
            builder.addQueryParamHandler(QueryParamHandler.create(QueryParamMapping.create("accessToken", TOKEN_HANDLER)))
                    .addQueryParamHandler(QueryParamHandler.create(QueryParamMapping.create("secondaryToken", secondary)));
        }
        return JerseySupport.builder().register(ObservedResource.class).register(builder.build()).build();
    }

    private static void assertIdentity(Invocation.Builder request, String user, String authorization) {
        try (Response response = request.get()) {
            assertThat(response.getStatus(), is(200));
            assertThat(response.readEntity(String.class), is("user=" + user + ";authorization=" + authorization));
        }
    }

    private static void assertUnauthorized(Invocation.Builder request) {
        try (Response response = request.get()) {
            assertThat(response.getStatus(), is(401));
        }
    }

    @Path("/observe")
    public static class ObservedResource {
        @Context
        private SecurityContext context;

        @Context
        private HttpHeaders headers;

        @GET
        @Authenticated
        @Produces(MediaType.TEXT_PLAIN)
        public String observe() {
            String user = context.user().map(Subject::principal).map(Principal::getName).orElse("anonymous");
            String authorization = Optional.ofNullable(headers.getRequestHeader("Authorization"))
                    .map(values -> String.join("||", values))
                    .orElse("<missing>");
            return "user=" + user + ";authorization=" + authorization;
        }
    }

    private static class TestAuthProvider implements AuthenticationProvider {
        @Override
        public CompletionStage<AuthenticationResponse> authenticate(ProviderRequest request) {
            AuthenticationResponse response;
            try {
                response = TOKEN_HANDLER.extractToken(request.env().headers())
                        .filter(token -> !token.isEmpty())
                        .map(Principal::create)
                        .map(AuthenticationResponse::success)
                        .orElseGet(() -> AuthenticationResponse.failed("Missing token"));
            } catch (SecurityException e) {
                response = AuthenticationResponse.failed("Invalid token", e);
            }
            return CompletableFuture.completedFuture(response);
        }
    }
}
