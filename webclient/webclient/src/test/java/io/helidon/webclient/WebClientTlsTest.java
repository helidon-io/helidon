/*
 * Copyright (c) 2020, 2026 Oracle and/or its affiliates.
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
package io.helidon.webclient;

import java.util.Optional;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.net.ssl.SSLParameters;

import io.helidon.config.Config;
import io.helidon.config.ConfigSources;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * TODO Javadoc
 */
public class WebClientTlsTest {

    @Test
    void omittedNamedGroupsPreserveDefaults() throws Exception {
        SSLParameters parameters = new SSLParameters();
        WebClientTls.builder().build().configure(parameters);
        if (supportsNamedGroups()) {
            assertThat(parameters.getClass().getMethod("getNamedGroups").invoke(parameters), nullValue());
        }
    }

    @Test
    void unsupportedNamedGroupsFailClosed() {
        assumeTrue(!supportsNamedGroups(), "Runtime supports SSLParameters.setNamedGroups");
        assertThrows(IllegalStateException.class, () -> WebClientTls.builder().namedGroups(List.of("x25519")).build());
    }

    @Test
    void namedGroupConfigurationAndPoolIdentity() throws Exception {
        assumeTrue(supportsNamedGroups(), "Runtime lacks SSLParameters.setNamedGroups");
        Config config = Config.just(ConfigSources.create(Map.of("named-groups.0", "secp256r1",
                                                               "named-groups.1", "x25519",
                                                               "protocols.0", "TLSv1.3")));
        WebClientTls tls = WebClientTls.builder().config(config).build();
        SSLParameters parameters = new SSLParameters();
        tls.configure(parameters);
        assertThat(parameters.getClass().getMethod("getNamedGroups").invoke(parameters),
                   is(new String[] {"secp256r1", "x25519"}));
        assertThat(tls.enabledProtocols(), is(List.of("TLSv1.3")));
        WebClientTls reversed = WebClientTls.builder().namedGroups(List.of("x25519", "secp256r1"))
                .enabledProtocols(List.of("TLSv1.3")).build();
        Map<WebClientTls, String> poolKeys = new HashMap<>();
        poolKeys.put(tls, "configured");
        poolKeys.put(reversed, "reversed");
        assertThat(poolKeys.size(), is(2));
        assertThat(poolKeys.get(WebClientTls.builder().config(config).build()), is("configured"));
        assertThat(poolKeys.get(reversed), is("reversed"));
        assertThat(WebClientTls.builder().build(), not(WebClientTls.builder().namedGroups(List.of()).build()));
    }

    @Test
    void protocolOrderAffectsPoolIdentity() {
        WebClientTls tls = WebClientTls.builder().enabledProtocols(List.of("TLSv1.3", "TLSv1.2")).build();
        WebClientTls reversed = WebClientTls.builder().enabledProtocols(List.of("TLSv1.2", "TLSv1.3")).build();
        Map<WebClientTls, String> poolKeys = new HashMap<>();
        poolKeys.put(tls, "configured");
        poolKeys.put(reversed, "reversed");
        assertThat(poolKeys.size(), is(2));
        assertThat(poolKeys.get(WebClientTls.builder().enabledProtocols(List.of("TLSv1.3", "TLSv1.2")).build()),
                   is("configured"));
        assertThat(poolKeys.get(reversed), is("reversed"));
    }

    @Test
    public void sslDefaults() {
        WebClientTls webClientTls = WebClientTls.builder().build();

        assertThat(webClientTls.disableHostnameVerification(), is(false));
        assertThat(webClientTls.trustAll(), is(false));
        assertThat(webClientTls.certificates().size(), is(0));
        assertThat(webClientTls.clientCertificateChain().size(), is(0));
        assertThat(webClientTls.clientPrivateKey(), is(Optional.empty()));
        assertThat(webClientTls.sslContext(), is(Optional.empty()));
        assertThat(webClientTls.allowedCipherSuite(), is(Set.of()));
    }

    private static boolean supportsNamedGroups() {
        try {
            SSLParameters.class.getMethod("setNamedGroups", String[].class);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    //@Test
    public void sslFromConfig() {
        Config config = Config.builder()
                .disableSystemPropertiesSource()
                .disableEnvironmentVariablesSource()
                .sources(ConfigSources.classpath("tls-config.yaml"))
                .build();
        WebClientTls webClientTls = WebClientTls.builder().config(config.get("tls")).build();

        assertThat(webClientTls.disableHostnameVerification(), is(true));
        assertThat(webClientTls.trustAll(), is(true));
    }

}
