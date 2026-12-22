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

package io.helidon.webclient.api;

import java.net.SocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;

import io.helidon.builder.api.Option;
import io.helidon.builder.api.Prototype;
import io.helidon.common.Api;
import io.helidon.common.media.type.ParserMode;
import io.helidon.common.socket.SocketOptions;
import io.helidon.common.uri.UriFragment;
import io.helidon.common.uri.UriQuery;
import io.helidon.http.ClientRequestHeaders;
import io.helidon.http.Header;
import io.helidon.http.HeaderName;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.media.MediaContext;
import io.helidon.http.media.MediaSupport;
import io.helidon.webclient.spi.DnsResolver;
import io.helidon.webclient.spi.WebClientService;
import io.helidon.webclient.spi.WebClientServiceProvider;

/**
 * This can be used by any HTTP client version, and does not act as a factory, for easy extensibility.
 */
@Prototype.Configured
@Prototype.Blueprint(decorator = HttpClientConfigSupport.HttpBuilderDecorator.class)
@Prototype.CustomMethods(HttpClientConfigSupport.HttpCustomMethods.class)
@Prototype.RegistrySupport
@Api.Stable
interface HttpClientConfigBlueprint extends HttpConfigBaseBlueprint {
    /**
     * Base uri used by the client in all requests.
     *
     * @return base uri of the client requests
     */
    @Option.Configured
    Optional<ClientUri> baseUri();

    /**
     * Base address used by the client in all requests.
     * This may be either an Inet address or a UNIX domain socket address.
     * <p>
     * A UNIX domain socket address overrides only the physical transport. The request URI resolved against
     * {@link #baseUri()} or an absolute request URI still provides the logical HTTP authority used for the
     * {@code Host} header, HTTP/2 {@code :authority}, SNI, and endpoint identification.
     *
     * @return base address of the client requests
     */
    @Option.Configured
    Optional<SocketAddress> baseAddress();

    /**
     * Client-side TLS SNI configuration.
     * <p>
     * If this is not configured, WebClient preserves the configured {@link #tls()} SSL parameters and uses the JDK TLS
     * defaults for SNI. If this is configured without an explicit {@code mode}, the resolved request URI host is used.
     *
     * @return SNI configuration
     */
    @Option.Configured
    Optional<SniConfig> sni();

    /**
     * Client policy for accepting and using HTTP {@code Alt-Svc} response advertisements.
     * <p>
     * Alternative service handling is disabled when this configuration is absent. Configure an empty
     * {@link ClientAltSvcConfig} to opt in with its defaults.
     *
     * @return alternative service policy, or empty if alternative service handling is disabled
     */
    @Api.Preview
    @Option.Configured
    Optional<ClientAltSvcConfig> altSvc();

    /**
     * Base query used by the client in all requests.
     *
     * @return base query of the client requests
     */
    Optional<UriQuery> baseQuery();

    /**
     * Base fragment used by the client in all requests (unless overwritten on
     * per-request basis).
     *
     * @return fragment to use
     */
    Optional<UriFragment> baseFragment();

    /**
     * Socket options for connections opened by this client.
     * If there is a value explicitly configured on this type and on the socket options,
     * the one configured on this type's builder will win:
     * <ul>
     *     <li>{@link #readTimeout()}</li>
     *     <li>{@link #connectTimeout()}</li>
     * </ul>
     *
     * @return socket options
     */
    @Option.Configured
    SocketOptions socketOptions();

    /**
     * DNS resolver to be used by this client.
     *
     * @return dns resolver
     */
    DnsResolver dnsResolver();

    /**
     * DNS address lookup preferences to be used by this client.
     * Default value is determined by capabilities of the system.
     *
     * @return dns address lookup strategy
     */
    DnsAddressLookup dnsAddressLookup();

    /**
     * Default headers to be used in every request from configuration.
     *
     * @return default headers
     */
    @Option.Configured("default-headers")
    Map<String, String> defaultHeadersMap();

    /**
     * Default headers to be used in every request.
     *
     * @return default headers
     */
    @Option.Singular
    Set<Header> headers();

    /**
     * Whether headers sensitive to cross-origin redirects should be filtered before the redirected request is sent.
     * <p>
     * When enabled, header names from {@link #redirectSensitiveHeaders()} are stripped on cross-origin redirects.
     *
     * @return whether redirect header filtering is enabled
     */
    @Option.Configured
    @Option.DefaultBoolean(true)
    boolean filterRedirectHeaders();

    /**
     * Whether redirects that preserve request method and entity may be followed across origins.
     * <p>
     * When disabled, {@code 307} and {@code 308} redirects, and {@code 301} and {@code 302} redirects of a
     * {@link io.helidon.http.Method#QUERY QUERY} request, to a different origin fail instead of replaying the request
     * entity to the redirect target.
     *
     * @return whether cross-origin redirects may replay request entities
     */
    @Option.Configured
    @Option.DefaultBoolean(false)
    boolean followCrossOriginEntityRedirects();

    /**
     * Request header names to strip on cross-origin redirects.
     * <p>
     * Header names are matched case-insensitively.
     * The returned set always contains {@value io.helidon.http.HeaderNames#AUTHORIZATION_NAME},
     * {@value io.helidon.http.HeaderNames#COOKIE_NAME}, and
     * {@value io.helidon.http.HeaderNames#PROXY_AUTHORIZATION_NAME}, even if any was not explicitly configured.
     *
     * @return sensitive redirect headers
     */
    @Option.Configured
    @Option.Singular
    @Option.DefaultCode("new @java.util.LinkedHashSet@<>(@java.util.Set@.of(@io.helidon.http.HeaderNames@.AUTHORIZATION, "
            + "@io.helidon.http.HeaderNames@.COOKIE, @io.helidon.http.HeaderNames@.PROXY_AUTHORIZATION))")
    Set<HeaderName> redirectSensitiveHeaders();

    /**
     * Default headers as a headers object. Creates a new instance for each call, so the returned value
     * can be safely mutated.
     *
     * @return default headers
     */
    default ClientRequestHeaders defaultRequestHeaders() {
        WritableHeaders<?> headers = WritableHeaders.create();
        headers().forEach(headers::set);
        return ClientRequestHeaders.create(headers);
    }

    /**
     * Configure media type parsing mode for HTTP {@code Content-Type} header.
     *
     * @return media type parsing mode
     */
    @Option.Configured
    @Option.Default("STRICT")
    ParserMode mediaTypeParserMode();

    /**
     * Configure the listener specific {@link io.helidon.http.encoding.ContentEncodingContext}.
     * This method discards all previously registered ContentEncodingContext.
     * If no content encoding context is registered, default encoding context is used.
     *
     * @return content encoding context
     */
    @Option.Configured
    ContentEncodingContext contentEncoding();

    /**
     * Configure the listener specific {@link io.helidon.http.media.MediaContext}.
     * This method discards all previously registered MediaContext.
     * If no media context is registered, default media context is used.
     *
     * @return media context
     */
    @Option.Configured
    @Option.Default("create()")
    MediaContext mediaContext();

    /**
     * Media supports (manually added). If both {@link #mediaContext()} and this is configured,
     * there will be a new context created from return of this method, with fallback of {@link #mediaContext()}.
     *
     * @return list of explicitly added media supports
     */
    @Option.Singular
    List<MediaSupport> mediaSupports();

    /**
     * WebClient services.
     *
     * @return services to use with this web client
     */
    @Option.Singular
    @Option.Configured
    @Option.Provider(WebClientServiceProvider.class)
    List<WebClientService> services();

    /**
     * Can be set to {@code true} to force the use of relative URIs in all requests,
     * regardless of the presence or absence of proxies or no-proxy lists.
     *
     * @return relative URIs flag
     */
    @Option.Configured
    @Option.DefaultBoolean(false)
    boolean relativeUris();

    /**
     * Client executor service.
     *
     * @return executor service to use when needed (such as for HTTP/2)
     */
    ExecutorService executor();

    /**
     * Whether Expect-100-Continue header is sent to verify server availability before sending an entity.
     * <p>
     * Defaults to {@code true}.
     * </p>
     *
     * @return whether Expect:100-Continue header should be sent on streamed transfers
     */
    @Option.Configured
    @Option.DefaultBoolean(true)
    boolean sendExpectContinue();

    /**
     * Maximum number of reusable physical connections each HTTP protocol retains for a single connection target.
     * A connection target identifies the logical HTTP authority, TLS configuration and generation, configured SNI, DNS
     * resolver and address lookup, selected proxy route, and physical transport. For UNIX domain socket transports, the
     * target includes the socket path and does not include proxy configuration.
     * <p>
     * Each configured HTTP protocol honors this common option independently; it is not an aggregate cache quota across
     * protocol versions. This is a retention limit, not a limit on concurrent requests or streams and not a hard cap on
     * live sockets. Active or draining connections may temporarily cause the number of live sockets for a target to
     * exceed this value. Each protocol retains at most {@code 1,000} connection-target entries; adding another target
     * retires the oldest cached target entry. The value must be greater than zero. Defaults to {@code 256}.
     *
     * @return maximum number of reusable physical connections retained per target by each HTTP protocol
     */
    @Option.Configured
    @Option.DefaultInt(256)
    int connectionCacheSize();

    /**
     * WebClient cookie manager.
     *
     * @return cookie manager to use
     */
    @Option.Configured
    Optional<WebClientCookieManager> cookieManager();

    /**
     * How long to wait for a response to Expect: 100-continue and, for HTTP/1.1 output stream uploads,
     * for a rejection after a transport failure.
     * The default is one second. The first wait occurs before the client sends the request body.
     * <p>
     * The second wait applies only if a transport write or close fails after the server sends {@code 100 Continue}.
     * The client waits for the final response headers for at most one second, subject to a shorter nonzero
     * read timeout and a minimum of one millisecond. It returns a 4xx or 5xx response received in time
     * or propagates the original failure.
     *
     * @return the configured timeout
     * @see io.helidon.webclient.api.ClientRequest#readContinueTimeout(java.time.Duration)
     */
    @Option.Configured
    @Option.Default("PT1S")
    Duration readContinueTimeout();

    /**
     * Whether to use protocol-specific JVM-wide connection caches shared by compatible WebClient instances.
     * <p>
     * When {@code true}, each HTTP protocol uses its own JVM-wide cache. Closing an individual client does not close
     * that shared cache. For each connection target, the first shared client to create the target entry establishes
     * its capacity from {@link #connectionCacheSize()} for as long as that entry remains cached. When {@code false},
     * each client owns its connection caches, which are closed when the client is closed. Defaults to {@code true}.
     * <p>
     * Transport observation partitions shared caches by observer configuration and meter registry. Observed clients
     * cannot borrow unobserved connections or connections reporting to another registry. The last client owning an
     * observed partition retires its cache when closed; asynchronous observer cleanup can finish after active
     * connections close. Use {@link ReleasableResource#closeResourceAsync()} to await that cleanup after all sharing
     * clients have been closed.
     *
     * @return whether to use protocol-specific JVM-wide shared connection caches
     */
    @Option.Configured
    @Option.DefaultBoolean(true)
    boolean shareConnectionCache();

    /**
     * If the entity is expected to be smaller that this number of bytes, it would be buffered in memory to optimize performance.
     * If bigger, streaming will be used.
     * <p>
     * Note that for some entity types we cannot use streaming, as they are already fully in memory (String, byte[]), for such
     * cases, this option is ignored. Default is 128Kb.
     *
     * @return maximal number of bytes to buffer in memory for supported writers
     */
    @Option.Configured
    @Option.DefaultInt(131072)
    int maxInMemoryEntity();

    /**
     * Buffer size used when writing data to the underlying socket on a client TCP
     * connection. A value that is less or equal to 1 can be set to disable buffering
     * at this level. Note that if writing data to the socket in small chunks, they
     * may not be delivered to the network immediately due to Nagle's algorithm (i.e.,
     * if TCP_NO_DELAY is turned off).
     *
     * @return number of bytes in write buffer
     */
    @Option.Configured
    @Option.DefaultInt(4096)
    int writeBufferSize();

    /**
     * Socket lifecycle callbacks. The default implementation does nothing, and
     * Initializer logic that is called immediately after the client connection is
     * established, before any TLS or HTTP data is written. The default initializer
     * does nothing.
     *
     * @return The socket listener.
     */
    @Option.Default("createNoop()")
    ConnectionListener connectionListener();
}
