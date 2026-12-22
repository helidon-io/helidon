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

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.http.ForbiddenException;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.Method;
import io.helidon.http.NotFoundException;
import io.helidon.http.Status;
import io.helidon.webclient.api.HttpClient;
import io.helidon.webclient.http1.Http1Client;
import io.helidon.webclient.http2.Http2Client;
import io.helidon.webclient.http2.Http2ClientProtocolConfig;
import io.helidon.webserver.ErrorHandling;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.HttpRouting;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static io.helidon.common.testing.http.junit5.HttpHeaderMatcher.hasHeader;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

class CorsFilterErrorTest {
    @ParameterizedTest(name = "http2={0}, fromRoute={1}, writeResponse={2}, includeEntity={3}")
    @CsvSource({"false, false, false, false", "false, false, true, false",
                "false, true, false, false", "false, true, true, false",
                "true, false, false, false", "true, false, true, false",
                "true, true, false, false", "true, true, true, false",
                "false, false, false, true", "false, false, true, true",
                "true, false, false, true", "true, false, true, true"})
    void preflightSucceedsAndRegularRequestsHonorErrorHandler(boolean http2,
                                                            boolean fromRoute,
                                                            boolean writeResponse,
                                                            boolean includeEntity) {
        var config = config();
        var routing = HttpRouting.builder();
        routing.addFilter(new CorsHttpFilter(CorsValidator.create(config, WebServer.DEFAULT_SOCKET_NAME),
                                             WebServer.DEFAULT_SOCKET_NAME));
        if (fromRoute) {
            routing.any((_, _) -> {
                throw new ForbiddenException("Rejected by route");
            });
        } else {
            routing.addFilter((_, _, _) -> {
                throw new ForbiddenException("Rejected by filter");
            });
        }
        var invocations = new AtomicInteger();
        routing.error(ForbiddenException.class, (_, response, _) -> {
            invocations.incrementAndGet();
            if (writeResponse) {
                response.header(HeaderNames.create("X-Error-Mapping"), "not-found")
                        .status(Status.NOT_FOUND_404)
                        .send("Mapped to not found");
            } else {
                throw new NotFoundException("Mapped to not found")
                        .header(HeaderValues.create(HeaderNames.create("X-Error-Mapping"), "not-found"));
            }
        });
        var server = WebServer.builder().port(-1)
                .errorHandling(ErrorHandling.builder().includeEntity(includeEntity).build())
                .routing(routing).build().start();
        var client = client(server, http2);
        try {
            try (var response = client.method(Method.OPTIONS)
                    .header(HeaderNames.ORIGIN, "https://example.com")
                    .header(HeaderNames.ACCESS_CONTROL_REQUEST_METHOD, "GET")
                    .request()) {
                assertThat(response.status(), is(Status.OK_200));
                assertThat(response.headers().first(HeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN).orElseThrow(),
                           is("https://example.com"));
                response.entity().consume();
            }
            assertThat("A validated preflight completes before invoking application error handling", invocations.get(), is(0));
            for (var method : new Method[] {Method.OPTIONS, Method.GET}) {
                try (var response = client.method(method)
                        .header(HeaderNames.ORIGIN, "https://example.com")
                        .request()) {
                    assertThat(method.text(), response.status(), is(Status.NOT_FOUND_404));
                    assertThat(response.headers().first(HeaderNames.create("X-Error-Mapping")).orElseThrow(),
                               is("not-found"));
                    String body = response.entity().hasEntity() ? response.as(String.class) : "";
                    assertThat(body, is(writeResponse || includeEntity ? "Mapped to not found" : ""));
                }
            }
            assertThat("Each regular request invokes the error handler once", invocations.get(), is(2));
        } finally {
            client.closeResource();
            server.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void optionsHandlerRunsOnlyForOrdinaryOptions(boolean http2) {
        var invocations = new AtomicInteger();
        var server = WebServer.builder().port(-1)
                .featuresDiscoverServices(false)
                .clearFeatures()
                .addFeature(CorsFeature.create(config()))
                .routing(routing -> routing.options("/resource", (_, response) -> {
                    invocations.incrementAndGet();
                    response.status(Status.FORBIDDEN_403).send();
                }))
                .build().start();
        var client = client(server, http2);
        try {
            String origin = "https://example.com";
            try (var response = client.method(Method.OPTIONS).uri("/resource")
                    .header(HeaderNames.ORIGIN, origin)
                    .header(HeaderNames.ACCESS_CONTROL_REQUEST_METHOD, "GET")
                    .request()) {
                assertThat(response.status(), is(Status.OK_200));
                assertThat(response.headers(), hasHeader(HeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN, origin));
            }
            assertThat("A permitted preflight skips the OPTIONS handler", invocations.get(), is(0));
            try (var response = client.method(Method.OPTIONS).uri("/resource")
                    .header(HeaderNames.ORIGIN, origin)
                    .request()) {
                assertThat(response.status(), is(Status.FORBIDDEN_403));
            }
            assertThat("Ordinary OPTIONS invokes the handler once", invocations.get(), is(1));
        } finally {
            client.closeResource();
            server.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void permittedPreflightWithoutApplicationRouteSucceeds(boolean http2) {
        var server = WebServer.builder().port(-1)
                .featuresDiscoverServices(false)
                .clearFeatures()
                .addFeature(CorsFeature.create(config()))
                .build().start();
        var client = client(server, http2);
        try {
            try (var response = client.method(Method.OPTIONS)
                    .uri("/unmatched")
                    .header(HeaderNames.ORIGIN, "https://example.com")
                    .header(HeaderNames.ACCESS_CONTROL_REQUEST_METHOD, "GET")
                    .request()) {
                assertThat(response.status(), is(Status.OK_200));
                assertThat(response.headers().first(HeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN).orElseThrow(),
                           is("https://example.com"));
                response.entity().consume();
            }
        } finally {
            client.closeResource();
            server.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void downstreamFilterNotFoundAppliesToRegularRequests(boolean http2) {
        var config = config();
        var routing = HttpRouting.builder();
        routing.addFilter(new CorsHttpFilter(CorsValidator.create(config, WebServer.DEFAULT_SOCKET_NAME),
                                             WebServer.DEFAULT_SOCKET_NAME));
        routing.addFilter((_, _, _) -> {
            throw new NotFoundException("No endpoint");
        });
        routing.options("/*", (_, response) -> response.send());
        var server = WebServer.builder().port(-1).routing(routing).build().start();
        var client = client(server, http2);
        try {
            try (var response = client.method(Method.OPTIONS)
                    .header(HeaderNames.ORIGIN, "https://example.com")
                    .header(HeaderNames.ACCESS_CONTROL_REQUEST_METHOD, "GET")
                    .request()) {
                assertThat(response.status(), is(Status.OK_200));
                assertThat(response.headers().first(HeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN).orElseThrow(),
                           is("https://example.com"));
                response.entity().consume();
            }
            for (var method : new Method[] {Method.OPTIONS, Method.GET}) {
                try (var response = client.method(method)
                        .header(HeaderNames.ORIGIN, "https://example.com")
                        .request()) {
                    assertThat(method.text(), response.status(), is(Status.NOT_FOUND_404));
                    assertThat(response.headers().first(HeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN).orElseThrow(),
                               is("https://example.com"));
                    response.entity().consume();
                }
            }
        } finally {
            client.closeResource();
            server.stop();
        }
    }

    private static CorsConfig config() {
        return CorsConfig.builder().addDefaults(false)
                .addPath(path -> path.pathPattern("/*").clearAllowOrigins().addAllowOrigin("https://example.com")
                        .addAllowMethod(Method.GET).addAllowMethod(Method.OPTIONS))
                .buildPrototype();
    }

    private static HttpClient<?> client(WebServer server, boolean http2) {
        var uri = "http://localhost:" + server.port();
        return http2 ? Http2Client.builder().baseUri(uri).readTimeout(Duration.ofSeconds(5))
                .protocolConfig(Http2ClientProtocolConfig.builder().priorKnowledge(true).build())
                .build()
                : Http1Client.builder().baseUri(uri).readTimeout(Duration.ofSeconds(5)).build();
    }
}
