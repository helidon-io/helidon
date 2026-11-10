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
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import io.helidon.common.http.Http;
import io.helidon.common.http.MediaType;
import io.helidon.security.Security;
import io.helidon.security.integration.webserver.WebSecurity;
import io.helidon.security.jwt.jwk.JwkKeys;
import io.helidon.security.providers.oidc.common.OidcConfig;
import io.helidon.webserver.Routing;
import io.helidon.webserver.WebServer;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.startsWith;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;

class OidcRedirectTest {
    private static final String TOKEN = "test-access-token";

    @Test
    void originalUriHeadersCannotChangeAuthenticatedReturnUri() throws Exception {
        for (boolean supportFirst : Arrays.asList(false, true)) {
            for (boolean queryToken : Arrays.asList(false, true)) {
                try (Fixture fixture = new Fixture(supportFirst, queryToken)) {
                    for (String header : Arrays.asList(Security.HEADER_ORIG_URI, "x_orig_uri_header", "X_Orig_Uri_Header")) {
                        for (String path : Arrays.asList("/protected%20resource?value=a%26b%3Dc&next=%2Fhome",
                                                         "/protected", "/protected?")) {
                            String scenario = "support first: " + supportFirst + ", query token: " + queryToken
                                    + ", header: " + header + ", path: " + path;
                            Reply login = fixture.get(path, header, "/attacker-chosen?from=client", scenario + ", phase: login");
                            assertThat(scenario, login.status, is(307));
                            assertThat(scenario, login.cookie, containsString("_STATE_NONCE="));

                            int before = fixture.tokenRequests.get();
                            Reply callback = fixture.callback(queryParam(login.location, "state"), login.cookie, scenario);
                            String prefix = path + (path.contains("?") ? "&" : "?");
                            assertAll(() -> assertThat(scenario, callback.status, is(307)),
                                      () -> assertThat(scenario, fixture.tokenRequests.get(), is(before + 1)),
                                      () -> assertThat(scenario, fixture.tokenForm.get(), containsString("code=test-code")));
                            if (queryToken) {
                                assertThat(scenario, callback.location, startsWith(prefix + "accessToken=h."));
                                assertThat(scenario, callback.location, not(containsString(TOKEN)));
                                assertThat(scenario, callback.location, containsString("h_ra=1"));
                            } else {
                                assertThat(scenario, callback.location, is(prefix + "h_ra=1"));
                                assertThat(scenario, callback.cookie, containsString(fixture.config.cookieName() + "="));
                            }
                        }
                    }
                }
            }
        }
    }

    private static String queryParam(String location, String name) throws Exception {
        for (String pair : URI.create(location).getRawQuery().split("&")) {
            String[] parts = pair.split("=", 2);
            if (URLDecoder.decode(parts[0], StandardCharsets.UTF_8.name()).equals(name)) {
                return parts.length == 2 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8.name()) : "";
            }
        }
        throw new IllegalStateException("Missing redirect parameter " + name);
    }

    private static final class Fixture implements AutoCloseable {
        private final AtomicInteger tokenRequests = new AtomicInteger();
        private final AtomicReference<String> tokenForm = new AtomicReference<>();
        private final List<AutoCloseable> resources = new ArrayList<>();
        private final WebServer tokenServer;
        private final WebServer applicationServer;
        private final OidcConfig config;

        private Fixture(boolean supportFirst, boolean queryToken) throws Exception {
            try {
                tokenServer = WebServer.builder(Routing.builder().post("/token", (request, response) ->
                                request.content().as(String.class).thenAccept(form -> {
                                    tokenForm.set(form);
                                    tokenRequests.incrementAndGet();
                                    response.headers().contentType(MediaType.APPLICATION_JSON);
                                    response.send("{\"access_token\":\"" + TOKEN + "\"}");
                                })))
                        .port(0).bindAddress(InetAddress.getByName("127.0.0.1")).build();
                resources.add(() -> tokenServer.shutdown().toCompletableFuture().get(10, TimeUnit.SECONDS));
                tokenServer.start().toCompletableFuture().get(10, TimeUnit.SECONDS);
                String identityUri = "http://127.0.0.1:" + tokenServer.port();
                config = OidcConfig.builder()
                        .clientId("test-client")
                        .clientSecret("test-secret")
                        .identityUri(URI.create(identityUri))
                        .authorizationEndpointUri(URI.create(identityUri + "/authorize"))
                        .tokenEndpointUri(URI.create(identityUri + "/token"))
                        .frontendUri("http://127.0.0.1")
                        .oidcMetadataWellKnown(false)
                        .cookieEncryptionPassword("test-password".toCharArray())
                        .signJwk(JwkKeys.builder().build())
                        .useParam(queryToken)
                        .useCookie(!queryToken)
                        .build();
                resources.add(config.generalClient()::close);
                resources.add(config.appClient()::close);
                Security security = Security.builder().addProvider(OidcProvider.create(config)).build();
                Routing.Builder routing = Routing.builder();
                if (supportFirst) {
                    routing.register(OidcSupport.create(config)).register(WebSecurity.create(security));
                } else {
                    routing.register(WebSecurity.create(security)).register(OidcSupport.create(config));
                }
                routing.any(WebSecurity.authenticate(), (request, response) -> response.send(request.path().toString()));
                applicationServer = WebServer.builder(routing).port(0).bindAddress(InetAddress.getByName("127.0.0.1")).build();
                resources.add(() -> applicationServer.shutdown().toCompletableFuture().get(10, TimeUnit.SECONDS));
                applicationServer.start().toCompletableFuture().get(10, TimeUnit.SECONDS);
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
            for (int i = resources.size() - 1; i >= 0; i--) {
                try {
                    resources.remove(i).close();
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

        private Reply callback(String state, String cookie, String scenario) throws IOException {
            return get(config.redirectUri() + "?code=test-code&state="
                               + URLEncoder.encode(state, StandardCharsets.UTF_8.name()), "Cookie", cookie,
                       scenario + ", phase: callback");
        }

        private Reply get(String path, String header, String value, String scenario) throws IOException {
            HttpURLConnection connection = (HttpURLConnection)
                    new URL("http://127.0.0.1:" + applicationServer.port() + path).openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout((int) TimeUnit.SECONDS.toMillis(10));
            // Allow time for authenticated state and token processing.
            connection.setReadTimeout((int) TimeUnit.SECONDS.toMillis(60));
            connection.setRequestProperty(header, value);
            try {
                int status = connection.getResponseCode();
                String cookie = connection.getHeaderFields().entrySet().stream()
                        .filter(entry -> Http.Header.SET_COOKIE.equalsIgnoreCase(entry.getKey()))
                        .flatMap(entry -> entry.getValue().stream())
                        .map(item -> item.split(";", 2)[0])
                        .collect(Collectors.joining("; "));
                return new Reply(status, connection.getHeaderField(Http.Header.LOCATION), cookie);
            } catch (IOException failure) {
                throw new IOException("OIDC request failed: " + scenario, failure);
            } finally {
                connection.disconnect();
            }
        }
    }

    private static final class Reply {
        private final int status;
        private final String location;
        private final String cookie;

        private Reply(int status, String location, String cookie) {
            this.status = status;
            this.location = location;
            this.cookie = cookie;
        }
    }
}
