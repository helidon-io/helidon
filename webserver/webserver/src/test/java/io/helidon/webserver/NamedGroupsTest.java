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
package io.helidon.webserver;

import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

import io.helidon.common.configurable.Resource;
import io.helidon.common.pki.KeyConfig;
import io.helidon.common.pki.NamedGroups;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.webclient.WebClient;
import io.helidon.webclient.WebClientTls;
import io.helidon.webserver.spi.FakeReloadableTlsManager;
import io.helidon.webserver.spi.FakeTlsManagerProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;

class NamedGroupsTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Test
    void unsupportedRuntimeFailsClosed() {
        assumeTrue(!supportsNamedGroups(), "Runtime supports SSLParameters.setNamedGroups");
        assertThrows(IllegalStateException.class, () -> WebServerTls.builder().namedGroups(List.of("x25519")).build());
    }

    @Test
    void explicitDisableTakesPrecedenceOverPrivateKey() {
        WebServerTls tls = WebServerTls.builder()
                .namedGroups(List.of("x25519"))
                .enabled(false)
                .privateKey(KeyConfig.pemBuilder()
                                    .key(Resource.create("ssl/key.pkcs8.pem"))
                                    .certChain(Resource.create("ssl/certificate.pem")))
                .build();
        assertThat(tls.enabled(), is(false));
    }

    @Test
    void disabledTlsOnUnsupportedRuntime() {
        assumeTrue(!supportsNamedGroups(), "Runtime supports SSLParameters.setNamedGroups");
        Config config = Config.just(ConfigSources.create(Map.of("enabled", "false", "named-groups.0", "x25519")));
        WebServerTls.Builder builder = WebServerTls.builder().config(config);
        assertThat(builder.build().enabled(), is(false));

        builder.enabled(true);
        IllegalStateException error = assertThrows(IllegalStateException.class, builder::build);
        assertThat(error.getMessage(), is("TLS named-groups configuration requires SSLParameters.setNamedGroups support"));
    }

    @Test
    void missingReplacementContextPreservesTls() throws Exception {
        KeyConfig key = KeyConfig.pemBuilder()
                .key(Resource.create("ssl/key.pkcs8.pem"))
                .certChain(Resource.create("ssl/named-groups-certificate.pem"))
                .build();
        WebServer server = createServer(WebServerTls.builder().privateKey(key).build());
        WebClient client = WebClient.builder()
                .tls(WebClientTls.builder().sslContext(trustedContext(key.certChain().get(0))).build())
                .keepAlive(false)
                .build();
        WebServerTls replacement = WebServerTls.builder().tlsManager(mock(TlsManager.class)).build();
        try {
            server.start().await(TIMEOUT);
            assertThat(request(server, client), is("named groups"));
            assertThrows(IllegalStateException.class, () -> server.updateTls(replacement));
            assertThat(request(server, client), is("named groups"));
        } finally {
            server.shutdown().await(TIMEOUT);
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    void namedGroupsAndTlsReload() throws Exception {
        assumeTrue(supportsNamedGroups(), "Runtime lacks SSLParameters.setNamedGroups");
        String updatedGroup = supportsHybridTls() ? "X25519MLKEM768" : "secp256r1";
        FakeReloadableTlsManager manager = (FakeReloadableTlsManager)
                new FakeTlsManagerProvider().create(Config.empty(), "named-groups");
        WebServer server = createServer(serverTls("x25519", manager));
        try {
            server.start().await(TIMEOUT);
            assertThat(request(server, client("x25519")), is("named groups"));
            assertRejected(server, client(updatedGroup));
            server.updateTls(serverTls(updatedGroup));
            assertThat(request(server, client(updatedGroup)), is("named groups"));
            assertRejected(server, client("x25519"));
            KeyConfig rotatedKey = KeyConfig.pemBuilder()
                    .key(Resource.create("ssl/key.pkcs8.pem"))
                    .certChain(Resource.create("ssl/named-groups-certificate.pem"))
                    .build();
            SSLContext rotatedContext = WebServerTls.builder().privateKey(rotatedKey).build().sslContext();
            manager.subscribers().forEach(subscriber -> subscriber.accept(rotatedContext));
            assertThat(request(server, client(updatedGroup)), is("named groups"));
            assertRejected(server, client("x25519"));
            assertCertificate(server, updatedGroup, rotatedKey.certChain().get(0));
        } finally {
            server.shutdown().await(TIMEOUT);
        }
    }

    @Test
    void hybridTls13FromConfigurationRejectsClassicalPeer() throws Exception {
        assumeTrue(supportsHybridTls(), "Default SunJSSE runtime does not support X25519MLKEM768");
        Config config = Config.create(ConfigSources.classpath("named-groups.yaml"));
        WebServer server = WebServer.builder()
                .config(config.get("server"))
                .routing(routing -> routing.any((req, res) -> res.send("named groups")))
                .build();
        try {
            server.start().await(TIMEOUT);
            WebClient hybrid = WebClient.builder().config(config.get("webclient")).keepAlive(false).build();
            assertThat(request(server, hybrid), is("named groups"));
            assertRejected(server, client("x25519"));
        } finally {
            server.shutdown().await(TIMEOUT);
        }
        WebServer classicalServer = createServer(serverTls("x25519"));
        try {
            classicalServer.start().await(TIMEOUT);
            assertRejected(classicalServer, client("X25519MLKEM768"));
        } finally {
            classicalServer.shutdown().await(TIMEOUT);
        }
    }

    @Test
    void namedGroupsSurviveReenablingTls() throws Exception {
        assumeTrue(supportsHybridTls(), "Default SunJSSE runtime does not support X25519MLKEM768");
        Config config = Config.just(ConfigSources.create(Map.of("enabled", "false",
                                                               "named-groups.0", "X25519MLKEM768")));
        WebServer server = createServer(WebServerTls.builder()
                .config(config)
                .enabled(true)
                .enabledProtocols("TLSv1.3")
                .privateKey(KeyConfig.pemBuilder()
                                    .key(Resource.create("ssl/key.pkcs8.pem"))
                                    .certChain(Resource.create("ssl/certificate.pem")))
                .build());
        try {
            server.start().await(TIMEOUT);
            assertThat(request(server, client("X25519MLKEM768")), is("named groups"));
            assertRejected(server, client("x25519"));
        } finally {
            server.shutdown().await(TIMEOUT);
        }
    }

    @ParameterizedTest
    @CsvSource({"TLS_AES_256_GCM_SHA384, TLS_AES_128_GCM_SHA256, true",
                "TLS_AES_128_GCM_SHA256, TLS_AES_256_GCM_SHA384, true",
                "TLS_AES_256_GCM_SHA384, TLS_AES_128_GCM_SHA256, false",
                "TLS_AES_128_GCM_SHA256, TLS_AES_256_GCM_SHA384, false"})
    void serverCipherSuiteOrder(String first, String second, boolean configureServerOrder) throws Exception {
        KeyConfig key = KeyConfig.pemBuilder()
                .key(Resource.create("ssl/key.pkcs8.pem"))
                .certChain(Resource.create("ssl/named-groups-certificate.pem"))
                .build();
        SSLContext supplied = ClientCipherOrderContext.wrap(WebServerTls.builder().privateKey(key).build().sslContext());
        WebServerTls.Builder tls = WebServerTls.builder().sslContext(supplied).enabledProtocols("TLSv1.3");
        if (configureServerOrder) {
            tls.allowedCipherSuite(List.of(first, second));
        }
        WebServer server = createServer(tls.build());
        SSLContext client = trustedContext(key.certChain().get(0));
        try {
            server.start().await(TIMEOUT);
            try (SSLSocket socket = (SSLSocket) client.getSocketFactory().createSocket("localhost", server.port())) {
                socket.setSoTimeout((int) TIMEOUT.toMillis());
                socket.setEnabledProtocols(new String[] {"TLSv1.3"});
                socket.setEnabledCipherSuites(new String[] {second, first});
                socket.startHandshake();
                assertThat(socket.getSession().getCipherSuite(), is(configureServerOrder ? first : second));
            }
        } finally {
            server.shutdown().await(TIMEOUT);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void explicitClientProtocols(boolean suppliedContext) throws Exception {
        KeyConfig trust = KeyConfig.pemBuilder()
                .certificates(Resource.create("ssl/named-groups-certificate.pem"))
                .build();
        WebServer server = createServer(WebServerTls.builder()
                .enabledProtocols("TLSv1.3")
                .privateKey(KeyConfig.pemBuilder()
                                    .key(Resource.create("ssl/key.pkcs8.pem"))
                                    .certChain(Resource.create("ssl/named-groups-certificate.pem")))
                .build());
        try {
            server.start().await(TIMEOUT);
            WebClientTls.Builder tls = WebClientTls.builder()
                    .certificateTrustStore(trust)
                    .enabledProtocols(List.of("TLSv1.3"));
            if (suppliedContext) {
                tls.sslContext(trustedContext(trust.certs().get(0)));
            }
            WebClient client = WebClient.builder().tls(tls.build()).keepAlive(false).build();
            assertThat(request(server, client), is("named groups"));
            tls.enabledProtocols(List.of("TLSv1.2"));
            WebClient tls12Client = WebClient.builder().tls(tls.build()).keepAlive(false).build();
            assertRejected(server, tls12Client);
        } finally {
            server.shutdown().await(TIMEOUT);
        }
    }

    private static boolean supportsHybridTls() throws Exception {
        SSLContext context = SSLContext.getDefault();
        if (!"SunJSSE".equals(context.getProvider().getName())) {
            return false;
        }
        try {
            String[] groups = (String[]) SSLParameters.class.getMethod("getNamedGroups")
                    .invoke(context.getSupportedSSLParameters());
            return groups != null && Arrays.stream(groups).anyMatch("X25519MLKEM768"::equalsIgnoreCase);
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    private static boolean supportsNamedGroups() {
        try {
            SSLParameters.class.getMethod("setNamedGroups", String[].class);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    private static WebServer createServer(WebServerTls tls) {
        return WebServer.builder().tls(tls)
                .routing(routing -> routing.any((req, res) -> res.send("named groups")))
                .build();
    }

    private static WebServerTls serverTls(String group) {
        return serverTls(group, new ConfiguredTlsManager());
    }

    private static WebServerTls serverTls(String group, TlsManager manager) {
        Config config = Config.just(ConfigSources.create(Map.of("protocols.0", "TLSv1.3", "named-groups.0", group)));
        return WebServerTls.builder().config(config).tlsManager(manager)
                .privateKey(KeyConfig.pemBuilder()
                                    .key(Resource.create("ssl/key.pkcs8.pem"))
                                    .certChain(Resource.create("ssl/certificate.pem")))
                .build();
    }

    private static void assertCertificate(WebServer server, String group, X509Certificate certificate) throws Exception {
        SSLContext context = trustedContext(certificate);
        try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket("localhost", server.port())) {
            socket.setSoTimeout((int) TIMEOUT.toMillis());
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setProtocols(new String[] {"TLSv1.3"});
            NamedGroups.configure(parameters, List.of(group));
            socket.setSSLParameters(parameters);
            socket.startHandshake();
            assertThat(socket.getSession().getProtocol(), is("TLSv1.3"));
            assertThat(socket.getSession().getPeerCertificates()[0], is(certificate));
        }
    }

    private static SSLContext trustedContext(X509Certificate certificate) throws Exception {
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        trust.setCertificateEntry("rotated", certificate);
        TrustManagerFactory trustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManager.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trustManager.getTrustManagers(), null);
        return context;
    }

    private static WebClient client(String group) {
        return WebClient.builder().keepAlive(false)
                .tls(WebClientTls.builder().trustAll(true).enabledProtocols(List.of("TLSv1.3"))
                                     .namedGroups(List.of(group)).build())
                .build();
    }

    private static String request(WebServer server, WebClient client) throws Exception {
        return client.get().uri("https://localhost:" + server.port()).request(String.class)
                .toCompletableFuture().get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    }

    private static void assertRejected(WebServer server, WebClient client) {
        ExecutionException failure = assertThrows(ExecutionException.class, () -> request(server, client));
        Throwable cause = failure;
        while (cause.getCause() != null && !(cause instanceof SSLException)) {
            cause = cause.getCause();
        }
        assertThat("expected a TLS failure, got " + failure, cause instanceof SSLException, is(true));
    }
}
