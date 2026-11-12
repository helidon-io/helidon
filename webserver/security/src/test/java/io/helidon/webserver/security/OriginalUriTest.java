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

import java.util.List;
import java.util.Map;

import io.helidon.http.HeaderNames;
import io.helidon.security.Security;
import io.helidon.security.SecurityContext;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.testing.junit5.DirectClient;
import io.helidon.webserver.testing.junit5.RoutingTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

@RoutingTest
class OriginalUriTest {
    private static final String TRUSTED_URI = "/trusted%20original?value=a%26b";

    private final DirectClient client;

    OriginalUriTest(DirectClient client) {
        this.client = client;
    }

    @SetUpServer
    static void server(WebServerConfig.Builder builder) {
        builder.featuresDiscoverServices(false);
    }

    @SetUpRoute
    static void routing(HttpRouting.Builder routing) {
        // Rule 0.1 / Rule 1.5: Java 21 requires a named unused filter response parameter.
        routing.addFilter((chain, request, response) -> {
            if (request.path().path().equals("/trusted")) {
                request.context().register(SecurityHttpFeature.CONTEXT_ADD_HEADERS,
                                           Map.of(Security.HEADER_ORIG_URI, List.of(TRUSTED_URI)));
            }
            chain.proceed();
        });
        // Run the trusted context filter before security registers the environment.
        routing.addFeature(SecurityFeature.builder().security(Security.builder().build()).weight(0).build().routingFeature())
                .get((request, response) -> {
                    var headers = request.context().get(SecurityContext.class).orElseThrow().env().headers();
                    String custom = headers.getOrDefault("X-Custom", List.of("missing")).getFirst();
                    response.send(headers.get(Security.HEADER_ORIG_URI).getFirst() + "|" + custom);
                });
    }

    @Test
    void originalUriComesFromRequest() {
        String path = "/unit%20test?next=%2Fhome&value=a%26b%3Dc";
        for (String header : List.of(Security.HEADER_ORIG_URI, "x_orig_uri_header", "X_Orig_Uri_Header")) {
            String response = client.get("/unit test")
                    .queryParam("value", "a&b=c")
                    .queryParam("next", "/home")
                    .header(HeaderNames.create(header), "//example.com/untrusted", "https://example.com/another")
                    .header(HeaderNames.create("X-Custom"), "preserved")
                    .request()
                    .as(String.class);
            assertThat(header, response, is(path + "|preserved"));
        }
    }

    @Test
    void trustedOriginalUriOverrideIsPreserved() {
        String response = client.get("/trusted")
                .header(HeaderNames.create("x_orig_uri_header"), "//example.com/untrusted")
                .request()
                .as(String.class);
        assertThat(response, is(TRUSTED_URI + "|missing"));
    }
}
