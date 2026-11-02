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

package io.helidon.security.providers.oidc;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import io.helidon.common.configurable.AllowList;
import io.helidon.common.http.FormParams;
import io.helidon.common.http.MediaType;
import io.helidon.security.jwt.jwk.JwkKeys;
import io.helidon.security.providers.oidc.common.OidcConfig;
import io.helidon.webserver.WebServer;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.MatcherAssert.assertThat;

class OidcFrontendRoutesTest {
    @Test
    void callbackRejectsUnconfiguredOriginBeforeTokenExchange() throws Exception {
        callback(builder -> { }, "attacker.example", false, null);
    }

    @Test
    void callbackUsesAllowedOrigin() throws Exception {
        callback(builder -> builder.frontendUriAllowList(AllowList.builder().addAllowed("http://frontend.example").build()),
                 "frontend.example:80", true, "http://frontend.example/oidc/redirect");
    }

    @Test
    void callbackUsesConfiguredFrontend() throws Exception {
        callback(builder -> builder.frontendUri("https://configured.example/application"),
                 "attacker.example", true, "https://configured.example/application/oidc/redirect");
    }

    @Test
    void callbackForceHttpsNormalizesDefaultPort() throws Exception {
        callback(builder -> builder.forceHttpsRedirects(true).frontendUriAllowList(
                AllowList.builder().addAllowed("https://frontend.example").build()),
                 "frontend.example:80", true, "https://frontend.example/oidc/redirect");
    }

    @Test
    void logoutRejectsUnconfiguredOriginAndClearsCookies() throws Exception {
        String response = logout(builder -> { }, "attacker.example");
        assertThat(response, containsString("401 Unauthorized"));
        assertThat(response.toLowerCase(), containsString("www-authenticate: bearer realm=\"route-realm\""));
        assertThat(response.toLowerCase(), not(containsString("location:")));
        assertThat(response, containsString("JSESSIONID=;"));
        assertThat(response, containsString("JSESSIONID_2=;"));
    }

    @Test
    void logoutUsesConfiguredOriginAndPreservesEncodedPath() throws Exception {
        String response = logout(builder -> builder.frontendUri("https://configured.example/application")
                .postLogoutUri(URI.create("/logged%2Fout")), "attacker.example");
        assertThat(response, containsString("307 Temporary Redirect"));
        assertThat(response, containsString("post_logout_redirect_uri=https://configured.example/logged%2Fout"));
    }

    @Test
    void absoluteLogoutBypassesDynamicOriginPolicy() throws Exception {
        String response = logout(builder -> builder.postLogoutUri(URI.create("https://configured.example/logged-out")),
                                 "attacker.example");
        assertThat(response, containsString("307 Temporary Redirect"));
        assertThat(response, containsString("post_logout_redirect_uri=https://configured.example/logged-out"));
    }

    @Test
    void logoutNormalizesIpv6() throws Exception {
        String response = logout(builder -> builder.frontendUriAllowList(
                AllowList.builder().addAllowed("http://[::1]").build()), "[0:0:0:0:0:0:0:1]:80");
        assertThat(response, containsString("307 Temporary Redirect"));
        assertThat(response, containsString("post_logout_redirect_uri=http://[::1]/logged-out"));
    }

    private static void callback(Consumer<OidcConfig.Builder> configuration,
                                 String host,
                                 boolean allowed,
                                 String expectedRedirect) throws Exception {
        AtomicInteger requests = new AtomicInteger();
        AtomicReference<String> redirectUri = new AtomicReference<>();
        WebServer tokenServer = WebServer.builder().routing(routing -> routing.post("/token", (req, res) -> {
            requests.incrementAndGet();
            req.content().as(FormParams.class).thenAccept(form -> {
                redirectUri.set(form.first("redirect_uri").orElseThrow());
                res.headers().contentType(MediaType.APPLICATION_JSON);
                res.send("{\"access_token\":\"access-token\"}");
            });
        })).build().start().await(Duration.ofSeconds(10));
        try {
            OidcConfig.Builder builder = configuration(tokenServer.port());
            configuration.accept(builder);
            OidcConfig config = builder.build();
            WebServer callbackServer = WebServer.builder().routing(routing -> routing.register(OidcSupport.create(config)))
                    .build().start().await(Duration.ofSeconds(10));
            try {
                String state = OidcState.createLoginState("/protected", config, "state-nonce");
                String cookie = OidcState.loginStateNonceCookieName(config.tokenCookieHandler().cookieName()) + "=state-nonce";
                String response = request(callbackServer.port(), config.redirectUri() + "?code=code&state="
                        + URLEncoder.encode(state, StandardCharsets.UTF_8), host, cookie);
                if (allowed) {
                    assertThat(response, containsString("307 Temporary Redirect"));
                    assertThat(requests.get(), is(1));
                    assertThat(redirectUri.get(), is(expectedRedirect));
                } else {
                    assertThat(response, containsString("401 Unauthorized"));
                    assertThat(response.toLowerCase(), containsString("www-authenticate: bearer realm=\"route-realm\""));
                    assertThat(response.toLowerCase(), not(containsString("location:")));
                    assertThat(requests.get(), is(0));
                }
            } finally {
                callbackServer.shutdown().await(Duration.ofSeconds(10));
            }
        } finally {
            tokenServer.shutdown().await(Duration.ofSeconds(10));
        }
    }

    private static String logout(Consumer<OidcConfig.Builder> configuration, String host) throws Exception {
        OidcConfig.Builder builder = configuration(7774).logoutEnabled(true).postLogoutUri(URI.create("/logged-out"));
        configuration.accept(builder);
        OidcConfig config = builder.build();
        WebServer server = WebServer.builder().routing(routing -> routing.register(OidcSupport.create(config)))
                .build().start().await(Duration.ofSeconds(10));
        try {
            String setCookie = config.idTokenCookieHandler().createCookie("id-token").await().build().toString();
            return request(server.port(), config.logoutUri(), host, setCookie.substring(0, setCookie.indexOf(';')));
        } finally {
            server.shutdown().await(Duration.ofSeconds(10));
        }
    }

    private static OidcConfig.Builder configuration(int tokenPort) {
        return OidcConfig.builder().clientId("test").clientSecret("secret").realm("route-realm")
                .identityUri(URI.create("http://localhost:" + tokenPort))
                .tokenEndpointUri(URI.create("http://localhost:" + tokenPort + "/token"))
                .logoutEndpointUri(URI.create("http://identity.example/logout"))
                .authorizationEndpointUri(URI.create("http://identity.example/authorize"))
                .oidcMetadataWellKnown(false).signJwk(JwkKeys.builder().build())
                .cookieEncryptionPassword("test-password".toCharArray());
    }

    private static String request(int port, String path, String host, String cookie) throws Exception {
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10000);
            String request = "GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\nCookie: " + cookie
                    + "\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                                                                                 StandardCharsets.UTF_8))) {
                return reader.lines().collect(Collectors.joining("\n"));
            }
        }
    }
}
