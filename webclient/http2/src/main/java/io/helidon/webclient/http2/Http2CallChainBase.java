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

package io.helidon.webclient.http2;

import java.io.InputStream;
import java.net.SocketAddress;
import java.net.UnixDomainSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import io.helidon.common.buffers.BufferData;
import io.helidon.http.ClientRequestHeaders;
import io.helidon.http.ClientResponseHeaders;
import io.helidon.http.Header;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.LogFormatter;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentDecoder;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.media.ReadableEntity;
import io.helidon.webclient.api.ClientConnection;
import io.helidon.webclient.api.ClientConnectionTarget;
import io.helidon.webclient.api.ClientResponseEntity;
import io.helidon.webclient.api.ClientUri;
import io.helidon.webclient.api.ConnectionKey;
import io.helidon.webclient.api.HttpClientConfig;
import io.helidon.webclient.api.HttpClientResponse;
import io.helidon.webclient.api.ProxyRoute;
import io.helidon.webclient.api.ReleasableResource;
import io.helidon.webclient.api.ResolvedClientTarget;
import io.helidon.webclient.api.TcpClientConnection;
import io.helidon.webclient.api.WebClientProtocolResponse;
import io.helidon.webclient.api.WebClientServiceRequest;
import io.helidon.webclient.api.WebClientServiceResponse;
import io.helidon.webclient.spi.WebClientService;

import static io.helidon.http.HeaderNames.CONTENT_ENCODING;
import static io.helidon.webclient.api.ClientRequestBase.USER_AGENT_HEADER;

abstract class Http2CallChainBase implements WebClientService.TransportChain {
    private final Http2ClientImpl http2Client;
    private final HttpClientConfig clientConfig;
    private final Http2ClientRequestImpl clientRequest;
    private final Http1FallbackHandler http1FallbackHandler;
    private final CompletableFuture<WebClientServiceResponse> whenComplete;
    private Http2ClientStream stream;
    private HttpClientResponse response;
    private ClientRequestHeaders requestHeaders;
    private Status responseStatus;
    private ResolvedClientTarget responseTarget;
    private Http2AltSvcCache.Selection selectedAlternative;
    private WebClientProtocolResponse pendingProtocolResponse;
    private boolean explicitConnectionRequest;
    private ClientConnectionTarget.LookupKey connectionLookupKey;

    Http2CallChainBase(Http2ClientImpl http2Client,
                       Http2ClientRequestImpl clientRequest,
                       CompletableFuture<WebClientServiceResponse> whenComplete,
                       Http1FallbackHandler http1FallbackHandler) {

        this.http2Client = http2Client;
        this.clientConfig = http2Client.clientConfig();
        this.clientRequest = clientRequest;
        this.whenComplete = whenComplete;
        this.http1FallbackHandler = http1FallbackHandler;
    }

    static WebClientServiceResponse createServiceResponse(WebClientServiceRequest serviceRequest,
                                                          HttpClientConfig clientConfig,
                                                          Http2ClientStream stream,
                                                          CompletableFuture<WebClientServiceResponse> whenComplete,
                                                          Status responseStatus,
                                                          ClientResponseHeaders clientResponseHeaders,
                                                          boolean streamingUpload) {
        WebClientServiceResponse.Builder builder = WebClientServiceResponse.builder();
        boolean advertisedTrailers = clientResponseHeaders.contains(HeaderNames.TRAILER);

        // we need an instance to create it, so let's just use a reference
        AtomicReference<WebClientServiceResponse> response = new AtomicReference<>();
        if (stream.hasEntity()) {
            ContentDecoder decoder = contentDecoder(clientResponseHeaders, clientConfig);
            var wireInput = new RequestingInputStream(stream, whenComplete, response);
            InputStream decoded = decoder.apply(wireInput);
            // A decoder can still supply bytes to a forwarding service after the wire input is exhausted.
            if (advertisedTrailers || decoded != wireInput) {
                var tracked = new EntityReadTrackingStream(decoded);
                stream.decodedInputStream(tracked);
                decoded = tracked;
            }
            builder.inputStream(decoded);
        }
        if (advertisedTrailers) {
            builder.trailers(stream.responseTrailers());
        } else if (!streamingUpload) {
            // Streaming uploads use the builder's empty trailers when none are advertised.
            builder.trailers(CompletableFuture.failedFuture(new IllegalStateException("No trailers are expected.")));
        }
        WebClientServiceResponse serviceResponse = builder
                .serviceRequest(serviceRequest)
                .whenComplete(whenComplete)
                .status(responseStatus)
                .headers(clientResponseHeaders)
                .connection(stream)
                .build();

        response.set(serviceResponse);
        return serviceResponse;
    }

    static Http2Headers readHeaders(Http2ClientStream stream) {
        return readHeaders(stream, null);
    }

    static boolean canCompleteEntityWithoutReading(InputStream inputStream) {
        return inputStream instanceof RequestingInputStream requesting
                && (requesting.finished || (!requesting.hasPendingPayload() && requesting.stream.entityFullyRead()));
    }

    static long bytesRead(InputStream inputStream) {
        return inputStream instanceof RequestingInputStream requesting ? requesting.bytesRead : 0;
    }

    static void discardEntity(InputStream inputStream) {
        if (inputStream instanceof RequestingInputStream requesting) {
            requesting.finished = true;
            requesting.currentBuffer = null;
        }
    }

    static boolean readPendingTrailers(InputStream inputStream, boolean waitForTrailers) {
        // Only wait after the original stream supplied DATA to the entity reader.
        return inputStream instanceof RequestingInputStream requesting
                && !requesting.hasPendingPayload()
                && requesting.stream.readPendingTrailers(waitForTrailers && requesting.currentBuffer != null);
    }

    static Http2Headers readHeaders(Http2ClientStream stream, Duration readTimeout) {
        try {
            Http2Headers headers = readTimeout == null ? stream.readHeaders() : stream.readHeaders(readTimeout);
            stream.finishNoContent();
            return headers;
        } catch (Http2Exception e) {
            resetAndClose(stream, e);
            throw e;
        }
    }

    static Status waitFor100Continue(Http2ClientStream stream) {
        return waitFor100Continue(stream, null);
    }

    static Status waitFor100Continue(Http2ClientStream stream, Duration readContinueTimeout) {
        try {
            return stream.waitFor100Continue(readContinueTimeout);
        } catch (Http2Exception e) {
            resetAndClose(stream, e);
            throw e;
        }
    }

    protected static Http2Headers prepareHeaders(Method method, ClientRequestHeaders headers, ClientUri uri) {
        Http2Headers h2Headers = Http2Headers.create(headers);
        h2Headers.method(method);
        if (!Method.CONNECT.equals(method)) {
            h2Headers.path(requestTarget(uri));
            h2Headers.scheme(uri.scheme());
        }

        return h2Headers;
    }

    static void alignHostHeader(ClientUri uri, ClientRequestHeaders requestHeaders) {
        requestHeaders.first(Http2Headers.AUTHORITY_NAME)
                .ifPresentOrElse(authority -> requestHeaders.set(HeaderValues.create(HeaderNames.HOST, authority)),
                                 () -> requestHeaders.setIfAbsent(HeaderValues.create(HeaderNames.HOST, uri.authority())));
    }

    @Override
    public WebClientServiceResponse proceed(WebClientServiceRequest serviceRequest) {
        ClientUri uri = serviceRequest.uri();
        requestHeaders = serviceRequest.headers();
        explicitConnectionRequest = clientRequest.connection().isPresent() && !clientRequest.ownsExplicitConnection();
        http1FallbackHandler.explicitConnection(explicitConnectionRequest);

        clientRequest.sanitizeRedirectHeaders(uri, requestHeaders);
        boolean originAuthorityOverride = requestHeaders.contains(Http2Headers.AUTHORITY_NAME)
                || requestHeaders.contains(HeaderNames.HOST);
        alignHostHeader(uri, requestHeaders);
        requestHeaders.remove(HeaderNames.CONNECTION, LogHeaderConsumer.INSTANCE);
        requestHeaders.setIfAbsent(USER_AGENT_HEADER);

        ConnectionKey connectionKey = Http2ConnectionKeys.create(uri, clientRequest, clientConfig, requestHeaders);
        ClientConnectionTarget connectionTarget = connectionTarget(uri,
                                                                    requestHeaders,
                                                                    connectionKey,
                                                                    originAuthorityOverride);
        ClientConnectionTarget.LookupKey connectionLookupKey = this.connectionLookupKey;

        Http2ConnectionCache cache = http2Client.connectionCache();
        Http2AltSvcCache.Selection alternative = null;
        if (http2Client.altSvcEnabled()) {
            if (connectionLookupKey == null) {
                alternative = cache.currentAlternative(connectionTarget, explicitConnectionRequest);
            } else {
                Http2AltSvcCache.Candidate candidate = cache.currentAlternative(connectionLookupKey,
                                                                                 explicitConnectionRequest);
                if (candidate != null) {
                    ClientConnectionTarget candidateTarget = originAuthorityOverride
                            ? ClientConnectionTarget.create(connectionKey,
                                                            uri,
                                                            requestHeaders,
                                                            candidate.proxyRoute())
                            : ClientConnectionTarget.create(connectionKey, uri.scheme(), candidate.proxyRoute());
                    alternative = cache.currentAlternative(candidateTarget, explicitConnectionRequest);
                    if (alternative != null) {
                        connectionTarget = candidateTarget;
                        connectionLookupKey = null;
                        clientRequest.selectedProxyRoute(connectionTarget.proxyRoute());
                    }
                }
            }
        }

        Http2ConnectionAttemptResult result;
        if (alternative == null) {
            result = newOriginStream(cache,
                                     connectionTarget,
                                     connectionLookupKey,
                                     uri,
                                     serviceRequest);
        } else {
            try {
                result = cache.newAlternativeStream(http2Client,
                                                    alternative,
                                                    clientRequest,
                                                    http1FallbackHandler);
            } catch (AlternativeConnectionException e) {
                if (e.reason() == AlternativeConnectionException.Reason.PRE_SEND_FAILURE) {
                    cache.recordAlternativeFailure(e.selection());
                }
                try {
                    result = newOriginStream(cache, connectionTarget, null, uri, serviceRequest);
                } catch (RuntimeException | Error originFailure) {
                    originFailure.addSuppressed(e);
                    throw originFailure;
                }
            }
        }

        responseTarget = result.resolvedTarget().orElse(null);
        selectedAlternative = result.alternative().orElse(null);

        try {
            if (connectionLookupKey != null) {
                clientRequest.selectedProxyRoute(result.connectionTarget().proxyRoute());
            }
            if (result.result() == Http2ConnectionAttemptResult.Result.HTTP_2) {
                // ALPN, prior knowledge, or upgrade success
                this.stream = result.stream();
                ClientRequestHeaders transportHeaders = requestHeaders;
                if (selectedAlternative != null) {
                    transportHeaders = ClientRequestHeaders.create(WritableHeaders.create(requestHeaders));
                    transportHeaders.set(HeaderValues.create(HeaderNames.ALT_USED,
                                                             selectedAlternative.authority().toString()));
                    requestHeaders = transportHeaders;
                }
                try {
                    return doProceed(serviceRequest, transportHeaders, result.stream());
                } finally {
                    if (selectedAlternative != null) {
                        transportHeaders.remove(HeaderNames.ALT_USED);
                    }
                }
            } else {
                // upgrade failed
                this.response = result.response();
                return doProceed(serviceRequest, result.response());
            }
        } catch (StreamTimeoutException e) {
            //This request was waiting for 100 Continue, but it was very likely not supported by the server.
            //Do not remove connection from the cache in that case.
            Http2ClientConnectionHandler resultHandler = result.handler();
            if (resultHandler != null
                    && !clientRequest().outputStreamRedirect()
                    && (clientRequest.connection().isEmpty()
                            || Http2ClientConnectionHandler.ownsExplicitConnection(clientRequest))) {
                Http2AltSvcCache.Selection failedAlternative = result.alternative().orElse(null);
                if (failedAlternative == null) {
                    cache.remove(result.connectionTarget(), resultHandler);
                } else {
                    cache.removeAlternative(failedAlternative);
                }
                closeFailedStream(result);
            }
            throw e;
        } catch (RuntimeException e) {
            closeFailedStream(result);
            throw e;
        }
    }

    ClientRequestHeaders requestHeaders() {
        return requestHeaders;
    }

    Status responseStatus() {
        return responseStatus;
    }

    boolean hasRequestEntity() {
        return false;
    }

    Object requestEntity() {
        return null;
    }

    void releaseRequestEntity() {
    }

    @Override
    public String protocolId() {
        return response == null ? http1FallbackHandler.actualProtocolId() : response.protocolId();
    }

    @Override
    public Optional<WebClientProtocolResponse> protocolResponse(WebClientServiceResponse response) {
        if (this.response != null) {
            return Optional.empty();
        }
        Optional<WebClientProtocolResponse> result = Optional.ofNullable(pendingProtocolResponse);
        pendingProtocolResponse = null;
        if (result.isPresent() && !http2Client.responseNotificationsManagedByWebClient()) {
            http2Client.publishResponse(result.get());
            return Optional.empty();
        }
        return result;
    }

    void publishProtocolResponse() {
        WebClientProtocolResponse response = pendingProtocolResponse;
        pendingProtocolResponse = null;
        if (response != null) {
            http2Client.publishResponse(response);
        }
    }

    CompletableFuture<WebClientServiceResponse> whenComplete() {
        return whenComplete;
    }

    /**
     * HTTP/2.
     *
     * @param serviceRequest request
     * @param headers        used request headers
     * @param stream         allocated stream for the current request
     * @return correct response
     */
    protected abstract WebClientServiceResponse doProceed(WebClientServiceRequest serviceRequest,
                                                          ClientRequestHeaders headers,
                                                          Http2ClientStream stream);

    /**
     * HTTP/1 - failed to upgrade to HTTP/2.
     *
     * @param serviceRequest request
     * @param response       HTTP/1 response
     * @return correct response
     */
    protected WebClientServiceResponse doProceed(WebClientServiceRequest serviceRequest, HttpClientResponse response) {
        this.responseStatus = response.status();

        WebClientServiceResponse.Builder builder = WebClientServiceResponse.builder();
        ReadableEntity entity = response.entity();
        var resource = new Http1ResponseResource(response, entity);
        if (resource.inputStream() != null) {
            builder.inputStream(resource.inputStream());
        }
        return builder
                .serviceRequest(serviceRequest)
                .whenComplete(whenComplete)
                .status(response.status())
                .headers(response.headers())
                .connection(resource)
                .build();
    }

    protected WebClientServiceResponse readResponse(WebClientServiceRequest serviceRequest, Http2ClientStream stream) {
        return readResponse(serviceRequest, stream, null);
    }

    protected WebClientServiceResponse readResponse(WebClientServiceRequest serviceRequest,
                                                    Http2ClientStream stream,
                                                    Duration readTimeout) {
        Http2Headers headers = readHeaders(stream, readTimeout);

        ClientResponseHeaders responseHeaders = ClientResponseHeaders.create(headers.httpHeaders(),
                                                                              clientConfig.mediaTypeParserMode());
        this.responseStatus = headers.status();
        captureProtocolResponse(responseStatus, responseHeaders);

        return createServiceResponse(serviceRequest, clientConfig, stream, whenComplete, responseStatus, responseHeaders, false);
    }

    protected void captureProtocolResponse(Status status, ClientResponseHeaders headers) {
        if (!http2Client.altSvcNotificationsEnabled() || pendingProtocolResponse != null) {
            return;
        }

        Http2AltSvcCache.Selection alternative = selectedAlternative;
        if (alternative != null) {
            boolean misdirected = status.code() == Status.MISDIRECTED_REQUEST_421_CODE;
            if (misdirected) {
                http2Client.connectionCache().recordAlternativeMisdirected(alternative);
            }
            if (!misdirected && responseTarget != null && headers.contains(HeaderNames.ALT_SVC)) {
                pendingProtocolResponse = WebClientProtocolResponse.createAlternative(responseTarget,
                                                                                      explicitConnectionRequest,
                                                                                      protocolId(),
                                                                                      status,
                                                                                      headers,
                                                                                      Instant.now(),
                                                                                      alternative.authority());
            }
        } else if (responseTarget != null && headers.contains(HeaderNames.ALT_SVC)) {
            pendingProtocolResponse = WebClientProtocolResponse.create(responseTarget,
                                                                       explicitConnectionRequest,
                                                                       protocolId(),
                                                                       status,
                                                                       headers,
                                                                       Instant.now());
        }
    }

    protected HttpClientConfig clientConfig() {
        return clientConfig;
    }

    protected Http2ClientRequestImpl clientRequest() {
        return clientRequest;
    }

    protected void stream(Http2ClientStream stream) {
        this.stream = stream;
    }

    void closeResponse() {
        if (response != null) {
            response.close();
        }
        if (stream != null) {
            try {
                stream.cancel();
            } finally {
                stream.close();
            }
        }
    }

    private static void resetAndClose(Http2ClientStream stream, Http2Exception e) {
        stream.resetAndClose(e.code());
    }

    private static ContentDecoder contentDecoder(ClientResponseHeaders responseHeaders, HttpClientConfig clientConfig) {
        ContentEncodingContext encodingSupport = clientConfig.contentEncoding();
        if (encodingSupport.contentDecodingEnabled() && responseHeaders.contains(CONTENT_ENCODING)) {
            String contentEncoding = responseHeaders.get(CONTENT_ENCODING).get();
            if (encodingSupport.contentDecodingSupported(contentEncoding)) {
                return encodingSupport.decoder(contentEncoding);
            }
        }
        return ContentDecoder.NO_OP;
    }

    private static String requestTarget(ClientUri uri) {
        String requestTarget = uri.pathWithQueryAndFragment();
        var fragment = uri.fragment();
        if (!fragment.hasValue()) {
            return requestTarget;
        }
        String rawFragment = fragment.rawValue();
        int fragmentLength = requestTarget.endsWith(rawFragment) ? rawFragment.length() : fragment.value().length();
        return requestTarget.substring(0, requestTarget.length() - fragmentLength - 1);
    }

    private ClientConnectionTarget connectionTarget(ClientUri uri,
                                                    ClientRequestHeaders headers,
                                                    ConnectionKey connectionKey,
                                                    boolean originAuthorityOverride) {
        connectionLookupKey = null;
        boolean ownsExplicitConnection = Http2ClientConnectionHandler.ownsExplicitConnection(clientRequest);
        ClientConnection explicitConnection = clientRequest.connection().orElse(null);
        ClientConnectionTarget explicitTarget = null;
        if (explicitConnection != null) {
            clientRequest.clearSelectedProxyRoute();
            if (explicitConnection instanceof TcpClientConnection tcpConnection) {
                ResolvedClientTarget resolvedTarget = tcpConnection.resolvedTarget().orElse(null);
                Optional<ProxyRoute> matchingRoute = ClientConnectionTarget.matchingRoute(explicitConnection,
                                                                                           connectionKey,
                                                                                           uri,
                                                                                           headers);
                if (matchingRoute.isPresent()) {
                    clientRequest.selectedProxyRoute(matchingRoute.get());
                    if (resolvedTarget != null) {
                        explicitTarget = resolvedTarget.logicalTarget();
                    }
                }
            }
        }
        if (ownsExplicitConnection && explicitConnection != null && explicitTarget == null) {
            clientRequest.clearConnection();
            explicitConnection.closeResource();
            explicitConnection = null;
        }
        if (explicitTarget != null) {
            return explicitTarget;
        }

        SocketAddress address = clientRequest.address().orElse(null);
        if (address instanceof UnixDomainSocketAddress udsAddress) {
            clientRequest.clearSelectedProxyRoute();
            return ClientConnectionTarget.createUnixDomainSocket(connectionKey, uri, headers, udsAddress);
        }

        ProxyRoute selectedProxyRoute = clientRequest.selectedProxyRoute().orElse(null);
        if (explicitConnection == null
                && selectedProxyRoute == null
                && connectionKey.proxy().ipNoProxyConfigured()) {
            connectionLookupKey = originAuthorityOverride
                    ? ClientConnectionTarget.lookupKey(connectionKey, uri, headers)
                    : ClientConnectionTarget.lookupKey(connectionKey, uri.scheme());
            clientRequest.clearSelectedProxyRoute();
            return null;
        }

        ClientConnectionTarget connectionTarget;
        if (originAuthorityOverride) {
            connectionTarget = selectedProxyRoute == null
                    ? ClientConnectionTarget.create(connectionKey, uri, headers)
                    : ClientConnectionTarget.create(connectionKey, uri, headers, selectedProxyRoute);
        } else {
            connectionTarget = selectedProxyRoute == null
                    ? ClientConnectionTarget.create(connectionKey, uri.scheme())
                    : ClientConnectionTarget.create(connectionKey, uri.scheme(), selectedProxyRoute);
        }
        if (explicitConnection == null || clientRequest.selectedProxyRoute().isPresent()) {
            clientRequest.selectedProxyRoute(connectionTarget.proxyRoute());
        }
        return connectionTarget;
    }

    private Http2ConnectionAttemptResult newOriginStream(Http2ConnectionCache cache,
                                                         ClientConnectionTarget connectionTarget,
                                                         ClientConnectionTarget.LookupKey connectionLookupKey,
                                                         ClientUri uri,
                                                         WebClientServiceRequest serviceRequest) {
        return connectionLookupKey == null
                ? cache.newStream(http2Client,
                                  connectionTarget,
                                  clientRequest,
                                  uri,
                                  serviceRequest,
                                  http1FallbackHandler)
                : cache.newStream(http2Client,
                                  connectionLookupKey,
                                  clientRequest,
                                  uri,
                                  serviceRequest,
                                  http1FallbackHandler);
    }

    private void closeFailedStream(Http2ConnectionAttemptResult result) {
        if (result.result() == Http2ConnectionAttemptResult.Result.HTTP_2) {
            Http2ClientStream failedStream = result.stream();
            try {
                failedStream.cancel();
            } catch (RuntimeException ignored) {
                // Preserve the original request failure; close still releases the reserved stream slot.
            } finally {
                failedStream.close();
            }
        }
    }

    private static final class LogHeaderConsumer implements Consumer<Header> {
        private static final System.Logger LOGGER = System.getLogger(LogHeaderConsumer.class.getName());
        private static final LogHeaderConsumer INSTANCE = new LogHeaderConsumer();

        @Override
        public void accept(Header httpHeader) {
            if (LOGGER.isLoggable(System.Logger.Level.DEBUG)) {
                LOGGER.log(System.Logger.Level.DEBUG,
                           "HTTP/2 request contains wrong header, removing {0}",
                           LogFormatter.escape(httpHeader.name()));
            }
        }
    }

    private static class RequestingInputStream extends InputStream {
        private final Http2ClientStream stream;
        private final Runnable entityProcessedRunnable;

        private BufferData currentBuffer;
        private boolean finished;
        private long bytesRead;

        RequestingInputStream(Http2ClientStream stream,
                              CompletableFuture<WebClientServiceResponse> whenComplete,
                              AtomicReference<WebClientServiceResponse> response) {
            this.stream = stream;
            stream.responseInputStream(this);
            // we can only get the response at the time of completion, as the instance is created after this constructor
            // returns
            this.entityProcessedRunnable = () -> whenComplete.complete(response.get());
        }

        @Override
        public int read() {
            if (finished) {
                return -1;
            }
            ensureBuffer(512);
            if (finished || currentBuffer == null) {
                return -1;
            }
            int value = currentBuffer.read();
            if (value >= 0) {
                bytesRead++;
            }
            return value;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (finished) {
                return -1;
            }
            ensureBuffer(len);
            if (finished || currentBuffer == null) {
                return -1;
            }
            int count = currentBuffer.read(b, off, len);
            if (count > 0) {
                bytesRead += count;
            }
            return count;
        }

        private void ensureBuffer(int estimate) {
            if (currentBuffer != null && currentBuffer.consumed()) {
                currentBuffer = null;
            }
            if (currentBuffer == null) {
                currentBuffer = stream.read(estimate);
                if (currentBuffer == null || currentBuffer == BufferData.empty()) {
                    entityProcessedRunnable.run();
                    finished = true;
                }
            }
        }

        private boolean hasPendingPayload() {
            return currentBuffer != null && !currentBuffer.consumed();
        }
    }

    protected static class Http1ResponseResource implements ReleasableResource {
        private final HttpClientResponse response;
        private final ClientResponseEntity.StreamingResponse owner;
        private final EntityReadTrackingStream inputStream;

        Http1ResponseResource(HttpClientResponse response, ReadableEntity entity) {
            this.response = response;
            this.owner = entity instanceof ClientResponseEntity clientEntity
                    ? clientEntity.streamingResponse().orElse(null)
                    : null;
            if (entity.hasEntity()) {
                this.inputStream = new EntityReadTrackingStream(entity.inputStream());
            } else {
                this.inputStream = null;
            }
        }

        EntityReadTrackingStream inputStream() {
            return inputStream;
        }

        void closeStreaming(Runnable checkEof) {
            try (HttpClientResponse _ = response) {
                if (owner != null) {
                    owner.closeStreaming(checkEof);
                }
            }
        }

        void finishStreaming(Runnable checkEof) {
            try (HttpClientResponse _ = response) {
                if (owner != null) {
                    owner.finishStreaming(checkEof);
                }
            }
        }

        void abandonStreaming() {
            try (HttpClientResponse _ = response) {
                if (owner != null) {
                    owner.abandonStreaming();
                }
            }
        }

        @Override
        public void closeResource() {
            response.close();
        }
    }
}
