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

package io.helidon.webserver.http2;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import io.helidon.common.LazyValue;
import io.helidon.common.buffers.BufferData;
import io.helidon.common.concurrency.limits.LimitAlgorithm;
import io.helidon.common.context.Context;
import io.helidon.common.context.Contexts;
import io.helidon.common.socket.PeerInfo;
import io.helidon.common.uri.UriInfo;
import io.helidon.common.uri.UriQuery;
import io.helidon.http.Header;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.HttpPrologue;
import io.helidon.http.RequestedUriDiscoveryContext;
import io.helidon.http.RoutedPath;
import io.helidon.http.ServerRequestHeaders;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentDecoder;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.media.ReadableEntity;
import io.helidon.http.media.ReadableEntityBase;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.TransferBufferProvider;
import io.helidon.webserver.ListenerContext;
import io.helidon.webserver.ProxyProtocolData;
import io.helidon.webserver.SniContext;
import io.helidon.webserver.http.HttpSecurity;
import io.helidon.webserver.http.RoutingRequest;

/**
 * HTTP/2 server request.
 */
class Http2ServerRequest implements RoutingRequest, TransferBufferProvider {
    private static final RequestedUriDiscoveryContext DEFAULT_REQUESTED_URI_DISCOVERY_CONTEXT =
            RequestedUriDiscoveryContext.builder()
                    .build();

    private static final Runnable NO_OP_RUNNABLE = () -> {
    };
    private final Http2Headers http2Headers;
    private final ServerRequestHeaders headers;
    private final ConnectionContext ctx;
    private final HttpPrologue originalPrologue;
    private final int requestId;
    private final String authority;
    private final LazyValue<ReadableEntity> entity;
    private final HttpSecurity security;
    private final LazyValue<UriInfo> uriInfo = LazyValue.create(this::createUriInfo);
    private final LimitAlgorithm.Outcome limitOutcome;

    private HttpPrologue prologue;
    private RoutedPath path;
    private WritableHeaders<?> writable;
    private Context context;
    // preparation for continue support in HTTP/2
    private boolean continueSent;
    private boolean streamFilterRegistered;
    private ByteBuffer transferBuffer;
    private UnaryOperator<InputStream> streamFilter = UnaryOperator.identity();
    private String matchingPattern;
    private Supplier<Optional<String>> matchingPatternSupplier;

    Http2ServerRequest(ConnectionContext ctx,
                       HttpSecurity security,
                       HttpPrologue prologue,
                       Http2Headers headers,
                       ContentDecoder decoder,
                       int requestId,
                       boolean hasEntity,
                       Supplier<BufferData> entitySupplier,
                       LimitAlgorithm.Outcome limitOutcome,
                       long maxPayloadSize,
                       long maxBufferedEntitySize) {
        this.ctx = ctx;
        this.security = security;
        this.originalPrologue = prologue;
        this.http2Headers = headers;
        this.requestId = requestId;
        WritableHeaders<?> requestHeaders = requestHeaders(headers);
        this.authority = requestHeaders.first(HeaderNames.HOST).orElse(null);
        this.headers = ServerRequestHeaders.create(requestHeaders);
        this.limitOutcome = limitOutcome;

        if (hasEntity) {
            long exactLength = this.headers.contentLength().orElse(-1);
            this.entity = LazyValue.create(() -> new Http2ServerRequestEntity(streamFilter,
                                                                              decoder,
                                                                              it -> entitySupplier.get(),
                                                                              NO_OP_RUNNABLE,
                                                                              this.headers,
                                                                              ctx.listenerContext().mediaContext(),
                                                                              maxPayloadSize,
                                                                              maxBufferedEntitySize,
                                                                              streamFilterRegistered ? -1 : exactLength));
        } else {
            this.entity = LazyValue.create(ReadableEntityBase.empty());
        }

    }

    static WritableHeaders<?> requestHeaders(Http2Headers headers) {
        WritableHeaders<?> requestHeaders = WritableHeaders.create(headers.httpHeaders());
        String authority = headers.authority();
        if (authority != null && !authority.isEmpty()) {
            requestHeaders.set(HeaderValues.create(HeaderNames.HOST, authority));
        }
        return requestHeaders;
    }

    @SuppressWarnings("checkstyle:ParameterNumber")
    static Http2ServerRequest create(ConnectionContext ctx,
                                     HttpSecurity security,
                                     HttpPrologue httpPrologue,
                                     Http2Headers headers,
                                     ContentDecoder decoder,
                                     int streamId,
                                     boolean hasEntity,
                                     Supplier<BufferData> entitySupplier,
                                     LimitAlgorithm.Outcome limitOutcome,
                                     long maxPayloadSize,
                                     long maxBufferedEntitySize) {
        return new Http2ServerRequest(ctx,
                                      security,
                                      httpPrologue,
                                      headers,
                                      decoder,
                                      streamId,
                                      hasEntity,
                                      entitySupplier,
                                      limitOutcome,
                                      maxPayloadSize,
                                      maxBufferedEntitySize);
    }

    @Override
    public void reset() {
    }

    @Override
    public boolean isSecure() {
        return ctx.isSecure();
    }

    @Override
    public RoutedPath path() {
        return path;
    }

    @Override
    public ReadableEntity content() {
        return entity.get();
    }

    @Override
    public String socketId() {
        return ctx.childSocketId();
    }

    @Override
    public String serverSocketId() {
        return ctx.socketId();
    }

    @Override
    public HttpPrologue prologue() {
        return prologue == null ? originalPrologue : prologue;
    }

    @Override
    public ServerRequestHeaders headers() {
        return headers;
    }

    @Override
    public UriQuery query() {
        return prologue().query();
    }

    @Override
    public PeerInfo remotePeer() {
        return ctx.remotePeer();
    }

    @Override
    public PeerInfo localPeer() {
        return ctx.localPeer();
    }

    @Override
    public String authority() {
        return authority;
    }

    @Override
    public void header(Header header) {
        if (writable == null) {
            writable = WritableHeaders.create(headers);
        }
        writable.set(header);
    }

    @Override
    public int id() {
        return requestId;
    }

    @Override
    public Http2ServerRequest path(RoutedPath routedPath) {
        this.path = routedPath;
        return this;
    }

    @Override
    public RoutingRequest prologue(HttpPrologue newPrologue) {
        this.prologue = newPrologue;
        return this;
    }

    @Override
    public RoutingRequest matchingPattern(String matchingPattern) {
        this.matchingPattern = matchingPattern;
        this.matchingPatternSupplier = null;
        return this;
    }

    @Override
    public RoutingRequest matchingPattern(Supplier<Optional<String>> matchingPattern) {
        Objects.requireNonNull(matchingPattern, "Parameter 'matchingPattern' is null!");
        this.matchingPatternSupplier = LazyValue.create(() -> Objects.requireNonNull(matchingPattern.get(),
                                                                                     "Matching pattern supplier returned null"));
        this.matchingPattern = null;
        return this;
    }

    @Override
    public Optional<String> matchingPattern() {
        Supplier<Optional<String>> matchingPatternSupplier = this.matchingPatternSupplier;
        if (matchingPatternSupplier != null) {
            return matchingPatternSupplier.get();
        }
        return Optional.ofNullable(matchingPattern);
    }

    @Override
    public ByteBuffer transferBuffer() {
        ByteBuffer buffer = transferBuffer;
        if (buffer == null) {
            buffer = ByteBuffer.allocate(8192);
            transferBuffer = buffer;
        }
        return buffer;
    }

    @Override
    public ListenerContext listenerContext() {
        return ctx.listenerContext();
    }

    @Override
    public Context context() {
        if (context == null) {
            context = Contexts.context().orElseGet(() -> Context.builder()
                    .parent(ctx.listenerContext().context())
                    .id("[" + serverSocketId() + " " + socketId() + "] http/1.1: " + requestId)
                    .build());
            if (limitOutcome != null) {
                context.register(limitOutcome);
            }
        }
        return context;
    }

    @Override
    public HttpSecurity security() {
        return security;
    }

    @Override
    public UriInfo requestedUri() {
        return uriInfo.get();
    }

    @Override
    public boolean continueSent() {
        return continueSent;
    }

    @Override
    public void streamFilter(UnaryOperator<InputStream> filterFunction) {
        Objects.requireNonNull(filterFunction);
        streamFilterRegistered = true;
        UnaryOperator<InputStream> current = this.streamFilter;
        this.streamFilter = it -> filterFunction.apply(current.apply(it));
    }

    @Override
    public Optional<ProxyProtocolData> proxyProtocolData() {
        return ctx.proxyProtocolData();
    }

    @Override
    public Optional<String> sniRequestedHost() {
        return ctx.sniContext().flatMap(SniContext::presentedHost);
    }

    @Override
    public Optional<String> sniMatchedHost() {
        return ctx.sniContext().flatMap(SniContext::matchedHost);
    }

    private UriInfo createUriInfo() {
        return ctx.listenerContext().config().requestedUriDiscoveryContext()
                .orElse(DEFAULT_REQUESTED_URI_DISCOVERY_CONTEXT)
                .uriInfo(remotePeer().address(),
                         localPeer().address(),
                         path.absolute().path(),
                         http2Headers.scheme(),
                         headers,
                         query(),
                         isSecure());
    }
}
