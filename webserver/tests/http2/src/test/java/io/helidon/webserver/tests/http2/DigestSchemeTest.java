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

package io.helidon.webserver.tests.http2;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import io.helidon.common.configurable.Resource;
import io.helidon.common.pki.Keys;
import io.helidon.common.tls.Tls;
import io.helidon.http.HeaderNames;
import io.helidon.http.Status;
import io.helidon.security.Security;
import io.helidon.security.SecurityContext;
import io.helidon.security.providers.httpauth.HttpDigest;
import io.helidon.security.providers.httpauth.HttpDigestAuthProvider;
import io.helidon.security.providers.httpauth.SecureUserStore;
import io.helidon.webclient.api.ConnectionKey;
import io.helidon.webclient.api.DefaultDnsResolver;
import io.helidon.webclient.api.DnsAddressLookup;
import io.helidon.webclient.api.Proxy;
import io.helidon.webclient.api.TcpClientConnection;
import io.helidon.webclient.api.WebClient;
import io.helidon.webclient.http2.Http2Client;
import io.helidon.webclient.http2.Http2ClientRequest;
import io.helidon.webclient.http2.Http2ClientResponse;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.context.ContextFeature;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.security.SecurityFeature;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

@ServerTest
@Timeout(30)
@SuppressWarnings("removal")
class DigestSchemeTest {
    private static final String USERNAME = "jack";
    private static final String PASSWORD = "test-password";
    private final int tlsPort;
    private final Tls clientTls;

    DigestSchemeTest(WebServer server) {
        tlsPort = server.port("https");
        clientTls = Tls.builder()
                .trust(trust -> trust.keystore(store -> store.passphrase("password")
                        .trustStore(true).keystore(Resource.create("client.p12"))))
                .build();
    }

    @SetUpServer
    static void server(WebServerConfig.Builder server) {
        Keys keys = Keys.builder()
                .keystore(store -> store.passphrase("password").keystore(Resource.create("server.p12")))
                .build();
        server.host("localhost").featuresDiscoverServices(false)
                .addFeature(ContextFeature.create())
                .addFeature(SecurityFeature.builder().security(security()).build())
                .putSocket("https", socket -> socket.host("localhost")
                        .tls(Tls.builder().privateKey(keys).privateKeyCertChain(keys).build()));
    }

    @SetUpRoute("https")
    static void routing(HttpRouting.Builder routing) {
        routing.get("/digest", SecurityFeature.authenticate(), (req, res) -> {
            SecurityContext security = req.context().get(SecurityContext.class).orElseThrow();
            res.send(security.userName() + "|" + req.isSecure() + "|" + security.env().transport()
                             + "|" + req.requestedUri().toUri());
        });
    }

    @ParameterizedTest
    @CsvSource({"http, 80", "http, 443", "https, 80", "https, 443"})
    void digestUsesRequestSchemeOverTls(String scheme, int authorityPort) {
        String uri = scheme + "://example.org:" + authorityPort + "/digest";
        Reply challenge = request(uri, "");
        assertThat(challenge.status(), is(Status.UNAUTHORIZED_401));

        Reply matching = request(uri, authorization(challenge.challenge(), uri));
        assertThat(matching.status(), is(Status.OK_200));
        assertThat(matching.body(), is(USERNAME + "|true|https|" + uri));

        String otherScheme = scheme.equals("http") ? "https" : "http";
        Reply mismatching = request(uri, authorization(challenge.challenge(),
                                                      otherScheme + "://example.org:" + authorityPort + "/digest"));
        assertThat(mismatching.status(), is(Status.UNAUTHORIZED_401));
        assertThat(request(uri, authorization(challenge.challenge(), "/digest")).status(), is(Status.OK_200));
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

    private static String authorization(String challenge, String uri) {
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

    private Reply request(String uri, String authorization) {
        ConnectionKey key = ConnectionKey.create("https", "localhost", tlsPort, clientTls,
                                                 DefaultDnsResolver.create(), DnsAddressLookup.defaultLookup(), Proxy.noProxy());
        WebClient client = WebClient.builder().readTimeout(Duration.ofSeconds(10)).build();
        TcpClientConnection connection = TcpClientConnection.create(client, key, List.of(Http2Client.PROTOCOL_ID),
                                                                    ignored -> false, ignored -> { });
        try {
            connection.connect();
            assertThat(connection.helidonSocket().protocol(), is(Http2Client.PROTOCOL_ID));
            Http2ClientRequest request = Http2Client.create().get().uri(uri).priorKnowledge(true)
                    .tls(Tls.builder().enabled(false).build()).connection(connection);
            if (!authorization.isEmpty()) {
                request.header(HeaderNames.AUTHORIZATION, authorization);
            }
            try (Http2ClientResponse response = request.request()) {
                return new Reply(response.status(), response.headers().first(HeaderNames.WWW_AUTHENTICATE).orElse(""),
                                 response.as(String.class));
            }
        } finally {
            connection.closeResource();
        }
    }

    private record Reply(Status status, String challenge, String body) {
    }
}
