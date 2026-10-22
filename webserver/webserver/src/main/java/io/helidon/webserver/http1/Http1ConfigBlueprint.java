/*
 * Copyright (c) 2022, 2026 Oracle and/or its affiliates.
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

package io.helidon.webserver.http1;

import java.util.List;

import io.helidon.builder.api.Option;
import io.helidon.builder.api.Prototype;
import io.helidon.http.HttpConfig;
import io.helidon.http.RequestedUriDiscoveryContext;
import io.helidon.webserver.spi.ProtocolConfig;
import io.helidon.webserver.spi.ProtocolConfigProvider;

/**
 * HTTP/1.1 server configuration.
 */
@Prototype.Blueprint(decorator = Http1BuilderDecorator.class)
@Prototype.Configured(root = false, value = Http1ConnectionProvider.CONFIG_NAME)
@Prototype.Provides(ProtocolConfigProvider.class)
@Prototype.IncludeDefaultMethods({"maxBufferedEntitySize", "log"})
interface Http1ConfigBlueprint extends HttpConfig, ProtocolConfig {
    /**
     * Name of this configuration, in most cases the same as {@link #type()}.
     *
     * @return name of this configuration
     */
    @Override
    String name();

    /**
     * Maximal size of received HTTP prologue (GET /path HTTP/1.1).
     *
     * @return maximal size in bytes
     */
    @Option.Configured
    @Option.DefaultInt(4096)
    int maxPrologueLength();

    /**
     * Maximum size of received headers in bytes, which must be greater than {@code 0}.
     * Defaults to {@code 16384}.
     * <p>
     * This override preserves generated {@code Http1Config.BuilderBase} binary compatibility.
     *
     * @return maximum headers size
     */
    @Option.Configured
    @Option.DefaultInt(16384)
    int maxHeadersSize();

    /**
     * Request host header validation.
     * When host header is invalid, we return {@link io.helidon.http.Status#BAD_REQUEST_400}.
     * <p>
     * The validation is done according to RFC-3986 (see {@link io.helidon.common.uri.UriValidator}). This is a requirement of
     * the HTTP specification.
     * <p>
     * This option allows you to disable the "full-blown" validation. Simple validation still requires any non-empty
     * port to be an ASCII decimal integer in the supported range; an empty port uses the scheme's default.
     *
     * @return whether to do a full validation of {@code Host} header according to the specification
     * @deprecated this switch exists for temporary backward compatible behavior, and will be removed in a future Helidon
     *              version
     */
    @Option.Configured
    @Option.DefaultBoolean(true)
    @Deprecated(forRemoval = true, since = "4.1.3")
    boolean validateRequestHostHeader();

    /**
     * Whether to send the default {@code Connection: keep-alive} response header for persistent HTTP/1.1 connections.
     * <p>
     * RFC 9112 does not require this header for persistent connections, but Helidon 4 defaults to {@code true} for
     * backward compatibility. Set this to {@code false} to omit the header unless the application sets it explicitly.
     * </p>
     *
     * @return whether to send the default keep-alive response header
     */
    @Option.Configured
    @Option.DefaultBoolean(true)
    boolean sendKeepAliveHeader();

    /**
     * Disables query and fragment syntax validation when set to {@code false}; intended only for closed systems receiving
     * trusted, valid request targets, as behavior for invalid input is unspecified.
     * Validation of path is controlled by {@link #validatePath()}.
     *
     * @return whether to validate prologue query and fragment
     */
    @Option.Configured
    @Option.DefaultBoolean(true)
    boolean validatePrologue();


    /**
     * Whether to validate path characters and HTTP/1.1 request-target forms.
     *
     * @return whether to validate path
     */
    @Option.Configured
    @Option.DefaultBoolean(true)
    boolean validatePath();

    /**
     * When true WebServer answers to expect continue with 100 continue immediately,
     * not waiting for user to actually request the data.
     *
     * @return if {@code true} answer with 100 continue immediately after expect continue
     */
    @Option.Configured
    @Option.DefaultBoolean(false)
    boolean continueImmediately();

    /**
     * Requested URI discovery settings.
     *
     * @return settings for computing the requested URI
     */
    @Option.Configured
    RequestedUriDiscoveryContext requestedUriDiscovery();

    /**
     * Connection send event listeners for HTTP/1.1.
     *
     * @return send event listeners
     */
    @Option.Singular
    List<Http1ConnectionListener> sendListeners();

    /**
     * Connection receive event listeners for HTTP/1.1.
     *
     * @return receive event listeners
     */
    @Option.Singular
    List<Http1ConnectionListener> receiveListeners();

    /**
     * A single send listener, this value is computed.
     *
     * @return send listener
     */
    Http1ConnectionListener compositeSendListener();

    /**
     * A single receive listener, this value is computed.
     *
     * @return receive listener
     */
    Http1ConnectionListener compositeReceiveListener();

    /**
     * Protocol configuration type.
     *
     * @return type of this configuration
     */
    default String type() {
        return Http1ConnectionProvider.CONFIG_NAME;
    }

    /**
     * Logging of received packets. Uses trace and debug levels on logger of
     * {@link Http1LoggingConnectionListener} with suffix of {@code .recv`}.
     *
     * @return {@code true} if logging should be enabled for received packets, {@code false} if no logging should be done
     *
     * @deprecated use {@link #log()}
     */
    @Deprecated(forRemoval = true, since = "4.5.0")
    @Option.Configured("recv-log")
    @Option.DefaultBoolean(true)
    boolean receiveLog();

    /**
     * Logging of sent packets. Uses trace and debug levels on logger of
     * {@link Http1LoggingConnectionListener} with suffix of {@code .send`}.
     *
     * @return {@code true} if logging should be enabled for sent packets, {@code false} if no logging should be done
     *
     * @deprecated use {@link #log()}
     */
    @Deprecated(forRemoval = true, since = "4.5.0")
    @Option.Configured
    @Option.DefaultBoolean(true)
    boolean sendLog();
}
