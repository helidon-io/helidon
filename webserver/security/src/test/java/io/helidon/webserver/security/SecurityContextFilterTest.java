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

import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.http.HeaderNames;
import io.helidon.http.ServerRequestHeaders;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.security.Security;
import io.helidon.webclient.http1.Http1Client;
import io.helidon.webclient.http1.Http1ClientResponse;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.context.ContextFeature;
import io.helidon.webserver.http.HttpRequest;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class SecurityContextFilterTest {
    @Test
    void testRequestHeadersCopiedCaseInsensitive() {
        WritableHeaders<?> writableHeaders = WritableHeaders.create();
        writableHeaders.set(HeaderNames.HOST, "example.org:8080");
        writableHeaders.set(HeaderNames.DATE, "Sun, 08 Jun 2014 18:32:30 GMT");
        ServerRequestHeaders requestHeaders = ServerRequestHeaders.create(writableHeaders);
        HttpRequest request = mock(HttpRequest.class);
        when(request.headers()).thenReturn(requestHeaders);

        Map<String, List<String>> headers = SecurityContextFilter.headers(request);

        assertThat(headers.get("host"), is(List.of("example.org:8080")));
        assertThat(headers.get("DATE"), is(List.of("Sun, 08 Jun 2014 18:32:30 GMT")));
        verify(request).headers();
        verifyNoMoreInteractions(request);
    }

    @Test
    void sharedHandlerUsesDefaultsFromEachListener() {
        Config config = Config.just(ConfigSources.classpath("security-application.yaml"));
        Security security = Security.builder(config.get("security"))
                .tracingEnabled(false)
                .build();
        SecurityHandler sharedHandler = SecurityFeature.enforce();

        WebServer publicServer = serverWithDefaults(security, SecurityFeature.enforce(), sharedHandler);
        try {
            WebServer adminServer = serverWithDefaults(security, SecurityFeature.rolesAllowed("admin"), sharedHandler);
            try {
                Http1Client publicClient = Http1Client.builder()
                        .baseUri("http://localhost:" + publicServer.port())
                        .servicesDiscoverServices(false)
                        .build();
                try {
                    Http1Client adminClient = Http1Client.builder()
                            .baseUri("http://localhost:" + adminServer.port())
                            .servicesDiscoverServices(false)
                            .build();
                    try {
                        try (Http1ClientResponse response = adminClient.get("/control").request()) {
                            assertThat(response.status(), is(Status.UNAUTHORIZED_401));
                        }
                        try (Http1ClientResponse response = publicClient.get("/shared").request()) {
                            assertThat(response.status(), is(Status.OK_200));
                        }
                        try (Http1ClientResponse response = adminClient.get("/shared").request()) {
                            assertThat(response.status(), is(Status.UNAUTHORIZED_401));
                        }
                        try (Http1ClientResponse response = publicClient.get("/shared").request()) {
                            assertThat(response.status(), is(Status.OK_200));
                        }
                    } finally {
                        adminClient.closeResource();
                    }
                } finally {
                    publicClient.closeResource();
                }
            } finally {
                adminServer.stop();
            }
        } finally {
            publicServer.stop();
        }
    }

    private static WebServer serverWithDefaults(Security security, SecurityHandler defaults, SecurityHandler sharedHandler) {
        return WebServer.builder()
                .host("localhost")
                .port(0)
                .shutdownHook(false)
                .featuresDiscoverServices(false)
                .addFeature(ContextFeature.create())
                .addFeature(SecurityFeature.builder()
                                    .security(security)
                                    .defaults(defaults)
                                    .build())
                .routing(routing -> routing
                        .get("/control", SecurityHandler.builder().build(), (req, res) -> res.send())
                        .get("/shared", sharedHandler, (req, res) -> res.send()))
                .build()
                .start();
    }
}
