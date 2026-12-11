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

package io.helidon.webserver.tests;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.SocketException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

import io.helidon.common.tls.Tls;
import io.helidon.common.tls.TlsConfig;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.http.Status;
import io.helidon.webclient.http1.Http1Client;
import io.helidon.webserver.WebServer;

import org.hamcrest.Matcher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.anyOf;
import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class NamedGroupsTest {
    private static final Config CONFIG = Config.just(ConfigSources.classpath("namedGroupsConfig.yaml"));
    private static final String SERVER_CIPHER = "TLS_AES_256_GCM_SHA384";
    private static final String CLIENT_CIPHER = "TLS_AES_128_GCM_SHA256";

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void configuredGroupsRestrictHandshake(boolean useNio) throws Exception {
        assumeHybridGroupSupported();
        assertHandshakePolicy(useNio, "server", "client", "classical-client");
    }

    @Test
    void hybridOnlyClientRejectsClassicalOnlyServer() throws Exception {
        assumeHybridGroupSupported();
        assertHandshakePolicy(true, "classical-server", "classical-client", "client");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void classicalGroupsRestrictHandshake(boolean useNio) {
        assertHandshakePolicy(useNio, "classical-server", "classical-client", "secp256r1-client");
    }

    @Test
    void blockingListenerRestrictsProtocolsWithoutNamedGroups() {
        assertHandshakePolicy(false, "tls12-server", "tls12-client", "tls13-client");
        assertHandshakePolicy(false, "tls13-server", "tls13-client", "tls12-client");
    }

    @Test
    void blockingListenerRejectsExcludedCipherSuite() {
        assertHandshakePolicy(false, "aes128-server", "aes128-client", "aes256-client");
        assertHandshakePolicy(false, "aes256-server", "aes256-client", "aes128-client");
    }

    @Test
    void blockingListenerRequiresClientCertificate() {
        // The server can close the socket before the client reads the TLS alert.
        assertHandshakePolicy(false, "mtls-server", "mtls-client", "tls13-client",
                              anyOf(instanceOf(SSLException.class), instanceOf(SocketException.class)));
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void listenerUsesExpectedCipherSuiteOrder(boolean useNio, boolean explicitClientPreference) throws IOException {
        TlsConfig.Builder serverTls = Tls.builder()
                .config(CONFIG.get("tls13-server.tls"))
                .provider("SunJSSE")
                .enabledCipherSuites(List.of(SERVER_CIPHER, CLIENT_CIPHER));
        if (explicitClientPreference) {
            SSLParameters parameters = serverTls.buildPrototype().sslParameters().orElseThrow();
            parameters.setUseCipherSuitesOrder(false);
            serverTls.sslParameters(parameters);
        }

        Tls clientTls = Tls.builder()
                .config(CONFIG.get("tls13-client.tls"))
                .provider("SunJSSE")
                .build();
        WebServer server = WebServer.builder()
                .port(0)
                .tls(serverTls.build())
                .useNio(useNio)
                .shutdownHook(false)
                .routing(routing -> routing.get("/", (request, response) -> response.send("ok")))
                .build()
                .start();
        try {
            try (SSLSocket socket = (SSLSocket) clientTls.sslContext().getSocketFactory()
                    .createSocket("localhost", server.port())) {
                socket.setSoTimeout(5000);
                socket.setEnabledProtocols(new String[] {"TLSv1.3"});
                socket.setEnabledCipherSuites(new String[] {CLIENT_CIPHER, SERVER_CIPHER});
                socket.startHandshake();
                String expectedCipher = explicitClientPreference ? CLIENT_CIPHER : SERVER_CIPHER;
                assertThat(socket.getSession().getCipherSuite(), is(expectedCipher));
            }
        } finally {
            server.stop();
        }
    }

    private static void assumeHybridGroupSupported() throws Exception {
        SSLContext context = SSLContext.getInstance("TLS", "SunJSSE");
        context.init(null, null, null);
        String[] groups = context.getSupportedSSLParameters().getNamedGroups();
        assumeTrue(Arrays.stream(groups).anyMatch("X25519MLKEM768"::equalsIgnoreCase),
                   "SunJSSE must support X25519MLKEM768 for hybrid key exchange");
    }

    private static void assertHandshakePolicy(boolean useNio,
                                              String serverNode,
                                              String allowedClient,
                                              String rejectedClient) {
        assertHandshakePolicy(useNio, serverNode, allowedClient, rejectedClient, instanceOf(SSLException.class));
    }

    private static void assertHandshakePolicy(boolean useNio,
                                              String serverNode,
                                              String allowedClient,
                                              String rejectedClient,
                                              Matcher<Throwable> rejection) {
        WebServer server = WebServer.builder()
                .config(CONFIG.get(serverNode))
                .useNio(useNio)
                .shutdownHook(false)
                .routing(routing -> routing.get("/", (request, response) -> response.send("ok")))
                .build()
                .start();
        try {
            Http1Client allowed = client(server, allowedClient);
            Http1Client rejected = client(server, rejectedClient);
            try {
                try (var response = allowed.get().request()) {
                    assertThat(response.status(), is(Status.OK_200));
                    assertThat(response.as(String.class), is("ok"));
                }

                UncheckedIOException failure = assertThrows(UncheckedIOException.class, () -> {
                    try (var response = rejected.get().request()) {
                        throw new AssertionError("Request using the disallowed TLS policy returned HTTP " + response.status());
                    }
                });
                assertThat(failure.getCause(), rejection);
            } finally {
                allowed.closeResource();
                rejected.closeResource();
            }
        } finally {
            server.stop();
        }
    }

    private static Http1Client client(WebServer server, String node) {
        return Http1Client.builder()
                .config(CONFIG.get(node))
                .shareConnectionCache(false)
                .baseUri("https://localhost:" + server.port())
                .readTimeout(Duration.ofSeconds(5))
                .build();
    }
}
