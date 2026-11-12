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

import java.time.Duration;
import java.util.List;
import java.util.Map;

import io.helidon.common.configurable.AllowList;
import io.helidon.common.testing.http.junit5.SocketHttpClient;
import io.helidon.http.HeaderNames;
import io.helidon.http.Method;
import io.helidon.http.RequestedUriDiscoveryContext;
import io.helidon.http.Status;
import io.helidon.security.Security;
import io.helidon.security.SecurityContext;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.context.ContextFeature;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpServer;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

@ServerTest
class OriginalUriProxyTest {
    private static final String HOST = "127.0.0.1";

    private final int port;

    OriginalUriProxyTest(WebServer server) {
        this.port = server.port();
    }

    @SetUpServer
    static void setup(WebServerConfig.Builder server) {
        var discovery = RequestedUriDiscoveryContext.builder()
                .addDiscoveryType(RequestedUriDiscoveryContext.RequestedUriDiscoveryType.X_FORWARDED)
                .trustedProxies(AllowList.builder().addAllowed(HOST).addAllowed("proxy.example").build())
                .build();
        server.host(HOST)
                .featuresDiscoverServices(false)
                .requestedUriDiscoveryContext(discovery)
                .addFeature(ContextFeature.create())
                .addFeature(SecurityFeature.builder().security(Security.builder().build()).build())
                .routing(routing -> routing.get((request, response) -> response
                        .header(Security.HEADER_ORIG_URI,
                                request.context().get(SecurityContext.class).orElseThrow()
                                        .env().headers().get(Security.HEADER_ORIG_URI).getFirst())
                        .send()));
    }

    @Test
    void trustedPrefixPreservesRawPathAndQuery() throws Exception {
        var targets = Map.of("/protected", "/app/protected",
                             "/a%2Fb?", "/app/a%2Fb?",
                             "/a%2Fb?value=a%26b", "/app/a%2Fb?value=a%26b",
                             "/one/../protected;part=a%2Fb?", "/app/one/../protected;part=a%2Fb?",
                             "http://example.com/a%2Fb?", "/app/a%2Fb?",
                             "http://example.com?", "/app/?",
                             "/", "/app/");
        for (var target : targets.entrySet()) {
            assertOriginalUri(target.getKey(),
                              List.of("X-Forwarded-For: client.example,proxy.example", "X-Forwarded-Prefix: /app",
                                      "X_Orig_Uri_Header: /untrusted"),
                              target.getValue());
        }
    }

    @Test
    void trustedPrefixIsEncodedWithoutReencodingRequestPath() throws Exception {
        assertOriginalUri("/a%2Fb?",
                          List.of("X-Forwarded-For: client.example,proxy.example", "X-Forwarded-Prefix: /app space"),
                          "/app%20space/a%2Fb?");
    }

    @Test
    void untrustedProxyChainCannotAddPrefix() throws Exception {
        for (String chain : List.of("client.example", "client.example,untrusted.example")) {
            assertOriginalUri("/a%2Fb?", List.of("X-Forwarded-For: " + chain, "X-Forwarded-Prefix: /untrusted"), "/a%2Fb?");
        }
        assertOriginalUri("/a%2Fb?", List.of("X-Forwarded-Prefix: /untrusted"), "/a%2Fb?");
    }

    private void assertOriginalUri(String target, List<String> headers, String expected) throws Exception {
        try (SocketHttpClient client = SocketHttpClient.create(HOST, port, Duration.ofSeconds(5))) {
            String response = client.sendAndReceive(Method.GET, target, null, headers);
            assertThat(target, SocketHttpClient.statusFromResponse(response), is(Status.OK_200));
            assertThat(target, SocketHttpClient.headersFromResponse(response)
                    .get(HeaderNames.create(Security.HEADER_ORIG_URI)).get(), is(expected));
        }
    }
}
