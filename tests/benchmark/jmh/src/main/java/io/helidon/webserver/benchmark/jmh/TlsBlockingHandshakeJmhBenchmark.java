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

package io.helidon.webserver.benchmark.jmh;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import io.helidon.common.configurable.Resource;
import io.helidon.common.pki.Keys;
import io.helidon.common.tls.Tls;
import io.helidon.webserver.WebServer;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

/**
 * Fresh TCP connections with a full TLS 1.3 handshake and a small HTTP/1 response on a blocking listener.
 * Requires the existing {@code server.p12} and {@code client.p12} fixtures from {@code target/test-classes}.
 * Each socket uses a unique logical peer host to prevent client session resumption. SNI stays fixed, and the
 * client pins the protocol, suite and group so baseline and candidate negotiate the same handshake.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class TlsBlockingHandshakeJmhBenchmark {
    private static final String CIPHER = "TLS_AES_128_GCM_SHA256";
    private static final byte[] STATUS = "HTTP/1.1 200".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] REQUEST = """
            GET / HTTP/1.1\r
            Host: localhost\r
            Connection: close\r
            \r
            """.getBytes(StandardCharsets.US_ASCII);

    private final byte[] response = new byte[1_024];

    @Param({"x25519", "X25519MLKEM768"})
    public String namedGroup;

    @Param({"false", "true"})
    public boolean configureListener;

    private WebServer server;
    private SSLSocketFactory clientSockets;
    private SSLParameters parameters;
    private long connectionId;

    @Setup
    public void setup() throws IOException {
        parameters = new SSLParameters(new String[] {CIPHER}, new String[] {"TLSv1.3"});
        parameters.setNamedGroups(new String[] {namedGroup});
        parameters.setEndpointIdentificationAlgorithm("");
        parameters.setServerNames(List.of(new SNIHostName("localhost")));
        Keys keys = Keys.builder()
                .keystore(store -> store.keystore(Resource.create("server.p12")).passphrase("password"))
                .build();
        var tls = Tls.builder().privateKey(keys).privateKeyCertChain(keys);
        if (configureListener) {
            SSLParameters listenerParameters = new SSLParameters(new String[] {CIPHER}, new String[] {"TLSv1.3"});
            listenerParameters.setNamedGroups(new String[] {namedGroup});
            tls.sslParameters(listenerParameters);
        }
        server = WebServer.builder()
                .host("127.0.0.1")
                .port(0)
                .useNio(false)
                .shutdownHook(false)
                .tls(tls.build())
                .routing(routing -> routing.get("/", (req, res) -> res.send("OK")))
                .build()
                .start();
        try {
            Tls clientTls = Tls.builder()
                    .trust(trust -> trust.keystore(store -> store.passphrase("password")
                            .trustStore(true).keystore(Resource.create("client.p12"))))
                    .build();
            clientTls.sslContext().getClientSessionContext().setSessionCacheSize(1);
            clientSockets = clientTls.sslContext().getSocketFactory();
            connectHandshakeAndExchange();
        } catch (IOException | RuntimeException | Error failure) {
            server.stop();
            throw failure;
        }
    }

    @Benchmark
    public int connectHandshakeAndExchange() throws IOException {
        try (Socket tcp = new Socket("127.0.0.1", server.port())) {
            tcp.setTcpNoDelay(true);
            tcp.setSoTimeout(5_000);
            String peer = "connection-" + connectionId++ + ".invalid";
            try (SSLSocket socket = (SSLSocket) clientSockets.createSocket(tcp, peer, server.port(), false)) {
                socket.setSSLParameters(parameters);
                socket.startHandshake();
                if (!"TLSv1.3".equals(socket.getSession().getProtocol())
                        || !CIPHER.equals(socket.getSession().getCipherSuite())) {
                    throw new IOException("Unexpected negotiated protocol or cipher suite");
                }
                socket.getOutputStream().write(REQUEST);
                socket.getOutputStream().flush();
                int count = 0;
                int read;
                while ((read = socket.getInputStream().read(response, count, response.length - count)) != -1) {
                    count += read;
                    if (count == response.length) {
                        throw new IOException("Benchmark response exceeded buffer");
                    }
                }
                if (count < STATUS.length
                        || !Arrays.equals(response, 0, STATUS.length, STATUS, 0, STATUS.length)
                        || response[count - 2] != 'O'
                        || response[count - 1] != 'K') {
                    throw new IOException("Unexpected HTTP response");
                }
                return count;
            }
        }
    }

    @TearDown
    public void tearDown() {
        server.stop();
    }
}
