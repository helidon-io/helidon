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
package io.helidon.security.providers.httpsign;

import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.helidon.common.uri.UriPath;
import io.helidon.common.uri.UriQuery;
import io.helidon.security.EndpointConfig;
import io.helidon.security.OutboundSecurityResponse;
import io.helidon.security.Security;
import io.helidon.security.SecurityEnvironment;
import io.helidon.security.SecurityResponse;
import io.helidon.security.providers.common.OutboundConfig;
import io.helidon.security.providers.common.OutboundTarget;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.hamcrest.CoreMatchers.endsWith;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(10)
class OriginFormSignatureTest {
    @Test
    void outboundSignaturePreservesOriginFormAndRejectsReplay() {
        for (String target : List.of("/", "//", "///", "//?x=1", "//?", "//user@host/path?x=%2F")) {
            assertOriginFormSignature(target);
        }
    }

    @Test
    void malformedOriginFormIsRejected() {
        SecurityEnvironment environment = SecurityEnvironment.builder().requestedPath(rawPath("/invalid%"))
                .requestedQuery(rawQuery("/invalid%")).build();
        HttpSignature signature = new HttpSignature("key", "hmac-sha256", List.of("(request-target)"), false);
        assertThrows(IllegalArgumentException.class, () -> signature.getSignedString(null, environment));
        InboundClientDefinition client = InboundClientDefinition.builder("key").hmacSecret("secret").build();
        assertThat(signature.validate(environment, client, List.of("(request-target)"), Duration.ZERO),
                   is(Optional.of("Invalid request target")));
    }

    private static void assertOriginFormSignature(String target) {
        List<String> signedHeaders = List.of("date", "host", "(request-target)");
        OutboundTargetDefinition definition = OutboundTargetDefinition.builder("key")
                .hmacSecret("secret")
                .signedHeaders(SignedHeadersConfig.builder()
                                       .defaultConfig(SignedHeadersConfig.HeadersConfig.create(signedHeaders)).build())
                .build();
        HttpSignProvider provider = HttpSignProvider.builder()
                .outbound(OutboundConfig.builder()
                                  .addTarget(OutboundTarget.builder("signed")
                                                     .addHost("example.org")
                                                     .customObject(OutboundTargetDefinition.class, definition).build())
                                  .build())
                .build();
        Security security = Security.builder().disableTracing().addProvider(provider).build();
        SecurityEnvironment environment = SecurityEnvironment.builder()
                .targetUri(URI.create("http://example.org" + target))
                .requestedPath(rawPath(target)).requestedQuery(rawQuery(target))
                .header("host", "example.org")
                .build();
        OutboundSecurityResponse response = security.createContext("origin-form")
                .outboundClientBuilder()
                .outboundEnvironment(environment)
                .outboundEndpointConfig(EndpointConfig.create())
                .buildAndGet();
        assertThat(response.status(), is(SecurityResponse.SecurityStatus.SUCCESS));
        HttpSignature signature = HttpSignature.fromHeader(response.requestHeaders().get("Signature").get(0), false);
        assertThat(signature.validate(), is(Optional.empty()));
        Map<String, List<String>> headers = new HashMap<>(environment.headers());
        headers.putAll(response.requestHeaders());
        SecurityEnvironment inbound = SecurityEnvironment.builder()
                .targetUri(URI.create("http://example.org" + target))
                .requestedPath(rawPath(target)).requestedQuery(rawQuery(target)).headers(headers).build();
        assertThat(signature.getSignedString(null, inbound), endsWith("(request-target): get " + target));
        InboundClientDefinition client = InboundClientDefinition.builder("key").hmacSecret("secret").build();
        assertThat(signature.validate(inbound, client, signedHeaders, Duration.ZERO), is(Optional.empty()));
        SecurityEnvironment replay = SecurityEnvironment.builder()
                .targetUri(URI.create("http://example.org" + target + "changed"))
                .requestedPath(rawPath(target + "changed")).requestedQuery(rawQuery(target + "changed")).headers(headers).build();
        assertThat(signature.validate(replay, client, signedHeaders, Duration.ZERO), not(Optional.empty()));
    }
    private static UriPath rawPath(String target) {
        int query = target.indexOf('?');
        return UriPath.create(query < 0 ? target : target.substring(0, query));
    }

    private static Optional<UriQuery> rawQuery(String target) {
        int query = target.indexOf('?');
        return query < 0 ? Optional.empty() : Optional.of(UriQuery.create(target.substring(query + 1)));
    }

}
