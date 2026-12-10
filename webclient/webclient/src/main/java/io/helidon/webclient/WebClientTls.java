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

import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

import io.helidon.common.pki.KeyConfig;
import io.helidon.common.pki.NamedGroups;
import io.helidon.config.Config;
import io.helidon.config.metadata.Configured;
import io.helidon.config.metadata.ConfiguredOption;

/**
 * Configuration of TLS requests.
 */
public class WebClientTls {

    private final boolean trustAll;
    private final boolean disableHostnameVerification;
    private final PrivateKey clientPrivateKey;
    private final List<X509Certificate> certificates;
    private final List<X509Certificate> clientCertificateChain;
    private final Set<String> allowedCipherSuite;
    private final SSLContext sslContext;
    private final List<String> namedGroups;
    private final List<String> enabledProtocols;
    private final int namedGroupsAndProtocolsHash;

    private WebClientTls(Builder builder) {
        this.trustAll = builder.trustAll;
        this.disableHostnameVerification = builder.disableHostnameVerification;
        this.certificates = builder.certificates;
        this.clientPrivateKey = builder.clientPrivateKey;
        this.clientCertificateChain = builder.clientCertificateChain;
        this.sslContext = builder.sslContext;
        this.allowedCipherSuite = builder.allowedCipherSuite;
        this.namedGroups = builder.namedGroups;
        this.enabledProtocols = builder.enabledProtocols;
        this.namedGroupsAndProtocolsHash = 31 * Objects.hashCode(namedGroups) + Objects.hashCode(enabledProtocols);
    }

    /**
     * Fluent API builder for new instances.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * If all server certificates should be trusted. Trust store is ignored.
     *
     * Default value is {@code false}.
     *
     * @return trust all certificates
     */
    boolean trustAll() {
        return trustAll;
    }

    /**
     * If server hostname verification should be disabled.
     *
     * Default value is {@code false}.
     *
     * @return disable hostname verification
     */
    boolean disableHostnameVerification() {
        return disableHostnameVerification;
    }

    /**
     * Trusted certificates.
     *
     * @return trusted certificates
     */
    List<X509Certificate> certificates() {
        return certificates;
    }

    /**
     * Client private key for authentication.
     *
     * @return client private key
     */
    Optional<PrivateKey> clientPrivateKey() {
        return Optional.ofNullable(clientPrivateKey);
    }

    /**
     * Client certificate chain.
     *
     * @return client certificate chain
     */
    List<X509Certificate> clientCertificateChain() {
        return clientCertificateChain;
    }

    /**
     * Instance of {@link SSLContext}.
     *
     * @return ssl context
     */
    Optional<SSLContext> sslContext() {
        return Optional.ofNullable(sslContext);
    }

    /**
     * Allowed cipher suite.
     *
     * @return allowed cipher suite
     */
    Set<String> allowedCipherSuite() {
        return allowedCipherSuite;
    }

    List<String> enabledProtocols() {
        return enabledProtocols;
    }

    boolean namedGroupsConfigured() {
        return namedGroups != null;
    }

    void configure(SSLParameters parameters) {
        if (namedGroups != null) {
            NamedGroups.configure(parameters, namedGroups);
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        WebClientTls that = (WebClientTls) o;
        return trustAll == that.trustAll
                && disableHostnameVerification == that.disableHostnameVerification
                && Objects.equals(clientPrivateKey, that.clientPrivateKey)
                && Objects.equals(certificates, that.certificates)
                && Objects.equals(clientCertificateChain, that.clientCertificateChain)
                && Objects.equals(allowedCipherSuite, that.allowedCipherSuite)
                && Objects.equals(namedGroups, that.namedGroups)
                && Objects.equals(enabledProtocols, that.enabledProtocols)
                && Objects.equals(sslContext, that.sslContext);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(trustAll,
                                 disableHostnameVerification,
                                 clientPrivateKey,
                                 certificates,
                                 clientCertificateChain,
                                 allowedCipherSuite);
        result = 31 * 31 * result + namedGroupsAndProtocolsHash;
        return 31 * result + Objects.hashCode(sslContext);
    }

    /**
     * Fluent API builder for {@link WebClientTls} instance.
     */
    @Configured
    public static final class Builder implements io.helidon.common.Builder<Builder, WebClientTls> {

        private boolean trustAll = false;
        private boolean disableHostnameVerification = false;
        private PrivateKey clientPrivateKey;
        private List<X509Certificate> certificates = new ArrayList<>();
        private List<X509Certificate> clientCertificateChain = new ArrayList<>();
        private Set<String> allowedCipherSuite = Set.of();
        private SSLContext sslContext;
        private List<String> namedGroups;
        private List<String> enabledProtocols = List.of();

        private Builder() {
        }

        /**
         * Sets if hostname verification should be disabled.
         *
         * @param disableHostnameVerification disabled verification
         * @return updated builder instance
         */
        @ConfiguredOption(key = "server.disable-hostname-verification",
                          value = "false",
                          description = "Whether this client should perform hostname verification")
        public Builder disableHostnameVerification(boolean disableHostnameVerification) {
            this.disableHostnameVerification = disableHostnameVerification;
            return this;
        }

        /**
         * Sets if all certificates should be trusted to.
         *
         * @param trustAll trust all certificates
         * @return updated builder instance
         */
        @ConfiguredOption(key = "server.trust-all",
                          value = "false",
                          description = "Whether this client should trust all certificates")
        public Builder trustAll(boolean trustAll) {
            this.trustAll = trustAll;
            return this;
        }

        /**
         * Sets new certificate trust store.
         *
         * @param keyStore trust store
         * @return updated builder instance
         */
        @ConfiguredOption(key = "server.truststore",
                          description = "Trust store which contains trusted certificates. "
                                  + "If set, replaces those present by default")
        public Builder certificateTrustStore(KeyConfig keyStore) {
            Objects.requireNonNull(keyStore);
            certificates = keyStore.certs();
            return this;
        }

        /**
         * Sets new certificate key store.
         *
         * @param keyConfig key store
         * @return updated builder instance
         */
        @ConfiguredOption(key = "client.keystore",
                          description = "Client key store which contains client private key and certificate")
        public Builder clientKeyStore(KeyConfig keyConfig) {
            Objects.requireNonNull(keyConfig);
            keyConfig.privateKey().ifPresent(privateKey -> clientPrivateKey = privateKey);
            clientCertificateChain = keyConfig.certChain();
            return this;
        }

        /**
         * Sets new {@link SSLContext} which will be used as base for {@link io.netty.handler.ssl.SslContext}.
         *
         * @param sslContext ssl context
         * @return updated builder instance
         */
        public Builder sslContext(SSLContext sslContext) {
            this.sslContext = sslContext;
            return this;
        }

        /**
         * Set allowed cipher suite for the client.
         *
         * @param allowedCipherSuite cipher suite
         * @return updated builder instance
         */
        @ConfiguredOption(key = "server.cipher-suite",
                          type = String.class,
                          kind = ConfiguredOption.Kind.LIST,
                          description = "List of allowed ciphers. If set, replaces those present by default")
        public Builder allowedCipherSuite(List<String> allowedCipherSuite) {
            Objects.requireNonNull(allowedCipherSuite, "Allowed cipher suite cannot be null");
            if (allowedCipherSuite.isEmpty()) {
                throw new IllegalStateException("Allowed cipher suite has to have at least one cipher specified");
            }
            this.allowedCipherSuite = Set.copyOf(allowedCipherSuite);
            return this;
        }

        /**
         * Configure ordered key exchange groups. The builder retains this selection across configuration updates.
         * To use provider defaults, start with a new builder and omit this option.
         * An empty list disables named-group negotiation on providers that honor it.
         * Names must be nonblank and unique. Support depends on the runtime and TLS provider.
         *
         * @param groups ordered group names
         * @return this builder
         */
        @ConfiguredOption(key = "named-groups", type = String.class, kind = ConfiguredOption.Kind.LIST)
        public Builder namedGroups(List<String> groups) {
            this.namedGroups = List.copyOf(groups);
            return this;
        }

        /**
         * Configure the TLS protocols. An empty list preserves provider defaults.
         *
         * @param protocols protocols to enable
         * @return this builder
         */
        @ConfiguredOption(key = "protocols", type = String.class, kind = ConfiguredOption.Kind.LIST)
        public Builder enabledProtocols(List<String> protocols) {
            this.enabledProtocols = List.copyOf(protocols);
            return this;
        }

        /**
         * Configure client TLS using the following options.
         * <table>
         * <caption>Client TLS configuration options</caption>
         * <tr>
         *     <th>key</th>
         *     <th>default</th>
         *     <th>description</th>
         * </tr>
         * <tr>
         *     <td>{@link #namedGroups(List) named-groups}</td>
         *     <td>Provider defaults</td>
         *     <td>Ordered key exchange groups. An empty list disables named-group negotiation on providers that honor it.</td>
         * </tr>
         * <tr>
         *     <td>{@link #enabledProtocols(List) protocols}</td>
         *     <td>Provider defaults</td>
         *     <td>TLS protocols to enable. An empty list uses the provider defaults.</td>
         * </tr>
         * <tr>
         *     <td>server.disable-hostname-verification</td>
         *     <td>{@code false}</td>
         *     <td>Whether this client should perform hostname verification</td>
         * </tr>
         * <tr>
         *     <td>server.trust-all</td>
         *     <td>{@code false}</td>
         *     <td>Whether this client should trust all certificates</td>
         * </tr>
         * <tr>
         *     <td>server.truststore</td>
         *     <td>{@code no default}</td>
         *     <td>Trust store which contains trusted certificates. If set, replaces those present by default</td>
         * </tr>
         * <tr>
         *     <td>server.cipher-suite</td>
         *     <td>{@code no default}</td>
         *     <td>List of allowed ciphers. If set, replaces those present by default</td>
         * </tr>
         * <tr>
         *     <td>client.keystore</td>
         *     <td>{@code no default}</td>
         *     <td>Client key store name/location</td>
         * </tr>
         * </table>
         *
         * @param config configuration to configure this ssl
         * @return updated builder instance
         */
        public Builder config(Config config) {
            config.get("named-groups").asList(String.class).ifPresent(this::namedGroups);
            config.get("protocols").asList(String.class).ifPresent(this::enabledProtocols);
            Config serverConfig = config.get("server");
            serverConfig.get("disable-hostname-verification").asBoolean().ifPresent(this::disableHostnameVerification);
            serverConfig.get("trust-all").asBoolean().ifPresent(this::trustAll);
            serverConfig.as(KeyConfig::create).ifPresent(this::certificateTrustStore);
            serverConfig.get("cipher-suite").asList(String.class).ifPresent(this::allowedCipherSuite);

            config.get("client").as(KeyConfig::create).ifPresent(this::clientKeyStore);
            return this;
        }

        @Override
        public WebClientTls build() {
            if (namedGroups != null) {
                NamedGroups.configure(new SSLParameters(), namedGroups);
            }
            return new WebClientTls(this);
        }
    }
}
