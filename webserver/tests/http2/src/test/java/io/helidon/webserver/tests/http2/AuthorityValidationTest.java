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
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.http.HeaderNames;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.FlowControl;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http2.Http2Config;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;
import io.helidon.webserver.testing.junit5.http2.Http2TestClient;
import io.helidon.webserver.testing.junit5.http2.Http2TestConnection;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static io.helidon.http.Method.GET;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;

@ServerTest
class AuthorityValidationTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final AtomicInteger REJECTED_ROUTE_INVOCATIONS = new AtomicInteger();

    @SetUpServer
    static void setupServer(WebServerConfig.Builder server) {
        server.addProtocol(Http2Config.builder().build());
    }

    @SetUpRoute
    static void routing(HttpRouting.Builder routing) {
        routing.get("/rejected", (req, res) -> {
            REJECTED_ROUTE_INVOCATIONS.incrementAndGet();
            res.send(req.authority());
        });
        routing.get("/accepted", (req, res) -> res.send(req.authority() + "|"
                                                               + req.headers().get(HeaderNames.HOST).get()));
        routing.get("/requested-uri", (req, res) -> res.send(req.requestedUri().authority()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"victim.example\r\ninjected", "victim.example\0injected", "admin@victim.example",
            "victim.example/path", "victim.example:not-a-port", "[::1]bad"})
    void rejectsMalformedAuthority(String authority, Http2TestClient client) {
        Http2Headers headers = Http2Headers.create(WritableHeaders.create())
                .method(GET)
                .scheme("http")
                .path("/rejected")
                .authority(authority);

        assertRejected(client, headers);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http\r\ninjected", "http\0injected", "1http", "http\u00e9", "\u00e9http"})
    void rejectsMalformedScheme(String scheme, Http2TestClient client) {
        Http2Headers headers = Http2Headers.create(WritableHeaders.create())
                .method(GET)
                .scheme(scheme)
                .path("/rejected")
                .authority("victim.example");

        assertRejected(client, headers);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http\r\ninjected", "http\u00e9", "\u00e9http"})
    void rejectsMalformedSchemeWithUserInfo(String scheme, Http2TestClient client) {
        Http2Headers headers = Http2Headers.create(WritableHeaders.create())
                .method(GET)
                .scheme(scheme)
                .path("/rejected")
                .authority("admin@victim.example");

        assertRejected(client, headers);
    }

    @ParameterizedTest
    @ValueSource(strings = {"admin@victim.example", "victim.example/path", "victim.example:not-a-port"})
    void rejectsMalformedHostWithoutAuthority(String host, Http2TestClient client) {
        WritableHeaders<?> httpHeaders = WritableHeaders.create();
        Http2Headers headers = Http2Headers.create(httpHeaders)
                .method(GET)
                .scheme("http")
                .path("/rejected");
        httpHeaders.add(HeaderNames.HOST, host);

        assertThat(headers.authority(), is(nullValue()));
        assertRejected(client, headers);
    }

    @Test
    void rejectsHostUserInfoForNonHttpScheme(Http2TestClient client) {
        WritableHeaders<?> httpHeaders = WritableHeaders.create();
        Http2Headers headers = Http2Headers.create(httpHeaders)
                .method(GET)
                .scheme("ftp")
                .path("/rejected");
        httpHeaders.add(HeaderNames.HOST, "admin@victim.example");

        assertThat(headers.authority(), is(nullValue()));
        assertRejected(client, headers);
    }

    @Test
    void rejectsHostUserInfoEvenWithAuthorityForNonHttpScheme(Http2TestClient client) {
        WritableHeaders<?> httpHeaders = WritableHeaders.create();
        Http2Headers headers = Http2Headers.create(httpHeaders)
                .method(GET)
                .scheme("ftp")
                .path("/rejected")
                .authority("admin@victim.example");
        httpHeaders.add(HeaderNames.HOST, "admin@victim.example");

        assertRejected(client, headers);
    }

    @Test
    void acceptsValidHostWithoutAuthority(Http2TestClient client) {
        WritableHeaders<?> httpHeaders = WritableHeaders.create();
        Http2Headers headers = Http2Headers.create(httpHeaders)
                .method(GET)
                .scheme("http")
                .path("/accepted");
        httpHeaders.add(HeaderNames.HOST, "victim.example");

        assertThat(headers.authority(), is(nullValue()));
        assertAccepted(client, headers, "victim.example|victim.example");
    }

    @Test
    void emptyAuthorityPortDoesNotBreakRequestedUri(Http2TestClient client) {
        Http2Headers headers = Http2Headers.create(WritableHeaders.create())
                .method(GET)
                .scheme("http")
                .path("/requested-uri")
                .authority("victim.example:");

        assertAccepted(client, headers, "victim.example:80");
    }

    @Test
    void emptyIpv6AuthorityPortDoesNotBreakRequestedUri(Http2TestClient client) {
        Http2Headers headers = Http2Headers.create(WritableHeaders.create())
                .method(GET)
                .scheme("http")
                .path("/requested-uri")
                .authority("[::1]:");

        assertAccepted(client, headers, "[::1]:80");
    }

    @Test
    void emptyHostPortDoesNotBreakRequestedUri(Http2TestClient client) {
        WritableHeaders<?> httpHeaders = WritableHeaders.create();
        Http2Headers headers = Http2Headers.create(httpHeaders)
                .method(GET)
                .scheme("http")
                .path("/requested-uri");
        httpHeaders.add(HeaderNames.HOST, "victim.example:");

        assertThat(headers.authority(), is(nullValue()));
        assertAccepted(client, headers, "victim.example:80");
    }

    @Test
    void emptyIpv6HostPortDoesNotBreakRequestedUri(Http2TestClient client) {
        WritableHeaders<?> httpHeaders = WritableHeaders.create();
        Http2Headers headers = Http2Headers.create(httpHeaders)
                .method(GET)
                .scheme("http")
                .path("/requested-uri");
        httpHeaders.add(HeaderNames.HOST, "[::1]:");

        assertThat(headers.authority(), is(nullValue()));
        assertAccepted(client, headers, "[::1]:80");
    }

    @ParameterizedTest
    @CsvSource({
            "victim.example:, victim.example:, victim.example:80",
            "victim.example:, victim.example, victim.example:80",
            "victim.example, victim.example:, victim.example:80",
            "victim.example:, victim.example:80, victim.example:80",
            "xn--9ca.example:, xn--9ca.example, xn--9ca.example:80",
            "xn--9ca.example:, xn--9ca.example:80, xn--9ca.example:80",
            "[::1]:, [::1]:, [::1]:80",
            "[::1]:, [::1], [::1]:80",
            "[::1]:80, [::1]:, [::1]:80"
    })
    void acceptsMatchingEmptyAuthorityAndHostPorts(String authority,
                                                   String host,
                                                   String expected,
                                                   Http2TestClient client) {
        WritableHeaders<?> httpHeaders = WritableHeaders.create();
        Http2Headers headers = Http2Headers.create(httpHeaders)
                .method(GET)
                .scheme("http")
                .path("/requested-uri")
                .authority(authority);
        httpHeaders.add(HeaderNames.HOST, host);

        assertAccepted(client, headers, expected);
    }

    @ParameterizedTest
    @CsvSource({"victim.example:80, victim.example:80:", "[::1]:80, [::1]:80:"})
    void rejectsHostWithPortAndTrailingColon(String authority, String host, Http2TestClient client) {
        WritableHeaders<?> httpHeaders = WritableHeaders.create();
        Http2Headers headers = Http2Headers.create(httpHeaders)
                .method(GET)
                .scheme("http")
                .path("/rejected")
                .authority(authority);
        httpHeaders.add(HeaderNames.HOST, host);

        assertRejected(client, headers);
    }

    @ParameterizedTest
    @CsvSource({
            "xn--9ca.example:, é.example",
            "xn--9ca.example, é.example",
            "xn--9ca.example:80, é.example",
            "xn--9ca.example:, é.example:80"
    })
    void rejectsNonAsciiHostWithAuthority(String authority, String host, Http2TestClient client) {
        WritableHeaders<?> httpHeaders = WritableHeaders.create();
        Http2Headers headers = Http2Headers.create(httpHeaders)
                .method(GET)
                .scheme("http")
                .path("/rejected")
                .authority(authority);
        httpHeaders.add(HeaderNames.HOST, host);

        assertRejected(client, headers);
    }

    @Test
    void rejectsOverflowingAuthorityPort(Http2TestClient client) {
        Http2Headers headers = Http2Headers.create(WritableHeaders.create())
                .method(GET)
                .scheme("http")
                .path("/rejected")
                .authority("victim.example:2147483648");

        assertRejected(client, headers);
    }

    @ParameterizedTest
    @ValueSource(strings = {"victim.example", "victim.example:8080", "[2001:db8::1]:8443"})
    void acceptsValidAuthority(String authority, Http2TestClient client) {
        Http2Headers headers = Http2Headers.create(WritableHeaders.create())
                .method(GET)
                .scheme("http")
                .path("/accepted")
                .authority(authority);

        assertAccepted(client, headers, authority + "|" + authority);
    }

    private static void assertAccepted(Http2TestClient client, Http2Headers headers, String expectedBody) {
        try (Http2TestConnection connection = client.createConnection()) {
            connection.writer().writeHeaders(headers,
                                             1,
                                             Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                             FlowControl.Outbound.NOOP);
            connection.assertSettings(TIMEOUT);
            connection.assertWindowsUpdate(0, TIMEOUT);
            connection.assertSettings(TIMEOUT);

            assertThat(connection.assertHeaders(1, TIMEOUT).status(), is(Status.OK_200));
            Http2FrameData data = connection.assertNextFrame(Http2FrameType.DATA, TIMEOUT);
            assertThat(new String(data.data().readBytes(), StandardCharsets.UTF_8), is(expectedBody));
        }
    }

    private static void assertRejected(Http2TestClient client, Http2Headers headers) {
        int routeInvocations = REJECTED_ROUTE_INVOCATIONS.get();
        try (Http2TestConnection connection = client.createConnection()) {
            connection.writer().writeHeaders(headers,
                                             1,
                                             Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                             FlowControl.Outbound.NOOP);
            connection.assertSettings(TIMEOUT);
            connection.assertWindowsUpdate(0, TIMEOUT);
            connection.assertSettings(TIMEOUT);

            Http2FrameData frame = connection.assertNextFrame(Http2FrameType.RST_STREAM, TIMEOUT);
            assertThat(Http2RstStream.create(frame.data()).errorCode(), is(Http2ErrorCode.PROTOCOL));
            assertThat(REJECTED_ROUTE_INVOCATIONS.get(), is(routeInvocations));

            Http2Headers valid = Http2Headers.create(WritableHeaders.create())
                    .method(GET)
                    .scheme("http")
                    .path("/accepted")
                    .authority("victim.example");
            connection.writer().writeHeaders(valid,
                                             3,
                                             Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                             FlowControl.Outbound.NOOP);
            assertThat(ResetPingSupport.headers(connection, 3, TIMEOUT).status(), is(Status.OK_200));
        }
    }
}
