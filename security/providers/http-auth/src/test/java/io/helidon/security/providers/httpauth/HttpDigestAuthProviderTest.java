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

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalInt;

import io.helidon.common.uri.UriPath;
import io.helidon.common.uri.UriQuery;
import io.helidon.security.AuthenticationResponse;
import io.helidon.security.Security;
import io.helidon.security.SecurityContext;
import io.helidon.security.SecurityEnvironment;
import io.helidon.security.SecurityResponse.SecurityStatus;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.startsWith;
import static org.hamcrest.MatcherAssert.assertThat;

@SuppressWarnings("removal")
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
        SecurityEnvironment.Builder environment = environment("/rewritten").requestedPath(rawPath("/original"))
                .requestedQuery(rawQuery("/original"));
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
        SecurityEnvironment.Builder environment = environment("/digest").requestedPath(rawPath("/digest?"))
                .requestedQuery(rawQuery("/digest?"));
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
                .requestedPath(rawPath("/digest/?account=one")).requestedQuery(rawQuery("/digest/?account=one"));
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
                             environment("/digest").requestedPath(rawPath("/digest?")).requestedQuery(rawQuery("/digest?")),
                             header,
                             SecurityStatus.SUCCESS);
        assertAuthentication(legacy, environment("/digest"), header, SecurityStatus.FAILURE);
    }

    @Test
    void optionalProviderPreservesEmptyQueryFromBoundaryTarget() {
        Security optional = security(true, HttpDigest.Qop.AUTH);
        String header = header(security, ORIGIN + "/digest?", HttpDigest.Qop.AUTH);
        assertAuthentication(optional,
                             environment("/digest").requestedPath(rawPath("/digest?")).requestedQuery(rawQuery("/digest?")),
                             header,
                             SecurityStatus.SUCCESS);
        assertAuthentication(optional, environment("/digest"), header, SecurityStatus.ABSTAIN);
    }

    @Test
    void absoluteDigestUriRequiresKnownAuthority() {
        String header = header(security, ORIGIN + "/digest", HttpDigest.Qop.AUTH);
        assertAuthentication(security, SecurityEnvironment.builder().path("/digest"), header, SecurityStatus.FAILURE);
        assertAuthentication(security,
                             environmentUri("/digest"),
                             header,
                             SecurityStatus.FAILURE);
    }

    @Test
    void absoluteDigestUriUsesHostWithRelativeTargetUri() {
        SecurityEnvironment.Builder environment = environmentUri("/digest?view=one")
                .header("Host", "localhost:8080");

        assertAuthentication(security,
                             environment,
                             header(security, ORIGIN + "/digest?view=one", HttpDigest.Qop.AUTH),
                             SecurityStatus.SUCCESS);
    }

    @Test
    void absoluteDigestUriUsesHostInsteadOfListeningAuthority() {
        SecurityEnvironment.Builder environment = environmentUri("http://127.0.0.1:8080/digest?view=one")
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
        SecurityEnvironment.Builder environment = environmentUri("/digest")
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
        SecurityEnvironment.Builder environment = environmentUri("/digest")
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
        SecurityEnvironment.Builder environment = environmentUri("https://127.0.0.1:8080/digest")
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
                    SecurityEnvironment.Builder environment = environmentUri("/digest")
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
    void escapedRegisteredNamesIgnoreCase() {
        for (String host : List.of("SVC%21name", "API%2FName.example")) {
            assertAuthentication(security, environment("/digest").header("Host", host),
                                 header(security, "http://" + host.toLowerCase(Locale.ROOT) + "/digest",
                                        HttpDigest.Qop.AUTH), SecurityStatus.SUCCESS);
        }
    }

    @Test
    void ipv6AddressIgnoresCaseWhileZonePreservesCase() {
        for (String zone : List.of("%eth0", "%25Eth0")) {
            SecurityEnvironment.Builder environment = environment("/digest").header("Host", "[fe80::ABCD" + zone + "]");
            assertAuthentication(security, environment,
                                 header(security, "http://[fe80::abcd" + zone + "]/digest", HttpDigest.Qop.AUTH),
                                 SecurityStatus.SUCCESS);
            assertAuthentication(security, environment,
                                 header(security, "http://[fe80::ABCD" + zone.toUpperCase(Locale.ROOT) + "]/digest",
                                        HttpDigest.Qop.AUTH), SecurityStatus.FAILURE);
        }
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
            SecurityEnvironment.Builder environment = environmentUri("/digest")
                    .requestedPath(rawPath("/digest")).requestedQuery(rawQuery("/digest"))
                    .header("Host", host)
                    .addAttribute("io.helidon.security.requested-origin", "http://" + host + ":80");
            assertAuthentication(security, environment, authorization, SecurityStatus.FAILURE);
        }
    }

    @Test
    void optionalProviderAbstainsOnAuthorityMismatch() {
        Security optional = security(true, HttpDigest.Qop.AUTH);
        SecurityEnvironment.Builder environment = environmentUri("/digest")
                .header("Host", "other.example:8080");

        assertAuthentication(optional,
                             environment,
                             header(security, ORIGIN + "/digest", HttpDigest.Qop.AUTH),
                             SecurityStatus.ABSTAIN);
    }

    @Test
    void legacyDigestSupportsAbsoluteUriWithHost() {
        Security legacy = security(false, HttpDigest.Qop.NONE);
        SecurityEnvironment.Builder environment = environmentUri("/digest")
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
                                 environmentUri(target),
                                 header(security, target, HttpDigest.Qop.AUTH),
                                 SecurityStatus.FAILURE);
        }
    }

    @Test
    void exactAbsoluteRequestTargetStillRejectsInvalidUriForms() {
        for (String target : List.of(ORIGIN + "/digest#fragment", "http://jack@localhost:8080/digest", "http:/digest")) {
            assertAuthentication(security,
                                 environmentUri(target).requestedPath(rawPath(target)).requestedQuery(rawQuery(target)),
                                 header(security, target, HttpDigest.Qop.AUTH),
                                 SecurityStatus.FAILURE);
        }
    }

    @Test
    void explicitAbsoluteRequestTargetIsSupported() {
        String target = ORIGIN + "/digest?view=one";
        SecurityEnvironment.Builder environment = environment("/digest?view=one").requestedPath(rawPath(target))
                .requestedQuery(rawQuery(target));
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
        SecurityEnvironment.Builder environment = environmentUri(target)
                .requestedPath(rawPath(target)).requestedQuery(rawQuery(target))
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
    void ipv6ZoneIdentifierCannotBecomeAnotherAddress() {
        SecurityEnvironment.Builder environment = environment("/digest").header("Host", "[fe80::1%65]");
        assertAuthentication(security, environment,
                             header(security, "http://[fe80::1%65]/digest", HttpDigest.Qop.AUTH), SecurityStatus.SUCCESS);
        assertAuthentication(security, environment,
                             header(security, "http://[fe80::1e]/digest", HttpDigest.Qop.AUTH), SecurityStatus.FAILURE);
    }

    @Test
    void connectBindsAuthorityFormTarget() {
        for (String target : List.of("example.org:443", "192.0.2.1:443", "[2001:db8::1]:443")) {
            String challenge = security.contextBuilder("challenge").build().authenticate()
                    .responseHeaders().get(HttpDigestAuthProvider.HEADER_AUTHENTICATION_REQUIRED).getFirst();
            String authorization = digestHeader(challenge, "CONNECT", target, HttpDigest.Qop.AUTH);
            SecurityEnvironment.Builder environment = SecurityEnvironment.builder()
                    .method("CONNECT").requestedMethod("CONNECT").requestedPath(UriPath.create(target));
            assertAuthentication(security, environment, authorization, SecurityStatus.SUCCESS);
            assertAuthentication(security, environment.requestedPath(UriPath.create(target.replace(":443", ":8443"))),
                                 authorization, SecurityStatus.FAILURE);
            assertAuthentication(security, environment.requestedPath(UriPath.create("other.example:443")),
                                 authorization, SecurityStatus.FAILURE);
            assertAuthentication(security, environment.requestedPath(UriPath.create(target)).method("GET").requestedMethod("GET"),
                                 authorization, SecurityStatus.FAILURE);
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

    private static void assertAuthentication(Security security,
                                             SecurityEnvironment.Builder environment,
                                             String header,
                                             SecurityStatus expected) {
        SecurityContext context = security.contextBuilder("request")
                .env(environment.header(HttpDigestAuthProvider.HEADER_AUTHENTICATION, header).build())
                .build();
        AuthenticationResponse response = context.authenticate();
        assertThat(context.env().requestedPath().rawPath(), response.status(), is(expected));
        assertThat(context.user().isPresent(), is(expected == SecurityStatus.SUCCESS));
        if (expected == SecurityStatus.SUCCESS) {
            assertThat(context.userName(), is(USERNAME));
        } else if (expected == SecurityStatus.FAILURE) {
            assertThat(response.statusCode(), is(OptionalInt.of(401)));
            assertThat(response.responseHeaders().get(HttpDigestAuthProvider.HEADER_AUTHENTICATION_REQUIRED).get(0),
                       startsWith("Digest "));
        } else {
            assertThat(response.statusCode(), is(OptionalInt.empty()));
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

    private static SecurityEnvironment.Builder environment(String target) {
        return environmentUri(ORIGIN + target).requestedPath(rawPath(target)).requestedQuery(rawQuery(target));
    }

    private static SecurityEnvironment.Builder environmentUri(String uriValue) {
        URI uri = URI.create(uriValue);
        String path = uri.getRawPath();
        return SecurityEnvironment.builder()
                .targetUri(uri)
                .requestedPath(UriPath.create(path == null || path.isEmpty() ? "/" : path))
                .requestedQuery(Optional.ofNullable(uri.getRawQuery()).map(UriQuery::create));
    }

    private static UriPath rawPath(String target) {
        int query = target.indexOf('?');
        return UriPath.create(query < 0 ? target : target.substring(0, query));
    }

    private static Optional<UriQuery> rawQuery(String target) {
        int query = target.indexOf('?');
        return query < 0 ? Optional.empty() : Optional.of(UriQuery.create(target.substring(query + 1)));
    }

    private void assertTarget(String digestTarget, String requestTarget, SecurityStatus expected) {
        assertAuthentication(security, environment(requestTarget), header(security, digestTarget, HttpDigest.Qop.AUTH), expected);
    }
}
