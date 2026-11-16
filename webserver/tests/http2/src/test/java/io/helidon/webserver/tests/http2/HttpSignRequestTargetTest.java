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
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import io.helidon.common.configurable.AllowList;
import io.helidon.http.HeaderNames;
import io.helidon.http.Method;
import io.helidon.http.RequestedUriDiscoveryContext;
import io.helidon.http.Status;
import io.helidon.security.Security;
import io.helidon.security.SecurityContext;
import io.helidon.security.providers.httpsign.HttpSignHeader;
import io.helidon.security.providers.httpsign.HttpSignProvider;
import io.helidon.security.providers.httpsign.InboundClientDefinition;
import io.helidon.security.providers.httpsign.SignedHeadersConfig;
import io.helidon.webclient.http2.Http2Client;
import io.helidon.webclient.http2.Http2ClientProtocolConfig;
import io.helidon.webclient.http2.Http2ClientResponse;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.context.ContextFeature;
import io.helidon.webserver.http2.Http2Config;
import io.helidon.webserver.security.SecurityFeature;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static io.helidon.security.providers.httpsign.SignedHeadersConfig.REQUEST_TARGET;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

@ServerTest
class HttpSignRequestTargetTest {
    private static final String DATE = "Sun, 08 Jun 2014 18:32:30 GMT";
    private static final String KEY_ID = "myServiceKeyId";
    private static final String HMAC_SECRET = "MyPasswordForHmac";
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final Http2Client client;

    HttpSignRequestTargetTest(WebServer server) {
        client = Http2Client.builder()
                .baseUri("http://localhost:" + server.port())
                .protocolConfig(Http2ClientProtocolConfig.builder().priorKnowledge(true).build())
                .connectTimeout(TIMEOUT)
                .readTimeout(TIMEOUT)
                .shareConnectionCache(false)
                .build();
    }

    @SetUpServer
    static void setup(WebServerConfig.Builder server) {
        SignedHeadersConfig signedHeaders = SignedHeadersConfig.builder()
                .defaultConfig(SignedHeadersConfig.HeadersConfig.create(List.of("date", REQUEST_TARGET)))
                .build();
        HttpSignProvider provider = HttpSignProvider.builder()
                .optional(false)
                .addAcceptHeader(HttpSignHeader.AUTHORIZATION)
                .inboundDateValidity(Duration.ZERO)
                .inboundRequiredHeaders(signedHeaders)
                .addInbound(InboundClientDefinition.builder(KEY_ID)
                                    .principalName("aSetOfTrustedServices")
                                    .hmacSecret(HMAC_SECRET)
                                    .build())
                .build();

        server.host("localhost").featuresDiscoverServices(false)
                .requestedUriDiscoveryContext(RequestedUriDiscoveryContext.builder()
                                                      .enabled(true)
                                                      .addDiscoveryType(
                                                              RequestedUriDiscoveryContext.RequestedUriDiscoveryType.X_FORWARDED)
                                                      .trustedProxies(AllowList.builder().allowAll(true).build())
                                                      .build())
                .addFeature(ContextFeature.create())
                .addFeature(SecurityFeature.builder()
                                    .security(Security.builder().addProvider(provider).build())
                                    .build())
                .addProtocol(Http2Config.create())
                .routing(routing -> routing.any(SecurityFeature.authenticate())
                        .any((req, res) -> {
                            var environment = req.context().get(SecurityContext.class).orElseThrow().env();
                            res.status(Status.OK_200)
                                    .send(req.prologue().method().text() + "|" + req.prologue().uriPath().rawPath()
                                                  + "|" + environment.headers().get(Security.HEADER_ORIG_URI).getFirst());
                        }));
    }

    @AfterEach
    void cleanup() {
        client.closeResource();
    }

    @Test
    void getSignaturePreservesRawPathAndQueryWithForwardedPrefix() throws Exception {
        try (var response = request(Method.GET,
                                    "/admin/a%2Fb?role=reader&role=writer",
                                    "/edge",
                                    "/edge/admin/a%2Fb?role=reader&role=writer")) {
            assertThat(response.status(), is(Status.OK_200));
            assertThat(response.as(String.class),
                       is("GET|/admin/a%2Fb|/edge/admin/a%2Fb?role=reader&role=writer"));
        }
    }

    @ParameterizedTest
    @CsvSource({
            "/app space, /app%20space",
            "/app%20space, /app%20space",
            "/app%2Fmount, /app%2Fmount",
            "/app%2fmount, /app%2fmount",
            "/app%252Fmount, /app%252Fmount",
            "/app %2Fmount, /app%20%2Fmount",
            "/app%GG, /app%25GG"
    })
    void getSignaturePreservesPrefixEscapes(String prefix, String signedPrefix) throws Exception {
        String target = "/admin/a%2Fb?role=reader&role=writer";
        try (var response = request(Method.GET, target, prefix, signedPrefix + target)) {
            assertThat(response.status(), is(Status.OK_200));
        }
        try (var response = request(Method.GET, target, prefix, signedPrefix + target + "changed")) {
            assertThat(response.status(), is(Status.UNAUTHORIZED_401));
        }
    }

    @Test
    void getRejectsDecodedPathSignature() throws Exception {
        try (var response = request(Method.GET,
                                    "/admin/a%2Fb?role=reader&role=writer",
                                    "/edge",
                                    "/edge/admin/a/b?role=reader&role=writer")) {
            assertThat(response.status(), is(Status.UNAUTHORIZED_401));
        }
    }

    private Http2ClientResponse request(Method method, String path, String prefix, String signedTarget) throws Exception {
        String signedString = "date: " + DATE + "\n(request-target): "
                + method.text().toLowerCase(Locale.ROOT) + " " + signedTarget;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(HMAC_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = Base64.getEncoder().encodeToString(mac.doFinal(signedString.getBytes(StandardCharsets.UTF_8)));
        String authorization = "Signature keyId=\"" + KEY_ID
                + "\",algorithm=\"hmac-sha256\",headers=\"date (request-target)\",signature=\"" + signature + "\"";

        return client.method(method)
                .uri(path)
                .skipUriEncoding(true)
                .header(HeaderNames.DATE, DATE)
                .header(HeaderNames.AUTHORIZATION, authorization)
                .header(HeaderNames.X_FORWARDED_FOR, "client.example, proxy.example")
                .header(HeaderNames.X_FORWARDED_PREFIX, prefix)
                .request();
    }
}
