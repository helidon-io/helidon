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

package io.helidon.webserver;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketAddress;
import java.net.SocketOption;
import java.nio.channels.ServerSocketChannel;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.helidon.builder.api.Option;
import io.helidon.builder.api.Prototype;
import io.helidon.common.Api;
import io.helidon.common.concurrency.limits.Limit;
import io.helidon.common.concurrency.limits.spi.LimitProvider;
import io.helidon.common.context.Context;
import io.helidon.common.socket.SocketOptions;
import io.helidon.common.tls.Tls;
import io.helidon.config.ConfigException;
import io.helidon.http.RequestedUriDiscoveryContext;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.media.MediaContext;
import io.helidon.webserver.http.DirectHandlers;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.spi.ProtocolConfig;
import io.helidon.webserver.spi.ProtocolConfigProvider;
import io.helidon.webserver.spi.ServerConnectionSelector;
import io.helidon.webserver.spi.ServerConnectionSelectorProvider;
import io.helidon.webserver.spi.TransportBindingFactory;
import io.helidon.webserver.spi.TransportBindingFactoryProvider;

/**
 * Configuration of a server listener (server socket).
 */
@Prototype.Configured
@Prototype.Blueprint(decorator = WebServerConfigSupport.ListenerConfigDecorator.class)
@Prototype.CustomMethods(WebServerConfigSupport.ListenerCustomMethods.class)
@Prototype.IncludeDefaultMethods({"bindings", "proxyProtocol"})
@Api.Stable
interface ListenerConfigBlueprint {
    /**
     * Configuration of protocols. This may be either protocol selectors, or protocol upgraders from HTTP/1.1.
     * As the order is not important (providers are ordered by weight by default), we can use a configuration as an object,
     * such as:
     * <pre>
     * protocols:
     *   providers:
     *     http_1_1:
     *       max-prologue-length: 8192
     *     http_2:
     *       max-frame-size: 4096
     *     websocket:
     *       ....
     * </pre>
     *
     * @return all defined protocol configurations, loaded from service loader by default
     */
    @Option.Configured
    @Option.Singular
    @Option.Provider(ProtocolConfigProvider.class)
    List<ProtocolConfig> protocols();

    /**
     * Transport bindings that serve this listener are configured as one object keyed by binding type; list form and
     * nested {@code name} or {@code type} are invalid, and built-in TCP remains enabled unless
     * {@code bindings.tcp.enabled=false}.
     * <p>
     * Configuration uses one object keyed by binding type. The object key is the binding's sole identity; list form and
     * nested {@code type} or {@code name} properties are not supported. Each binding type may occur at most once.
     * <p>
     * TCP is an overlay default: when no TCP binding is configured, the listener adds the built-in TCP binding even when
     * another binding is configured. Set {@code bindings.tcp.enabled=false} to explicitly disable TCP. An explicit TCP
     * entry replaces the synthesized default.
     *
     * @return configured transport bindings
     */
    @Option.Configured
    @Option.Singular
    @Option.Provider(value = TransportBindingFactoryProvider.class,
                     identity = Option.Provider.Identity.TYPE_ONLY)
    @Api.Internal
    default List<TransportBindingFactory> bindings() {
        return List.of();
    }

    /**
     * Http routing. This will always be added to the resulting {@link io.helidon.webserver.Router}, if defined,
     *  overriding any HTTP routing already present.
     * If a custom listener has routing defined, it will be used, otherwise routing defined on web server will be used.
     *
     * @return HTTP Routing for this listener/server
     */
    Optional<HttpRouting.Builder> routing();

    /**
     * List of all routings (possibly for multiple protocols). This allows adding non-http protocols as well,
     * as opposed to {@link #routing()}
     *
     * @return router for this listener/server
     */
    @Option.Singular
    @Option.Decorator(WebServerConfigSupport.RoutingsDecorator.class)
    List<io.helidon.common.Builder<?, ? extends Routing>> routings();

    /**
     * Name of this socket. Defaults to {@code @default}.
     * Must be defined if more than one socket is needed.
     *
     * @return name of the socket
     */
    @Option.Configured
    @Option.Default(WebServer.DEFAULT_SOCKET_NAME)
    String name();

    /**
     * Host of the default socket. Defaults to all host addresses ({@code 0.0.0.0}).
     *
     * @return host address to listen on (for the default socket)
     */
    @Option.Configured
    @Option.Default("0.0.0.0")
    String host();

    /**
     * Address to use. If both this and {@link #host()} is configured, this will be used.
     *
     * @return address to use
     */
    InetAddress address();

    /**
     * The TCP address to bind to ({@code <host>:<port>}); Unix domain addresses are rejected and must instead use
     * {@code bindings.uds.socket}. If this is set it will override {@link #host()}, {@link #address()} and {@link #port()}.
     * <p>
     * To bind a Unix domain socket, configure an explicit {@code uds} transport binding instead.
     * The legacy {@code unix:/path} form is rejected; use {@code bindings.uds.socket=/path} and explicitly disable TCP
     * when the listener should be UDS-only.
     *
     * @return the socket address to bind on.
     */
    @Option.Configured
    Optional<SocketAddress> bindAddress();

    /**
     * Port of the default socket.
     * If configured to {@code 0} (the default), server starts on a random port.
     *
     * @return port to listen on (for the default socket)
     */
    @Option.Configured
    @Option.DefaultInt(0)
    int port();

    /**
     * Accept backlog.
     *
     * @return backlog
     */
    @Option.Configured
    @Option.DefaultInt(1024)
    int backlog();

    /**
     * Maximal number of bytes an entity may have.
     * If {@link io.helidon.http.HeaderNames#CONTENT_LENGTH} is used, this is checked immediately,
     * if {@link io.helidon.http.HeaderValues#TRANSFER_ENCODING_CHUNKED} is used, we will fail when the
     * number of bytes read would exceed the max payload size.
     * Defaults to unlimited ({@code -1}).
     *
     * @return maximal number of bytes of entity
     */
    @Option.Configured
    @Option.DefaultInt(-1)
    long maxPayloadSize();

    /**
     * Number of buffers queued for write operations.
     *
     * @return maximal number of queued writes, defaults to 0
     */
    @Option.Configured
    @Option.DefaultInt(0)
    int writeQueueLength();

    /**
     * Maximum duration of a single socket write, in ISO 8601 duration format.
     * The duration covers writing the entire buffer supplied to the socket, including partial writes and TLS records.
     * Each socket write has its own deadline, starting when the write is invoked, including for asynchronous writers.
     * Expiry aborts the connection and fails the write. For HTTP/2, all streams on the connection are affected.
     * JVM scheduling and operating system wake-up latency can delay the write's return beyond its deadline.
     * The duration must be positive and representable in nanoseconds.
     * By default, socket writes have no timeout.
     *
     * @return maximum duration of each socket write
     */
    @Option.Configured
    Optional<Duration> writeTimeout();

    /**
     * If enabled and {@link #writeQueueLength()} is greater than 1, then
     * start with async writes but possibly switch to sync writes if
     * async queue size is always below a certain threshold.
     *
     * @return smart async setting
     */
    @Option.Configured
    @Option.DefaultBoolean(false)
    boolean smartAsyncWrites();

    /**
     * Initial buffer size in bytes of {@link java.io.BufferedOutputStream} created internally to
     * write data to a socket connection. Default is {@code 4096}. Set buffer size to a value
     * less than one to turn off buffering.
     *
     * @return initial buffer size used for writing
     */
    @Option.Configured
    @Option.DefaultInt(4096)
    int writeBufferSize();

    /**
     * Grace period in ISO 8601 duration format to allow running tasks to complete before listener shutdown
     * and to bound HTTP/2 error GOAWAY writes and observed HTTP/2 connection teardown.
     * Default is {@code 500} milliseconds.
     * An error GOAWAY waits for writer serialization and transport publication within this period,
     * after which the transport is aborted, including when HTTP transport observation is disabled.
     * Observed HTTP/2 teardown waits for admitted terminal response writes before interrupting pending writers
     * and aborting the transport.
     * <p>Configuration file values example: {@code PT0.5S}, {@code PT2S}.
     *
     * @return grace period
     */
    @Option.Configured
    @Option.Default("PT0.5S")
    Duration shutdownGracePeriod();

    /**
     * Listener TLS configuration.
     *
     * @return tls of this configuration
     */
    @Option.Configured
    Optional<Tls> tls();

    /**
     * Listener TLS virtual hosts selected by SNI; requires listener TLS and NIO socket-channel transport
     * ({@code use-nio=true}).
     * <p>
     * Virtual hosts select TLS material only. The listener routing is used for all requests.
     * Server startup fails if virtual hosts are configured without listener TLS or with {@code use-nio} disabled.
     *
     * @return configured listener virtual hosts
     */
    @Option.Configured
    @Option.Singular
    List<VirtualHostConfig> virtualHosts();

    /**
     * Listener-scoped server TLS SNI policy.
     *
     * @return SNI policy
     */
    @Option.Configured
    @Option.DefaultMethod("create")
    SniConfig sni();

    /**
     * Configure the listener specific {@link io.helidon.http.encoding.ContentEncodingContext}.
     * This method discards all previously registered ContentEncodingContext.
     * If no content encoding context is registered, content encoding context of the webserver would be used.
     *
     * @return content encoding context
     */
    @Option.Configured
    Optional<ContentEncodingContext> contentEncoding();

    /**
     * Configure the listener specific {@link io.helidon.http.media.MediaContext}.
     * This method discards all previously registered MediaContext.
     * If no media context is registered, media context of the webserver would be used.
     *
     * @return media context
     */
    @Option.Configured
    Optional<MediaContext> mediaContext();

    /**
     * Options for connections accepted by this listener.
     * This is not used to setup server connection.
     *
     * @return socket options
     */
    @Option.Configured
    SocketOptions connectionOptions();

    /**
     * Limits listener-wide connection admission shared by all connection-oriented bindings.
     *
     * @return pre-accept connection admission capacity for this listener
     * @deprecated use {@link #maxConnections()}
     */
    @Deprecated(forRemoval = true, since = "27.0.0")
    @Option.Deprecated("maxConnections")
    @Option.Configured
    @Option.DefaultInt(-1)
    @Option.Decorator(WebServerConfigSupport.MaxTcpConnectionsDecorator.class)
    int maxTcpConnections();

    /**
     * Limits listener-wide connection admission shared by all connection-oriented bindings.
     * A permit is acquired before accepting or admitting connection work and released after the connection finishes,
     * or immediately if admission, setup, or submission fails.
     * Defaults to {@code -1}, meaning "unlimited" - what the system allows.
     * {@code 0} has the same meaning as {@code -1} - unlimited number of connections.
     * A finite value must be at least the number of active connection-oriented bindings that reserve a permit while
     * waiting to accept; listener planning fails otherwise.
     * If the finite limit is {@code L} and {@code N} active bindings hold an idle permit, concentrated traffic has
     * worst-case immediately usable capacity {@code L - N + 1}. The shared limit provides neither per-binding quotas nor
     * strict fairness; an event-driven binding can be temporarily starved while idle pre-accept reservations are held.
     *
     * @return pre-accept connection admission capacity for this listener, regardless of transport binding or protocol
     */
    @Option.Configured
    @Option.DefaultInt(-1)
    int maxConnections();

    /**
     * Limits the number of requests that can be executed at the same time (the number of active virtual threads of requests).
     * Defaults to {@code -1}, meaning "unlimited" - what the system allows.
     * {@code 0} has the same meaning as {@code -1} - unlimited number of requests.
     * Also make sure that this number is higher than the expected time it takes to handle a single request in your application,
     * as otherwise you may stop in-progress requests.
     * <p>
     * Setting this option will always ignore {@link #concurrencyLimit()} and will use
     * the {@link io.helidon.common.concurrency.limits.FixedLimit}.
     *
     * @return number of requests that can be processed on this listener, regardless of protocol
     */
    @Option.Configured
    @Option.DefaultInt(-1)
    int maxConcurrentRequests();

    /**
     * Concurrency limit to use to limit concurrent execution of incoming requests.
     * The default is to have unlimited concurrency.
     * <p>
     * Note that if {@link #maxConcurrentRequests()} is configured, this is ignored.
     *
     * @return concurrency limit
     */
    @Option.Provider(value = LimitProvider.class, discoverServices = false)
    @Option.Configured
    Optional<Limit> concurrencyLimit();

    /**
     * How long should we wait before closing a connection that has no traffic on it.
     * Defaults to {@code PT5M} (5 minutes). Note that the timestamp is refreshed max. once per second, so this setting
     * would be useless if configured for shorter periods of time (also not a very good support for connection keep alive,
     * if the connections are killed so soon anyway).
     *
     * @return timeout of idle connections
     */
    @Option.Configured
    @Option.Default("PT5M")
    Duration idleConnectionTimeout();

    /**
     * How often should we check for {@link #idleConnectionTimeout()}.
     * Defaults to {@code PT2M} (2 minutes).
     *
     * @return period of checking for idle connections
     */
    @Option.Configured
    @Option.Default("PT2M")
    Duration idleConnectionPeriod();

    /**
     * If the entity is expected to be smaller that this number of bytes, it would be buffered in memory to optimize
     * performance when writing it.
     * If bigger, streaming will be used.
     * <p>
     * Note that for some entity types we cannot use streaming, as they are already fully in memory (String, byte[]), for such
     * cases, this option is ignored.
     * <p>
     * Default is 128Kb.
     *
     * @return maximal number of bytes to buffer in memory for supported writers
     */
    @Option.Configured
    @Option.DefaultInt(131072)
    int maxInMemoryEntity();

    /**
     * Server listener socket options.
     * Unless configured through builder, {@code SO_REUSEADDR} is set to {@code true},
     * and {@code SO_RCVBUF} is set to {@code 4096}.
     *
     * @return custom socket options
     */
    @Option.Singular
    @Option.SameGeneric
    Map<SocketOption<?>, Object> listenerSocketOptions();

    /**
     * Explicitly defined connection selectors to be used with this socket.
     * This list is augmented with the result of {@link #protocols()}, but custom selectors are always used first.
     *
     * @return connection selectors to be used for this socket
     */
    @Option.Singular
    List<ServerConnectionSelector> connectionSelectors();

    /**
     * Providers of connection selectors discovered for this listener.
     *
     * @return connection selector providers
     */
    @SuppressWarnings("rawtypes")
    @Api.Internal
    @Option.Provider(ServerConnectionSelectorProvider.class)
    @Option.Singular
    List<ServerConnectionSelectorProvider> connectionSelectorProviders();

    /**
     * Direct handlers specific for this listener.
     * A direct handler takes care of problems that happen before (or outside of) routing, such as bad request.
     *
     * @return direct handlers
     */
    Optional<DirectHandlers> directHandlers();

    /**
     * Listener scoped context to be used as a parent for webserver request contexts (if used).
     * If an explicit context is used, you need to take care of correctly configuring its parent.
     * It is expected that the parent of this context is the WebServer context. You should also configure explicit
     * WebServer context when using this method
     *
     * @return listener context
     * @see WebServerConfig#serverContext()
     */
    Optional<Context> listenerContext();

    /**
     * Deprecated PROXY protocol enablement flag for this socket. This protocol is supported by
     * some load balancers/reverse proxies as a means to convey client information that
     * would otherwise be lost. If enabled, the proxy protocol header must be present
     * on every new connection established with your server. For more information,
     * see <a href="https://www.haproxy.org/download/1.8/doc/proxy-protocol.txt">
     * the specification</a>. Default is {@code false}.
     * <p>
     * This deprecated option cannot enable PROXY protocol support by itself. Configure
     * {@link #proxyProtocol()} with {@link ProxyProtocolConfig#trustedProxies()} instead.
     *
     * @return proxy support status
     * @deprecated use {@link #proxyProtocol()} instead
     */
    @Deprecated(forRemoval = true, since = "4.5.2")
    @Option.Configured
    @Option.Default("false")
    boolean enableProxyProtocol();

    /**
     * PROXY protocol configuration.
     * <p>
     * If configured and {@link ProxyProtocolConfig#enabled()} is {@code true}, PROXY protocol support is enabled for this
     * listener. The {@link ProxyProtocolConfig#trustedProxies()} allow list must be configured explicitly when support is
     * enabled.
     *
     * @return PROXY protocol configuration
     */
    @Option.Configured("proxy-protocol")
    @SuppressWarnings("removal")
    default Optional<ProxyProtocolConfig> proxyProtocol() {
        if (enableProxyProtocol()) {
            throw new ConfigException("The deprecated \"enable-proxy-protocol\" option cannot enable PROXY protocol"
                                              + " support by itself. Configure \"proxy-protocol.trusted-proxies\""
                                              + " for the listener.");
        }
        return Optional.empty();
    }

    /**
     * Requested URI discovery context.
     *
     * @return discovery context
     */
    @Option.Configured("requested-uri-discovery")
    Optional<RequestedUriDiscoveryContext> requestedUriDiscoveryContext();

    /**
     * Update the server socket with configured socket options.
     *
     * @param socket socket to update
     */
    @SuppressWarnings("unchecked")
    default void configureSocket(ServerSocket socket) {
        for (Map.Entry<SocketOption<?>, Object> entry : listenerSocketOptions().entrySet()) {
            try {
                SocketOption<Object> opt = (SocketOption<Object>) entry.getKey();
                socket.setOption(opt, entry.getValue());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    /**
     * Update the server socket with configured socket options.
     *
     * @param socket socket to update
     */
    @SuppressWarnings("unchecked")
    default void configureSocket(ServerSocketChannel socket) {
        for (Map.Entry<SocketOption<?>, Object> entry : listenerSocketOptions().entrySet()) {
            try {
                SocketOption<Object> opt = (SocketOption<Object>) entry.getKey();
                socket.setOption(opt, entry.getValue());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    /**
     * Configuration for this listener's error handling.
     *
     * @return error handling
     */
    @Option.Configured
    @Option.DefaultMethod("create")
    ErrorHandling errorHandling();

    /**
     * Copy and restore response headers before and after passing a request to Jersey
     * for processing. If Jersey fails to handle the request, and the Webserver continues
     * processing the request, it needs to make sure the original headers are restored.
     * Turn off this flag to avoid the extra overhead of copying headers when no handler
     * executes after Jersey returns.
     *
     * @return copy/restore header setting
     */
    @Option.Configured
    @Option.Default("true")
    boolean restoreResponseHeaders();

    /**
     * If set to {@code true}, any named routing configured that does not have an associated named listener will NOT
     * cause an exception to be thrown (default behavior is to throw an exception).
     *
     * @return whether to ignore invalid routing name, defaults to {@code false}
     */
    @Option.Configured
    boolean ignoreInvalidNamedRouting();

    /**
     * Whether to use an NIO socket channel instead of a socket; Unix domain socket bindings always use NIO and ignore
     * this setting, while listener TLS virtual hosts require it to be {@code true}.
     *
     * @return whether to use NIO socket channel, defaults to {@code true}
     */
    @Option.Configured
    @Option.DefaultBoolean(true)
    boolean useNio();
}
