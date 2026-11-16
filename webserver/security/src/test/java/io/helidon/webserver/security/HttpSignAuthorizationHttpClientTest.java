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

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import io.helidon.common.configurable.AllowList;
import io.helidon.common.testing.http.junit5.SocketHttpClient;
import io.helidon.http.HeaderNames;
import io.helidon.http.RequestedUriDiscoveryContext;
import io.helidon.http.Status;
import io.helidon.security.EndpointConfig;
import io.helidon.security.OutboundSecurityResponse;
import io.helidon.security.ProviderRequest;
import io.helidon.security.Security;
import io.helidon.security.SecurityContext;
import io.helidon.security.SecurityEnvironment;
import io.helidon.security.providers.common.OutboundConfig;
import io.helidon.security.providers.common.OutboundTarget;
import io.helidon.security.providers.httpsign.HttpSignHeader;
import io.helidon.security.providers.httpsign.HttpSignProvider;
import io.helidon.security.providers.httpsign.InboundClientDefinition;
import io.helidon.security.providers.httpsign.OutboundTargetDefinition;
import io.helidon.security.providers.httpsign.SignedHeadersConfig;
import io.helidon.webclient.http1.Http1Client;
import io.helidon.webclient.http1.Http1ClientResponse;
import io.helidon.webclient.security.WebClientSecurity;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.context.ContextFeature;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static io.helidon.security.providers.httpsign.SignedHeadersConfig.REQUEST_TARGET;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.startsWith;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ServerTest
class HttpSignAuthorizationHttpClientTest {
    private static final String DATE = "Sun, 08 Jun 2014 18:32:30 GMT";
    private static final String KEY_ID = "myServiceKeyId";
    private static final String HMAC_SECRET = "MyPasswordForHmac";

    private final Http1Client client;
    private final Http1Client signedClient;

    HttpSignAuthorizationHttpClientTest(Http1Client client, WebServer server) {
        this.client = client;
        this.signedClient = Http1Client.builder()
                .baseUri("http://localhost:" + server.port())
                .addService(WebClientSecurity.create(Security.builder().addProvider(httpSignProvider()).build()))
                .build();
    }

    @SetUpServer
    static void setup(WebServerConfig.Builder server) {
        server.featuresDiscoverServices(false)
                .requestedUriDiscoveryContext(RequestedUriDiscoveryContext.builder()
                                                      .enabled(true)
                                                      .addDiscoveryType(
                                                              RequestedUriDiscoveryContext.RequestedUriDiscoveryType.X_FORWARDED)
                                                      .trustedProxies(AllowList.builder().allowAll(true).build())
                                                      .build())
                .addFeature(ContextFeature.create())
                .addFeature(SecurityFeature.builder()
                                    .security(Security.builder().addProvider(httpSignProvider()).build())
                                    .defaults(SecurityFeature.authenticate())
                                    .build())
                .routing(r -> r.get("/secured", SecurityFeature.authenticate(), (req, res) -> res.send("ok"))
                        .any(SecurityFeature.authenticate())
                        .any((_, res) -> res.status(Status.NOT_IMPLEMENTED_501).send("ok")));
    }

    @Test
    void rejectsCommaDelimitedAuthorizationValueWithQuotedParameter() {
        String authorization = signedAuthorizationHeader() + ", Digest username=\"u\"";

        try (Http1ClientResponse response = client.get("/secured")
                .header(HeaderNames.DATE, DATE)
                .header(HeaderNames.AUTHORIZATION, authorization)
                .request()) {
            assertThat(response.status(), is(Status.UNAUTHORIZED_401));
        }
    }

    @Test
    void webClientSignaturePreservesEmptyQueryDelimiter() {
        try (Http1ClientResponse response = signedClient.get()
                .uri(URI.create("/secured?"))
                .header(HeaderNames.DATE, DATE)
                .request()) {
            assertThat(response.status(), is(Status.OK_200));
        }
    }

    @ParameterizedTest
    @CsvSource({"http, example.org, example.org, ''", "http, %65xample.org, example.org, ''",
                "http, service_name:, service_name, ''", "http, [::1]:80, [::1]:80, ''",
                "http, example.org, example.org, /external", "http, %65xample.org, example.org, /external",
                "http, service_name:, service_name, /external", "http, [::1]:80, [::1]:80, /external",
                "ftp, example.org, example.org, ''", "ftp, example.org, example.org, /external",
                "custom, example.org, example.org, /external"})
    void absoluteFormSignatureBindsRawTargetAndNativeHost(String scheme,
                                                        String authority,
                                                        String host,
                                                        String prefix,
                                                        SocketHttpClient rawClient)
            throws Exception {
        String date = "date: " + DATE;
        String signedString = date + "\nhost: " + host + "\n(request-target): get "
                + scheme + "://" + authority + prefix + "/secured?";
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(HMAC_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = Base64.getEncoder().encodeToString(mac.doFinal(signedString.getBytes(StandardCharsets.UTF_8)));
        String authorization = "Authorization: Signature keyId=\"" + KEY_ID
                + "\",algorithm=\"hmac-sha256\",headers=\"date host (request-target)\",signature=\"" + signature + "\"";
        List<String> headers = new ArrayList<>(List.of(date, authorization));
        if (!prefix.isEmpty()) {
            headers.add("X-Forwarded-For: client.example, proxy.example");
            headers.add("X-Forwarded-Prefix: " + prefix);
        }
        rawClient.request("GET", scheme + "://" + authority + "/secured?", "HTTP/1.1", "ignored.example", headers, null);
        assertThat(rawClient.receive(), startsWith("HTTP/1.1 200 "));
        rawClient.request("GET", scheme + "://" + authority + "/secured", "HTTP/1.1", "ignored.example", headers, null);
        assertThat(rawClient.receive(), startsWith("HTTP/1.1 401 "));
        rawClient.request("GET", scheme + "://other.example/secured?", "HTTP/1.1", "ignored.example", headers, null);
        assertThat(rawClient.receive(), startsWith("HTTP/1.1 401 "));
    }

    @Test
    void absoluteFormRequiresSignedHostWithCustomRequiredHeaders(SocketHttpClient rawClient) {
        rawClient.request("GET", "http://localhost/secured", "HTTP/1.1", "ignored.example",
                          List.of("Date: " + DATE, "Authorization: " + signedAuthorizationHeader()), null);
        assertThat(rawClient.receive(), startsWith("HTTP/1.1 401 "));
    }

    @ParameterizedTest
    @CsvSource({
            "/secured, /app space, /app%20space/secured, 200",
            "http://example.org/secured, /app space, http://example.org/app%20space/secured, 200",
            "http://example.org, /app, http://example.org/app/, 501",
            "http://example.org?, /app, http://example.org/app/?, 501",
            "/admin/a%2Fb?x=1, /edge, /edge/admin/a%2Fb?x=1, 501",
            "/secured, /app%20space, /app%20space/secured, 200",
            "/secured, /app%2Fmount, /app%2Fmount/secured, 200",
            "http://example.org/secured, /app%2Fmount, http://example.org/app%2Fmount/secured, 200",
            "http://example.org?, /app%2Fmount, http://example.org/app%2Fmount/?, 501",
            "/secured, /app%2fmount, /app%2fmount/secured, 200",
            "/secured, /app%252Fmount, /app%252Fmount/secured, 200",
            "/secured, /app %2Fmount, /app%20%2Fmount/secured, 200",
            "/secured, /app%25mount, /app%25mount/secured, 200",
            "/secured, /app%, /app%25/secured, 200",
            "/secured, /app%2, /app%252/secured, 200",
            "/secured, /app%GG, /app%25GG/secured, 200",
            "/secured, /app%3F%23mount, /app%3F%23mount/secured, 200",
            "/secured, /app%2Fmount, /app/mount/secured, 401",
            "/secured, /app%2Fmount, /app%252Fmount/secured, 401",
            "/secured, /app%2Fmount, /app%2fmount/secured, 401",
            "/secured, /app%252Fmount, /app%2Fmount/secured, 401"
    })
    void trustedPrefixSignaturePreservesRawTarget(String target, String prefix, String signedTarget,
                                                  int status, SocketHttpClient rawClient) throws Exception {
        String signedString = "date: " + DATE + "\nhost: example.org\n(request-target): get " + signedTarget;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(HMAC_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = Base64.getEncoder().encodeToString(mac.doFinal(signedString.getBytes(StandardCharsets.UTF_8)));
        String authorization = "Authorization: Signature keyId=\"" + KEY_ID
                + "\",algorithm=\"hmac-sha256\",headers=\"date host (request-target)\",signature=\"" + signature + "\"";
        List<String> headers = List.of("Date: " + DATE, authorization,
                                       "X-Forwarded-For: client.example, proxy.example",
                                       "X-Forwarded-Prefix: " + prefix);
        rawClient.request("GET", target, "HTTP/1.1", "example.org", headers, null);
        assertThat(rawClient.receive(), startsWith("HTTP/1.1 " + status + " "));
        rawClient.request("GET", target, "HTTP/1.1", "example.org",
                          List.of("Date: " + DATE, authorization,
                                  "X-Forwarded-For: client.example, proxy.example",
                                  "X-Forwarded-Prefix: /different"), null);
        assertThat(rawClient.receive(), startsWith("HTTP/1.1 401 "));
    }

    @Test
    void forwardedPrefixPreservesAbsoluteFormHostRequirement(SocketHttpClient rawClient) {
        List<String> headers = List.of("Date: " + DATE,
                                       "Authorization: " + signedAuthorizationHeader("/external/secured"),
                                       "X-Forwarded-For: client.example, proxy.example",
                                       "X-Forwarded-Prefix: /external");
        rawClient.request("GET", "/secured", "HTTP/1.1", "one.example", headers, null);
        assertThat(rawClient.receive(), startsWith("HTTP/1.1 200 "));
        for (String authority : List.of("one.example", "two.example")) {
            rawClient.request("GET", "http://" + authority + "/secured", "HTTP/1.1", "ignored.example", headers, null);
            assertThat(rawClient.receive(), startsWith("HTTP/1.1 401 "));
        }
    }

    @ParameterizedTest
    @CsvSource({"CONNECT, example.org:443, ''", "CONNECT, 192.0.2.1:443, ''", "CONNECT, [2001:db8::1]:443, ''",
                "CONNECT, example.org:443, /external", "CONNECT, 192.0.2.1:443, /external",
                "CONNECT, [2001:db8::1]:443, /external", "OPTIONS, *, ''", "OPTIONS, *, /external"})
    void specialTargetSignaturesIgnoreForwardedPrefix(String method, String target, String prefix, SocketHttpClient rawClient)
            throws Exception {
        String signedString = "date: " + DATE + "\n(request-target): " + method.toLowerCase(Locale.ROOT) + " " + target;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(HMAC_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = Base64.getEncoder().encodeToString(mac.doFinal(signedString.getBytes(StandardCharsets.UTF_8)));
        String authorization = "Authorization: Signature keyId=\"" + KEY_ID
                + "\",algorithm=\"hmac-sha256\",headers=\"date (request-target)\",signature=\"" + signature + "\"";
        List<String> headers = new ArrayList<>(List.of("Date: " + DATE, authorization));
        if (!prefix.isEmpty()) {
            headers.add("X-Forwarded-For: client.example, proxy.example");
            headers.add("X-Forwarded-Prefix: " + prefix);
        }
        String host = method.equals("CONNECT") ? target : "example.org";
        rawClient.request(method, target, "HTTP/1.1", host, headers, null);
        assertThat(rawClient.receive(), startsWith("HTTP/1.1 501 "));
        String other = method.equals("CONNECT") ? target.replace(":443", ":8443") : "/secured";
        rawClient.request(method, other, "HTTP/1.1", host, headers, null);
        assertThat(rawClient.receive(), startsWith("HTTP/1.1 401 "));
    }

    private static String signedAuthorizationHeader() {
        return signedAuthorizationHeader("/secured");
    }

    private static String signedAuthorizationHeader(String path) {
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put("date", List.of(DATE));

        ProviderRequest request = mock(ProviderRequest.class);
        when(request.securityContext()).thenReturn(mock(SecurityContext.class));

        OutboundSecurityResponse response = httpSignProvider().outboundSecurity(
                request,
                SecurityEnvironment.builder()
                        .method("GET")
                        .path(path)
                        .targetUri(URI.create("http://localhost" + path))
                        .headers(headers)
                        .build(),
                EndpointConfig.create());

        assertThat(response.status().isSuccess(), is(true));
        return response.requestHeaders().get("Authorization").getFirst();
    }

    private static HttpSignProvider httpSignProvider() {
        SignedHeadersConfig signedHeaders = SignedHeadersConfig.builder()
                .defaultConfig(SignedHeadersConfig.HeadersConfig.create(List.of("date", REQUEST_TARGET)))
                .build();

        return HttpSignProvider.builder()
                .optional(false)
                .addAcceptHeader(HttpSignHeader.AUTHORIZATION)
                .inboundDateValidity(Duration.ZERO)
                .inboundRequiredHeaders(signedHeaders)
                .addInbound(InboundClientDefinition.builder(KEY_ID)
                                    .principalName("aSetOfTrustedServices")
                                    .hmacSecret(HMAC_SECRET)
                                    .build())
                .outbound(OutboundConfig.builder()
                                  .addTarget(OutboundTarget.builder("default")
                                                     .customObject(OutboundTargetDefinition.class,
                                                                   OutboundTargetDefinition.builder(KEY_ID)
                                                                           .header(HttpSignHeader.AUTHORIZATION)
                                                                           .hmacSecret(HMAC_SECRET)
                                                                           .signedHeaders(signedHeaders)
                                                                           .build())
                                                     .build())
                                  .build())
                .build();
    }
}
