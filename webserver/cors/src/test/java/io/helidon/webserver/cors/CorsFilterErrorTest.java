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

package io.helidon.webserver.cors;

import java.net.URI;

import io.helidon.http.HeaderNames;
import io.helidon.http.HttpException;
import io.helidon.http.Method;
import io.helidon.http.NotFoundException;
import io.helidon.http.Status;
import io.helidon.webclient.http1.Http1Client;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static io.helidon.http.Status.create;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

@ServerTest
class CorsFilterErrorTest {
    private final Http1Client client;
    private final URI uri;

    CorsFilterErrorTest(Http1Client client, URI uri) {
        this.client = client;
        this.uri = uri;
    }

    @SetUpServer
    static void server(WebServerConfig.Builder builder) {
        builder.featuresDiscoverServices(false).addFeature(CorsFeature.create());
    }

    @SetUpRoute
    static void routing(HttpRouting.Builder rules) {
        rules.addFilter((chain, request, response) -> {
            response.beforeSend(() -> response.headers().set(HeaderNames.create("x-existing-listener"), "present"));
            if (request.path().path().startsWith("/explicit/")) {
                chain.proceed();
                return;
            }
            int code = Integer.parseInt(request.path().path().substring(1));
            if (code == 404) {
                throw new NotFoundException("Synthetic missing downstream filter endpoint");
            }
            if (code >= 400) {
                throw new HttpException("Synthetic downstream filter rejection", create(code));
            }
            chain.proceed();
        }).options("/explicit/{code}", (request, response) ->
                response.status(create(Integer.parseInt(request.path().pathParameters().get("code")))).send())
                .options("/{code}", (request, response) ->
                response.status(create(Integer.parseInt(request.path().pathParameters().get("code")))).send());
    }

    @Test
    void registeredNotFoundHandlerPreservesItsDeliberateResponse() {
        var server = WebServer.builder().port(-1).featuresDiscoverServices(false).addFeature(CorsFeature.create())
                .routing(routing -> routing
                        .error(NotFoundException.class, (_, response, _) -> response.status(404).send("deliberate"))
                        .options("/", (_, _) -> {
                            throw new NotFoundException("Synthetic handled endpoint failure");
                        }))
                .build().start();
        try {
            var local = Http1Client.builder().baseUri("http://localhost:" + server.port()).build();
            try (var response = local.method(Method.OPTIONS)
                    .header(HeaderNames.ORIGIN, "https://example.com")
                    .header(HeaderNames.ACCESS_CONTROL_REQUEST_METHOD, "GET").request()) {
                assertThat(response.status(), is(Status.NOT_FOUND_404));
                assertThat(response.entity().as(String.class), is("deliberate"));
            }
        } finally {
            server.stop();
        }
    }

    @ParameterizedTest
    @CsvSource({"404", "403", "200"})
    void explicitPreflightResponseStatusIsPreserved(int status) {
        try (var response = client.method(Method.OPTIONS).path("/explicit/" + status)
                .header(HeaderNames.ORIGIN, "https://example.com")
                .header(HeaderNames.ACCESS_CONTROL_REQUEST_METHOD, "GET").request()) {
            assertThat(response.status().code(), is(status));
            assertThat(response.headers().first(HeaderNames.create("x-existing-listener")).orElseThrow(), is("present"));
            assertThat(response.headers().contains(HeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN), is(true));
            response.entity().consume();
        }
    }

    @ParameterizedTest
    @CsvSource({"true, 404, 200", "false, 404, 404", "true, 403, 403", "true, 500, 500",
                "true, 204, 204", "false, 204, 204"})
    void preflightFallbackPreservesOtherResponses(boolean preflight, int code, int expected) {
        var request = client.method(Method.OPTIONS).path("/" + code);
        if (preflight) {
            request.header(HeaderNames.ORIGIN, "https://example.com")
                    .header(HeaderNames.ACCESS_CONTROL_REQUEST_METHOD, "GET");
        }
        try (var response = request.request()) {
            assertThat(response.status().code(), is(expected));
            assertThat(response.headers().first(HeaderNames.create("x-existing-listener")).orElseThrow(), is("present"));
            if (preflight) {
                assertThat(response.headers().contains(HeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN), is(true));
            }
            response.entity().consume();
        }
    }

    @Test
    void sameOriginOptionsWithPreflightHeadersRetainsNotFound() {
        try (var response = client.method(Method.OPTIONS).path("/404")
                .header(HeaderNames.ORIGIN, uri.getScheme() + "://" + uri.getRawAuthority())
                .header(HeaderNames.ACCESS_CONTROL_REQUEST_METHOD, "GET").request()) {
            assertThat(response.status(), is(Status.NOT_FOUND_404));
            response.entity().consume();
        }
    }

}
