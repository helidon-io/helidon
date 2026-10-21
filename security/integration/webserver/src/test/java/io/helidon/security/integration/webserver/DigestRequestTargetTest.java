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

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.common.configurable.AllowList;
import io.helidon.security.Security;
import io.helidon.security.SecurityContext;
import io.helidon.security.providers.httpauth.HttpDigest;
import io.helidon.security.providers.httpauth.HttpDigestAuthProvider;
import io.helidon.security.providers.httpauth.SecureUserStore;
import io.helidon.webserver.SocketConfiguration;
import io.helidon.webserver.WebServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.startsWith;
import static org.hamcrest.MatcherAssert.assertThat;

class DigestRequestTargetTest {
    private static final String USERNAME = "jack";
    private static final String PASSWORD = "test-password";
    private static final String HOST = "example.org";

    private final AtomicInteger protectedRequests = new AtomicInteger();

    private WebServer server;

    @BeforeEach
    void startServer() {
        startServer(null);
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.shutdown().await(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void absoluteDigestUriAuthenticatesOriginFormRequest() throws IOException {
        assertOriginFormAuthentication("/digest?view=one", "/other?view=one");
    }

    @Test
    void absoluteDigestUriCannotBeReplayedWithAnotherQuery() throws IOException {
        assertOriginFormAuthentication("/digest?view=one", "/digest?view=two");
    }

    @Test
    void absoluteDigestUriPreservesEmptyQuery() throws IOException {
        assertOriginFormAuthentication("/digest?", "/digest");
    }

    @Test
    void absoluteDigestUriPreservesRawPath() throws IOException {
        assertOriginFormAuthentication("/digest%2Fchild?value=%2F", "/digest/child?value=%2F");
    }

    @Test
    void absoluteDigestUriPreservesRawQuery() throws IOException {
        assertOriginFormAuthentication("/digest?value=%2F", "/digest?value=/");
    }

    @Test
    void absoluteDigestUriPreservesTrailingSlash() throws IOException {
        assertOriginFormAuthentication("/digest/?view=one", "/digest?view=one");
    }

    @Test
    void relativeDigestUriStillAuthenticates() throws IOException {
        String challenge = exchange("/digest", HOST, "");
        assertThat(challenge, startsWith("HTTP/1.1 401 "));
        String authorization = authorization(challenge, "/digest");

        assertThat(exchange("/digest", HOST, authorization), startsWith("HTTP/1.1 200 "));
        assertThat(exchange("/other", HOST, authorization), startsWith("HTTP/1.1 401 "));
        assertThat(protectedRequests.get(), is(1));
    }

    @Test
    void absoluteRequestTargetKeepsItsOwnAuthority() throws IOException {
        String target = "http://" + HOST + "/digest";
        String challenge = exchange(target, "other.example", "");
        assertThat(challenge, startsWith("HTTP/1.1 401 "));
        String authorization = authorization(challenge, target);

        assertThat(exchange(target, "other.example", authorization), startsWith("HTTP/1.1 200 "));
        assertThat(exchange("http://other.example/digest", HOST, authorization), startsWith("HTTP/1.1 401 "));
        assertThat(protectedRequests.get(), is(1));
    }

    @Test
    void absoluteRequestTargetAcceptsCaseEquivalentDigestUri() throws IOException {
        String target = "http://" + HOST + "/digest?account=one";
        String challenge = exchange(target, HOST, "");
        assertThat(challenge, startsWith("HTTP/1.1 401 "));
        String authorization = authorization(challenge, "HTTP://EXAMPLE.ORG/digest?account=one");

        assertThat(exchange(target, HOST, authorization), startsWith("HTTP/1.1 200 "));
        assertThat(exchange("http://example.org/digest?account=two", HOST, authorization), startsWith("HTTP/1.1 401 "));
        assertThat(protectedRequests.get(), is(1));
    }

    @Test
    void doubleSlashPathWithAtSignAuthenticatesOnlyItself() throws IOException {
        String target = "//user@host/digest";
        String challenge = exchange(target, HOST, "");
        assertThat(challenge, startsWith("HTTP/1.1 401 "));
        String authorization = authorization(challenge, target);

        assertThat(exchange(target, HOST, authorization), startsWith("HTTP/1.1 200 "));
        assertThat(exchange("/user@host/digest", HOST, authorization), startsWith("HTTP/1.1 401 "));
        assertThat(protectedRequests.get(), is(1));
    }

    @Test
    void registeredNameHostAuthenticatesOnlyTheRequestedPath() throws IOException {
        String host = "service_name";
        String challenge = exchange("/digest", host, "");
        assertThat(challenge, startsWith("HTTP/1.1 401 "));
        String authorization = authorization(challenge, "http://" + host + "/digest");

        assertThat(exchange("/digest", host, authorization), startsWith("HTTP/1.1 200 "));
        assertThat(exchange("/other", host, authorization), startsWith("HTTP/1.1 401 "));
        assertThat(protectedRequests.get(), is(1));
    }

    @Test
    void trustedForwardedIpv6AuthorityAuthenticatesOnlyTheRequestedPath() throws IOException {
        stopServer();
        startServer("127.0.0.1", SocketConfiguration.RequestedUriDiscoveryType.FORWARDED);
        String forwarded = "host=\"[2001:db8::1]:443\";proto=https";
        String target = "/digest";
        String challenge = exchange(target, HOST, "", null, null, null, forwarded);
        assertThat(challenge, startsWith("HTTP/1.1 401 "));
        String authorization = authorization(challenge, "https://[2001:db8::1]:443" + target);

        assertThat(exchange(target, HOST, authorization, null, null, null, forwarded), startsWith("HTTP/1.1 200 "));
        assertThat(exchange("/other", HOST, authorization, null, null, null, forwarded),
                   startsWith("HTTP/1.1 401 "));
        assertThat(protectedRequests.get(), is(1));
    }

    @Test
    void trustedProxySchemeBindsAbsoluteDigestUriToExternalOrigin() throws IOException {
        stopServer();
        startServer("127.0.0.1");
        String backendHost = "localhost:" + server.port();
        String target = "/digest?account=one";
        String challenge = exchange(target, backendHost, "", null, "https", null);
        assertThat(challenge, startsWith("HTTP/1.1 401 "));
        String authorization = authorization(challenge, "https://" + backendHost + target);

        assertThat(exchange(target, backendHost, authorization, null, "https", null), startsWith("HTTP/1.1 200 "));
        assertThat(exchange(target, backendHost, authorization), startsWith("HTTP/1.1 401 "));
        assertThat(exchange("/digest?account=two", backendHost, authorization, null, "https", null),
                   startsWith("HTTP/1.1 401 "));
        assertThat(protectedRequests.get(), is(1));
    }

    @Test
    void trustedProxyHostBindsAbsoluteDigestUriToExternalOrigin() throws IOException {
        stopServer();
        startServer("127.0.0.1");
        String backendHost = "localhost:" + server.port();
        String target = "/digest?account=one";
        String externalHost = "external.example";
        String challenge = exchange(target, backendHost, "", null, null, externalHost);
        assertThat(challenge, startsWith("HTTP/1.1 401 "));
        String authorization = authorization(challenge, "http://" + externalHost + target);

        assertThat(exchange(target, backendHost, authorization, null, null, externalHost), startsWith("HTTP/1.1 200 "));
        assertThat(exchange(target, backendHost, authorization), startsWith("HTTP/1.1 401 "));
        assertThat(protectedRequests.get(), is(1));
    }

    @Test
    void hostPortDoesNotImpersonateTrustedHttpsScheme() throws IOException {
        String host = "example.org:443";
        String target = "/digest?account=one";
        String challenge = exchange(target, host, "");
        assertThat(challenge, startsWith("HTTP/1.1 401 "));
        String httpsAuthorization = authorization(challenge, "https://" + host + target);

        assertThat(exchange(target, host, httpsAuthorization), startsWith("HTTP/1.1 401 "));
        String httpAuthorization = authorization(challenge, "http://" + host + target);
        assertThat(exchange(target, host, httpAuthorization), startsWith("HTTP/1.1 200 "));
        assertThat(protectedRequests.get(), is(1));
    }

    @Test
    void untrustedForwardedSchemeDoesNotImpersonateHttpsOnHostPort443() throws IOException {
        stopServer();
        startServer("192.0.2.1");
        String host = "example.org:443";
        String target = "/digest?account=one";
        String challenge = exchange(target, host, "", null, "https", null);
        assertThat(challenge, startsWith("HTTP/1.1 401 "));
        String authorization = authorization(challenge, "https://" + host + target);

        assertThat(exchange(target, host, authorization, null, "https", null), startsWith("HTTP/1.1 401 "));
        assertThat(protectedRequests.get(), is(0));
    }

    @Test
    void trustedForwardedSchemeWorksWithHostPort443() throws IOException {
        stopServer();
        startServer("127.0.0.1");
        String host = "example.org:443";
        String target = "/digest?account=one";
        String challenge = exchange(target, host, "", null, "https", null);
        assertThat(challenge, startsWith("HTTP/1.1 401 "));
        String authorization = authorization(challenge, "https://" + host + target);

        assertThat(exchange(target, host, authorization, null, "https", null), startsWith("HTTP/1.1 200 "));
        assertThat(protectedRequests.get(), is(1));
    }

    @Test
    void trustedForwardedHostWithPortAcceptsExternalDigestUri() throws IOException {
        stopServer();
        startServer("127.0.0.1");
        String backendHost = "localhost:" + server.port();
        String target = "/digest?account=one";
        String externalHost = "external.example:443";
        String challenge = exchange(target, backendHost, "", null, "https", externalHost);
        assertThat(challenge, startsWith("HTTP/1.1 401 "));
        String authorization = authorization(challenge, "https://" + externalHost + target);

        assertThat(exchange(target, backendHost, authorization, null, "https", externalHost),
                   startsWith("HTTP/1.1 200 "));
        assertThat(protectedRequests.get(), is(1));
    }

    @Test
    void untrustedProxyCannotChangeAbsoluteDigestOrigin() throws IOException {
        stopServer();
        startServer("192.0.2.1");
        String backendHost = "localhost:" + server.port();
        String target = "/digest?account=one";
        String challenge = exchange(target, backendHost, "", null, "https", "external.example");
        assertThat(challenge, startsWith("HTTP/1.1 401 "));

        String externalAuthorization = authorization(challenge, "https://external.example" + target);
        assertThat(exchange(target, backendHost, externalAuthorization, null, "https", "external.example"),
                   startsWith("HTTP/1.1 401 "));
        String backendAuthorization = authorization(challenge, "http://" + backendHost + target);
        assertThat(exchange(target, backendHost, backendAuthorization, null, "https", "external.example"),
                   startsWith("HTTP/1.1 200 "));
        assertThat(protectedRequests.get(), is(1));
    }

    @Test
    void trustedProxyPrefixBindsDigestToExternalTarget() throws IOException {
        stopServer();
        startServer("127.0.0.1");

        String target = "/digest%2Fchild?value=%2F";
        String challenge = exchange(target, HOST, "", "/external");
        assertThat(challenge, startsWith("HTTP/1.1 401 "));
        String authorization = authorization(challenge, "/external" + target);

        assertThat(exchange(target, HOST, authorization, "/external"), startsWith("HTTP/1.1 200 "));
        assertThat(exchange("/digest/child?value=%2F", HOST, authorization, "/external"),
                   startsWith("HTTP/1.1 401 "));
        assertThat(exchange(target, HOST, authorization, "/another"), startsWith("HTTP/1.1 401 "));
        assertThat(exchange(target, HOST, authorization), startsWith("HTTP/1.1 401 "));
        assertThat(protectedRequests.get(), is(1));
    }

    @Test
    void trustedPrefixPreservesDoubleSlashDigestTarget() throws IOException {
        stopServer();
        startServer("127.0.0.1");
        String target = "//user@host/digest";
        String challenge = exchange(target, HOST, "", "/external");
        assertThat(challenge, startsWith("HTTP/1.1 401 "));
        String authorization = authorization(challenge, "/external" + target);

        assertThat(exchange(target, HOST, authorization, "/external"), startsWith("HTTP/1.1 200 "));
        assertThat(exchange("/user@host/digest", HOST, authorization, "/external"), startsWith("HTTP/1.1 401 "));
        String shortenedAuthorization = authorization(challenge, "/external/digest");
        assertThat(exchange(target, HOST, shortenedAuthorization, "/external"), startsWith("HTTP/1.1 401 "));
        assertThat(protectedRequests.get(), is(1));
    }

    @Test
    void emptyHostPortPreservesPublicAndProtectedRoutes() throws IOException {
        assertThat(exchange("/hello", HOST + ":", ""), startsWith("HTTP/1.1 200 "));
        String challenge = exchange("/digest", HOST + ":", "");
        assertThat(challenge, startsWith("HTTP/1.1 401 "));
        String authorization = authorization(challenge, "http://" + HOST + "/digest");
        assertThat(exchange("/digest", HOST + ":", authorization), startsWith("HTTP/1.1 200 "));
        assertThat(exchange("/other", HOST + ":", authorization), startsWith("HTTP/1.1 401 "));
        assertThat(protectedRequests.get(), is(1));
    }

    @Test
    void emptyForwardedHostPortPreservesPublicAndProtectedRoutes() throws IOException {
        assertEmptyForwardedHostPort("example.org:");
    }

    @Test
    void emptyForwardedIpv6HostPortPreservesPublicAndProtectedRoutes() throws IOException {
        assertEmptyForwardedHostPort("[2001:db8::1]:");
    }

    @Test
    void malformedForwardedHostPortIsRejected() throws IOException {
        stopServer();
        startServer("127.0.0.1");
        for (String host : List.of("example.org:-1", "[2001:db8::1]:-1", "example.org:notaport")) {
            assertThat(exchange("/hello", HOST, "", null, "https", host), startsWith("HTTP/1.1 400 "));
        }
        assertThat(protectedRequests.get(), is(0));
    }

    @Test
    void uppercaseForwardedHttpsSchemeUsesHttpsDefaultPort() throws IOException {
        assertTrustedHttpsDefaultPort(true);
    }

    @Test
    void uppercaseXForwardedHttpsSchemeUsesHttpsDefaultPort() throws IOException {
        assertTrustedHttpsDefaultPort(false);
    }

    @Test
    void ipv6Http10WithoutHostPreservesPublicRoute() throws IOException {
        stopServer();
        startServer(null, SocketConfiguration.RequestedUriDiscoveryType.HOST, "::1");
        try (Socket socket = new Socket("::1", server.port())) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write("GET /hello HTTP/1.0\r\nConnection: close\r\n\r\n"
                    .getBytes(StandardCharsets.ISO_8859_1));
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            assertThat(response, startsWith("HTTP/1.1 200 "));
            assertThat(response, containsString("hello"));
            assertThat(protectedRequests.get(), is(0));
        }
    }

    @Test
    void malformedHostDoesNotCauseInternalServerError() throws IOException {
        assertThat(exchange("/digest", "example.org:notaport", ""), startsWith("HTTP/1.1 400 "));
        assertThat(exchange("/digest", "example.org/evil", ""), startsWith("HTTP/1.1 400 "));
        assertThat(exchange("/digest", "example.org?query", ""), startsWith("HTTP/1.1 400 "));
        assertThat(exchange("/digest", "user@service_name", ""), startsWith("HTTP/1.1 400 "));
        assertThat(exchange("/digest", "foo:80:81", ""), startsWith("HTTP/1.1 400 "));
        assertThat(exchange("/digest", ":80", ""), startsWith("HTTP/1.1 400 "));
        stopServer();
        startServer("127.0.0.1");
        assertThat(exchange("/digest", "example.org:notaport", "", "/external"), startsWith("HTTP/1.1 400 "));
    }

    private static String authorization(String challenge, String digestUri) {
        String realm = directive(challenge, "realm");
        String nonce = directive(challenge, "nonce");
        String opaque = directive(challenge, "opaque");
        String nonceCount = "00000001";
        String clientNonce = "test-client-nonce";
        String ha1 = md5(USERNAME + ":" + realm + ":" + PASSWORD);
        String ha2 = md5("GET:" + digestUri);
        String response = md5(ha1 + ":" + nonce + ":" + nonceCount + ":" + clientNonce + ":auth:" + ha2);
        return "Digest username=\"" + USERNAME + "\", realm=\"" + realm + "\", nonce=\"" + nonce
                + "\", uri=\"" + digestUri + "\", algorithm=MD5, response=\"" + response + "\", opaque=\"" + opaque
                + "\", qop=auth, nc=" + nonceCount + ", cnonce=\"" + clientNonce + "\"";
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

    private void assertEmptyForwardedHostPort(String forwardedHost) throws IOException {
        stopServer();
        startServer("127.0.0.1");
        assertThat(exchange("/hello", HOST, "", null, "https", forwardedHost), startsWith("HTTP/1.1 200 "));
        String challenge = exchange("/digest", HOST, "", null, "https", forwardedHost);
        assertThat(challenge, startsWith("HTTP/1.1 401 "));
        String authority = forwardedHost.substring(0, forwardedHost.length() - 1);
        String authorization = authorization(challenge, "https://" + authority + "/digest");
        assertThat(exchange("/digest", HOST, authorization, null, "https", forwardedHost), startsWith("HTTP/1.1 200 "));
        assertThat(exchange("/other", HOST, authorization, null, "https", forwardedHost), startsWith("HTTP/1.1 401 "));
        assertThat(exchange("/digest", HOST, authorization), startsWith("HTTP/1.1 401 "));
        assertThat(protectedRequests.get(), is(1));
    }

    private void assertTrustedHttpsDefaultPort(boolean forwarded) throws IOException {
        stopServer();
        startServer("127.0.0.1", forwarded ? SocketConfiguration.RequestedUriDiscoveryType.FORWARDED
                : SocketConfiguration.RequestedUriDiscoveryType.X_FORWARDED);
        String proto = forwarded ? null : "HTTPS";
        String host = forwarded ? null : "public.example";
        String header = forwarded ? "host=public.example;proto=HTTPS" : null;
        String challenge = exchange("/digest", HOST, "", null, proto, host, header);
        assertThat(challenge, startsWith("HTTP/1.1 401 "));
        String authorization = authorization(challenge, "https://public.example/digest");
        assertThat(exchange("/digest", HOST, authorization, null, proto, host, header), startsWith("HTTP/1.1 200 "));
        assertThat(exchange("/other", HOST, authorization, null, proto, host, header), startsWith("HTTP/1.1 401 "));
        assertThat(exchange("/digest", HOST, authorization), startsWith("HTTP/1.1 401 "));
        assertThat(protectedRequests.get(), is(1));
    }

    private void startServer(String trustedProxy) {
        startServer(trustedProxy, SocketConfiguration.RequestedUriDiscoveryType.X_FORWARDED);
    }

    private void startServer(String trustedProxy, SocketConfiguration.RequestedUriDiscoveryType discoveryType) {
        startServer(trustedProxy, discoveryType, "127.0.0.1");
    }

    private void startServer(String trustedProxy, SocketConfiguration.RequestedUriDiscoveryType discoveryType, String host) {
        SecureUserStore.User user = new DigestUser();
        Security security = Security.builder()
                .disableTracing()
                .addAuthenticationProvider(HttpDigestAuthProvider.builder()
                                                   .realm("digest-test")
                                                   .userStore(login -> USERNAME.equals(login)
                                                           ? Optional.of(user) : Optional.empty()))
                .build();
        WebServer.Builder builder = WebServer.builder()
                .host(host)
                .port(0)
                .routing(routing -> routing.register(WebSecurity.create(security))
                        .get("/hello", (req, res) -> res.send("hello"))
                        .any(WebSecurity.authenticate(), (req, res) -> {
                            protectedRequests.incrementAndGet();
                            res.send(req.context().get(SecurityContext.class).orElseThrow().userName());
                        }));
        if (trustedProxy != null) {
            builder.requestedUriDiscoveryTypes(List.of(discoveryType))
                    .trustedProxies(AllowList.builder().addAllowed(trustedProxy).build());
        }
        server = builder.build().start().await(10, TimeUnit.SECONDS);
    }

    private void assertOriginFormAuthentication(String target, String replayTarget) throws IOException {
        String challenge = exchange(target, HOST, "");
        assertThat(challenge, startsWith("HTTP/1.1 401 "));
        String authorization = authorization(challenge, "http://" + HOST + target);

        String accepted = exchange(target, HOST, authorization);
        assertThat(accepted, startsWith("HTTP/1.1 200 "));
        assertThat(accepted, containsString(USERNAME));
        assertThat(exchange(replayTarget, HOST, authorization), startsWith("HTTP/1.1 401 "));
        assertThat(exchange(target, "other.example", authorization), startsWith("HTTP/1.1 401 "));
        assertThat(exchange(target, HOST + ":81", authorization), startsWith("HTTP/1.1 401 "));
        assertThat(protectedRequests.get(), is(1));
    }

    private String exchange(String target, String host, String authorization) throws IOException {
        return exchange(target, host, authorization, null);
    }

    private String exchange(String target, String host, String authorization, String prefix) throws IOException {
        return exchange(target, host, authorization, prefix, null, null);
    }

    private String exchange(String target, String host, String authorization, String prefix,
                            String forwardedProto, String forwardedHost) throws IOException {
        return exchange(target, host, authorization, prefix, forwardedProto, forwardedHost, null);
    }

    private String exchange(String target, String host, String authorization, String prefix,
                            String forwardedProto, String forwardedHost, String forwarded) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(5000);
            String request = "GET " + target + " HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n";
            if (!authorization.isEmpty()) {
                request += "Authorization: " + authorization + "\r\n";
            }
            if (prefix != null) {
                request += "X-Forwarded-Prefix: " + prefix + "\r\n";
            }
            if (forwardedProto != null) {
                request += "X-Forwarded-Proto: " + forwardedProto + "\r\n";
            }
            if (forwardedHost != null) {
                request += "X-Forwarded-Host: " + forwardedHost + "\r\n";
            }
            if (forwarded != null) {
                request += "Forwarded: " + forwarded + "\r\n";
            }
            socket.getOutputStream().write((request + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    private static final class DigestUser implements SecureUserStore.User {
        @Override
        public String login() {
            return USERNAME;
        }

        @Override
        public boolean isPasswordValid(char[] password) {
            return Arrays.equals(password, PASSWORD.toCharArray());
        }

        @Override
        public Optional<String> digestHa1(String realm, HttpDigest.Algorithm algorithm) {
            assertThat(algorithm, is(HttpDigest.Algorithm.MD5));
            return Optional.of(md5(USERNAME + ":" + realm + ":" + PASSWORD));
        }
    }
}
