/*
 * Copyright (c) 2018, 2026 Oracle and/or its affiliates.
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

package io.helidon.security.providers.httpsign;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import io.helidon.common.configurable.Resource;
import io.helidon.common.pki.Keys;
import io.helidon.common.uri.UriPath;
import io.helidon.common.uri.UriQuery;
import io.helidon.common.uri.UriQueryWriteable;
import io.helidon.security.SecurityEnvironment;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.equalTo;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Unit test for {@link HttpSignature}.
 */
class CurrentHttpSignatureTest {
    @Test
    void testValid() {
        String validSignature = "keyId=\"rsa-key-1\",algorithm=\"rsa-sha256\","
                + "headers=\"(request-target) host date digest content-length\","
                + "signature=\"Base64(RSA-SHA256(signing string))\"";

        testValid(validSignature);
    }

    @Test
    void testValidInvalidComponent() {
        String validSignature = "keyId=\"rsa-key-1\",algorithm=\"rsa-sha256\","
                + "headers=\"(request-target) host date digest content-length\","
                + "signature=\"Base64(RSA-SHA256(signing string))\",hurhur=\"ignored\"";

        testValid(validSignature);
    }

    @Test
    void testValidRepeatedComponent() {
        String validSignature = "keyId=\"rsa-key-1\",algorithm=\"hamc-sha256\","
                + "headers=\"(request-target) host date digest content-length\","
                + "signature=\"Base64(RSA-SHA256(signing string))\",algorithm=\"rsa-sha256\"";

        testValid(validSignature);
    }

    @Test
    void testValidInvalidLastComponent1() {
        String validSignature = "keyId=\"rsa-key-1\",algorithm=\"hamc-sha256\","
                + "headers=\"(request-target) host date digest content-length\","
                + "signature=\"Base64(RSA-SHA256(signing string))\",algorithm=\"rsa-sha256\",abcd";

        testValid(validSignature);
    }

    @Test
    void testValidInvalidLastComponent2() {
        String validSignature = "keyId=\"rsa-key-1\",algorithm=\"hamc-sha256\","
                + "headers=\"(request-target) host date digest content-length\","
                + "signature=\"Base64(RSA-SHA256(signing string))\",algorithm=\"rsa-sha256\",abcd=";

        testValid(validSignature);
    }

    @Test
    void testValidInvalidLastComponent3() {
        String validSignature = "keyId=\"rsa-key-1\",algorithm=\"hamc-sha256\","
                + "headers=\"(request-target) host date digest content-length\","
                + "signature=\"Base64(RSA-SHA256(signing string))\",algorithm=\"rsa-sha256\",abcd=\"asf";

        testValid(validSignature);
    }

    @Test
    void testInvalid1() {
        String invalidSignature = "keyId=\"rsa-key-1\",algorithm=\"hamc-sha256\","
                // missing quotes for headers
                + "headers=(request-target) host date digest content-length\","
                + "signature=\"Base64(RSA-SHA256(signing string))\",algorithm=\"rsa-sha256\",abcd=\"asf";

        HttpSignature httpSignature = HttpSignature.fromHeader(invalidSignature, false);
        Optional<String> validate = httpSignature.validate();

        validate.ifPresentOrElse(msg -> assertThat(msg, containsString("signature is a mandatory")),
                                 () -> fail("Should have failed validation"));
    }

    @Test
    void testInvalid2() {
        String invalidSignature = "This is a wrong signature";

        HttpSignature httpSignature = HttpSignature.fromHeader(invalidSignature, false);
        Optional<String> validate = httpSignature.validate();

        validate.ifPresentOrElse(msg -> assertThat(msg, containsString("keyId is a mandatory")),
                                 () -> fail("Should have failed validation"));
    }

    @Test
    void testSignRsa() {
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put("DATE", List.of("Thu, 08 Jun 2014 18:32:30 GMT"));
        headers.put("Authorization", List.of("basic dXNlcm5hbWU6cGFzc3dvcmQ="));
        headers.put("host", List.of("example.org"));

        SecurityEnvironment env = buildSecurityEnv("/my/resource", headers);
        OutboundTargetDefinition outboundDef = OutboundTargetDefinition.builder("rsa-key-12345")
                .privateKeyConfig(Keys.builder()
                                          .keystore(keystore ->
                                                            keystore.keystore(Resource.create(Paths.get(
                                                                            "src/test/resources/keystore.p12")))
                                                                    .passphrase("password")
                                                                    .keyAlias("myPrivateKey"))
                                          .build())
                .signedHeaders(SignedHeadersConfig.builder()
                                       .defaultConfig(SignedHeadersConfig
                                                              .HeadersConfig
                                                              .create(List.of("date",
                                                                              "host",
                                                                              "(request-target)",
                                                                              "authorization")))
                                       .build())
                .build();

        HttpSignature signature = HttpSignature.sign(env, outboundDef, new HashMap<>(), false);
        assertThat(signature.getBase64Signature(),
                   is("ptxE46kM/gV8L6Q0jcrY5Sxet7vy/rqldwxJfWT5ncbALbwvr4puc3/M0q8pT/srI/bLvtPPZxQN9flaWyHo2ieypRSRZe5/2FrcME"
                              + "+XuGNOu9BVJlCrALgLwi2VGJ3i2BIH2EvpLqF4TmM7AHIn/E6trWf30Kr90sTrk1ewx7kJ0bPVfY6Pv1mJpuA4MVr"
                              + "++BvvXMuGooMI+nepToPlseGgtnYMJPuTRwZJbTLo02yN1rKnRZauCxCCd0bgi9zhJRlXFuoLzthCgqHElCXVXrW"
                              + "+ZGACUaRDC+XawXg6eyMWp6GVegS/NVRnaqEkBsl0hn7X/dmEXDDERyK66qn0WA=="));
    }

    @Test
    void testSignHmac() {
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put("DATE", List.of("Thu, 08 Jun 2014 18:32:30 GMT"));
        headers.put("Authorization", List.of("basic dXNlcm5hbWU6cGFzc3dvcmQ="));
        headers.put("host", List.of("example.org"));
        SecurityEnvironment env = buildSecurityEnv("/my/resource", headers);

        OutboundTargetDefinition outboundDef = OutboundTargetDefinition.builder("myServiceKeyId")
                .hmacSecret("MyPasswordForHmac")
                .signedHeaders(SignedHeadersConfig.builder()
                                       .defaultConfig(SignedHeadersConfig
                                                              .HeadersConfig
                                                              .create(List.of("date",
                                                                              "host",
                                                                              "(request-target)",
                                                                              "authorization")))
                                       .build())
                .build();

        HttpSignature signature = HttpSignature.sign(env, outboundDef, new HashMap<>(), false);

        assertThat(signature.getBase64Signature(), is("yaxxY9oY0+qKhAr9sYCfmYQyKjRVctN6z1c9ANhbZ/c="));
    }

    @Test
    void testSignedStringUsesRawQueryParams() {
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put("DATE", List.of("Thu, 08 Jun 2014 18:32:30 GMT"));
        headers.put("Authorization", List.of("basic dXNlcm5hbWU6cGFzc3dvcmQ="));
        headers.put("host", List.of("example.org"));
        SecurityEnvironment env = SecurityEnvironment.builder()
                .path("/my/resource")
                .queryParams(UriQuery.create("b=2&a=1&a=3&encoded=a%2Fb&admin"))
                .headers(headers)
                .build();

        HttpSignature signature = new HttpSignature("myServiceKeyId",
                                                    "hmac-sha256",
                                                    List.of("date",
                                                            "host",
                                                            "(request-target)",
                                                            "authorization"),
                                                    false);

        assertThat(signature.getSignedString(null, env),
                   is("date: Thu, 08 Jun 2014 18:32:30 GMT\n"
                              + "host: example.org\n"
                              + "(request-target): get /my/resource?b=2&a=1&a=3&encoded=a%2Fb&admin\n"
                              + "authorization: basic dXNlcm5hbWU6cGFzc3dvcmQ="));
    }

    @Test
    void testRequestTargetLowercasesMethod() {
        HttpSignature signature = new HttpSignature("myServiceKeyId",
                                                    "hmac-sha256",
                                                    List.of("(request-target)"),
                                                    false);

        for (String method : List.of("GET", "get", "GeT")) {
            SecurityEnvironment env = SecurityEnvironment.builder()
                    .method(method)
                    .path("/my/resource")
                    .build();

            assertThat(method, signature.getSignedString(null, env), is("(request-target): get /my/resource"));
        }
    }

    @Test
    void testOutboundSigningUsesRequestedEmptyQuery() {
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put("DATE", List.of("Thu, 08 Jun 2014 18:32:30 GMT"));
        headers.put("Authorization", List.of("basic dXNlcm5hbWU6cGFzc3dvcmQ="));
        headers.put("host", List.of("example.org"));
        SecurityEnvironment env = SecurityEnvironment.builder()
                .path("/my/resource")
                .queryParams(UriQuery.create("changed=true"))
                .requestedPath(UriPath.create("/my%2Fresource"))
                .requestedQuery(Optional.of(UriQuery.empty()))
                .headers(headers)
                .build();

        HttpSignature signature = new HttpSignature("myServiceKeyId",
                                                    "hmac-sha256",
                                                    List.of("date",
                                                            "host",
                                                            "(request-target)",
                                                            "authorization"),
                                                    false);

        assertThat(signature.getSignedString(null, env),
                   is("date: Thu, 08 Jun 2014 18:32:30 GMT\n"
                              + "host: example.org\n"
                              + "(request-target): get /my%2Fresource?\n"
                              + "authorization: basic dXNlcm5hbWU6cGFzc3dvcmQ="));
    }

    @Test
    void testInboundValidationUsesRequestedTargetSnapshot() throws Exception {
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put("DATE", List.of("Thu, 08 Jun 2014 18:32:30 GMT"));
        headers.put("Authorization", List.of("basic dXNlcm5hbWU6cGFzc3dvcmQ="));
        headers.put("host", List.of("example.org"));

        String signedString = "date: Thu, 08 Jun 2014 18:32:30 GMT\n"
                + "host: example.org\n"
                + "(request-target): get /my%2Fresource?\n"
                + "authorization: basic dXNlcm5hbWU6cGFzc3dvcmQ=";
        String algorithm = "HmacSHA256";
        Mac mac = Mac.getInstance(algorithm);
        mac.init(new SecretKeySpec("MyPasswordForHmac".getBytes(StandardCharsets.UTF_8), algorithm));
        HttpSignature signature = HttpSignature.fromHeader(
                "keyId=\"myServiceKeyId\",algorithm=\"hmac-sha256\",headers=\"date host (request-target) authorization\","
                        + "signature=\""
                        + Base64.getEncoder().encodeToString(mac.doFinal(signedString.getBytes(StandardCharsets.UTF_8)))
                        + "\"", false);
        signature.validate().ifPresent(Assertions::fail);

        UriQueryWriteable queryParams = UriQueryWriteable.create();
        queryParams.fromQueryString("added=true");
        SecurityEnvironment env = SecurityEnvironment.builder()
                .path("/my/resource")
                .queryParams(queryParams)
                .requestedPath(UriPath.create("/my%2Fresource"))
                .requestedQuery(Optional.of(UriQuery.empty()))
                .headers(headers)
                .build();
        queryParams.clear();
        queryParams.fromQueryString("changed=true");

        InboundClientDefinition inboundClientDef = InboundClientDefinition.builder("myServiceKeyId")
                .principalName("theService")
                .hmacSecret("MyPasswordForHmac")
                .build();

        signature.validate(env,
                           inboundClientDef,
                           List.of("date"),
                           Duration.ZERO)
                .ifPresent(Assertions::fail);
    }

    @Test
    void testSignedStringPreservesAbsoluteRequestTargets() {
        HttpSignature signature = new HttpSignature("key",
                                                    "hmac-sha256",
                                                    List.of("(request-target)"),
                                                    false);

        for (String target : List.of("http://example.org/my%2Fresource/?b=2&a=1", "http://example.org/my%2Fresource?",
                                     "http://example.org", "http://example.org?x=1", "//example.org/signed?x=1")) {
            SecurityEnvironment env = SecurityEnvironment.builder()
                    .targetUri(URI.create("http://example.org/rewritten"))
                    .requestedPath(rawPath(target)).requestedQuery(rawQuery(target))
                    .build();

            assertThat(signature.getSignedString(null, env),
                       is("(request-target): get " + target));
        }
    }

    @Test
    void testAbsoluteRequestTargetRequiresSignedHost() {
        SecurityEnvironment env = SecurityEnvironment.builder()
                .targetUri(URI.create("http://example.org/signed"))
                .requestedPath(rawPath("http://example.org/signed")).requestedQuery(rawQuery("http://example.org/signed"))
                .header("host", "example.org")
                .build();
        HttpSignature signature = new HttpSignature("key", "hmac-sha256",
                                                    List.of("(request-target)"), false);
        InboundClientDefinition client = InboundClientDefinition.builder("key")
                .hmacSecret("secret")
                .build();

        assertThat(signature.validate(env, client, List.of("(request-target)"), Duration.ZERO),
                   is(Optional.of("Host must be signed for an absolute request target")));
    }

    @Test
    void connectSignaturesPreserveAuthorityForm() {
        for (String target : List.of("example.org:443", "192.0.2.1:443", "[2001:db8::1]:443")) {
            InboundClientDefinition client = InboundClientDefinition.builder("key").hmacSecret("secret").build();
            for (List<String> signedHeaders : List.of(List.of("host"), List.of("host", "(request-target)"))) {
                OutboundTargetDefinition outbound = OutboundTargetDefinition.builder("key")
                        .hmacSecret("secret")
                        .signedHeaders(SignedHeadersConfig.builder()
                                               .defaultConfig(SignedHeadersConfig.HeadersConfig.create(signedHeaders)).build())
                        .build();
                SecurityEnvironment env = SecurityEnvironment.builder()
                        .method("CONNECT").requestedMethod("CONNECT").requestedPath(UriPath.create(target))
                        .header("host", target).build();
                HttpSignature signed = HttpSignature.sign(env, outbound, new HashMap<>(), false);
                HttpSignature incoming = HttpSignature.fromHeader(signed.toSignatureHeader(), false);
                assertThat(incoming.validate(), is(Optional.empty()));
                assertThat(incoming.validate(env, client, signedHeaders, Duration.ZERO), is(Optional.empty()));
                if (signedHeaders.contains("(request-target)")) {
                    assertThat(incoming.getSignedString(null, env),
                               is("host: " + target + "\n(request-target): connect " + target));
                    SecurityEnvironment replay = SecurityEnvironment.builder().method("CONNECT").requestedMethod("CONNECT")
                            .requestedPath(UriPath.create("other.example:8443")).header("host", target).build();
                    assertThat(incoming.validate(replay, client, signedHeaders, Duration.ZERO), not(Optional.empty()));
                }
            }
        }
    }

    @Test
    void absoluteRequestTargetBindsScheme() {
        List<String> signedHeaders = List.of("host", "(request-target)");
        OutboundTargetDefinition outbound = OutboundTargetDefinition.builder("key")
                .hmacSecret("secret")
                .signedHeaders(SignedHeadersConfig.builder()
                                       .defaultConfig(SignedHeadersConfig.HeadersConfig.create(signedHeaders)).build())
                .build();
        InboundClientDefinition client = InboundClientDefinition.builder("key").hmacSecret("secret").build();
        SecurityEnvironment env = SecurityEnvironment.builder().requestedPath(UriPath.create("http://example.org/private"))
                .header("host", "example.org").build();
        HttpSignature signature = HttpSignature.sign(env, outbound, new HashMap<>(), false);
        HttpSignature incoming = HttpSignature.fromHeader(signature.toSignatureHeader(), false);
        assertThat(incoming.validate(), is(Optional.empty()));
        assertThat(incoming.validate(env, client, signedHeaders, Duration.ZERO), is(Optional.empty()));
        SecurityEnvironment replay = SecurityEnvironment.builder()
                .requestedPath(UriPath.create("https://example.org/private")).header("host", "example.org").build();
        assertThat(incoming.validate(replay, client, signedHeaders, Duration.ZERO), not(Optional.empty()));
    }

    @Test
    void absoluteRequestTargetAcceptsSignedRegisteredName() {
        for (String host : List.of("svc_name", "svc_name:", "svc_name:80", "svc_name:8080")) {
            String target = "http://" + host + "/signed?x=1";
            String date = "Thu, 08 Jun 2014 18:32:30 GMT";
            List<String> signedHeaders = List.of("date", "host", "(request-target)");
            SecurityEnvironment env = SecurityEnvironment.builder()
                    .targetUri(URI.create(target)).requestedPath(rawPath(target)).requestedQuery(rawQuery(target))
                    .header("date", date).header("host", host).build();
            OutboundTargetDefinition outbound = OutboundTargetDefinition.builder("key")
                    .hmacSecret("secret")
                    .signedHeaders(SignedHeadersConfig.builder()
                                           .defaultConfig(SignedHeadersConfig.HeadersConfig.create(signedHeaders)).build())
                    .build();
            HttpSignature signed = HttpSignature.sign(env, outbound, new HashMap<>(), false);
            HttpSignature incoming = HttpSignature.fromHeader(signed.toSignatureHeader(), false);
            InboundClientDefinition client = InboundClientDefinition.builder("key").hmacSecret("secret").build();
            assertThat(incoming.validate(), is(Optional.empty()));
            assertThat(incoming.validate(env, client, signedHeaders, Duration.ZERO), is(Optional.empty()));

            SecurityEnvironment mismatched = SecurityEnvironment.builder()
                    .targetUri(URI.create(target)).requestedPath(rawPath(target)).requestedQuery(rawQuery(target))
                    .header("date", date).header("host", "other_name").build();
            assertThat(incoming.validate(mismatched, client, signedHeaders, Duration.ZERO),
                       is(Optional.of("Host does not match the absolute request target")));
            String nonAsciiTarget = "http://\u017F" + host.substring(1) + "/signed?x=1";
            SecurityEnvironment nonAscii = SecurityEnvironment.builder()
                    .targetUri(URI.create(nonAsciiTarget)).requestedPath(rawPath(nonAsciiTarget))
                    .requestedQuery(rawQuery(nonAsciiTarget))
                    .header("date", date).header("host", host).build();
            assertThat(incoming.validate(nonAscii, client, signedHeaders, Duration.ZERO),
                       is(Optional.of("Host does not match the absolute request target")));
            for (String invalidHost : List.of("svc_name:bad", "svc_name:-1", "user@svc_name", "svc_name/other")) {
                SecurityEnvironment invalid = SecurityEnvironment.builder()
                        .targetUri(URI.create(target)).requestedPath(rawPath(target)).requestedQuery(rawQuery(target))
                        .header("date", date).header("host", invalidHost).build();
                assertThat(incoming.validate(invalid, client, signedHeaders, Duration.ZERO),
                           is(Optional.of("Host does not match the absolute request target")));
            }
        }
    }

    @Test
    void authorityCasePreservesOnlyIpv6ZoneCase() {
        List<String> signedHeaders = List.of("host", "(request-target)");
        OutboundTargetDefinition outbound = OutboundTargetDefinition.builder("key")
                .hmacSecret("secret")
                .signedHeaders(SignedHeadersConfig.builder()
                                       .defaultConfig(SignedHeadersConfig.HeadersConfig.create(signedHeaders)).build())
                .build();
        InboundClientDefinition client = InboundClientDefinition.builder("key").hmacSecret("secret").build();
        for (String host : List.of("SVC%21name", "API%2FName.example", "[fe80::ABCD%eth0]", "[fe80::ABCD%25eth0]")) {
            String target = "http://" + host.toLowerCase(Locale.ROOT) + "/signed";
            SecurityEnvironment env = SecurityEnvironment.builder().targetUri(URI.create(target))
                    .requestedPath(UriPath.create(target)).header("host", host).build();
            HttpSignature signed = HttpSignature.sign(env, outbound, new HashMap<>(), false);
            HttpSignature incoming = HttpSignature.fromHeader(signed.toSignatureHeader(), false);
            assertThat(incoming.validate(), is(Optional.empty()));
            assertThat(host, incoming.validate(env, client, signedHeaders, Duration.ZERO), is(Optional.empty()));
        }
        String target = "http://[fe80::abcd%25eth0]/signed";
        SecurityEnvironment env = SecurityEnvironment.builder().targetUri(URI.create(target))
                .requestedPath(UriPath.create(target)).header("host", "[fe80::abcd%25ETH0]").build();
        HttpSignature signed = HttpSignature.sign(env, outbound, new HashMap<>(), false);
        HttpSignature incoming = HttpSignature.fromHeader(signed.toSignatureHeader(), false);
        assertThat(incoming.validate(), is(Optional.empty()));
        assertThat(incoming.validate(env, client, signedHeaders, Duration.ZERO),
                   is(Optional.of("Host does not match the absolute request target")));
    }

    @Test
    void ipv6ZoneIdentifierCannotBecomeAnotherAddress() {
        String target = "http://[fe80::1%65]/signed";
        List<String> signedHeaders = List.of("host", "(request-target)");
        OutboundTargetDefinition outbound = OutboundTargetDefinition.builder("key")
                .hmacSecret("secret")
                .signedHeaders(SignedHeadersConfig.builder()
                                       .defaultConfig(SignedHeadersConfig.HeadersConfig.create(signedHeaders)).build())
                .build();
        InboundClientDefinition client = InboundClientDefinition.builder("key").hmacSecret("secret").build();
        for (String host : List.of("[fe80::1%65]", "[fe80::1e]")) {
            SecurityEnvironment env = SecurityEnvironment.builder().targetUri(URI.create(target))
                    .requestedPath(UriPath.create(target)).header("host", host).build();
            HttpSignature signed = HttpSignature.sign(env, outbound, new HashMap<>(), false);
            HttpSignature incoming = HttpSignature.fromHeader(signed.toSignatureHeader(), false);
            assertThat(incoming.validate(), is(Optional.empty()));
            assertThat(incoming.validate(env, client, signedHeaders, Duration.ZERO),
                       is(host.equals("[fe80::1%65]") ? Optional.empty()
                                  : Optional.of("Host does not match the absolute request target")));
        }
    }

    @Test
    void testSignHmacAddHeaders() {
        SecurityEnvironment env = SecurityEnvironment.builder()
                .targetUri(URI.create("http://localhost/test/path"))
                .build();

        OutboundTargetDefinition outboundDef = OutboundTargetDefinition.builder("myServiceKeyId")
                .hmacSecret("MyPasswordForHmac")
                .signedHeaders(SignedHeadersConfig.builder()
                                       .defaultConfig(SignedHeadersConfig
                                                              .HeadersConfig
                                                              .create(List.of("date",
                                                                              "host")))
                                       .build())
                .build();

        // just make sure this does not throw an exception for missing headers
        HttpSignature.sign(env, outboundDef, new HashMap<>(), false);
    }

    @Test
    void testSignHmacAddsHostWithoutUndefinedPort() {
        SecurityEnvironment env = SecurityEnvironment.builder()
                .targetUri(URI.create("http://example.org/test/path"))
                .build();
        Map<String, List<String>> newHeaders = new HashMap<>();

        OutboundTargetDefinition outboundDef = OutboundTargetDefinition.builder("myServiceKeyId")
                .hmacSecret("MyPasswordForHmac")
                .signedHeaders(SignedHeadersConfig.builder()
                                       .defaultConfig(SignedHeadersConfig
                                                              .HeadersConfig
                                                              .create(List.of("date",
                                                                              "host")))
                                       .build())
                .build();

        HttpSignature.sign(env, outboundDef, newHeaders, false);

        assertThat(newHeaders.get("host"), is(List.of("example.org")));
    }

    @Test
    void testSignHmacAddsHostWithExplicitPortsAndIpv6Literals() {
        assertAddedHost("http://example.org:8080/test/path", "example.org:8080");
        assertAddedHost("http://[::1]:8080/test/path", "[::1]:8080");
        assertAddedHost("http://[::1]/test/path", "[::1]");
    }

    @Test
    void testVerifyRsa() {
        HttpSignature signature = HttpSignature.fromHeader("keyId=\"rsa-key-12345\",algorithm=\"rsa-sha256\",headers=\"date "
                                                                   + "host (request-target) authorization\","
                                                                   + "signature=\"ptxE46kM/gV8L6Q0jcrY5Sxet7vy"
                                                                   + "/rqldwxJfWT5ncbALbwvr4puc3/M0q8pT/srI"
                                                                   + "/bLvtPPZxQN9flaWyHo2ieypRSRZe5/2FrcME"
                                                                   + "+XuGNOu9BVJlCrALgLwi2VGJ3i2BIH2EvpLqF4TmM7AHIn"
                                                                   + "/E6trWf30Kr90sTrk1ewx7kJ0bPVfY6Pv1mJpuA4MVr++BvvXMuGooMI"
                                                                   + "+nepToPlseGgtnYMJPuTRwZJbTLo02yN1rKnRZauCxCCd0bgi9zhJRlX"
                                                                   + "FuoLzthCgqHElCXVXrW+ZGACUaRDC+XawXg6eyMWp6GVegS/NVRnaqEk"
                                                                   + "Bsl0hn7X/dmEXDDERyK66qn0WA==\"",
                                                           false);
        signature.validate().ifPresent(Assertions::fail);

        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put("DATE", List.of("Thu, 08 Jun 2014 18:32:30 GMT"));
        headers.put("Authorization", List.of("basic dXNlcm5hbWU6cGFzc3dvcmQ="));
        headers.put("host", List.of("example.org"));

        InboundClientDefinition inboundClientDef = InboundClientDefinition.builder("rsa-key-12345")
                .principalName("theService")
                .publicKeyConfig(Keys.builder()
                                         .keystore(keystore ->
                                                           keystore.keystore(Resource.create(Paths.get(
                                                                           "src/test/resources/keystore.p12")))
                                                                   .passphrase("password")
                                                                   .certAlias("service_cert"))
                                         .build())
                .build();

        signature.validate(buildSecurityEnv("/my/resource", headers),
                           inboundClientDef,
                           List.of("date"),
                           Duration.ZERO)
                .ifPresent(Assertions::fail);
    }

    @Test
    void testVerifyRsaMissingSignedHeaderFailsValidation() {
        HttpSignature signature = HttpSignature.fromHeader("keyId=\"rsa-key-12345\",algorithm=\"rsa-sha256\",headers=\"date "
                                                                   + "host (request-target) authorization\","
                                                                   + "signature=\"ptxE46kM/gV8L6Q0jcrY5Sxet7vy"
                                                                   + "/rqldwxJfWT5ncbALbwvr4puc3/M0q8pT/srI"
                                                                   + "/bLvtPPZxQN9flaWyHo2ieypRSRZe5/2FrcME"
                                                                   + "+XuGNOu9BVJlCrALgLwi2VGJ3i2BIH2EvpLqF4TmM7AHIn"
                                                                   + "/E6trWf30Kr90sTrk1ewx7kJ0bPVfY6Pv1mJpuA4MVr++BvvXMuGooMI"
                                                                   + "+nepToPlseGgtnYMJPuTRwZJbTLo02yN1rKnRZauCxCCd0bgi9zhJRlX"
                                                                   + "FuoLzthCgqHElCXVXrW+ZGACUaRDC+XawXg6eyMWp6GVegS/NVRnaqEk"
                                                                   + "Bsl0hn7X/dmEXDDERyK66qn0WA==\"",
                                                           false);
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put("DATE", List.of("Thu, 08 Jun 2014 18:32:30 GMT"));
        headers.put("host", List.of("example.org"));

        InboundClientDefinition inboundClientDef = InboundClientDefinition.builder("rsa-key-12345")
                .principalName("theService")
                .publicKeyConfig(Keys.builder()
                                         .keystore(keystore ->
                                                           keystore.keystore(Resource.create(Paths.get(
                                                                           "src/test/resources/keystore.p12")))
                                                                   .passphrase("password")
                                                                   .certAlias("service_cert"))
                                         .build())
                .build();

        Optional<String> validation = signature.validate(buildSecurityEnv("/my/resource", headers),
                                                         inboundClientDef,
                                                         List.of("date"),
                                                         Duration.ZERO);

        assertThat(validation.orElse(""), containsString("Header authorization is required for signature"));
    }

    @Test
    void testVerifyHmac() {
        HttpSignature signature = HttpSignature.fromHeader(
                "keyId=\"myServiceKeyId\",algorithm=\"hmac-sha256\",headers=\"date host (request-target) authorization\","
                        + "signature=\"yaxxY9oY0+qKhAr9sYCfmYQyKjRVctN6z1c9ANhbZ/c=\"", false);

        signature.validate().ifPresent(Assertions::fail);

        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put("DATE", List.of("Thu, 08 Jun 2014 18:32:30 GMT"));
        headers.put("Authorization", List.of("basic dXNlcm5hbWU6cGFzc3dvcmQ="));
        headers.put("host", List.of("example.org"));
        SecurityEnvironment env = buildSecurityEnv("/my/resource", headers);

        InboundClientDefinition inboundClientDef = InboundClientDefinition.builder("myServiceKeyId")
                .principalName("theService")
                .hmacSecret("MyPasswordForHmac")
                .build();

        signature.validate(env,
                           inboundClientDef,
                           List.of("date"),
                           Duration.ZERO)
                .ifPresent(Assertions::fail);
    }

    private static UriPath rawPath(String target) {
        int query = target.indexOf('?');
        return UriPath.create(query < 0 ? target : target.substring(0, query));
    }

    private static Optional<UriQuery> rawQuery(String target) {
        int query = target.indexOf('?');
        return query < 0 ? Optional.empty() : Optional.of(UriQuery.create(target.substring(query + 1)));
    }

    private SecurityEnvironment buildSecurityEnv(String path, Map<String, List<String>> headers) {
        return SecurityEnvironment.builder()
                .path(path)
                .headers(headers)
                .build();
    }

    private void assertAddedHost(String uri, String expectedHost) {
        SecurityEnvironment env = SecurityEnvironment.builder()
                .targetUri(URI.create(uri))
                .build();
        Map<String, List<String>> newHeaders = new HashMap<>();

        OutboundTargetDefinition outboundDef = OutboundTargetDefinition.builder("myServiceKeyId")
                .hmacSecret("MyPasswordForHmac")
                .signedHeaders(SignedHeadersConfig.builder()
                                       .defaultConfig(SignedHeadersConfig
                                                              .HeadersConfig
                                                              .create(List.of("date",
                                                                              "host")))
                                       .build())
                .build();

        HttpSignature.sign(env, outboundDef, newHeaders, false);

        assertThat(newHeaders.get("host"), is(List.of(expectedHost)));
    }

    private void testValid(String validSignature) {
        HttpSignature httpSignature = HttpSignature.fromHeader(validSignature, false);

        assertThat(httpSignature.getAlgorithm(), is("rsa-sha256"));
        assertThat(httpSignature.getKeyId(), is("rsa-key-1"));
        assertThat(httpSignature.getBase64Signature(), is("Base64(RSA-SHA256(signing string))"));
        assertThat(httpSignature.getHeaders(),
                   equalTo(List.of("(request-target)", "host", "date", "digest", "content-length")));
    }
}
