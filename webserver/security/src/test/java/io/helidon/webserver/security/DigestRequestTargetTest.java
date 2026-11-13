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

package io.helidon.webserver.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import io.helidon.common.configurable.AllowList;
import io.helidon.common.testing.http.junit5.SocketHttpClient;
import io.helidon.http.Method;
import io.helidon.http.RequestedUriDiscoveryContext;
import io.helidon.http.Status;
import io.helidon.security.Security;
import io.helidon.security.SecurityContext;
import io.helidon.security.providers.httpauth.HttpDigest;
import io.helidon.security.providers.httpauth.HttpDigestAuthProvider;
import io.helidon.security.providers.httpauth.SecureUserStore;
import io.helidon.webserver.ListenerConfig;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.context.ContextFeature;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http1.Http1Config;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;
import io.helidon.webserver.testing.junit5.Socket;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.startsWith;
import static org.hamcrest.MatcherAssert.assertThat;

@ServerTest
@SuppressWarnings("removal")
class DigestRequestTargetTest {
    private static final String USERNAME = "jack";
    private static final String PASSWORD = "test-password";
    private static final String HOST = "example.org";
    private static final List<String> PROXY = List.of("X-Forwarded-For: client.example, proxy.example");
    private static final Security SECURITY = security();

    private final SocketHttpClient client;

    DigestRequestTargetTest(SocketHttpClient client) {
        this.client = client;
    }

    @SetUpServer
    static void server(WebServerConfig.Builder server) {
        server.host("localhost").featuresDiscoverServices(false)
                .addFeature(ContextFeature.create())
                .addFeature(SecurityFeature.builder().security(SECURITY).build());
    }

    @SetUpRoute
    static void routing(ListenerConfig.Builder listener, HttpRouting.Builder routing) {
        listener.requestedUriDiscoveryContext(RequestedUriDiscoveryContext.builder()
                                                      .enabled(true)
                                                      .addDiscoveryType(
                                                              RequestedUriDiscoveryContext.RequestedUriDiscoveryType.FORWARDED)
                                                      .addDiscoveryType(
                                                              RequestedUriDiscoveryContext.RequestedUriDiscoveryType.X_FORWARDED)
                                                      .trustedProxies(AllowList.builder().allowAll(true).build())
                                                      .build());
        protectedRouting(routing);
    }

    @SetUpRoute("untrusted")
    static void untrustedRouting(ListenerConfig.Builder listener, HttpRouting.Builder routing) {
        listener.requestedUriDiscoveryContext(RequestedUriDiscoveryContext.builder().enabled(false).build());
        protectedRouting(routing);
    }

    @SetUpRoute("scoped-ipv6")
    static void scopedIpv6Routing(ListenerConfig.Builder listener, HttpRouting.Builder routing) {
        listener.requestedUriDiscoveryContext(RequestedUriDiscoveryContext.builder().enabled(false).build())
                .addProtocol(Http1Config.builder().validateRequestHostHeader(false).build());
        protectedRouting(routing);
    }

    static Stream<Arguments> targets() {
        return Stream.of(
                Arguments.of("/digest", "/other"),
                Arguments.of("/digest?a=1&b=2", "/digest?b=2&a=1"),
                Arguments.of("/digest?", "/digest"),
                Arguments.of("/digest", "/digest?"),
                Arguments.of("/digest/?a=1", "/digest?a=1"),
                Arguments.of("/digest%2Fchild?q=%2F", "/digest/child?q=%2F"),
                Arguments.of("/digest?q=a%20b", "/digest?q=a+b"),
                Arguments.of("//user@host/digest", "/user@host/digest"),
                Arguments.of("/digest;account=one", "/digest;account=two"));
    }

    static Stream<Arguments> prefixTargets() {
        return Stream.of("/external", "/external;account=one", "/external/", "//external", "/external%2Fencoded",
                         "/external/../mount", "/external+mount")
                .flatMap(prefix -> Stream.of("/digest%2Fchild?q=%2F", "/digest+child?q=%2F")
                        .map(target -> Arguments.of(prefix, target)));
    }

    @ParameterizedTest
    @MethodSource("targets")
    void bindsRawOriginFormTarget(String original, String replay) {
        String challenge = send(client, original, HOST, "", List.of());
        assertThat(challenge, startsWith("HTTP/1.1 401 "));
        for (String digestUri : List.of(original, "http://" + HOST + original)) {
            String authorization = authorization(challenge, digestUri);
            assertThat(send(client, original, HOST, authorization, List.of()), startsWith("HTTP/1.1 200 "));
            assertThat(send(client, replay, HOST, authorization, List.of()), startsWith("HTTP/1.1 401 "));
        }
    }

    @Test
    void absoluteFormKeepsAuthorityAndRawTarget() {
        String target = "http://example.org/digest%2Fchild?x=1";
        String challenge = send(client, target, "other.example", "", List.of());
        String authorization = authorization(challenge, "HTTP://EXAMPLE.ORG/digest%2Fchild?x=1");
        assertThat(send(client, target, "other.example", authorization, List.of()), startsWith("HTTP/1.1 200 "));
        assertThat(send(client, "http://other.example/digest%2Fchild?x=1", HOST, authorization, List.of()),
                   startsWith("HTTP/1.1 401 "));
        assertThat(send(client, "http://example.org/digest%2Fchild?x=2", HOST, authorization, List.of()),
                   startsWith("HTTP/1.1 401 "));
    }

    @ParameterizedTest
    @ValueSource(strings = {"example.org:", "service_name", "[::1]:80", "%65xample.org"})
    void acceptsNativeAuthorityForms(String host) {
        String target = "/digest?";
        String challenge = send(client, target, host, "", List.of());
        String authorization = authorization(challenge, "http://" + host + target);
        assertThat(send(client, target, host, authorization, List.of()), startsWith("HTTP/1.1 200 "));
    }

    @Test
    void nativeOriginPreservesIpv6Zone(@Socket("scoped-ipv6") SocketHttpClient scoped) {
        String target = "/digest";
        String host = "[fe80::1%65]";
        String challenge = send(scoped, target, host, "", List.of());
        assertThat(send(scoped, target, host, authorization(challenge, "http://" + host + target), List.of()),
                   startsWith("HTTP/1.1 200 "));
        assertThat(send(scoped, target, host, authorization(challenge, "http://[fe80::1e]" + target), List.of()),
                   startsWith("HTTP/1.1 401 "));
    }

    @ParameterizedTest
    @CsvSource({"CONNECT, example.org:443, ''", "CONNECT, 192.0.2.1:443, ''", "CONNECT, [2001:db8::1]:443, ''",
                "CONNECT, example.org:443, /external", "CONNECT, 192.0.2.1:443, /external",
                "CONNECT, [2001:db8::1]:443, /external", "OPTIONS, *, ''", "OPTIONS, *, /external"})
    void specialTargetsAuthenticateWithoutForwardedPrefix(String method, String target, String prefix) {
        List<String> headers = prefix.isEmpty() ? List.of() : forwarded("X-Forwarded-Prefix: " + prefix);
        String host = method.equals("CONNECT") ? target : HOST;
        String challenge = send(client, method, target, host, "", headers);
        String authorization = authorization(challenge, method, target);
        String expectedStatus = method.equals("CONNECT") ? "HTTP/1.1 501 " : "HTTP/1.1 200 ";
        assertThat(send(client, method, target, host, authorization, headers), startsWith(expectedStatus));
        String other = method.equals("CONNECT") ? target.replace(":443", ":8443") : "/digest";
        assertThat(send(client, method, other, host, authorization, headers), startsWith("HTTP/1.1 401 "));
    }

    @ParameterizedTest
    @MethodSource("prefixTargets")
    void trustedPrefixPreservesRawPathAndQuery(String prefix, String target) {
        List<String> headers = forwarded("X-Forwarded-Prefix: " + prefix);
        String challenge = send(client, target, HOST, "", headers);
        String authorization = authorization(challenge, prefix + target);
        assertThat(send(client, target, HOST, authorization, headers), startsWith("HTTP/1.1 200 "));
        assertThat(send(client, target, HOST, authorization, forwarded("X-Forwarded-Prefix: /other")),
                   startsWith("HTTP/1.1 401 "));
        assertThat(send(client, target, HOST, authorization(challenge, target), headers), startsWith("HTTP/1.1 401 "));
        assertThat(send(client, target, HOST, authorization(challenge, "http://" + HOST + prefix + target), headers),
                   startsWith("HTTP/1.1 200 "));
    }

    @ParameterizedTest
    @ValueSource(strings = {"external.example", "external.example:", "external.example:443", "[2001:db8::1]:443"})
    void trustedForwardedHostBindsExternalOrigin(String host) {
        String target = "/digest?";
        List<String> headers = forwarded("X-Forwarded-Host: " + host, "X-Forwarded-Proto: https");
        String challenge = send(client, target, HOST, "", headers);
        String authorization = authorization(challenge, "https://" + host + target);
        assertThat(send(client, target, HOST, authorization, headers), startsWith("HTTP/1.1 200 "));
        assertThat(send(client, "/other?", HOST, authorization, headers), startsWith("HTTP/1.1 401 "));
        assertThat(send(client, target, HOST, authorization(challenge, "http://" + host + target), headers),
                   startsWith("HTTP/1.1 401 "));
    }

    @Test
    void emptyForwardedHostPortPreservesSeparatePort() {
        String target = "/digest";
        List<String> headers = forwarded("X-Forwarded-Host: external.example:", "X-Forwarded-Port: 8443",
                                         "X-Forwarded-Proto: https");
        String challenge = send(client, target, HOST, "", headers);
        String authorization = authorization(challenge, "https://external.example:8443" + target);
        assertThat(send(client, target, HOST, authorization, headers), startsWith("HTTP/1.1 200 "));
    }

    @Test
    void forwardedPortDoesNotImplyTlsForDigest() {
        String target = "/digest";
        List<String> headers = forwarded("X-Forwarded-Host: external.example", "X-Forwarded-Port: 443");
        String challenge = send(client, target, HOST, "", headers);
        String authorization = authorization(challenge, "http://external.example:443" + target);
        assertThat(send(client, target, HOST, authorization, headers), startsWith("HTTP/1.1 200 "));
        assertThat(send(client, target, HOST, authorization(challenge, "https://external.example" + target), headers),
                   startsWith("HTTP/1.1 401 "));
    }

    @Test
    void hostPortDoesNotImplyTlsForDigest() {
        String target = "/digest";
        String challenge = send(client, target, "example.org:443", "", List.of());
        String authorization = authorization(challenge, "http://example.org:443" + target);
        assertThat(send(client, target, "example.org:443", authorization, List.of()), startsWith("HTTP/1.1 200 "));
    }

    @Test
    void trustedForwardedIpv6OriginIsUsed() {
        String target = "/digest";
        List<String> headers = List.of("Forwarded: for=client.example;host=\"[2001:db8::1]:443\";proto=https");
        String challenge = send(client, target, HOST, "", headers);
        String authorization = authorization(challenge, "https://[2001:db8::1]" + target);
        assertThat(send(client, target, HOST, authorization, headers), startsWith("HTTP/1.1 200 "));
        assertThat(send(client, "/other", HOST, authorization, headers), startsWith("HTTP/1.1 401 "));
    }

    @Test
    void ignoresUntrustedForwarding(@Socket("untrusted") SocketHttpClient untrusted) {
        String target = "/digest?";
        List<String> headers = forwarded("X-Forwarded-Host: external.example", "X-Forwarded-Proto: https",
                                         "X-Forwarded-Prefix: /external");
        String challenge = send(untrusted, target, HOST, "", headers);
        String authorization = authorization(challenge, "http://" + HOST + target);
        assertThat(send(untrusted, target, HOST, authorization, headers), startsWith("HTTP/1.1 200 "));
        assertThat(send(untrusted, target, HOST, authorization(challenge, "https://external.example/external" + target), headers),
                   startsWith("HTTP/1.1 401 "));
    }

    @ParameterizedTest
    @ValueSource(strings = {"external.example:bad", "external.example:-1", "external.example:65536",
                           "user@external.example", "external.example/path", "external.example?query", "[::1]:-1"})
    void malformedTrustedHostIsBadRequest(String host) {
        assertThat(send(client, "/digest", HOST, "", forwarded("X-Forwarded-Host: " + host)),
                   startsWith("HTTP/1.1 400 "));
    }

    @Test
    void conflictingForwardedPortsAreBadRequest() {
        assertThat(send(client, "/digest", HOST, "", forwarded("X-Forwarded-Host: external.example:443",
                                                               "X-Forwarded-Port: 8443")), startsWith("HTTP/1.1 400 "));
    }

    private static void protectedRouting(HttpRouting.Builder routing) {
        routing.any(SecurityHandler.create().authenticate())
                .any((req, res) -> res.status(Method.CONNECT.equals(req.prologue().method())
                                                     ? Status.NOT_IMPLEMENTED_501 : Status.OK_200)
                        .send("user: " + req.context().get(SecurityContext.class).orElseThrow().userName()));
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

    private static List<String> forwarded(String... values) {
        List<String> headers = new ArrayList<>(PROXY);
        headers.addAll(List.of(values));
        return headers;
    }

    private static String send(SocketHttpClient client, String target, String host, String authorization, List<String> headers) {
        return send(client, "GET", target, host, authorization, headers);
    }

    private static String send(SocketHttpClient client,
                               String method,
                               String target,
                               String host,
                               String authorization,
                               List<String> headers) {
        List<String> requestHeaders = new ArrayList<>(headers);
        if (!authorization.isEmpty()) {
            requestHeaders.add("Authorization: " + authorization);
        }
        client.request(method, target, "HTTP/1.1", host, requestHeaders, null);
        return client.receive();
    }

    private static String authorization(String response, String uri) {
        return authorization(response, "GET", uri);
    }

    private static String authorization(String response, String method, String uri) {
        assertThat(response, startsWith("HTTP/1.1 401 "));
        String challenge = response.lines()
                .filter(line -> line.regionMatches(true, 0, "WWW-Authenticate:", 0, "WWW-Authenticate:".length()))
                .findFirst().orElseThrow();
        String realm = directive(challenge, "realm");
        String nonce = directive(challenge, "nonce");
        String opaque = directive(challenge, "opaque");
        String digest = md5(md5(USERNAME + ":" + realm + ":" + PASSWORD) + ":" + nonce
                                    + ":00000001:client-nonce:auth:" + md5(method + ":" + uri));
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
}
