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

package io.helidon.microprofile.security;

import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;

import io.helidon.config.Config;
import io.helidon.jersey.webserver.JaxRsService;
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
import io.helidon.webserver.WebServer;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.security.SecurityFeature;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;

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
import org.glassfish.jersey.server.ResourceConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

@ServerTest
class QueryParamHeaderIsolationTest {
    private static final TokenHandler TOKEN_HANDLER = TokenHandler.builder()
            .tokenHeader("Authorization")
            .tokenPrefix("bearer ")
            .build();

    private static final Security SECURITY = Security.builder().authenticationProvider(new TestAuthProvider()).build();

    private final Client client;
    private final WebTarget baseTarget;

    QueryParamHeaderIsolationTest(WebServer server) {
        client = ClientBuilder.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build();
        baseTarget = client.target(UriBuilder.fromUri("http://127.0.0.1/").port(server.port()).build());
    }

    @SetUpServer
    static void server(WebServerConfig.Builder builder) {
        builder.host("127.0.0.1")
                .addFeature(SecurityFeature.builder().security(SECURITY).build());
    }

    @SetUpRoute
    static void routing(HttpRouting.Builder routing) {
        routing.register("/post", application(SECURITY, false, true))
                .register("/pre", application(SECURITY, true, true))
                .register("/post-no-query", application(SECURITY, false, false))
                .register("/pre-no-query", application(SECURITY, true, false));
    }

    static Stream<Arguments> queryTokensRespectRequestHeaders() {
        return Stream.of("post", "pre").flatMap(mode -> {
            return Stream.of(
                    Arguments.of(mode, Named.of("header only",
                            (Consumer<WebTarget>) target -> assertIdentity(target.request()
                                    .header("Authorization", "bearer header-user"), "header-user", "bearer header-user"))),
                    Arguments.of(mode, Named.of("query only stays private",
                            (Consumer<WebTarget>) target -> assertIdentity(target
                                    .queryParam("accessToken", "bearer query-user").request(), "query-user", "<missing>"))),
                    Arguments.of(mode, Named.of("header takes precedence",
                            (Consumer<WebTarget>) target -> assertIdentity(target
                                    .queryParam("accessToken", "bearer query-user").request()
                                    .header("Authorization", "bearer header-user"), "header-user", "bearer header-user"))),
                    Arguments.of(mode, Named.of("header matching is case insensitive",
                            (Consumer<WebTarget>) target -> assertIdentity(target
                                    .queryParam("accessToken", "bearer query-user").request()
                                    .header("authorization", "bearer header-user"), "header-user", "bearer header-user"))),
                    Arguments.of(mode, Named.of("ignored query is not parsed",
                            (Consumer<WebTarget>) target -> assertIdentity(target
                                    .queryParam("accessToken", "not-a-bearer-token").request()
                                    .header("Authorization", "bearer header-user"), "header-user", "bearer header-user"))),
                    Arguments.of(mode, Named.of("malformed header is not rescued",
                            (Consumer<WebTarget>) target -> assertUnauthorized(target
                                    .queryParam("accessToken", "bearer query-user").request()
                                    .header("Authorization", "not-a-bearer-token")))),
                    Arguments.of(mode, Named.of("empty token is not rescued",
                            (Consumer<WebTarget>) target -> assertUnauthorized(target
                                    .queryParam("accessToken", "bearer query-user").request()
                                    .header("Authorization", "bearer ")))),
                    Arguments.of(mode, Named.of("unmapped query without header fails",
                            (Consumer<WebTarget>) target -> assertUnauthorized(target
                                    .queryParam("unmapped", "bearer query-user").request()))),
                    Arguments.of(mode, Named.of("unmapped query does not change header",
                            (Consumer<WebTarget>) target -> assertIdentity(target
                                    .queryParam("unmapped", "bearer query-user").request()
                                    .header("Authorization", "bearer header-user"), "header-user", "bearer header-user"))),
                    Arguments.of(mode, Named.of("repeated query cannot override header",
                            (Consumer<WebTarget>) target -> assertIdentity(target
                                    .queryParam("accessToken", "bearer first-user", "bearer query-user").request()
                                    .header("Authorization", "bearer header-user"), "header-user", "bearer header-user"))),
                    Arguments.of(mode, Named.of("repeated query-only behavior is preserved",
                            (Consumer<WebTarget>) target -> assertIdentity(target
                                    .queryParam("accessToken", "bearer first-user", "bearer query-user").request(),
                                    "query-user", "<missing>"))),
                    Arguments.of(mode, Named.of("query-only mappings share case-insensitive headers",
                            (Consumer<WebTarget>) target -> assertIdentity(target
                                    .queryParam("accessToken", "bearer first-user")
                                    .queryParam("secondaryToken", "bearer second-user").request(), "second-user", "<missing>"))),
                    Arguments.of(mode, Named.of("incoming header wins over all mappings",
                            (Consumer<WebTarget>) target -> assertIdentity(target
                                    .queryParam("accessToken", "bearer first-user")
                                    .queryParam("secondaryToken", "bearer second-user").request()
                                    .header("AUTHORIZATION", "bearer header-user"), "header-user", "bearer header-user"))));
        });
    }

    static Stream<Arguments> queryTokensAreIgnoredWithoutMappings() {
        return Stream.of("post-no-query", "pre-no-query").flatMap(mode -> {
            return Stream.of(
                    Arguments.of(mode, Named.of("header only",
                            (Consumer<WebTarget>) target -> assertIdentity(target.request()
                                    .header("Authorization", "bearer header-user"), "header-user", "bearer header-user"))),
                    Arguments.of(mode, Named.of("query token is ignored",
                            (Consumer<WebTarget>) target -> assertUnauthorized(target
                                    .queryParam("accessToken", "bearer query-user").request()))),
                    Arguments.of(mode, Named.of("query cannot change header",
                            (Consumer<WebTarget>) target -> assertIdentity(target
                                    .queryParam("accessToken", "bearer query-user").request()
                                    .header("Authorization", "bearer header-user"), "header-user", "bearer header-user"))),
                    Arguments.of(mode, Named.of("query cannot rescue invalid header",
                            (Consumer<WebTarget>) target -> assertUnauthorized(target
                                    .queryParam("accessToken", "bearer query-user").request()
                                    .header("Authorization", "not-a-bearer-token")))));
        });
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource({"queryTokensRespectRequestHeaders", "queryTokensAreIgnoredWithoutMappings"})
    void queryTokensAreIsolated(String mode, Consumer<WebTarget> scenario) {
        scenario.accept(baseTarget.path(mode).path("observe"));
    }

    @AfterEach
    void closeClient() {
        client.close();
    }

    private static JaxRsService application(Security security, boolean prematching, boolean queryMappings) {
        JerseySecurityFeature.Builder builder = JerseySecurityFeature.builder(security)
                .authorizeAnnotatedOnly(true)
                .usePrematchingAuthentication(prematching);
        if (queryMappings) {
            TokenHandler secondary = TokenHandler.builder().tokenHeader("authorization").tokenPrefix("bearer ").build();
            builder.addQueryParamHandler(QueryParamHandler.create(QueryParamMapping.create("accessToken", TOKEN_HANDLER)))
                    .addQueryParamHandler(QueryParamHandler.create(QueryParamMapping.create("secondaryToken", secondary)));
        }
        return JaxRsService.create(Config.empty(),
                                   new ResourceConfig().register(ObservedResource.class).register(builder.build()));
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
        public AuthenticationResponse authenticate(ProviderRequest request) {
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
            return response;
        }
    }
}
