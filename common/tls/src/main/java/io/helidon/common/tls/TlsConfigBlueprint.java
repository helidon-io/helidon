/*
 * Copyright (c) 2023, 2026 Oracle and/or its affiliates.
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

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

import io.helidon.builder.api.Option;
import io.helidon.builder.api.Prototype;
import io.helidon.common.Api;
import io.helidon.common.tls.spi.TlsManagerProvider;

/**
 * TLS configuration, used by web server listeners, web client and other components that need TLS.
 */
@Api.Stable
@Prototype.Blueprint(decorator = TlsConfigDecorator.class)
@Prototype.Configured
@Prototype.CustomMethods(TlsConfigSupport.CustomMethods.class)
@Prototype.IncludeDefaultMethods("namedGroups")
interface TlsConfigBlueprint extends TlsMaterialBlueprint, Prototype.Factory<Tls> {
    /**
     * Provide a fully configured {@link javax.net.ssl.SSLContext}. If defined, a custom TLS manager and options for
     * context creation, key or trust material, session cache size, and session timeout cannot be configured, and reload
     * of Tls is not supported and will throw an exception.
     * Engine-level options such as enabled protocols, cipher suites, client authentication, and application protocols
     * are supported and are applied to engines created by the context.
     *
     * @return SSL context to use
     */
    Optional<SSLContext> sslContext();

    /**
     * The configured TLS manager. If one is not explicitly defined in the config then a default manager will be created.
     * Configured manager providers are only invoked when TLS is enabled.
     * Default is either a configuration based TLS manager, or an explicit manager when {@link #sslContext()} is provided.
     * A {@link Tls} instance backed by the default {@link ConfiguredTlsManager} uses an isolated runtime manager, so this
     * method returns its configured prototype rather than its runtime manager. Use {@link Tls#generation()} to obtain the
     * runtime manager's material generation.
     *
     * @return the configured TLS manager
     * @see ConfiguredTlsManager
     */
    @Option.Configured
    @Option.Provider(value = TlsManagerProvider.class, discoverServices = false, enabledBy = "enabled")
    TlsManager manager();

    /**
     * Configure SSL parameters.
     * This will always have a value, as we compute ssl parameters in a builder interceptor from configured options.
     *
     * @return SSL parameters to use
     */
    Optional<SSLParameters> sslParameters();

    /**
     * Configure list of supported application protocols (such as {@code h2}) for application layer protocol negotiation (ALPN).
     *
     * @return application protocols
     */
    @Option.Singular
    List<String> applicationProtocols();

    /**
     * Identification algorithm for SSL endpoints.
     *
     * @return configure endpoint identification algorithm, or set to {@code NONE}
     *         to disable endpoint identification (equivalent to hostname verification).
     *         Defaults to {@value Tls#ENDPOINT_IDENTIFICATION_HTTPS}
     */
    @Option.Configured
    @Option.Default(Tls.ENDPOINT_IDENTIFICATION_HTTPS)
    String endpointIdentificationAlgorithm();

    /**
     * Flag indicating whether Tls is enabled.
     * Disabling TLS skips SSL context initialization. Named groups are validated when the builder creates SSL parameters.
     *
     * @return enabled flag
     */
    @Option.Configured
    @Option.DefaultBoolean(true)
    boolean enabled();

    /**
     * Configure requirement for mutual TLS.
     *
     * @return what type of mutual TLS to use, defaults to {@link TlsClientAuth#NONE}
     */
    @Option.Configured
    @Option.Default("NONE")
    TlsClientAuth clientAuth();

    /**
     * Configure the protocol used to obtain an instance of {@link javax.net.ssl.SSLContext}.
     *
     * @return protocol to use, defaults to {@value TlsConfigSupport.CustomMethods#DEFAULT_PROTOCOL}
     */
    @Option.Configured
    @Option.Default(TlsConfigSupport.CustomMethods.DEFAULT_PROTOCOL)
    String protocol();

    /**
     * Use explicit provider to obtain an instance of {@link javax.net.ssl.SSLContext}.
     *
     * @return provider to use, defaults to none (only {@link #protocol()} is used by default)
     */
    @Option.Configured
    Optional<String> provider();

    /**
     * Enabled cipher suites for TLS communication.
     *
     * @return cipher suites to enable, by default (or if list is empty), all available cipher suites
     *         are enabled
     */
    @Option.Configured("cipher-suite")
    @Option.Singular("enabledCipherSuite")
    List<String> enabledCipherSuites();

    /**
     * Enabled protocols for TLS communication.
     * Example of valid values for {@code TLS} protocol: {@code TLSv1.3}, {@code TLSv1.2}
     *
     * @return protocols to enable, by default (or if list is empty), all available protocols are enabled
     */
    @Option.Configured("protocols")
    @Option.Singular
    List<String> enabledProtocols();

    /**
     * When Helidon creates SSL parameters, omitting this option preserves the provider's default key exchange groups,
     * while providers that honor the setting disable named-group negotiation for an empty list and interpret the preference
     * order of a nonempty list.
     * Group names must be nonblank and unique when the builder creates the SSL parameters, even if TLS is disabled.
     * When reusing a builder or copying a prototype, call {@code clearSslParameters()} to rebuild the parameters
     * from the individual options.
     * <p>
     * Support depends on the TLS provider. A provider may ignore unknown names or the setting itself.
     *
     * @return optional ordered named groups
     * @see #sslParameters()
     * @see javax.net.ssl.SSLParameters#setNamedGroups(String[])
     */
    @Option.Configured
    @Option.Singular
    default Optional<List<String>> namedGroups() {
        return Optional.empty();
    }

    /**
     * SSL session cache size.
     *
     * @return session cache size, defaults to {@value TlsConfigSupport.CustomMethods#DEFAULT_SESSION_CACHE_SIZE}.
     */
    @Option.Configured
    @Option.DefaultInt(TlsConfigSupport.CustomMethods.DEFAULT_SESSION_CACHE_SIZE)
    int sessionCacheSize();

    /**
     * SSL session timeout.
     *
     * @return session timeout, defaults to {@value TlsConfigSupport.CustomMethods#DEFAULT_SESSION_TIMEOUT}.
     */
    @Option.Configured
    @Option.Default(TlsConfigSupport.CustomMethods.DEFAULT_SESSION_TIMEOUT)
    Duration sessionTimeout();

}
