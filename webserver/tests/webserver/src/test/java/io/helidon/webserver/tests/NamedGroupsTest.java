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

import java.io.UncheckedIOException;
import java.time.Duration;

import javax.net.ssl.SSLException;

import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.webclient.http1.Http1Client;
import io.helidon.webserver.WebServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class NamedGroupsTest {
    private static final Config CONFIG = Config.just(ConfigSources.classpath("namedGroupsConfig.yaml"));

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void configuredGroupsRestrictHandshake(boolean useNio) {
        assertHandshakePolicy(useNio, "server", "client", "classical-client");
    }

    @Test
    void hybridOnlyClientRejectsClassicalOnlyServer() {
        assertHandshakePolicy(true, "classical-server", "classical-client", "client");
    }

    @Test
    void blockingListenerRestrictsProtocolsWithoutNamedGroups() {
        assertHandshakePolicy(false, "tls13-server", "tls13-client", "tls12-client");
    }

    private static void assertHandshakePolicy(boolean useNio,
                                              String serverNode,
                                              String allowedClient,
                                              String rejectedClient) {
        WebServer server = WebServer.builder()
                .config(CONFIG.get(serverNode))
                .useNio(useNio)
                .shutdownHook(false)
                .routing(routing -> routing.get("/", (_, response) -> response.send("ok")))
                .build()
                .start();
        try {
            Http1Client allowed = client(server, allowedClient);
            Http1Client rejected = client(server, rejectedClient);
            try {
                assertThat(allowed.get().requestEntity(String.class), is("ok"));

                UncheckedIOException failure = assertThrows(UncheckedIOException.class, () -> rejected.get().request());
                assertThat(failure.getCause(), instanceOf(SSLException.class));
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
