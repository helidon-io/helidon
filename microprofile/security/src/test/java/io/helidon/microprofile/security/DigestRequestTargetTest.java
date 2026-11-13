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

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import io.helidon.common.configurable.AllowList;
import io.helidon.common.testing.http.junit5.SocketHttpClient;
import io.helidon.config.Config;
import io.helidon.http.RequestedUriDiscoveryContext;
import io.helidon.jersey.webserver.JaxRsService;
import io.helidon.security.Security;
import io.helidon.security.SecurityContext;
import io.helidon.security.annotations.Authenticated;
import io.helidon.security.providers.httpauth.HttpDigest;
import io.helidon.security.providers.httpauth.HttpDigestAuthProvider;
import io.helidon.security.providers.httpauth.SecureUserStore;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.security.SecurityFeature;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.Context;
import org.glassfish.jersey.server.ResourceConfig;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.startsWith;
import static org.hamcrest.MatcherAssert.assertThat;

@ServerTest
@SuppressWarnings("removal")
class DigestRequestTargetTest {
    private static final String USERNAME = "jack";
    private static final String PASSWORD = "test-password";
    private static final Security SECURITY = security();

    private final SocketHttpClient client;

    DigestRequestTargetTest(SocketHttpClient client) {
        this.client = client;
    }

    @SetUpServer
    static void server(WebServerConfig.Builder server) {
        server.host("localhost")
                .requestedUriDiscoveryContext(RequestedUriDiscoveryContext.builder()
                                                      .enabled(true)
                                                      .addDiscoveryType(
                                                              RequestedUriDiscoveryContext.RequestedUriDiscoveryType.X_FORWARDED)
                                                      .trustedProxies(AllowList.builder().allowAll(true).build())
                                                      .build())
                .addFeature(SecurityFeature.builder().security(SECURITY).build());
    }

    @SetUpRoute
    static void routing(HttpRouting.Builder routing) {
        ResourceConfig config = new ResourceConfig().register(DigestResource.class).register(RewriteFilter.class)
                .register(JerseySecurityFeature.builder(SECURITY).authorizeAnnotatedOnly(true)
                                  .usePrematchingAuthentication(false).build());
        routing.register(JaxRsService.create(Config.empty(), config));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/original", "/original?", "/original/?x=1", "/original%2Fencoded?q=%2F", "/original+child"})
    void jerseyRewritesPreserveOriginalTarget(String target) {
        String challenge = send(client, target, "example.org", "", List.of());
        String authorization = authorization(challenge, target);
        assertThat(send(client, target, "example.org", authorization, List.of()), startsWith("HTTP/1.1 200 "));
        assertThat(send(client, "/other", "example.org", authorization, List.of()), startsWith("HTTP/1.1 401 "));
        assertThat(send(client, target, "example.org", authorization(challenge, "/digest?changed=true"), List.of()),
                   startsWith("HTTP/1.1 401 "));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/original", "/original?", "/original/?x=1", "/original%2Fencoded?q=%2F", "/original+child"})
    void jerseyRewritesPreserveTrustedOriginAndPrefix(String target) {
        for (String prefix : List.of("/external", "/external;account=one", "/external/", "/external+mount")) {
            List<String> headers = List.of("X-Forwarded-For: client, proxy", "X-Forwarded-Prefix: " + prefix,
                                           "X-Forwarded-Host: frontend.example:", "X-Forwarded-Port: 443");
            String challenge = send(client, target, "backend.example", "", headers);
            String authorization = authorization(challenge, "http://frontend.example:443" + prefix + target);
            String accepted = send(client, target, "backend.example", authorization, headers);
            assertThat(accepted, startsWith("HTTP/1.1 200 "));
            assertThat(accepted, containsString("user: " + USERNAME));
            assertThat(send(client, "/other", "backend.example", authorization, headers), startsWith("HTTP/1.1 401 "));
            assertThat(send(client, target, "backend.example",
                            authorization(challenge, "https://frontend.example" + prefix + target), headers),
                       startsWith("HTTP/1.1 401 "));
        }
    }

    private static Security security() {
        SecureUserStore.User user = new SecureUserStore.User() {
            @Override
            public String login() {
                return USERNAME;
            }

            @Override
            public boolean isPasswordValid(char[] password) {
                return Arrays.equals(PASSWORD.toCharArray(), password);
            }

            @Override
            public Optional<String> digestHa1(String realm, HttpDigest.Algorithm algorithm) {
                return Optional.of(md5(USERNAME + ":" + realm + ":" + PASSWORD));
            }
        };
        return Security.builder().disableTracing()
                .addAuthenticationProvider(HttpDigestAuthProvider.builder().realm("test")
                                                   .digestServerSecret("test-server-secret".toCharArray())
                                                   .userStore(login -> USERNAME.equals(login)
                                                           ? Optional.of(user) : Optional.empty()))
                .build();
    }

    private static String send(SocketHttpClient client, String target, String host, String authorization, List<String> headers) {
        List<String> requestHeaders = new ArrayList<>(headers);
        if (!authorization.isEmpty()) {
            requestHeaders.add("Authorization: " + authorization);
        }
        client.request("GET", target, "HTTP/1.1", host, requestHeaders, null);
        return client.receive();
    }

    private static String authorization(String response, String uri) {
        assertThat(response, startsWith("HTTP/1.1 401 "));
        String challenge = response.lines()
                .filter(line -> line.regionMatches(true, 0, "WWW-Authenticate:", 0, "WWW-Authenticate:".length()))
                .findFirst().orElseThrow();
        String realm = directive(challenge, "realm");
        String nonce = directive(challenge, "nonce");
        String opaque = directive(challenge, "opaque");
        String digest = md5(md5(USERNAME + ":" + realm + ":" + PASSWORD) + ":" + nonce
                                    + ":00000001:client-nonce:auth:" + md5("GET:" + uri));
        return "Digest username=\"" + USERNAME + "\", realm=\"" + realm + "\", nonce=\"" + nonce
                + "\", uri=\"" + uri + "\", response=\"" + digest + "\", opaque=\"" + opaque
                + "\", qop=auth, nc=00000001, cnonce=\"client-nonce\"";
    }

    private static String directive(String challenge, String name) {
        String prefix = name + "=\"";
        int start = challenge.indexOf(prefix) + prefix.length();
        return challenge.substring(start, challenge.indexOf('"', start));
    }

    private static String md5(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 must be available", e);
        }
    }

    @Path("/digest")
    public static class DigestResource {
        @GET
        @Authenticated
        public String get(@Context SecurityContext context) {
            return "user: " + context.userName();
        }
    }

    @PreMatching
    public static class RewriteFilter implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            request.setRequestUri(URI.create("http://rewritten.example/digest?changed=true"));
        }
    }
}
