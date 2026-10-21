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

package io.helidon.security.providers.httpauth;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.TimeUnit;

import io.helidon.common.configurable.AllowList;
import io.helidon.security.AuthenticationResponse;
import io.helidon.security.Security;
import io.helidon.security.SecurityContext;
import io.helidon.security.SecurityEnvironment;
import io.helidon.security.SecurityResponse.SecurityStatus;
import io.helidon.security.integration.jersey.SecurityFeature;
import io.helidon.webserver.Routing;
import io.helidon.webserver.SocketConfiguration;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.jersey.JerseySupport;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.anyOf;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.startsWith;
import static org.hamcrest.MatcherAssert.assertThat;

class HttpDigestAuthProviderTest {
    private static final String USERNAME = "jack";
    private static final String PASSWORD = "jackIsGreat";
    private static final String ORIGIN = "http://localhost:8080";
    private static final char[] SERVER_SECRET = "test-server-secret".toCharArray();

    private final Security security = security(false, HttpDigest.Qop.AUTH);

    @Test
    void matchingTargetAuthenticates() {
        assertTarget("/digest", "/digest", SecurityStatus.SUCCESS);
    }

    @Test
    void capturedHeaderCannotAuthenticateAnotherPath() {
        String header = header(security, "/digest", HttpDigest.Qop.AUTH);
        assertAuthentication(security, environment("/digest"), header, SecurityStatus.SUCCESS);
        assertAuthentication(security, environment("/other"), header, SecurityStatus.FAILURE);
        assertAuthentication(security, environment("/another"), header, SecurityStatus.FAILURE);
    }

    @Test
    void legacyDigestCannotAuthenticateAnotherPath() {
        Security legacy = security(false, HttpDigest.Qop.NONE);
        String header = header(legacy, "/digest", HttpDigest.Qop.NONE);
        assertAuthentication(legacy, environment("/digest"), header, SecurityStatus.SUCCESS);
        assertAuthentication(legacy, environment("/other"), header, SecurityStatus.FAILURE);
    }

    @Test
    void optionalProviderAbstainsOnTargetMismatch() {
        Security optional = security(true, HttpDigest.Qop.AUTH);
        String header = header(security, "/digest", HttpDigest.Qop.AUTH);
        assertAuthentication(optional, environment("/digest"), header, SecurityStatus.SUCCESS);
        assertAuthentication(optional, environment("/other"), header, SecurityStatus.ABSTAIN);
    }

    @Test
    void rawQueryMustMatch() {
        String target = "/digest?a=1&b=2";
        assertTarget(target, target, SecurityStatus.SUCCESS);
        for (String other : List.of("/digest", "/digest?a=2&b=2", "/digest?b=2&a=1", "/digest?a=1&b=2&c=3")) {
            assertTarget(target, other, SecurityStatus.FAILURE);
        }
    }

    @Test
    void emptyQueryDelimiterIsPreserved() {
        assertTarget("/digest?", "/digest?", SecurityStatus.SUCCESS);
        assertTarget("/digest?", "/digest", SecurityStatus.FAILURE);
        assertTarget("/digest", "/digest?", SecurityStatus.FAILURE);
    }

    @Test
    void rawPathAndQueryAreNotDecoded() {
        String target = "/digest%2Fchild?q=a%20b&value=%2F";
        for (String digestTarget : List.of(target, ORIGIN + target)) {
            assertTarget(digestTarget, target, SecurityStatus.SUCCESS);
            assertTarget(digestTarget, "/digest/child?q=a%20b&value=%2F", SecurityStatus.FAILURE);
            assertTarget(digestTarget, "/digest%2Fchild?q=a+b&value=%2F", SecurityStatus.FAILURE);
            assertTarget(digestTarget, "/digest%2Fchild?q=a%20b&value=/", SecurityStatus.FAILURE);
        }
    }

    @Test
    void requestTargetTakesPrecedenceOverResourcePath() {
        String target = "/application/digest?view=one";
        assertAuthentication(security,
                             environment(target).path("digest"),
                             header(security, target, HttpDigest.Qop.AUTH),
                             SecurityStatus.SUCCESS);
        assertAuthentication(security,
                             environment(target).path("digest"),
                             header(security, "/digest", HttpDigest.Qop.AUTH),
                             SecurityStatus.FAILURE);
    }

    @Test
    void pathOnlyEnvironmentIsSupported() {
        String header = header(security, "/digest", HttpDigest.Qop.AUTH);
        assertAuthentication(security, SecurityEnvironment.builder().path("/digest"), header, SecurityStatus.SUCCESS);
        assertAuthentication(security, SecurityEnvironment.builder().path("/other"), header, SecurityStatus.FAILURE);
        assertAuthentication(security, SecurityEnvironment.builder(), header, SecurityStatus.FAILURE);
    }

    @Test
    void absoluteDigestUriMustMatchActualUri() {
        String target = "/digest?view=one";
        assertTarget(ORIGIN + target, target, SecurityStatus.SUCCESS);
        assertTarget(ORIGIN, "", SecurityStatus.SUCCESS);
        assertTarget(ORIGIN + "/digest?", "/digest?", SecurityStatus.SUCCESS);
        assertTarget(ORIGIN + target, "/other?view=one", SecurityStatus.FAILURE);
        assertTarget(ORIGIN + target, "/digest?view=two", SecurityStatus.FAILURE);
        for (String other : List.of("http://other.example:8080", "https://localhost:8080", "http://localhost:8081")) {
            assertTarget(other + target, target, SecurityStatus.FAILURE);
        }
    }

    @Test
    void absoluteDigestUriDoesNotOverrideBoundaryTarget() {
        SecurityEnvironment.Builder environment = environment("/rewritten").requestedTarget("/original");
        assertAuthentication(security, environment, header(security, "/original", HttpDigest.Qop.AUTH), SecurityStatus.SUCCESS);
        assertAuthentication(security,
                             environment,
                             header(security, ORIGIN + "/original", HttpDigest.Qop.AUTH),
                             SecurityStatus.SUCCESS);
        assertAuthentication(security,
                             environment,
                             header(security, ORIGIN + "/rewritten", HttpDigest.Qop.AUTH),
                             SecurityStatus.FAILURE);
    }

    @Test
    void absoluteDigestUriPreservesEmptyQueryFromBoundaryTarget() {
        SecurityEnvironment.Builder environment = environment("/digest").requestedTarget("/digest?");
        String header = header(security, ORIGIN + "/digest?", HttpDigest.Qop.AUTH);
        assertAuthentication(security, environment, header, SecurityStatus.SUCCESS);
        assertAuthentication(security, environment("/digest"), header, SecurityStatus.FAILURE);
        assertAuthentication(security,
                             environment,
                             header(security, ORIGIN + "/digest", HttpDigest.Qop.AUTH),
                             SecurityStatus.FAILURE);
    }

    @Test
    void absoluteDigestUriPreservesTrailingSlashFromBoundaryTarget() {
        SecurityEnvironment.Builder environment = environment("/digest?account=one")
                .requestedTarget("/digest/?account=one");
        assertAuthentication(security,
                             environment,
                             header(security, ORIGIN + "/digest/?account=one", HttpDigest.Qop.AUTH),
                             SecurityStatus.SUCCESS);
        assertAuthentication(security,
                             environment,
                             header(security, ORIGIN + "/digest?account=one", HttpDigest.Qop.AUTH),
                             SecurityStatus.FAILURE);
    }

    @Test
    void legacyDigestPreservesEmptyQueryFromBoundaryTarget() {
        Security legacy = security(false, HttpDigest.Qop.NONE);
        String header = header(legacy, ORIGIN + "/digest?", HttpDigest.Qop.NONE);
        assertAuthentication(legacy,
                             environment("/digest").requestedTarget("/digest?"),
                             header,
                             SecurityStatus.SUCCESS);
        assertAuthentication(legacy, environment("/digest"), header, SecurityStatus.FAILURE);
    }

    @Test
    void optionalProviderPreservesEmptyQueryFromBoundaryTarget() {
        Security optional = security(true, HttpDigest.Qop.AUTH);
        String header = header(security, ORIGIN + "/digest?", HttpDigest.Qop.AUTH);
        assertAuthentication(optional,
                             environment("/digest").requestedTarget("/digest?"),
                             header,
                             SecurityStatus.SUCCESS);
        assertAuthentication(optional, environment("/digest"), header, SecurityStatus.ABSTAIN);
    }

    @Test
    void absoluteDigestUriRequiresKnownAuthority() {
        String header = header(security, ORIGIN + "/digest", HttpDigest.Qop.AUTH);
        assertAuthentication(security, SecurityEnvironment.builder().path("/digest"), header, SecurityStatus.FAILURE);
        assertAuthentication(security,
                             SecurityEnvironment.builder().targetUri(URI.create("/digest")),
                             header,
                             SecurityStatus.FAILURE);
    }

    @Test
    void absoluteDigestUriUsesHostWithRelativeTargetUri() {
        SecurityEnvironment.Builder environment = SecurityEnvironment.builder()
                .targetUri(URI.create("/digest?view=one"))
                .header("Host", "localhost:8080");

        assertAuthentication(security,
                             environment,
                             header(security, ORIGIN + "/digest?view=one", HttpDigest.Qop.AUTH),
                             SecurityStatus.SUCCESS);
    }

    @Test
    void absoluteDigestUriUsesHostInsteadOfListeningAuthority() {
        SecurityEnvironment.Builder environment = SecurityEnvironment.builder()
                .targetUri(URI.create("http://127.0.0.1:8080/digest?view=one"))
                .header("Host", "localhost:8080");

        assertAuthentication(security,
                             environment,
                             header(security, ORIGIN + "/digest?view=one", HttpDigest.Qop.AUTH),
                             SecurityStatus.SUCCESS);
    }

    @Test
    void absoluteDigestUriCannotFallBackToListeningAuthorityWhenHostIsPresent() {
        SecurityEnvironment.Builder environment = environment("/digest").header("Host", "other.example:8080");

        assertAuthentication(security,
                             environment,
                             header(security, ORIGIN + "/digest", HttpDigest.Qop.AUTH),
                             SecurityStatus.FAILURE);
    }

    @Test
    void absoluteDigestUriRejectsMismatchedHostSchemeAndPort() {
        SecurityEnvironment.Builder environment = SecurityEnvironment.builder()
                .targetUri(URI.create("/digest"))
                .header("Host", "localhost:8080");
        for (String origin : List.of("http://other.example:8080", "https://localhost:8080", "http://localhost:8081")) {
            assertAuthentication(security,
                                 environment,
                                 header(security, origin + "/digest", HttpDigest.Qop.AUTH),
                                 SecurityStatus.FAILURE);
        }
    }

    @Test
    void absoluteDigestUriUsesHttpsTransportForRelativeUri() {
        SecurityEnvironment.Builder environment = SecurityEnvironment.builder()
                .targetUri(URI.create("/digest"))
                .transport("https")
                .header("Host", "localhost:8080");

        assertAuthentication(security,
                             environment,
                             header(security, "https://localhost:8080/digest", HttpDigest.Qop.AUTH),
                             SecurityStatus.SUCCESS);
        assertAuthentication(security,
                             environment,
                             header(security, ORIGIN + "/digest", HttpDigest.Qop.AUTH),
                             SecurityStatus.FAILURE);
    }

    @Test
    void absoluteDigestUriUsesAbsoluteUriSchemeWhenAvailable() {
        SecurityEnvironment.Builder environment = SecurityEnvironment.builder()
                .targetUri(URI.create("https://127.0.0.1:8080/digest"))
                .header("Host", "localhost:8080");

        assertAuthentication(security,
                             environment,
                             header(security, "https://localhost:8080/digest", HttpDigest.Qop.AUTH),
                             SecurityStatus.SUCCESS);
        assertAuthentication(security,
                             environment,
                             header(security, ORIGIN + "/digest", HttpDigest.Qop.AUTH),
                             SecurityStatus.FAILURE);
    }

    @Test
    void absoluteDigestUriAcceptsEquivalentAuthorities() {
        for (String scheme : List.of("http", "https")) {
            String port = scheme.equals("http") ? ":80" : ":443";
            for (String host : List.of("localhost", "[::1]", "service_name")) {
                for (String authority : List.of(host, host + port)) {
                    SecurityEnvironment.Builder environment = SecurityEnvironment.builder()
                            .targetUri(URI.create("/digest"))
                            .transport(scheme)
                            .header("Host", authority);
                    for (String digestAuthority : List.of(host, host + port)) {
                        String digestUri = scheme + "://" + digestAuthority + "/digest";
                        assertAuthentication(security,
                                             environment,
                                             header(security, digestUri, HttpDigest.Qop.AUTH),
                                             SecurityStatus.SUCCESS);
                    }
                }
            }
        }
        assertAuthentication(security,
                             environment("/digest").header("Host", "LOCALHOST:8080"),
                             header(security, "HTTP://localhost:8080/digest", HttpDigest.Qop.AUTH),
                             SecurityStatus.SUCCESS);
    }

    @Test
    void absoluteDigestUriRejectsEmptyAmbiguousOrMalformedHost() {
        for (List<String> hosts : List.of(List.<String>of(), List.of(""),
                                          List.of("localhost:8080", "other.example:8080"),
                                          List.of("localhost:8080/digest"), List.of("localhost:8080?query"),
                                          List.of("localhost:8080#fragment"), List.of("jack@localhost:8080"),
                                          List.of("jack@service_name:8080"))) {
            assertAuthentication(security,
                                 environment("/digest").header("Host", hosts),
                                 header(security, ORIGIN + "/digest", HttpDigest.Qop.AUTH),
                                 SecurityStatus.FAILURE);
        }
    }

    @Test
    void malformedDiscoveredOriginCannotAuthenticate() {
        String authorization = header(security, "http://example.org/digest", HttpDigest.Qop.AUTH);
        for (String suffix : List.of("/evil", "?query")) {
            String host = "example.org" + suffix;
            SecurityEnvironment.Builder environment = SecurityEnvironment.builder()
                    .targetUri(URI.create("/digest"))
                    .requestedTarget("/digest")
                    .header("Host", host)
                    .addAttribute("io.helidon.security.requested-origin", "http://" + host + ":80");
            assertAuthentication(security, environment, authorization, SecurityStatus.FAILURE);
        }
    }

    @Test
    void optionalProviderAbstainsOnAuthorityMismatch() {
        Security optional = security(true, HttpDigest.Qop.AUTH);
        SecurityEnvironment.Builder environment = SecurityEnvironment.builder()
                .targetUri(URI.create("/digest"))
                .header("Host", "other.example:8080");

        assertAuthentication(optional,
                             environment,
                             header(security, ORIGIN + "/digest", HttpDigest.Qop.AUTH),
                             SecurityStatus.ABSTAIN);
    }

    @Test
    void legacyDigestSupportsAbsoluteUriWithHost() {
        Security legacy = security(false, HttpDigest.Qop.NONE);
        SecurityEnvironment.Builder environment = SecurityEnvironment.builder()
                .targetUri(URI.create("/digest"))
                .header("Host", "localhost:8080");

        assertAuthentication(legacy,
                             environment,
                             header(legacy, ORIGIN + "/digest", HttpDigest.Qop.NONE),
                             SecurityStatus.SUCCESS);
    }

    @Test
    void invalidOrDifferentUriFormsAreRejected() {
        for (String target : List.of("", "digest", "/digest#fragment", "http://[", ORIGIN + "/digest#fragment",
                                     "http://jack@localhost:8080/digest", "http:/digest", ORIGIN + "/digest%zz")) {
            assertTarget(target, "/digest", SecurityStatus.FAILURE);
        }
    }

    @Test
    void invalidAbsoluteRequestUrisAreRejected() {
        for (String target : List.of(ORIGIN + "/digest#fragment", "http://jack@localhost:8080/digest", "http:/digest")) {
            assertAuthentication(security,
                                 SecurityEnvironment.builder().targetUri(URI.create(target)),
                                 header(security, target, HttpDigest.Qop.AUTH),
                                 SecurityStatus.FAILURE);
        }
    }

    @Test
    void exactAbsoluteRequestTargetStillRejectsInvalidUriForms() {
        for (String target : List.of(ORIGIN + "/digest#fragment", "http://jack@localhost:8080/digest", "http:/digest")) {
            assertAuthentication(security,
                                 SecurityEnvironment.builder().targetUri(URI.create(target)).requestedTarget(target),
                                 header(security, target, HttpDigest.Qop.AUTH),
                                 SecurityStatus.FAILURE);
        }
    }

    @Test
    void explicitAbsoluteRequestTargetIsSupported() {
        String target = ORIGIN + "/digest?view=one";
        SecurityEnvironment.Builder environment = environment("/digest?view=one").requestedTarget(target);
        assertAuthentication(security, environment, header(security, target, HttpDigest.Qop.AUTH), SecurityStatus.SUCCESS);
        assertAuthentication(security,
                             environment,
                             header(security, "HTTP://LOCALHOST:8080/digest?view=one", HttpDigest.Qop.AUTH),
                             SecurityStatus.SUCCESS);
        assertAuthentication(security,
                             environment,
                             header(security, "/digest?view=one", HttpDigest.Qop.AUTH),
                             SecurityStatus.FAILURE);
        assertAuthentication(security,
                             environment,
                             header(security, "HTTP://LOCALHOST:8080/digest?view=two", HttpDigest.Qop.AUTH),
                             SecurityStatus.FAILURE);
    }

    @Test
    void doubleSlashRequestTargetWithAtSignIsNotUserInfo() {
        String target = "//user@host/digest";
        SecurityEnvironment.Builder environment = SecurityEnvironment.builder()
                .targetUri(URI.create(target))
                .requestedTarget(target)
                .header("Host", "localhost:8080");
        assertAuthentication(security, environment, header(security, target, HttpDigest.Qop.AUTH), SecurityStatus.SUCCESS);
        assertAuthentication(security,
                             environment,
                             header(security, ORIGIN + target, HttpDigest.Qop.AUTH),
                             SecurityStatus.SUCCESS);
        assertAuthentication(security,
                             environment,
                             header(security, "/user@host/digest", HttpDigest.Qop.AUTH),
                             SecurityStatus.FAILURE);
    }

    @Test
    void changedMethodDoesNotAuthenticate() {
        assertAuthentication(security,
                             environment("/digest").method("POST"),
                             header(security, "/digest", HttpDigest.Qop.AUTH),
                             SecurityStatus.FAILURE);
    }

    @Test
    void httpHeaderCannotBeReplayedAcrossPaths() throws Exception {
        assertHttpReplay("/digest", "/digest/other");
    }

    @Test
    void httpHeaderCannotBeReplayedWithAnotherQuery() throws Exception {
        assertHttpReplay("/digest?account=one", "/digest?account=two");
    }

    @Test
    void httpRawTargetPreservesEmptyQuery() throws Exception {
        assertRawHttpReplay("/digest?", "/digest", false, false);
    }

    @Test
    void httpRawTargetPreservesTrailingSlashBeforeQuery() throws Exception {
        assertRawHttpReplay("/digest/?account=one", "/digest?account=one", false, false);
    }

    @Test
    void httpAbsoluteDigestUriPreservesEmptyQuery() throws Exception {
        assertRawHttpReplay("/digest?", "/digest", false, true);
    }

    @Test
    void httpAbsoluteDigestUriPreservesTrailingSlashBeforeQuery() throws Exception {
        assertRawHttpReplay("/digest/?account=one", "/digest?account=one", false, true);
    }

    @Test
    void httpAbsoluteRequestTargetAuthenticates() throws Exception {
        assertRawHttpReplay("/digest", "/digest/other", true, true);
    }

    @Test
    void httpAbsoluteRequestTargetAcceptsCaseEquivalentDigestUri() throws Exception {
        WebServer server = webServer();
        try {
            server.start().toCompletableFuture().get(10, TimeUnit.SECONDS);
            int port = server.port();
            String target = "http://localhost:" + port + "/digest?account=one";
            String challenge = exchange(port, target, "");
            assertThat(challenge, startsWith("HTTP/1.1 401 "));
            String authorization = digestHeader(digestChallenge(challenge), "GET",
                                                "HTTP://LOCALHOST:" + port + "/digest?account=one", HttpDigest.Qop.AUTH);

            assertThat(exchange(port, target, authorization), startsWith("HTTP/1.1 200 "));
            assertThat(exchange(port, "http://localhost:" + port + "/digest?account=two", authorization),
                       startsWith("HTTP/1.1 401 "));
        } finally {
            server.shutdown().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void httpTrustedProxyOriginAuthenticatesExternalAbsoluteDigestUri() throws Exception {
        WebServer server = webServer("127.0.0.1");
        try {
            server.start().toCompletableFuture().get(10, TimeUnit.SECONDS);
            int port = server.port();
            String target = "/digest?account=one";
            String challenge = exchange(port, target, "", null, "https", "external.example");
            assertThat(challenge, startsWith("HTTP/1.1 401 "));
            String authorization = digestHeader(digestChallenge(challenge), "GET",
                                                "https://external.example" + target, HttpDigest.Qop.AUTH);

            String accepted = exchange(port, target, authorization, null, "https", "external.example");
            assertThat(accepted, startsWith("HTTP/1.1 200 "));
            assertThat(accepted, containsString("user: " + USERNAME));
            assertThat(exchange(port, target, authorization), startsWith("HTTP/1.1 401 "));
            assertThat(exchange(port, "/digest?account=two", authorization, null, "https", "external.example"),
                       startsWith("HTTP/1.1 401 "));

            String hostWithPort = "external.example:443";
            String portChallenge = exchange(port, target, "", null, "https", hostWithPort);
            String portAuthorization = digestHeader(digestChallenge(portChallenge), "GET",
                                                    "https://" + hostWithPort + target, HttpDigest.Qop.AUTH);
            assertThat(exchange(port, target, portAuthorization, null, "https", hostWithPort),
                       startsWith("HTTP/1.1 200 "));
        } finally {
            server.shutdown().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void httpMalformedTrustedForwardedSchemeFailsWithoutServerError() throws Exception {
        WebServer server = webServer("127.0.0.1");
        try {
            server.start().toCompletableFuture().get(10, TimeUnit.SECONDS);
            int port = server.port();
            String target = "/digest";
            String challenge = exchange(port, target, "");
            assertThat(challenge, startsWith("HTTP/1.1 401 "));
            String authorization = digestHeader(digestChallenge(challenge), "GET",
                                                "http://localhost:" + port + target, HttpDigest.Qop.AUTH);

            assertThat(exchange(port, target, authorization, null, "bad scheme", null), startsWith("HTTP/1.1 401 "));
        } finally {
            server.shutdown().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void httpHostPort443DoesNotAdoptHttpsDigestScheme() throws Exception {
        WebServer server = webServer();
        try {
            server.start().toCompletableFuture().get(10, TimeUnit.SECONDS);
            int port = server.port();
            String target = "/digest";
            String host = "example.org:443";
            String challenge = exchange(port, target, "", null, null, null, host);
            assertThat(challenge, startsWith("HTTP/1.1 401 "));

            String httpsAuthorization = digestHeader(digestChallenge(challenge), "GET",
                                                     "https://" + host + target, HttpDigest.Qop.AUTH);
            assertThat(exchange(port, target, httpsAuthorization, null, null, null, host),
                       startsWith("HTTP/1.1 401 "));
            String httpAuthorization = digestHeader(digestChallenge(challenge), "GET",
                                                    "http://" + host + target, HttpDigest.Qop.AUTH);
            assertThat(exchange(port, target, httpAuthorization, null, null, null, host),
                       startsWith("HTTP/1.1 200 "));
        } finally {
            server.shutdown().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void httpMalformedHostPathOrQueryCannotAuthenticate() throws Exception {
        WebServer server = webServer();
        try {
            server.start().toCompletableFuture().get(10, TimeUnit.SECONDS);
            int port = server.port();
            String target = "/digest";
            String challenge = exchange(port, target, "", null, null, null, "example.org");
            assertThat(challenge, startsWith("HTTP/1.1 401 "));
            String authorization = digestHeader(digestChallenge(challenge), "GET",
                                                "http://example.org/digest", HttpDigest.Qop.AUTH);
            assertThat(exchange(port, target, authorization, null, null, null, "example.org"),
                       startsWith("HTTP/1.1 200 "));
            for (String host : List.of("example.org/evil", "example.org?query")) {
                assertThat(exchange(port, target, authorization, null, null, null, host),
                           anyOf(startsWith("HTTP/1.1 400 "), startsWith("HTTP/1.1 401 ")));
            }
        } finally {
            server.shutdown().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void httpTrustedProxyPrefixAuthenticatesExternalDigestUriOnly() throws Exception {
        WebServer server = webServer("127.0.0.1");
        try {
            server.start().toCompletableFuture().get(10, TimeUnit.SECONDS);
            int port = server.port();
            String challenge = exchange(port, "/digest?account=one", "", "/external");
            assertThat(challenge, startsWith("HTTP/1.1 401 "));
            String authorization = digestHeader(digestChallenge(challenge), "GET",
                                                "/external/digest?account=one", HttpDigest.Qop.AUTH);

            String accepted = exchange(port, "/digest?account=one", authorization, "/external");
            assertThat(accepted, startsWith("HTTP/1.1 200 "));
            assertThat(accepted, containsString("user: " + USERNAME));
            assertThat(exchange(port, "/digest?account=two", authorization, "/external"),
                       startsWith("HTTP/1.1 401 "));
            assertThat(exchange(port, "/digest/other?account=one", authorization, "/external"),
                       startsWith("HTTP/1.1 401 "));
            assertThat(exchange(port, "/digest?account=one", authorization, "/another"),
                       startsWith("HTTP/1.1 401 "));
            assertThat(exchange(port, "/digest?account=one", authorization),
                       startsWith("HTTP/1.1 401 "));
        } finally {
            server.shutdown().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void httpUntrustedProxyPrefixDoesNotOverrideDigestTarget() throws Exception {
        WebServer server = webServer("192.0.2.1");
        try {
            server.start().toCompletableFuture().get(10, TimeUnit.SECONDS);
            int port = server.port();
            String challenge = exchange(port, "/digest?account=one", "", "/external");
            assertThat(challenge, startsWith("HTTP/1.1 401 "));

            String external = digestHeader(digestChallenge(challenge), "GET",
                                           "/external/digest?account=one", HttpDigest.Qop.AUTH);
            assertThat(exchange(port, "/digest?account=one", external, "/external"),
                       startsWith("HTTP/1.1 401 "));

            String backend = digestHeader(digestChallenge(challenge), "GET",
                                          "/digest?account=one", HttpDigest.Qop.AUTH);
            assertThat(exchange(port, "/digest?account=one", backend, "/external"),
                       startsWith("HTTP/1.1 200 "));
        } finally {
            server.shutdown().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    private static String digestHeader(String challenge, String method, String target, HttpDigest.Qop qop) {
        String realm = directive(challenge, "realm");
        String nonce = directive(challenge, "nonce");
        String opaque = directive(challenge, "opaque");
        String nonceCount = "00000001";
        String clientNonce = "client-nonce";
        String ha1 = md5(USERNAME + ":" + realm + ":" + PASSWORD);
        String ha2 = md5(method + ":" + target);
        String response = qop == HttpDigest.Qop.NONE
                ? md5(ha1 + ":" + nonce + ":" + ha2)
                : md5(ha1 + ":" + nonce + ":" + nonceCount + ":" + clientNonce + ":auth:" + ha2);

        String header = "Digest username=\"" + USERNAME + "\", realm=\"" + realm
                + "\", nonce=\"" + nonce + "\", uri=\"" + target
                + "\", algorithm=MD5, response=\"" + response + "\", opaque=\"" + opaque + "\"";
        return qop == HttpDigest.Qop.NONE
                ? header
                : header + ", qop=auth, nc=" + nonceCount + ", cnonce=\"" + clientNonce + "\"";
    }

    private static Security security(boolean optional, HttpDigest.Qop qop) {
        TestUser user = new TestUser(USERNAME, PASSWORD.toCharArray());
        HttpDigestAuthProvider.Builder provider = HttpDigestAuthProvider.builder()
                .realm("mic")
                .optional(optional)
                .digestServerSecret(SERVER_SECRET)
                .userStore(login -> USERNAME.equals(login) ? Optional.of(user) : Optional.empty());
        if (qop == HttpDigest.Qop.NONE) {
            provider.noDigestQop();
        }
        return Security.builder().disableTracing().addAuthenticationProvider(provider, "http-digest-auth").build();
    }

    private static String header(Security security, String target, HttpDigest.Qop qop) {
        AuthenticationResponse challenge = security.contextBuilder("challenge").build().authenticate();
        assertThat(challenge.status(), is(SecurityStatus.FAILURE));
        assertThat(challenge.statusCode(), is(OptionalInt.of(401)));
        String value = challenge.responseHeaders().get(HttpDigestAuthProvider.HEADER_AUTHENTICATION_REQUIRED).get(0);
        return digestHeader(value, "GET", target, qop);
    }

    private static SecurityEnvironment.Builder environment(String target) {
        return SecurityEnvironment.builder().targetUri(URI.create(ORIGIN + target));
    }

    private static void assertAuthentication(Security security,
                                             SecurityEnvironment.Builder environment,
                                             String header,
                                             SecurityStatus expected) {
        SecurityContext context = security.contextBuilder("request")
                .env(environment.header(HttpDigestAuthProvider.HEADER_AUTHENTICATION, header).build())
                .build();
        AuthenticationResponse response = context.authenticate();
        assertThat(context.env().requestedTarget(), response.status(), is(expected));
        assertThat(context.user().isPresent(), is(expected == SecurityStatus.SUCCESS));
        if (expected == SecurityStatus.SUCCESS) {
            assertThat(context.userName(), is(USERNAME));
        } else if (expected == SecurityStatus.FAILURE) {
            assertThat(response.statusCode(), is(OptionalInt.of(401)));
            assertThat(response.responseHeaders().get(HttpDigestAuthProvider.HEADER_AUTHENTICATION_REQUIRED).get(0),
                       startsWith("Digest "));
        } else {
            assertThat(response.statusCode().isEmpty(), is(true));
        }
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

    private static String exchange(int port, String target, String authorization) throws IOException {
        return exchange(port, target, authorization, null);
    }

    private static String exchange(int port, String target, String authorization, String prefix) throws IOException {
        return exchange(port, target, authorization, prefix, null, null);
    }

    private static String exchange(int port, String target, String authorization, String prefix,
                                   String forwardedProto, String forwardedHost) throws IOException {
        return exchange(port, target, authorization, prefix, forwardedProto, forwardedHost, "localhost:" + port);
    }

    private static String exchange(int port, String target, String authorization, String prefix,
                                   String forwardedProto, String forwardedHost, String host) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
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
            socket.getOutputStream().write((request + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    private static String digestChallenge(String response) {
        String prefix = HttpDigestAuthProvider.HEADER_AUTHENTICATION_REQUIRED + ": ";
        return response.lines()
                .filter(line -> line.regionMatches(true, 0, prefix, 0, prefix.length()))
                .findFirst()
                .orElseThrow()
                .substring(prefix.length());
    }

    private void assertTarget(String digestTarget, String requestTarget, SecurityStatus expected) {
        assertAuthentication(security, environment(requestTarget), header(security, digestTarget, HttpDigest.Qop.AUTH), expected);
    }

    private void assertHttpReplay(String originalTarget, String replayTarget) throws Exception {
        WebServer server = webServer();
        Client client = ClientBuilder.newClient();
        try {
            server.start().toCompletableFuture().get(10, TimeUnit.SECONDS);
            String origin = "http://127.0.0.1:" + server.port();
            String authorization;
            try (Response challenge = client.target(origin + originalTarget).request().get()) {
                assertThat(challenge.getStatus(), is(401));
                authorization = digestHeader(
                        challenge.getHeaderString(HttpDigestAuthProvider.HEADER_AUTHENTICATION_REQUIRED),
                        "GET", originalTarget, HttpDigest.Qop.AUTH);
            }
            try (Response accepted = client.target(origin + originalTarget).request()
                    .header(HttpDigestAuthProvider.HEADER_AUTHENTICATION, authorization).get()) {
                assertThat(accepted.getStatus(), is(200));
                assertThat(accepted.readEntity(String.class), containsString("user: " + USERNAME));
            }
            try (Response replayed = client.target(origin + replayTarget).request()
                    .header(HttpDigestAuthProvider.HEADER_AUTHENTICATION, authorization).get()) {
                assertThat(replayed.getStatus(), is(401));
                assertThat(replayed.getHeaderString(HttpDigestAuthProvider.HEADER_AUTHENTICATION_REQUIRED),
                           startsWith("Digest "));
            }
        } finally {
            try {
                client.close();
            } finally {
                server.shutdown().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    private void assertRawHttpReplay(String originalPath,
                                     String replayPath,
                                     boolean absoluteForm,
                                     boolean absoluteDigestUri) throws Exception {
        WebServer server = webServer();
        try {
            server.start().toCompletableFuture().get(10, TimeUnit.SECONDS);
            String origin = absoluteForm ? "http://localhost:" + server.port() : "";
            String originalTarget = origin + originalPath;
            String challenge = exchange(server.port(), originalTarget, "");
            assertThat(challenge, startsWith("HTTP/1.1 401 "));
            String digestTarget = absoluteDigestUri && !absoluteForm
                    ? "http://localhost:" + server.port() + originalPath
                    : originalTarget;
            String authorization = digestHeader(digestChallenge(challenge), "GET", digestTarget, HttpDigest.Qop.AUTH);
            String accepted = exchange(server.port(), originalTarget, authorization);
            assertThat(accepted, startsWith("HTTP/1.1 200 "));
            assertThat(accepted, containsString("user: " + USERNAME));
            String replayed = exchange(server.port(), origin + replayPath, authorization);
            assertThat(replayed, startsWith("HTTP/1.1 401 "));
        } finally {
            server.shutdown().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    private WebServer webServer() {
        return webServer(null);
    }

    private WebServer webServer(String trustedProxy) {
        WebServer.Builder builder = WebServer.builder(Routing.builder()
                                                      .register(JerseySupport.builder()
                                                                        .register(TestResource.class)
                                                                        .register(SecurityFeature.builder(security)
                                                                                          .authorizeAnnotatedOnly(true)
                                                                                          .build())))
                .bindAddress("127.0.0.1")
                .port(0);
        if (trustedProxy != null) {
            builder.requestedUriDiscoveryTypes(List.of(SocketConfiguration.RequestedUriDiscoveryType.X_FORWARDED))
                    .trustedProxies(AllowList.builder().addAllowed(trustedProxy).build());
        }
        return builder.build();
    }
}
