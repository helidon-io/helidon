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

import java.time.Duration;
import java.util.List;

import io.helidon.common.configurable.Resource;
import io.helidon.common.pki.Keys;
import io.helidon.common.tls.Tls;
import io.helidon.http.Status;
import io.helidon.webclient.api.ConnectionKey;
import io.helidon.webclient.api.DefaultDnsResolver;
import io.helidon.webclient.api.DnsAddressLookup;
import io.helidon.webclient.api.Proxy;
import io.helidon.webclient.api.TcpClientConnection;
import io.helidon.webclient.api.WebClient;
import io.helidon.webclient.http2.Http2Client;
import io.helidon.webclient.http2.Http2ClientRequest;
import io.helidon.webclient.http2.Http2ClientResponse;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

@ServerTest
@Timeout(30)
class RequestSchemeTest {
    private final int tlsPort;
    private final Tls clientTls;

    RequestSchemeTest(WebServer server) {
        tlsPort = server.port("https");
        clientTls = Tls.builder()
                .trust(trust -> trust.keystore(store -> store.passphrase("password")
                        .trustStore(true).keystore(Resource.create("client.p12"))))
                .build();
    }

    @SetUpServer
    static void server(WebServerConfig.Builder server) {
        Keys keys = Keys.builder()
                .keystore(store -> store.passphrase("password").keystore(Resource.create("server.p12")))
                .build();
        server.host("localhost").featuresDiscoverServices(false)
                .putSocket("https", socket -> socket.host("localhost")
                        .tls(Tls.builder().privateKey(keys).privateKeyCertChain(keys).build()));
    }

    @SetUpRoute("https")
    static void routing(HttpRouting.Builder routing) {
        routing.get("/scheme", (req, res) -> res.send(req.isSecure() + "|" + req.requestedUri().toUri()));
    }

    @ParameterizedTest
    @CsvSource({"http, 80", "http, 443", "https, 80", "https, 443"})
    void requestedUriUsesRequestSchemeOverTls(String scheme, int authorityPort) {
        String uri = scheme + "://example.org:" + authorityPort + "/scheme";
        Reply reply = request(uri);

        assertThat(reply.status(), is(Status.OK_200));
        assertThat(reply.body(), is("true|" + uri));
    }

    private Reply request(String uri) {
        ConnectionKey key = ConnectionKey.create("https", "localhost", tlsPort, clientTls,
                                                 DefaultDnsResolver.create(), DnsAddressLookup.defaultLookup(), Proxy.noProxy());
        WebClient client = WebClient.builder().readTimeout(Duration.ofSeconds(10)).build();
        TcpClientConnection connection = TcpClientConnection.create(client, key, List.of(Http2Client.PROTOCOL_ID),
                                                                    _ -> false, _ -> { });
        try {
            connection.connect();
            assertThat(connection.helidonSocket().protocol(), is(Http2Client.PROTOCOL_ID));
            Http2ClientRequest request = Http2Client.create().get().uri(uri).priorKnowledge(true)
                    .tls(Tls.builder().enabled(false).build()).connection(connection);
            try (Http2ClientResponse response = request.request()) {
                return new Reply(response.status(), response.as(String.class));
            }
        } finally {
            connection.closeResource();
        }
    }

    private record Reply(Status status, String body) {
    }
}
