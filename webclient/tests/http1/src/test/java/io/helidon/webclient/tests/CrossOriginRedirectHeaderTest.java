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

package io.helidon.webclient.tests;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.common.configurable.Resource;
import io.helidon.common.pki.Keys;
import io.helidon.common.tls.Tls;
import io.helidon.http.HeaderName;
import io.helidon.http.HeaderNames;
import io.helidon.http.Status;
import io.helidon.webclient.api.HttpClientResponse;
import io.helidon.webclient.api.WebClient;
import io.helidon.webclient.api.WebClientServiceRequest;
import io.helidon.webclient.api.WebClientServiceResponse;
import io.helidon.webclient.http1.Http1Client;
import io.helidon.webclient.http1.Http1ClientResponse;
import io.helidon.webclient.spi.WebClientService;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.ServerRequest;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CrossOriginRedirectHeaderTest {
    private static final HeaderName API_KEY_HEADER = HeaderNames.create("X-Api-Key");
    private static final String AUTHORIZATION = "Bearer secret-token";
    private static final String API_KEY = "key-0xDEADBEEF";
    private static final String BLOCKED_REDIRECT_MESSAGE = "Cross-origin redirect is disabled.";

    private static final AtomicReference<CapturedHeaders> SAME_ORIGIN_CAPTURE = new AtomicReference<>();
    private static final AtomicReference<CapturedHeaders> CROSS_ORIGIN_CAPTURE = new AtomicReference<>();

    private static WebServer trustedServer;
    private static WebServer redirectTargetServer;

    @BeforeAll
    static void beforeAll() {
        redirectTargetServer = WebServer.builder()
                .host("127.0.0.1")
                .port(0)
                .routing(rules -> rules.get("/capture", (req, res) -> {
                    CROSS_ORIGIN_CAPTURE.set(capturedHeaders(req));
                    res.send("captured");
                }).get("/redirect/back-to-trusted", (req, res) -> {
                    CROSS_ORIGIN_CAPTURE.set(capturedHeaders(req));
                    res.status(Status.FOUND_302)
                            .header(HeaderNames.LOCATION,
                                    "http://127.0.0.1:" + trustedServer.port() + "/capture")
                            .send();
                }))
                .build()
                .start();

        trustedServer = WebServer.builder()
                .host("127.0.0.1")
                .port(0)
                .routing(rules -> rules.get("/redirect/cross-origin", (req, res) -> {
                            res.status(Status.FOUND_302)
                                    .header(HeaderNames.LOCATION,
                                            "http://localhost:" + redirectTargetServer.port() + "/capture")
                                    .send();
                        })
                        .get("/redirect/same-origin", (req, res) -> {
                            res.status(Status.FOUND_302)
                                    .header(HeaderNames.LOCATION, "/capture")
                                    .send();
                        })
                        .get("/redirect/same-then-cross", (_, res) -> {
                            res.status(Status.FOUND_302)
                                    .header(HeaderNames.LOCATION, "/redirect/cross-origin")
                                    .send();
                        })
                        .get("/redirect/unsupported", (_, res) -> {
                            res.status(Status.FOUND_302)
                                    .header(HeaderNames.LOCATION, "file:///etc/passwd")
                                    .send();
                        })
                        .put("/redirect/cross-origin-round-trip", (req, res) -> {
                            res.status(Status.FOUND_302)
                                    .header(HeaderNames.LOCATION,
                                            "http://localhost:" + redirectTargetServer.port() + "/redirect/back-to-trusted")
                                    .send();
                        })
                        .get("/capture", (req, res) -> {
                            SAME_ORIGIN_CAPTURE.set(capturedHeaders(req));
                            res.send("captured");
                        }))
                .build()
                .start();
    }

    @AfterAll
    static void afterAll() {
        if (trustedServer != null) {
            trustedServer.stop();
        }
        if (redirectTargetServer != null) {
            redirectTargetServer.stop();
        }
    }

    @BeforeEach
    void resetCapturedHeaders() {
        SAME_ORIGIN_CAPTURE.set(null);
        CROSS_ORIGIN_CAPTURE.set(null);
    }

    @Test
    void rejectsCrossOriginRedirectByDefault() {
        Http1Client client = defaultClient();
        try {
            IllegalStateException exception = assertThrows(IllegalStateException.class,
                                                           () -> client.get("/redirect/cross-origin").request());
            assertThat(exception.getMessage(), is(BLOCKED_REDIRECT_MESSAGE));
            assertThat(CROSS_ORIGIN_CAPTURE.get(), is(nullValue()));
        } finally {
            client.closeResource();
        }
    }

    @Test
    void returnsCrossOriginRedirectWhenFollowingIsDisabled() {
        Http1Client client = defaultClient();
        try {
            try (Http1ClientResponse response = client.get("/redirect/cross-origin")
                    .followRedirects(false)
                    .request()) {
                assertThat(response.status(), is(Status.FOUND_302));
            }
            assertThat(CROSS_ORIGIN_CAPTURE.get(), is(nullValue()));
        } finally {
            client.closeResource();
        }
    }

    @Test
    void genericClientRejectsCrossOriginRedirectByDefault() {
        WebClient client = WebClient.builder()
                .servicesDiscoverServices(false)
                .baseUri("http://127.0.0.1:" + trustedServer.port())
                .build();
        try {
            IllegalStateException exception = assertThrows(IllegalStateException.class,
                                                           () -> client.get("/redirect/cross-origin").request());
            assertThat(exception.getMessage(), is(BLOCKED_REDIRECT_MESSAGE));
            assertThat(CROSS_ORIGIN_CAPTURE.get(), is(nullValue()));
        } finally {
            client.closeResource();
        }
    }

    @Test
    void genericClientFollowsCrossOriginRedirectWhenEnabled() {
        WebClient client = WebClient.builder()
                .servicesDiscoverServices(false)
                .baseUri("http://127.0.0.1:" + trustedServer.port())
                .followCrossOriginRedirects(true)
                .build();
        try {
            try (HttpClientResponse response = client.get("/redirect/cross-origin").request()) {
                assertThat(response.status(), is(Status.OK_200));
            }
            assertThat(CROSS_ORIGIN_CAPTURE.get(), is(notNullValue()));
        } finally {
            client.closeResource();
        }
    }

    @Test
    void followsSameOriginRedirectByDefault() {
        Http1Client client = defaultClient();
        try {
            try (Http1ClientResponse response = client.get("/redirect/same-origin").request()) {
                assertThat(response.status(), is(Status.OK_200));
            }
            assertThat(SAME_ORIGIN_CAPTURE.get(), is(notNullValue()));
        } finally {
            client.closeResource();
        }
    }

    @Test
    void rejectsCrossOriginRedirectAfterSameOriginHop() {
        Http1Client client = defaultClient();
        try {
            IllegalStateException exception = assertThrows(IllegalStateException.class,
                                                           () -> client.get("/redirect/same-then-cross").request());
            assertThat(exception.getMessage(), is(BLOCKED_REDIRECT_MESSAGE));
            assertThat(CROSS_ORIGIN_CAPTURE.get(), is(nullValue()));
        } finally {
            client.closeResource();
        }
    }

    @Test
    void rejectsCrossOriginOutputStreamRedirectByDefault() {
        Http1Client client = defaultClient();
        try {
            IllegalStateException exception = assertThrows(IllegalStateException.class,
                                                           () -> client.put("/redirect/cross-origin-round-trip")
                                                                   .outputStream(OutputStream::close));
            assertThat(exception.getMessage(), is(BLOCKED_REDIRECT_MESSAGE));
            assertThat(CROSS_ORIGIN_CAPTURE.get(), is(nullValue()));
        } finally {
            client.closeResource();
        }
    }

    @Test
    void rejectsHttpsDowngradeByDefault() {
        WebServer server = secureRedirector();
        Http1Client client = secureClient(server, false);
        try {
            IllegalStateException exception = assertThrows(IllegalStateException.class,
                                                           () -> client.get("/redirect/plain").request());
            assertThat(exception.getMessage(), is(BLOCKED_REDIRECT_MESSAGE));
            assertThat(CROSS_ORIGIN_CAPTURE.get(), is(nullValue()));
        } finally {
            client.closeResource();
            server.stop();
        }
    }

    @Test
    void rejectsHttpsDowngradeWhenHostAndPortMatch() {
        WebServer server = secureRedirector();
        Http1Client client = secureClient(server, false);
        try {
            IllegalStateException exception = assertThrows(IllegalStateException.class,
                                                           () -> client.get("/redirect/same-port-plain").request());
            assertThat(exception.getMessage(), is(BLOCKED_REDIRECT_MESSAGE));
        } finally {
            client.closeResource();
            server.stop();
        }
    }

    @Test
    void followsHttpsDowngradeWhenExplicitlyEnabled() {
        WebServer server = secureRedirector();
        Http1Client client = secureClient(server, true);
        try {
            try (Http1ClientResponse response = client.get("/redirect/plain").request()) {
                assertThat(response.status(), is(Status.OK_200));
            }
            assertThat(CROSS_ORIGIN_CAPTURE.get(), is(notNullValue()));
        } finally {
            client.closeResource();
            server.stop();
        }
    }

    @Test
    void followsSchemeRelativeSameOriginHttpsRedirect() {
        WebServer server = secureRedirector();
        Http1Client client = secureClient(server, false);
        try {
            try (Http1ClientResponse response = client.get("/redirect/scheme-relative").request()) {
                assertThat(response.status(), is(Status.OK_200));
                assertThat(response.entity().as(String.class), is("secure"));
            }
        } finally {
            client.closeResource();
            server.stop();
        }
    }

    @Test
    void rejectsUnsupportedSchemeEvenWhenCrossOriginRedirectsAreEnabled() {
        Http1Client client = newClient();
        try {
            IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                                                              () -> client.get("/redirect/unsupported").request());
            assertThat(exception.getMessage(), startsWith("Not supported scheme file"));
        } finally {
            client.closeResource();
        }
    }

    @Test
    void stripsAuthorizationOnCrossOriginRedirect() {
        try (Http1ClientResponse response = newClient().get("/redirect/cross-origin").request()) {
            assertThat(response.status(), is(Status.OK_200));
        }

        CapturedHeaders captured = CROSS_ORIGIN_CAPTURE.get();
        assertThat(captured, is(notNullValue()));
        assertThat(captured.authorization(), is(nullValue()));
        assertThat(captured.apiKey(), is(API_KEY));
    }

    @Test
    void stripsConfiguredHeadersOnCrossOriginRedirect() {
        try (Http1ClientResponse response = newClient(true, true).get("/redirect/cross-origin").request()) {
            assertThat(response.status(), is(Status.OK_200));
        }

        CapturedHeaders captured = CROSS_ORIGIN_CAPTURE.get();
        assertThat(captured, is(notNullValue()));
        assertThat(captured.authorization(), is(nullValue()));
        assertThat(captured.apiKey(), is(nullValue()));
    }

    @Test
    void preservesConfiguredHeadersOnSameOriginRedirect() {
        try (Http1ClientResponse response = newClient(true, true).get("/redirect/same-origin").request()) {
            assertThat(response.status(), is(Status.OK_200));
        }

        CapturedHeaders captured = SAME_ORIGIN_CAPTURE.get();
        assertThat(captured, is(notNullValue()));
        assertThat(captured.authorization(), is(AUTHORIZATION));
        assertThat(captured.apiKey(), is(API_KEY));
    }

    @Test
    void preservesHeadersWhenRedirectFilteringDisabled() {
        try (Http1ClientResponse response = newClient(true, false).get("/redirect/cross-origin").request()) {
            assertThat(response.status(), is(Status.OK_200));
        }

        CapturedHeaders captured = CROSS_ORIGIN_CAPTURE.get();
        assertThat(captured, is(notNullValue()));
        assertThat(captured.authorization(), is(AUTHORIZATION));
        assertThat(captured.apiKey(), is(API_KEY));
    }

    @Test
    void stripsConfiguredHeadersAcrossCrossOriginRoundTripRedirects() {
        try (Http1ClientResponse response = newClient(true, true).put("/redirect/cross-origin-round-trip")
                .outputStream(it -> {
                    it.write(API_KEY.getBytes(StandardCharsets.UTF_8));
                    it.close();
                })) {
            assertThat(response.status(), is(Status.OK_200));
        }

        CapturedHeaders captured = SAME_ORIGIN_CAPTURE.get();
        assertThat(captured, is(notNullValue()));
        assertThat(captured.authorization(), is(nullValue()));
        assertThat(captured.apiKey(), is(nullValue()));
    }

    private static Http1Client newClient() {
        return newClient(false, true);
    }

    private static Http1Client newClient(boolean stripApiKeyOnRedirect, boolean filterRedirectHeaders) {
        var builder = Http1Client.builder()
                .servicesDiscoverServices(false)
                .baseUri("http://127.0.0.1:" + trustedServer.port())
                .followCrossOriginRedirects(true)
                .addHeader(API_KEY_HEADER, API_KEY)
                .addService(new AuthorizationService())
                .filterRedirectHeaders(filterRedirectHeaders);
        if (stripApiKeyOnRedirect) {
            builder.addRedirectSensitiveHeader(API_KEY_HEADER);
        }
        return builder.build();
    }

    private static Http1Client defaultClient() {
        return Http1Client.builder()
                .servicesDiscoverServices(false)
                .baseUri("http://127.0.0.1:" + trustedServer.port())
                .build();
    }

    private static Http1Client secureClient(WebServer server, boolean followCrossOriginRedirects) {
        var builder = Http1Client.builder()
                .servicesDiscoverServices(false)
                .baseUri("https://localhost:" + server.port())
                .tls(Tls.builder().trustAll(true).build());
        if (followCrossOriginRedirects) {
            builder.followCrossOriginRedirects(true);
        }
        return builder.build();
    }

    private static WebServer secureRedirector() {
        Keys keys = Keys.builder()
                .keystore(store -> store.passphrase("password").keystore(Resource.create("server.p12")))
                .build();
        Tls tls = Tls.builder()
                .privateKey(keys)
                .privateKeyCertChain(keys)
                .build();
        AtomicReference<WebServer> server = new AtomicReference<>();
        WebServer redirector = WebServer.builder()
                .host("localhost")
                .port(0)
                .tls(tls)
                .routing(rules -> rules.get("/redirect/plain", (_, res) -> res.status(Status.FOUND_302)
                                .header(HeaderNames.LOCATION,
                                        "http://localhost:" + redirectTargetServer.port() + "/capture")
                                .send())
                        .get("/redirect/same-port-plain", (_, res) -> res.status(Status.FOUND_302)
                                .header(HeaderNames.LOCATION, "http://localhost:" + server.get().port() + "/capture")
                                .send())
                        .get("/redirect/scheme-relative", (_, res) -> res.status(Status.FOUND_302)
                                .header(HeaderNames.LOCATION, "//localhost:" + server.get().port() + "/capture")
                                .send())
                        .get("/capture", (_, res) -> res.send("secure")))
                .build()
                .start();
        server.set(redirector);
        return redirector;
    }

    private record AuthorizationService() implements WebClientService {
        @Override
        public WebClientServiceResponse handle(Chain chain, WebClientServiceRequest request) {
            request.headers().set(HeaderNames.AUTHORIZATION, AUTHORIZATION);
            return chain.proceed(request);
        }
    }

    private static CapturedHeaders capturedHeaders(ServerRequest request) {
        return new CapturedHeaders(request.headers().first(HeaderNames.AUTHORIZATION).orElse(null),
                                   request.headers().first(API_KEY_HEADER).orElse(null));
    }

    private record CapturedHeaders(String authorization, String apiKey) {
    }
}
