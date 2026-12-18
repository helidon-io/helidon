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

package io.helidon.webclient.tests;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;

import io.helidon.common.configurable.Resource;
import io.helidon.common.pki.Keys;
import io.helidon.common.tls.Tls;
import io.helidon.http.Status;
import io.helidon.webclient.api.DnsAddressLookup;
import io.helidon.webclient.api.Proxy;
import io.helidon.webclient.http1.Http1Client;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

class CloseDelimitedHttpsGzipTest {
    @Test
    void readsGzipResponseUntilOrderlyTlsClosure() throws Exception {
        String entity = "A complete gzip response delimited by TLS closure";
        var compressed = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(compressed)) {
            gzip.write(entity.getBytes(StandardCharsets.UTF_8));
        }
        Keys keys = Keys.builder()
                .keystore(store -> store
                        .passphrase("password")
                        .keystore(Resource.create("server.p12")))
                .build();
        Tls serverTls = Tls.builder()
                .privateKey(keys)
                .privateKeyCertChain(keys)
                .build();
        Tls clientTls = Tls.builder()
                .trust(trust -> trust.keystore(store -> store
                        .passphrase("password")
                        .trustStore(true)
                        .keystore(Resource.create("client.p12"))))
                .build();

        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var server = serverTls.createServerSocket()) {
            server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            server.setSoTimeout(5000);
            var exchange = executor.submit(() -> {
                try (var socket = server.accept()) {
                    socket.setSoTimeout(5000);
                    var request = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                                                                          StandardCharsets.US_ASCII));
                    String line;
                    while ((line = request.readLine()) != null && !line.isEmpty()) {
                        // Consume the request headers before sending the response and TLS closure alert.
                    }
                    var output = socket.getOutputStream();
                    output.write(("HTTP/1.1 200 OK\r\n"
                            + "Content-Encoding: gzip\r\n"
                            + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    output.write(compressed.toByteArray());
                    output.flush();
                }
                return null;
            });
            var client = Http1Client.builder()
                    .baseUri("https://localhost:" + server.getLocalPort())
                    .dnsAddressLookup(DnsAddressLookup.IPV4)
                    .tls(clientTls)
                    .proxy(Proxy.noProxy())
                    .connectTimeout(Duration.ofSeconds(5))
                    .readTimeout(Duration.ofSeconds(5))
                    .build();
            var response = client.get().request(String.class);

            assertThat(response.status(), is(Status.OK_200));
            assertThat(response.entity(), is(entity));
            exchange.get(5, TimeUnit.SECONDS);
        }
    }
}
