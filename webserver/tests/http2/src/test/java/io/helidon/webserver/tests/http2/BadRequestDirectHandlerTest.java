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

import java.net.URI;
import java.util.stream.Stream;

import io.helidon.http.DirectHandler;
import io.helidon.http.HeaderName;
import io.helidon.http.HeaderNames;
import io.helidon.http.HttpException;
import io.helidon.http.Status;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.encoding.gzip.GzipEncoding;
import io.helidon.webclient.api.HttpClient;
import io.helidon.webclient.http1.Http1Client;
import io.helidon.webclient.http2.Http2Client;
import io.helidon.webclient.http2.Http2ClientProtocolConfig;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http.DirectHandlers;
import io.helidon.webserver.http.HttpRules;
import io.helidon.webserver.http2.Http2Config;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static io.helidon.common.testing.http.junit5.HttpHeaderMatcher.hasHeader;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

@ServerTest
class BadRequestDirectHandlerTest {
    private static final HeaderName HANDLER_HEADER = HeaderNames.create("X-Direct-Handler");
    private final URI uri;

    BadRequestDirectHandlerTest(URI uri) {
        this.uri = uri;
    }

    @SetUpServer
    static void server(WebServerConfig.Builder server) {
        DirectHandler handler = (request, eventType, status, headers, message) -> DirectHandler.TransportResponse.builder()
                .status(status)
                .headers(headers)
                .header(HANDLER_HEADER, eventType.name())
                .entity("custom " + eventType.name())
                .build();
        server.contentEncoding(ContentEncodingContext.builder()
                                       .addContentEncoding(GzipEncoding.create())
                                       .build())
                .directHandlers(DirectHandlers.builder()
                                        .addHandler(DirectHandler.EventType.BAD_REQUEST, handler)
                                        .addHandler(DirectHandler.EventType.OTHER, handler)
                                        .addHandler(DirectHandler.EventType.INTERNAL_ERROR, handler)
                                        .build())
                .addProtocol(Http2Config.create());
    }

    @SetUpRoute
    static void routing(HttpRules rules) {
        rules.post("/decode", (req, res) -> res.send(req.content().as(String.class)))
                .get("/http-400", (req, res) -> {
                    throw new HttpException("Bad input", Status.create(400, "Custom reason"));
                })
                .get("/http-415", (req, res) -> {
                    throw new HttpException("Unsupported input", Status.UNSUPPORTED_MEDIA_TYPE_415);
                })
                .get("/application-error", (req, res) -> {
                    throw new IllegalStateException("Application failure");
                });
    }

    static Stream<Arguments> errors() {
        return Stream.of(false, true).flatMap(http2 -> Stream.of(
                Arguments.of(http2, "/http-400", Status.BAD_REQUEST_400, DirectHandler.EventType.BAD_REQUEST),
                Arguments.of(http2, "/http-415", Status.UNSUPPORTED_MEDIA_TYPE_415, DirectHandler.EventType.OTHER),
                Arguments.of(http2, "/application-error", Status.INTERNAL_SERVER_ERROR_500,
                             DirectHandler.EventType.INTERNAL_ERROR)));
    }

    @ParameterizedTest(name = "HTTP/2={0}")
    @ValueSource(booleans = {false, true})
    void malformedEncodingUsesBadRequestHandler(boolean http2) {
        HttpClient<?> client = client(http2);
        try (var response = client.post("/decode")
                .header(HeaderNames.CONTENT_ENCODING, "gzip")
                .submit(new byte[] {1, 2, 3, 4})) {
            assertThat(response.status().code(), is(Status.BAD_REQUEST_400.code()));
            assertThat(response.headers(), hasHeader(HANDLER_HEADER, "BAD_REQUEST"));
            assertThat(response.as(String.class), is("custom BAD_REQUEST"));
        } finally {
            client.closeResource();
        }
    }

    @ParameterizedTest(name = "HTTP/2={0} {1}")
    @MethodSource("errors")
    void selectsHandlerForError(boolean http2, String path, Status status, DirectHandler.EventType eventType) {
        HttpClient<?> client = client(http2);
        try (var response = client.get(path).request()) {
            assertThat(response.status().code(), is(status.code()));
            assertThat(response.headers(), hasHeader(HANDLER_HEADER, eventType.name()));
            assertThat(response.as(String.class), is("custom " + eventType.name()));
        } finally {
            client.closeResource();
        }
    }

    private HttpClient<?> client(boolean http2) {
        if (http2) {
            return Http2Client.builder()
                    .baseUri(uri)
                    .protocolConfig(Http2ClientProtocolConfig.builder().priorKnowledge(true).build())
                    .shareConnectionCache(false)
                    .build();
        }
        return Http1Client.builder()
                .baseUri(uri)
                .shareConnectionCache(false)
                .build();
    }
}
