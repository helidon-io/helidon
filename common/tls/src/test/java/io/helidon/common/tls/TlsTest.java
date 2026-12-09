/*
 * Copyright (c) 2024, 2026 Oracle and/or its affiliates.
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

package io.helidon.common.tls;

import java.io.IOException;
import java.security.AlgorithmConstraints;
import java.security.AlgorithmParameters;
import java.security.CryptoPrimitive;
import java.security.Key;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;

import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.config.spi.ConfigNode;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.arrayContaining;
import static org.hamcrest.Matchers.emptyArray;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class TlsTest {
    @Test
    void namedGroupsPreserveProviderDefaultsWhenAbsent() {
        Tls tls = Tls.create(Config.empty());

        assertThat(tls.prototype().namedGroups(), is(Optional.empty()));
        assertThat(tls.sslParameters().getNamedGroups(), nullValue());
        assertThat(tls.newEngine().getSSLParameters().getNamedGroups(),
                   is(tls.sslContext().createSSLEngine().getSSLParameters().getNamedGroups()));
    }

    @Test
    void namedGroupsFromConfigPreservePreferenceOrder() {
        Config config = Config.just(ConfigSources.create(Map.of(
                "named-groups.0", "X25519MLKEM768",
                "named-groups.1", "x25519")));

        Tls tls = Tls.create(config);

        assertThat(tls.prototype().namedGroups().orElseThrow(), is(List.of("X25519MLKEM768", "x25519")));
        assertThat(tls.sslParameters().getNamedGroups(), arrayContaining("X25519MLKEM768", "x25519"));
        assertThat(tls.newEngine().getSSLParameters().getNamedGroups(), arrayContaining("X25519MLKEM768", "x25519"));
    }

    @Test
    void emptyNamedGroupsDisableNegotiation() {
        Config config = Config.just(ConfigSources.create(ConfigNode.ObjectNode.builder()
                .addList("named-groups", ConfigNode.ListNode.builder().build())
                .build()));

        Tls fromConfig = Tls.create(config);
        Tls fromBuilder = Tls.builder().namedGroups(List.of()).build();

        assertThat(fromConfig.prototype().namedGroups(), is(Optional.of(List.of())));
        assertThat(fromConfig.sslParameters().getNamedGroups(), emptyArray());
        assertThat(fromConfig.newEngine().getSSLParameters().getNamedGroups(), emptyArray());
        assertThat(fromBuilder.sslParameters().getNamedGroups(), emptyArray());
    }

    @Test
    void namedGroupsSurviveBuilderReuseAndPrototypeCopy() throws IOException {
        TlsConfig.Builder builder = Tls.builder().addNamedGroup("x25519").addNamedGroup("secp256r1");
        Tls first = builder.build();
        Tls repeated = builder.build();
        Tls copied = TlsConfig.builder(first.prototype()).build();

        assertThat(first.sslParameters().getNamedGroups(), arrayContaining("x25519", "secp256r1"));
        assertThat(repeated.sslParameters().getNamedGroups(), arrayContaining("x25519", "secp256r1"));
        assertThat(copied.sslParameters().getNamedGroups(), arrayContaining("x25519", "secp256r1"));
        try (SSLServerSocket socket = copied.createServerSocket()) {
            assertThat(socket.getSSLParameters().getNamedGroups(), arrayContaining("x25519", "secp256r1"));
        }
        SSLParameters parameters = copied.sslParameters();
        parameters.setNamedGroups(new String[] {"x448"});
        assertThat(copied.newEngine().getSSLParameters().getNamedGroups(), arrayContaining("x25519", "secp256r1"));
    }

    @Test
    void namedGroupsDistinguishTlsPoliciesSharingContext() throws Exception {
        SSLContext context = SSLContext.getDefault();
        Tls first = Tls.builder().sslContext(context).namedGroups(List.of("x25519", "secp256r1")).build();
        Tls same = Tls.builder().sslContext(context).namedGroups(List.of("x25519", "secp256r1")).build();
        Tls reversed = Tls.builder().sslContext(context).namedGroups(List.of("secp256r1", "x25519")).build();
        Tls defaults = Tls.builder().sslContext(context).build();
        Tls empty = Tls.builder().sslContext(context).namedGroups(List.of()).build();

        assertThat(first, is(same));
        assertThat(first.hashCode(), is(same.hashCode()));
        assertThat(first, not(reversed));
        assertThat(defaults, not(empty));
    }

    @Test
    void clearSslParametersRecomputesNamedGroupsOnReusedAndCopiedBuilders() {
        TlsConfig.Builder builder = Tls.builder().addNamedGroup("x25519");
        Tls first = builder.build();
        builder.namedGroups(List.of("secp256r1"));
        assertThat(builder.build().sslParameters().getNamedGroups(), arrayContaining("x25519"));
        assertThat(builder.clearSslParameters().build().sslParameters().getNamedGroups(), arrayContaining("secp256r1"));

        var copy = TlsConfig.builder(first.prototype()).clearNamedGroups();
        assertThat(copy.build().sslParameters().getNamedGroups(), arrayContaining("x25519"));
        assertThat(copy.clearSslParameters().build().sslParameters().getNamedGroups(), nullValue());
    }

    @Test
    void explicitSslParametersKeepPrecedenceOverNamedGroups() {
        var parameters = new SSLParameters();
        parameters.setNamedGroups(new String[] {"x25519"});
        TlsConfig.Builder builder = Tls.builder().sslParameters(parameters).namedGroups(List.of("secp256r1"));
        Tls first = builder.build();
        Tls repeated = builder.namedGroups(List.of()).build();
        Tls copied = TlsConfig.builder(first.prototype()).clearNamedGroups().build();

        assertThat(first.sslParameters().getNamedGroups(), arrayContaining("x25519"));
        assertThat(repeated.sslParameters().getNamedGroups(), arrayContaining("x25519"));
        assertThat(copied.sslParameters().getNamedGroups(), arrayContaining("x25519"));
    }

    @Test
    void explicitParametersFromPrototypeKeepTheirRestrictions() {
        var source = Tls.builder().addEnabledProtocol("TLSv1.3").addNamedGroup("X25519MLKEM768").buildPrototype();
        SSLParameters supplied = source.sslParameters().orElseThrow();
        var builder = TlsConfig.builder(source).sslParameters(supplied).namedGroups(List.of("x25519"));

        assertThat(builder.build().newEngine().getSSLParameters().getNamedGroups(), arrayContaining("X25519MLKEM768"));
        var transferred = Tls.builder().sslParameters(supplied).build();
        assertThat(transferred.sslParameters().getProtocols(), arrayContaining("TLSv1.3"));
        assertThat(transferred.sslParameters().getNamedGroups(), arrayContaining("X25519MLKEM768"));

        var merged = TlsConfig.builder(source).from(transferred.prototype()).namedGroups(List.of()).build();
        assertThat(merged.sslParameters().getNamedGroups(), arrayContaining("X25519MLKEM768"));
        var cleared = builder.clearSslParameters().build();
        assertThat(cleared.sslParameters().getNamedGroups(), arrayContaining("x25519"));
    }

    @Test
    void configuredNamedGroupsAreEnforcedWhenTlsIsReenabled() {
        var disabled = Tls.builder().enabled(false).addNamedGroup("X25519MLKEM768").buildPrototype();
        var enabled = TlsConfig.builder(disabled).enabled(true).build();

        assertThat(enabled.newEngine().getSSLParameters().getNamedGroups(), arrayContaining("X25519MLKEM768"));
    }

    @Test
    void disabledTlsRejectsDuplicateNamedGroupsAtBuildTime() {
        Config config = Config.just(ConfigSources.create(Map.of("enabled", "false",
                                                                "named-groups.0", "x25519",
                                                                "named-groups.1", "x25519")));
        TlsConfig.Builder builder = Tls.builder().config(config);

        assertThrows(IllegalArgumentException.class, builder::build);
    }

    @Test
    void namedGroupsValidateNamesWithoutRestrictingProviderNames() {
        assertThrows(IllegalArgumentException.class, () -> Tls.builder().namedGroups(List.of(" ")).build());
        assertThrows(IllegalArgumentException.class, () -> Tls.builder().namedGroups(List.of("x25519", "x25519")).build());

        Tls tls = Tls.builder().namedGroups(List.of("provider-specific-group")).build();
        assertThat(tls.sslParameters().getNamedGroups(), arrayContaining("provider-specific-group"));
    }

    @Test
    public void testTlsEquals() {
        SSLParameters first = new SSLParameters();
        SSLParameters second = new SSLParameters();

        assertThat(Tls.equals(first, second), is(true));

        AlgorithmConstraints constraints = new AlgorithmConstraints() {
            @Override
            public boolean permits(Set<CryptoPrimitive> primitives, String algorithm, AlgorithmParameters parameters) {
                return false;
            }

            @Override
            public boolean permits(Set<CryptoPrimitive> primitives, Key key) {
                return false;
            }

            @Override
            public boolean permits(Set<CryptoPrimitive> primitives, String algorithm, Key key, AlgorithmParameters parameters) {
                return false;
            }
        };

        first.setAlgorithmConstraints(constraints);
        second.setAlgorithmConstraints(constraints);

        assertThat(Tls.equals(first, second), is(true));

        first.setServerNames(List.of());
        second.setServerNames(List.of());

        assertThat(Tls.equals(first, second), is(true));

        first.setSNIMatchers(List.of());
        second.setSNIMatchers(List.of());
    }

    @Test
    public void testSslParametersCannotMutateTls() throws IOException {
        Tls tls = Tls.create(it -> it.addApplicationProtocol("h2")
                .endpointIdentificationAlgorithm(Tls.ENDPOINT_IDENTIFICATION_HTTPS));

        SSLParameters parameters = tls.sslParameters();
        parameters.setApplicationProtocols(new String[] {"http/1.1"});
        parameters.setEndpointIdentificationAlgorithm("");

        SSLParameters freshParameters = tls.sslParameters();
        assertThat(freshParameters.getApplicationProtocols(), arrayContaining("h2"));
        assertThat(freshParameters.getEndpointIdentificationAlgorithm(), is(Tls.ENDPOINT_IDENTIFICATION_HTTPS));

        SSLParameters engineParameters = tls.newEngine().getSSLParameters();
        assertThat(engineParameters.getApplicationProtocols(), arrayContaining("h2"));
        assertThat(engineParameters.getEndpointIdentificationAlgorithm(), is(Tls.ENDPOINT_IDENTIFICATION_HTTPS));

        try (SSLServerSocket serverSocket = tls.createServerSocket()) {
            SSLParameters serverParameters = serverSocket.getSSLParameters();
            assertThat(serverParameters.getApplicationProtocols(), arrayContaining("h2"));
            assertThat(serverParameters.getEndpointIdentificationAlgorithm(), is(""));
        }
    }

    @Test
    public void testConfiguredSslParametersCannotMutateTls() {
        SSLParameters configured = new SSLParameters();
        configured.setApplicationProtocols(new String[] {"h2"});
        configured.setEndpointIdentificationAlgorithm(Tls.ENDPOINT_IDENTIFICATION_HTTPS);

        Tls tls = Tls.create(it -> it.sslParameters(configured));

        configured.setApplicationProtocols(new String[] {"http/1.1"});
        configured.setEndpointIdentificationAlgorithm("");

        SSLParameters freshParameters = tls.sslParameters();
        assertThat(freshParameters.getApplicationProtocols(), arrayContaining("h2"));
        assertThat(freshParameters.getEndpointIdentificationAlgorithm(), is(Tls.ENDPOINT_IDENTIFICATION_HTTPS));

        SSLParameters engineParameters = tls.newEngine().getSSLParameters();
        assertThat(engineParameters.getApplicationProtocols(), arrayContaining("h2"));
        assertThat(engineParameters.getEndpointIdentificationAlgorithm(), is(Tls.ENDPOINT_IDENTIFICATION_HTTPS));
    }
}
