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

import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import io.helidon.http.ForbiddenException;
import io.helidon.http.NotFoundException;
import io.helidon.http.Status;
import io.helidon.webclient.api.HttpClient;
import io.helidon.webclient.http1.Http1Client;
import io.helidon.webclient.http2.Http2Client;
import io.helidon.webclient.http2.Http2ClientProtocolConfig;
import io.helidon.webserver.WebServer;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.sameInstance;

class RoutingRequestLastExceptionTest {
    @ParameterizedTest(name = "http2={0}")
    @ValueSource(booleans = {false, true})
    void enclosingFilterSeesLastExceptionForEachRequest(boolean http2) throws InterruptedException {
        var rejected = new ForbiddenException("Rejected by filter");
        var replacement = new NotFoundException("Hidden resource");
        var handlerFailure = new IllegalStateException("Handler failed");
        var observations = new LinkedBlockingQueue<Optional<Throwable>>();
        var server = WebServer.builder().port(-1).routing(routing -> {
            routing.addFilter((chain, request, _) -> {
                chain.proceed();
                observations.add(request.lastException());
            });
            routing.addFilter((chain, request, _) -> {
                if (request.path().path().equals("/rejected")) {
                    throw rejected;
                }
                chain.proceed();
            });
            routing.error(ForbiddenException.class, (_, response, _) -> response.status(Status.UNAUTHORIZED_401).send());
            routing.error(IllegalArgumentException.class, (_, _, _) -> {
                throw replacement;
            });
            routing.error(NotFoundException.class, (_, _, _) -> {
                throw handlerFailure;
            });
            routing.get("/mapped", (_, _) -> {
                throw new IllegalArgumentException("Invalid argument");
            });
            routing.get("/failed", (_, _) -> {
                throw new NotFoundException("Missing resource");
            });
            routing.get("/unavailable", (_, response) -> response.status(Status.SERVICE_UNAVAILABLE_503).send());
            routing.get("/ok", (_, response) -> response.send());
        }).build().start();
        String uri = "http://localhost:" + server.port();
        HttpClient<?> client = http2
                ? Http2Client.builder().baseUri(uri)
                        .protocolConfig(Http2ClientProtocolConfig.builder().priorKnowledge(true).build()).build()
                : Http1Client.builder().baseUri(uri).build();
        try {
            assertResponse(client, "/rejected", Status.UNAUTHORIZED_401, observations, rejected);
            assertResponse(client, "/mapped", Status.NOT_FOUND_404, observations, replacement);
            assertResponse(client, "/failed", Status.NOT_FOUND_404, observations, handlerFailure);
            assertResponse(client, "/unavailable", Status.SERVICE_UNAVAILABLE_503, observations, null);
            assertResponse(client, "/ok", Status.OK_200, observations, null);
        } finally {
            client.closeResource();
            server.stop();
        }
    }

    private static void assertResponse(HttpClient<?> client,
                                       String path,
                                       Status status,
                                       BlockingQueue<Optional<Throwable>> observations,
                                       Throwable expected) throws InterruptedException {
        try (var response = client.get(path).request()) {
            assertThat(path, response.status(), is(status));
            response.entity().consume();
        }
        var observed = observations.poll(5, TimeUnit.SECONDS);
        assertThat("Enclosing filter resumed for " + path, observed, notNullValue());
        assertThat("Last exception for " + path, observed.orElse(null), sameInstance(expected));
    }
}
