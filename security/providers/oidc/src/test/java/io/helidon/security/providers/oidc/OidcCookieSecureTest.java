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

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.http.HeaderNames;
import io.helidon.http.HttpMediaTypes;
import io.helidon.security.Security;
import io.helidon.security.jwt.Jwt;
import io.helidon.security.jwt.SignedJwt;
import io.helidon.security.jwt.jwk.Jwk;
import io.helidon.security.jwt.jwk.JwkKeys;
import io.helidon.security.providers.oidc.common.OidcConfig;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.security.SecurityFeature;
import io.helidon.webserver.security.SecurityHttpFeature;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static io.helidon.security.providers.oidc.common.spi.TenantConfigFinder.DEFAULT_TENANT_ID;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.hasItem;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;

class OidcCookieSecureTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    @Test
    void defaultCookiePolicy() throws Exception {
        verify(Mode.DEFAULT);
    }

    @Test
    void explicitBuilderOptOut() throws Exception {
        verify(Mode.BUILDER_FALSE);
    }

    @Test
    void explicitBuilderOptIn() throws Exception {
        verify(Mode.BUILDER_TRUE);
    }

    @Test
    void explicitConfigurationOptOut() throws Exception {
        verify(Mode.CONFIG_FALSE);
    }

    @Test
    void explicitConfigurationOptIn() throws Exception {
        verify(Mode.CONFIG_TRUE);
    }

    @Test
    void httpsFrontendDefaultCookiePolicy() throws Exception {
        verify(Mode.HTTPS_FRONTEND);
    }

    @Test
    void forceHttpsRedirectDefaultCookiePolicy() throws Exception {
        verify(Mode.HTTPS_REDIRECT);
    }

    private static void verify(Mode mode) throws Exception {
        List<Observation> observations;
        try (Fixture fixture = new Fixture(mode)) {
            observations = fixture.observe();
        }
        List<Executable> checks = new ArrayList<>();
        for (Observation observation : observations) {
            List<String> attributes = Arrays.stream(observation.header().split(";"))
                    .skip(1)
                    .map(String::trim)
                    .map(value -> value.split("=", 2)[0].toLowerCase(Locale.ROOT))
                    .toList();
            checks.add(() -> assertThat(mode + ": " + observation.phase() + " " + observation.family(),
                                       attributes,
                                       mode.expectedSecure ? hasItem("secure") : not(hasItem("secure"))));
        }
        assertAll(mode.name(), checks);
    }

    private static String queryParameter(String location, String name) {
        for (String pair : URI.create(location).getRawQuery().split("&")) {
            String[] parts = pair.split("=", 2);
            if (URLDecoder.decode(parts[0], StandardCharsets.UTF_8).equals(name)) {
                return parts.length == 2 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
            }
        }
        throw new IllegalStateException("Missing redirect parameter " + name);
    }

    private static Observation observation(Reply reply, String family, String phase, String cookieName) {
        String cookie = reply.cookies().stream()
                .filter(value -> value.startsWith(cookieName + "="))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Missing " + phase + " cookie " + cookieName));
        return new Observation(family, phase, cookie);
    }

    private static String requestCookies(Reply reply) {
        return reply.cookies().stream().map(value -> value.split(";", 2)[0]).collect(Collectors.joining("; "));
    }

    private enum Mode {
        DEFAULT(true),
        BUILDER_FALSE(false),
        BUILDER_TRUE(true),
        CONFIG_FALSE(false),
        CONFIG_TRUE(true),
        HTTPS_FRONTEND(true),
        HTTPS_REDIRECT(true);

        private final boolean expectedSecure;

        Mode(boolean expectedSecure) {
            this.expectedSecure = expectedSecure;
        }
    }

    private record Observation(String family, String phase, String header) {
    }

    private record Reply(int status, String location, List<String> cookies) {
    }

    private static final class Fixture implements AutoCloseable {
        private final AtomicInteger tokenRequests = new AtomicInteger();
        private final AtomicReference<String> tokenForm = new AtomicReference<>();
        private final AtomicReference<String> idToken = new AtomicReference<>();
        private final List<AutoCloseable> resources = new ArrayList<>();
        private final WebServer tokenServer;
        private final WebServer applicationServer;
        private final OidcConfig config;

        private Fixture(Mode mode) throws Exception {
            try {
                tokenServer = WebServer.builder().routing(routing -> routing.post("/token", (request, response) -> {
                            tokenForm.set(request.content().as(String.class));
                            tokenRequests.incrementAndGet();
                            response.headers().contentType(HttpMediaTypes.JSON);
                            response.send("{\"access_token\":\"probe-access-token\","
                                                  + "\"refresh_token\":\"probe-refresh-token\","
                                                  + "\"id_token\":\"" + idToken.get() + "\"}");
                        }))
                        .host("127.0.0.1").port(0).build();
                resources.add(tokenServer::stop);
                tokenServer.start();
                String identity = "http://127.0.0.1:" + tokenServer.port();
                OidcConfig.Builder builder = OidcConfig.builder()
                        .clientId("probe-client")
                        .clientSecret("probe-secret")
                        .identityUri(URI.create(identity))
                        .authorizationEndpointUri(URI.create(identity + "/authorize"))
                        .tokenEndpointUri(URI.create(identity + "/token"))
                        .logoutEndpointUri(URI.create(identity + "/logout"))
                        .postLogoutUri(URI.create("/logged-out"))
                        .frontendUri("http://127.0.0.1")
                        .oidcMetadataWellKnown(false)
                        .signJwk(JwkKeys.builder().addKey(Jwk.NONE_JWK).build())
                        .cookieEncryptionPassword("probe-password".toCharArray())
                        .useCookie(true)
                        .useParam(true)
                        .logoutEnabled(true);
                switch (mode) {
                case DEFAULT -> {
                }
                case BUILDER_FALSE -> builder.cookieSecure(false);
                case BUILDER_TRUE -> builder.cookieSecure(true);
                case CONFIG_FALSE -> builder.config(Config.create(ConfigSources.create(Map.of("cookie-secure", "false"))));
                case CONFIG_TRUE -> builder.config(Config.create(ConfigSources.create(Map.of("cookie-secure", "true"))));
                case HTTPS_FRONTEND -> builder.frontendUri("https://frontend.example");
                case HTTPS_REDIRECT -> builder.forceHttpsRedirects(true);
                }
                config = builder.build();
                Security security = Security.builder().addProvider(OidcProvider.create(config)).build();
                applicationServer = WebServer.builder().routing(routing -> routing
                        .addFeature(SecurityHttpFeature.create(security))
                        .addFeature(OidcFeature.create(config))
                        .any(SecurityFeature.authenticate(), (request, response) -> response.send(request.path().toString())))
                        .host("127.0.0.1").port(0).build();
                resources.add(applicationServer::stop);
                applicationServer.start();
            } catch (Exception | Error failure) {
                try {
                    close();
                } catch (Exception cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        @Override
        public void close() throws Exception {
            Exception failure = null;
            for (int index = resources.size() - 1; index >= 0; index--) {
                try {
                    resources.remove(index).close();
                } catch (Exception cleanup) {
                    if (failure == null) {
                        failure = cleanup;
                    } else {
                        failure.addSuppressed(cleanup);
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
        }

        private List<Observation> observe() throws IOException {
            String tokenName = config.tokenCookieHandler().cookieName();
            String idName = config.idTokenCookieHandler().cookieName();
            String tenantName = config.tenantCookieHandler().cookieName();
            String stateName = config.stateCookieHandler().cookieName();
            String refreshName = config.refreshTokenCookieHandler().cookieName();
            Reply login = get("/protected", "");
            assertThat("Login challenge", login.status(), is(307));
            idToken.set(SignedJwt.sign(Jwt.builder().algorithm("none")
                                              .nonce(queryParameter(login.location(), "nonce")).build(), Jwk.NONE_JWK)
                                .tokenContent());
            Reply callback = get(config.redirectUri() + "?code=probe-code&state="
                                         + URLEncoder.encode(queryParameter(login.location(), "state"), StandardCharsets.UTF_8),
                                 requestCookies(login));
            assertThat("Callback", callback.status(), is(307));
            assertThat("Token exchange", tokenRequests.get(), is(1));
            assertThat(tokenForm.get(), containsString("code=probe-code"));
            Reply logout = get(config.logoutUri() + "?" + config.tenantParamName() + "="
                                       + URLEncoder.encode(DEFAULT_TENANT_ID, StandardCharsets.UTF_8),
                               requestCookies(callback));
            assertThat("Logout", logout.status(), is(307));
            return List.of(observation(login, "state", "create", stateName),
                           observation(callback, "access-token", "create", tokenName),
                           observation(callback, "id-token", "create", idName),
                           observation(callback, "tenant", "create", tenantName),
                           observation(callback, "refresh-token", "create", refreshName),
                           observation(callback, "state", "callback-remove", stateName),
                           observation(logout, "access-token", "logout-remove", tokenName),
                           observation(logout, "id-token", "logout-remove", idName),
                           observation(logout, "tenant", "logout-remove", tenantName),
                           observation(logout, "refresh-token", "logout-remove", refreshName));
        }

        private Reply get(String path, String cookies) throws IOException {
            HttpURLConnection connection = (HttpURLConnection)
                    new URL("http://127.0.0.1:" + applicationServer.port() + path).openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout((int) TIMEOUT.toMillis());
            connection.setReadTimeout((int) TIMEOUT.toMillis());
            if (!cookies.isEmpty()) {
                connection.setRequestProperty("Cookie", cookies);
            }
            try {
                int status = connection.getResponseCode();
                List<String> responseCookies = connection.getHeaderFields().entrySet().stream()
                        .filter(entry -> HeaderNames.SET_COOKIE.defaultCase().equalsIgnoreCase(entry.getKey()))
                        .flatMap(entry -> entry.getValue().stream())
                        .toList();
                return new Reply(status, connection.getHeaderField(HeaderNames.LOCATION.defaultCase()), responseCookies);
            } finally {
                connection.disconnect();
            }
        }
    }
}
