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

import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

import io.helidon.common.tls.Tls;
import io.helidon.common.tls.TlsConfig;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.webserver.WebServer;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.arrayContaining;

class BlockingTlsSignatureSchemesIT {
    private static final Config CONFIG = Config.just(ConfigSources.classpath("namedGroupsConfig.yaml"));

    @Test
    void inheritsServerSignatureSchemes() throws IOException {
        assertAdvertisedSchemes(serverTls().build(), "RSASSA-PSS", "SHA256withRSA");
    }

    @Test
    void honorsExplicitSignatureSchemes() throws IOException {
        TlsConfig.Builder server = serverTls();
        SSLParameters parameters = server.buildPrototype().sslParameters().orElseThrow();
        parameters.setSignatureSchemes(new String[] {"rsa_pss_rsae_sha256", "rsa_pkcs1_sha384", "rsa_pkcs1_sha256"});
        assertAdvertisedSchemes(server.sslParameters(parameters).build(), "RSASSA-PSS", "SHA384withRSA", "SHA256withRSA");
    }

    private static TlsConfig.Builder serverTls() {
        return Tls.builder().config(CONFIG.get("mtls-server.tls")).provider("SunJSSE");
    }

    private static void assertAdvertisedSchemes(Tls serverTls, String... expected) throws IOException {
        Tls client = Tls.builder().config(CONFIG.get("mtls-client.tls")).provider("SunJSSE").build();
        WebServer server = WebServer.builder().port(0).tls(serverTls).useNio(false).shutdownHook(false).build().start();
        try (SSLSocket socket = (SSLSocket) client.sslContext().getSocketFactory().createSocket("localhost", server.port())) {
            socket.setSoTimeout(5000);
            socket.startHandshake();
            // Mutual TLS exposes the schemes advertised by the server in its CertificateRequest.
            ExtendedSSLSession session = (ExtendedSSLSession) socket.getSession();
            assertThat(session.getPeerSupportedSignatureAlgorithms(), arrayContaining(expected));
        } finally {
            server.stop();
        }
    }
}
