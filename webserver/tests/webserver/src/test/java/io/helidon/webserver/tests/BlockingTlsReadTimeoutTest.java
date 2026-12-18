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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import javax.net.ssl.SSLSocket;

import io.helidon.common.socket.SocketOptions;
import io.helidon.common.tls.Tls;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.http.Status;
import io.helidon.webserver.WebServer;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BlockingTlsReadTimeoutTest {
    private static final Config CONFIG = Config.just(ConfigSources.classpath("namedGroupsConfig.yaml"));

    @Test
    void firstApplicationReadTimesOutAfterHandshake() throws Exception {
        WebServer server = server();
        try (var socket = clientSocket(server)) {
            socket.startHandshake();
            assertThat("server closed after its first application read timed out", socket.getInputStream().read(), is(-1));
        } finally {
            server.stop();
        }
    }

    @Test
    void establishedTlsConnectionCanWaitForAnotherRequest() throws IOException {
        WebServer server = server();
        try (var socket = clientSocket(server)) {
            var parameters = socket.getSSLParameters();
            parameters.setApplicationProtocols(new String[] {"http/1.1"});
            socket.setSSLParameters(parameters);
            socket.startHandshake();
            assertThat(socket.getApplicationProtocol(), is("http/1.1"));
            var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            request(socket, reader);
            socket.setSoTimeout(3000);
            assertThrows(SocketTimeoutException.class, reader::readLine);
            socket.setSoTimeout(10000);
            request(socket, reader);
        } finally {
            server.stop();
        }
    }

    private static void request(SSLSocket socket, BufferedReader reader) throws IOException {
        socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        assertThat(reader.readLine(), startsWith("HTTP/1.1 204"));
        String header;
        do {
            header = reader.readLine();
            assertThat("complete response headers", header, notNullValue());
        } while (!header.isEmpty());
    }

    private static WebServer server() {
        return WebServer.builder()
                .port(0)
                .useNio(false)
                .tls(Tls.builder().config(CONFIG.get("tls13-server.tls")))
                .connectionOptions(SocketOptions.builder().readTimeout(Duration.ofSeconds(2)))
                .idleConnectionTimeout(Duration.ofMinutes(5))
                .routing(routing -> routing.get("/", (_, response) -> response.status(Status.NO_CONTENT_204).send()))
                .build()
                .start();
    }

    private static SSLSocket clientSocket(WebServer server) throws IOException {
        Tls client = Tls.builder().config(CONFIG.get("tls13-client.tls")).build();
        var socket = (SSLSocket) client.sslContext().getSocketFactory().createSocket("localhost", server.port());
        socket.setSoTimeout(10000);
        return socket;
    }
}
