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

package io.helidon.webclient.http1;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.UnixDomainSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.Supplier;

import io.helidon.common.ParserHelper;
import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.Bytes;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.HelidonSocket;
import io.helidon.common.uri.UriFragment;
import io.helidon.http.ClientRequestHeaders;
import io.helidon.http.ClientResponseHeaders;
import io.helidon.http.Header;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.Headers;
import io.helidon.http.Http1HeadersParser;
import io.helidon.http.HttpPrologue;
import io.helidon.http.HttpTransportObserver;
import io.helidon.http.HttpTransportObserver.ConnectionObservation;
import io.helidon.http.HttpTransportObserver.ConnectionOutcome;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentDecoder;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.http1.Http1ConnectionListener;
import io.helidon.webclient.api.ClientAltSvcConfig;
import io.helidon.webclient.api.ClientConnection;
import io.helidon.webclient.api.ClientConnectionTarget;
import io.helidon.webclient.api.ClientRequestBase;
import io.helidon.webclient.api.ClientUri;
import io.helidon.webclient.api.ConnectionKey;
import io.helidon.webclient.api.HttpClientConfig;
import io.helidon.webclient.api.HttpTransportObserverSupport;
import io.helidon.webclient.api.HttpTransportObserverSupport.ConnectionObservationContext;
import io.helidon.webclient.api.Proxy;
import io.helidon.webclient.api.ProxyRoute;
import io.helidon.webclient.api.TcpClientConnection;
import io.helidon.webclient.api.WebClientProtocolResponse;
import io.helidon.webclient.api.WebClientServiceRequest;
import io.helidon.webclient.api.WebClientServiceResponse;
import io.helidon.webclient.spi.WebClientService;

abstract class Http1CallChainBase implements WebClientService.TransportChain {
    private static final Supplier<IllegalArgumentException> INVALID_SIZE_EXCEPTION_SUPPLIER =
            () -> new IllegalArgumentException("Chunk size is invalid");

    private final BufferData writeBuffer = BufferData.growing(128);
    private final HttpClientConfig clientConfig;
    private final Http1ClientProtocolConfig protocolConfig;
    private final ClientConnection connection;
    private final Http1ClientRequestImpl originalRequest;
    private final Proxy proxy;
    private final boolean keepAlive;
    private final CompletableFuture<WebClientServiceResponse> whenComplete;
    private final Duration timeout;
    private final Http1ClientImpl http1Client;
    private final Http1ConnectionListener sendListener;
    private final Http1ConnectionListener recvListener;
    private final boolean explicitConnectionRequest;
    private final boolean altSvcEnabled;

    private ClientConnection effectiveConnection;
    private boolean forwardProxy;
    private WebClientProtocolResponse pendingProtocolResponse;
    private Http1TransportObservation transportObservation;
    private WebClientServiceResponse transportResponse;

    Http1CallChainBase(Http1ClientImpl http1Client,
                       Http1ClientRequestImpl clientRequest,
                       CompletableFuture<WebClientServiceResponse> whenComplete) {
        this.clientConfig = http1Client.clientConfig();
        this.protocolConfig = http1Client.protocolConfig();
        this.originalRequest = clientRequest;
        this.timeout = clientRequest.readTimeout();
        this.connection = clientRequest.connection().orElse(null);
        this.proxy = clientRequest.effectiveProxy();
        this.keepAlive = clientRequest.keepAlive();
        this.http1Client = clientRequest.http1Client();
        this.whenComplete = whenComplete;
        this.sendListener = http1Client.sendListener();
        this.recvListener = http1Client.recvListener();
        this.explicitConnectionRequest = clientRequest.connection().isPresent()
                && !clientRequest.ownsExplicitConnection();
        this.altSvcEnabled = clientConfig.altSvc()
                .map(ClientAltSvcConfig::enabled)
                .orElse(false);
    }

    static WebClientServiceResponse createServiceResponse(Http1ClientImpl http1Client,
                                                          WebClientServiceRequest serviceRequest,
                                                          ClientConnection connection,
                                                          Status responseStatus,
                                                          ClientResponseHeaders responseHeaders,
                                                          CompletableFuture<WebClientServiceResponse> whenComplete,
                                                          Http1TransportObservation transportObservation) {
        HttpClientConfig clientConfig = http1Client.clientConfig();
        Http1ConnectionListener recvListener = http1Client.recvListener();
        WebClientServiceResponse.Builder builder = WebClientServiceResponse.builder();
        AtomicReference<WebClientServiceResponse> response = new AtomicReference<>();
        boolean successfulConnect = isSuccessfulConnect(serviceRequest.method(), responseStatus);
        boolean exposeEntity = mayExposeEntity(serviceRequest.method(), responseStatus, responseHeaders);
        boolean exposesChunkedEntity = !successfulConnect
                && exposeEntity
                && isChunkedFinalTransferCoding(responseHeaders);
        ClientConnection responseConnection = exposesChunkedEntity
                ? new SingleReleaseClientConnection(connection)
                : connection;

        if (exposeEntity) {
            // this may be an entity (if content length is set to zero, we know there is no entity)
            try {
                InputStream inputStream = successfulConnect
                        ? new EverythingInputStream(responseConnection.helidonSocket(),
                                                    responseConnection.reader(),
                                                    whenComplete,
                                                    response,
                                                    recvListener,
                                                    transportObservation)
                        : inputStream(clientConfig,
                                      recvListener,
                                      responseConnection,
                                      response,
                                      responseHeaders,
                                      whenComplete,
                                      transportObservation);
                builder.inputStream(transportObservation == null || inputStream instanceof CloseOnceInputStream
                                            ? inputStream : transportObservation.inputStream(inputStream));
            } catch (RuntimeException | Error e) {
                whenComplete.completeExceptionally(e);
                throw e;
            }
        }

        if (transportObservation != null) {
            transportObservation.responseHeaders(serviceRequest.method(), responseStatus, responseHeaders);
        }

        WebClientServiceResponse serviceResponse = builder
                .connection(responseConnection)
                .headers(responseHeaders)
                .status(responseStatus)
                .whenComplete(whenComplete)
                .serviceRequest(serviceRequest)
                .build();

        response.set(serviceResponse);
        return serviceResponse;
    }

    static boolean isEntityDiscarded(InputStream inputStream) {
        InputStream wireStream = inputStream instanceof CloseOnceInputStream closeOnce ? closeOnce.wireInputStream : inputStream;
        return switch (wireStream) {
            case ContentLengthInputStream contentLength -> contentLength.discarded;
            case ChunkedInputStream chunked -> chunked.discarded;
            case EverythingInputStream everything -> everything.discarded;
            case null, default -> false;
        };
    }

    static boolean canCompleteEntityWithoutReading(InputStream inputStream) {
        if (inputStream instanceof ContentLengthInputStream contentLength) {
            return contentLength.remainingLength == 0;
        }
        if (inputStream instanceof CloseOnceInputStream closeOnce) {
            return switch (closeOnce.wireInputStream) {
                case ContentLengthInputStream contentLength -> contentLength.remainingLength == 0;
                case ChunkedInputStream chunked -> chunked.canCompleteWithoutReading();
                default -> false;
            };
        }
        return false;
    }

    static void deferChunkedCompletion(InputStream inputStream, CompletableFuture<Void> responseCompletion) {
        InputStream wireStream = inputStream instanceof CloseOnceInputStream closeOnce ? closeOnce.wireInputStream : inputStream;
        if (wireStream instanceof ChunkedInputStream chunked) {
            chunked.responseCompletion = responseCompletion;
        }
    }

    static boolean readPendingFinalChunk(InputStream inputStream) {
        InputStream wireStream = inputStream instanceof CloseOnceInputStream closeOnce ? closeOnce.wireInputStream : inputStream;
        return wireStream instanceof ChunkedInputStream chunked && chunked.readPendingFinalChunk();
    }

    static EntityReadTrackingStream trackEntityReads(InputStream inputStream) {
        return inputStream instanceof CloseOnceInputStream closeOnce ? closeOnce.trackReads() : null;
    }

    static void discardEntity(InputStream inputStream) {
        switch (inputStream) {
            case CloseOnceInputStream closeOnce -> closeOnce.discard();
            case ContentLengthInputStream contentLength -> {
                contentLength.finished = true;
                contentLength.discarded = true;
                contentLength.currentBuffer = null;
            }
            case ChunkedInputStream chunked -> {
                chunked.finished = true;
                chunked.discarded = true;
                chunked.currentBuffer = null;
            }
            case EverythingInputStream everything -> {
                everything.finished = true;
                everything.discarded = true;
                everything.currentBuffer = null;
            }
            case null, default -> {
            }
        }
    }

    static void writeHeaders(ClientConnection connection,
                             WritableHeaders<?> headers,
                             BufferData bufferData,
                             boolean addProxyConnection,
                             boolean validate,
                             Http1ConnectionListener sendListener) {
        boolean addedProxyConnection = addProxyConnection
                && !headers.contains(ClientRequestBase.PROXY_CONNECTION.headerName());
        if (addedProxyConnection) {
            headers.set(ClientRequestBase.PROXY_CONNECTION);
        }
        try {
            for (Header header : headers) {
                if (validate) {
                    header.validate();
                }
                header.writeHttp1Header(bufferData);
            }
            bufferData.write(Bytes.CR_BYTE);
            bufferData.write(Bytes.LF_BYTE);

            sendListener.headers(connection.helidonSocket(), headers);
        } finally {
            if (addedProxyConnection) {
                headers.remove(ClientRequestBase.PROXY_CONNECTION.headerName());
            }
        }
    }

    @Override
    public WebClientServiceResponse proceed(WebClientServiceRequest serviceRequest) {
        ClientUri uri = serviceRequest.uri();
        ClientRequestHeaders headers = serviceRequest.headers();

        writeBuffer.clear();
        originalRequest.sanitizeRedirectHeaders(uri, headers);
        boolean originAuthorityOverride = headers.contains(HeaderNames.HOST);
        headers.setIfAbsent(HeaderValues.create(HeaderNames.HOST, uri.authority()));

        var address = originalRequest.address();
        UnixDomainSocketAddress udsAddress = address.filter(a -> a instanceof UnixDomainSocketAddress)
                .map(UnixDomainSocketAddress.class::cast)
                .orElse(null);
        ClientConnectionTarget connectionTarget = null;
        ClientConnectionTarget.LookupKey connectionLookupKey = null;
        ClientConnection suppliedConnection = connection;
        if (connection != null) {
            ConnectionKey connectionKey = Http1ConnectionCache.connectionKey(originalRequest,
                                                                              uri,
                                                                              headers,
                                                                              http1Client.clientConfig());
            originalRequest.clearSelectedProxyRoute();
            Optional<ProxyRoute> matchingRoute = ClientConnectionTarget.matchingRoute(connection,
                                                                                      connectionKey,
                                                                                      uri,
                                                                                      headers);
            matchingRoute.ifPresent(originalRequest::selectedProxyRoute);
            if (originalRequest.ownsExplicitConnection() && matchingRoute.isEmpty()) {
                originalRequest.clearConnection();
                suppliedConnection.closeResource();
                suppliedConnection = null;
            }
        }
        if (suppliedConnection == null && udsAddress == null) {
            ConnectionKey connectionKey = Http1ConnectionCache.connectionKey(originalRequest,
                                                                              uri,
                                                                              headers,
                                                                              http1Client.clientConfig());
            ProxyRoute selectedProxyRoute = originalRequest.selectedProxyRoute().orElse(null);
            if (selectedProxyRoute == null && connectionKey.proxy().ipNoProxyConfigured()) {
                connectionLookupKey = originAuthorityOverride
                        ? ClientConnectionTarget.lookupKey(connectionKey, uri, headers)
                        : ClientConnectionTarget.lookupKey(connectionKey, uri.scheme());
                originalRequest.clearSelectedProxyRoute();
            } else {
                if (originAuthorityOverride) {
                    connectionTarget = selectedProxyRoute == null
                            ? ClientConnectionTarget.create(connectionKey, uri, headers)
                            : ClientConnectionTarget.create(connectionKey, uri, headers, selectedProxyRoute);
                } else {
                    connectionTarget = selectedProxyRoute == null
                            ? ClientConnectionTarget.create(connectionKey, uri.scheme())
                            : ClientConnectionTarget.create(connectionKey, uri.scheme(), selectedProxyRoute);
                }
                originalRequest.selectedProxyRoute(connectionTarget.proxyRoute());
            }
        } else if (suppliedConnection == null) {
            ConnectionKey connectionKey = Http1ConnectionCache.unixConnectionKey(originalRequest,
                                                                                  uri,
                                                                                  headers,
                                                                                  udsAddress,
                                                                                  http1Client.clientConfig());
            connectionTarget = ClientConnectionTarget.createUnixDomainSocket(connectionKey,
                                                                               uri,
                                                                               headers,
                                                                               udsAddress);
            originalRequest.clearSelectedProxyRoute();
        }

        // either use the explicit connection, or obtain one (keep alive or one-off)
        effectiveConnection = suppliedConnection == null
                ? obtainConnection(connectionTarget, connectionLookupKey, headers, udsAddress)
                : suppliedConnection;
        try {
            if (connectionLookupKey != null) {
                TcpClientConnection tcpConnection = (TcpClientConnection) effectiveConnection;
                ProxyRoute acquiredRoute = tcpConnection.resolvedTarget()
                        .orElseThrow()
                        .proxyRoute();
                originalRequest.selectedProxyRoute(acquiredRoute);
            }
            effectiveConnection.readTimeout(this.timeout);
            transportObservation = Http1TransportObservation.open(effectiveConnection);

            DataWriter writer = effectiveConnection.writer();
            DataReader reader = effectiveConnection.reader();

            prologue(effectiveConnection, writeBuffer, serviceRequest, uri);

            WebClientServiceResponse response = doProceed(effectiveConnection,
                                                          serviceRequest,
                                                          headers,
                                                          writer,
                                                          reader,
                                                          writeBuffer);
            // Preserve the original framing and body ownership before client services replace response headers or content.
            transportResponse = response;
            return response;
        } catch (RuntimeException | Error e) {
            if (e instanceof RuntimeException && transportObservation != null) {
                transportObservation.fail(e);
            }
            if (!explicitConnectionRequest) {
                try {
                    closeConnectionOnFailure(effectiveConnection);
                } catch (Throwable closeFailure) {
                    e.addSuppressed(closeFailure);
                }
            }
            throw e;
        }
    }

    void closeConnectionOnFailure(ClientConnection failedConnection) {
        failedConnection.closeResource();
    }

    @Override
    public String protocolId() {
        return Http1Client.PROTOCOL_ID;
    }

    @Override
    public Optional<WebClientProtocolResponse> protocolResponse(WebClientServiceResponse response) {
        return Optional.ofNullable(takeProtocolResponse());
    }

    abstract WebClientServiceResponse doProceed(ClientConnection connection,
                                                WebClientServiceRequest request,
                                                ClientRequestHeaders headers,
                                                DataWriter writer,
                                                DataReader reader,
                                                BufferData writeBuffer);

    void prologue(ClientConnection effectiveConnection,
                  BufferData nonEntityData,
                  WebClientServiceRequest request,
                  ClientUri uri) {
        forwardProxy = false;
        if (request.method() == Method.CONNECT) {
            // When CONNECT, the first line contains the remote host:port, in the same way as the HOST header.
            nonEntityData.writeAscii(request.method().text()
                                             + " "
                                             + request.headers().get(HeaderNames.HOST).get()
                                             + " HTTP/1.1\r\n");
        } else {
            String requestTarget = requestTarget(uri);
            // When proxy is set, ensure that the request uses absolute URI because of Section 5.1.2 Request-URI in
            // https://www.w3.org/Protocols/rfc2616/rfc2616-sec5.html which states: "The absoluteURI form is REQUIRED when the
            // request is being made to a proxy."
            String absoluteUri = uri.scheme() + "://" + uri.host() + ":" + uri.port();
            forwardProxy = effectiveConnection instanceof TcpClientConnection tcpConnection
                    ? tcpConnection.resolvedTarget()
                            .map(target -> target.proxyRoute().forwardProxy())
                            .orElse(false)
                    : proxy != Proxy.noProxy()
                            && !(proxy.type() == Proxy.ProxyType.HTTP
                                    && proxy.isNoHosts(new InetSocketAddress(uri.host(), uri.port())))
                            && !(proxy.type() == Proxy.ProxyType.SYSTEM && !proxy.isUsingSystemProxy(absoluteUri));
            String requestUri = forwardProxy && !clientConfig.relativeUris() ? absoluteUri : "";
            nonEntityData.writeAscii(request.method().text()
                                             + " "
                                             + requestUri
                                             + requestTarget
                                             + " HTTP/1.1\r\n");
        }

        if (sendListener.enabled()) {
            sendListener.prologue(effectiveConnection.helidonSocket(), HttpPrologue.create("HTTP/1.1",
                                                                                           "HTTP",
                                                                                           "1.1",
                                                                                           request.method(),
                                                                                           uri.path(),
                                                                                           uri.query(),
                                                                                           UriFragment.empty()));
        }
    }

    ClientResponseHeaders readHeaders(DataReader reader) {
        WritableHeaders<?> writable = Http1HeadersParser.readHeaders(reader,
                                                                     Http1ClientConfigSupport.maxHeadersSize(protocolConfig),
                                                                     protocolConfig.validateResponseHeaders());
        return ClientResponseHeaders.create(writable, clientConfig.mediaTypeParserMode());
    }

    HttpClientConfig clientConfig() {
        return clientConfig;
    }

    Http1ClientProtocolConfig protocolConfig() {
        return protocolConfig;
    }

    ClientConnection connection() {
        return effectiveConnection;
    }

    WebClientServiceResponse transportResponse() {
        return transportResponse;
    }

    Http1ClientRequestImpl originalRequest() {
        return originalRequest;
    }

    CompletableFuture<WebClientServiceResponse> whenComplete() {
        return whenComplete;
    }

    Http1TransportObservation transportObservation() {
        return transportObservation;
    }

    void transportObservation(Http1TransportObservation observation) {
        transportObservation = observation;
    }

    WebClientServiceResponse readResponse(WebClientServiceRequest serviceRequest,
                                          ClientConnection connection,
                                          DataReader reader) {
        ResponseHead responseHead = readResponseHead(connection, reader);

        captureProtocolResponse(connection, responseHead.status(), responseHead.headers());
        return createServiceResponse(http1Client,
                                     serviceRequest,
                                     connection,
                                     responseHead.status(),
                                     responseHead.headers(),
                                     whenComplete,
                                     transportObservation);
    }

    void captureProtocolResponse(ClientConnection connection,
                                 Status status,
                                 ClientResponseHeaders headers) {
        // Each redirect hop has its own chain and publishes its response before its services unwind.
        if (altSvcEnabled
                && pendingProtocolResponse == null
                && headers.contains(HeaderNames.ALT_SVC)
                && connection instanceof TcpClientConnection tcpConnection) {
            var target = tcpConnection.resolvedTarget().orElse(null);
            if (target != null) {
                pendingProtocolResponse = WebClientProtocolResponse.create(target,
                                                                           explicitConnectionRequest,
                                                                           protocolId(),
                                                                           status,
                                                                           headers,
                                                                           Instant.now());
            }
        }
    }

    Http1ConnectionListener sendListener() {
        return sendListener;
    }

    boolean forwardProxy() {
        return forwardProxy;
    }

    ResponseHead readResponseHead(ClientConnection connection, DataReader reader) {
        return readResponseHead(connection, reader, Http1CallChainBase::isInterimResponse);
    }

    ResponseHead readResponseHead(ClientConnection connection, DataReader reader, Predicate<Status> skippedResponse) {
        return readResponseHead(connection, reader, skippedResponse, true);
    }

    ResponseHead readResponseHead(ClientConnection connection,
                                  DataReader reader,
                                  Predicate<Status> skippedResponse,
                                  boolean closeOnReadFailure) {
        while (true) {
            Status responseStatus = readResponseStatus(connection, reader, closeOnReadFailure);
            ClientResponseHeaders responseHeaders = readResponseHeaders(connection, reader);

            if (!skippedResponse.test(responseStatus)) {
                return new ResponseHead(responseStatus, responseHeaders);
            }
        }
    }

    Status readResponseStatus(ClientConnection connection, DataReader reader, boolean closeOnReadFailure) {
        Status responseStatus;
        try {
            responseStatus = Http1StatusParser.readStatus(reader, protocolConfig.maxStatusLineLength());
        } catch (RuntimeException e) {
            if (closeOnReadFailure || !(e instanceof UncheckedIOException)) {
                if (transportObservation != null) {
                    transportObservation.fail(e);
                }
                // A connection cannot be reused after a malformed status or a normal response read failure.
                try {
                    connection.closeResource();
                } catch (Exception ex) {
                    e.addSuppressed(ex);
                }
            }
            throw e;
        }
        recvListener.status(connection.helidonSocket(), responseStatus);
        return responseStatus;
    }

    ClientResponseHeaders readResponseHeaders(ClientConnection connection, DataReader reader) {
        ClientResponseHeaders responseHeaders = readHeaders(reader);
        recvListener.headers(connection.helidonSocket(), responseHeaders);
        return responseHeaders;
    }

    static boolean isPreContinueInterimResponse(Status responseStatus) {
        return isInterimResponse(responseStatus)
                && responseStatus.code() != Status.CONTINUE_100.code();
    }

    private static boolean isInterimResponse(Status responseStatus) {
        return responseStatus.family() == Status.Family.INFORMATIONAL
                && responseStatus.code() != Status.SWITCHING_PROTOCOLS_101.code();
    }

    record ResponseHead(Status status, ClientResponseHeaders headers) {
    }

    Http1ConnectionListener recvListener() {
        return recvListener;
    }

    static boolean statusAllowsEntity(Status responseStatus) {
        int statusCode = responseStatus.code();
        return responseStatus.family() != Status.Family.INFORMATIONAL
                && statusCode != Status.NO_CONTENT_204.code()
                && statusCode != Status.RESET_CONTENT_205.code()
                && statusCode != Status.NOT_MODIFIED_304.code();
    }

    static boolean isSuccessfulConnect(Method requestMethod, Status responseStatus) {
        return requestMethod == Method.CONNECT && responseStatus.family() == Status.Family.SUCCESSFUL;
    }

    static boolean isChunkedFinalTransferCoding(Headers headers) {
        if (!headers.contains(HeaderNames.TRANSFER_ENCODING)) {
            return false;
        }
        List<String> values = headers.get(HeaderNames.TRANSFER_ENCODING).allValues();
        String lastValue = values.get(values.size() - 1);
        int lastSeparator = lastValue.lastIndexOf(',');
        String finalCoding = lastValue.substring(lastSeparator + 1).trim();
        return HeaderValues.TRANSFER_ENCODING_CHUNKED.get().equalsIgnoreCase(finalCoding);
    }

    private static boolean mayExposeEntity(Method requestMethod, Status responseStatus, ClientResponseHeaders responseHeaders) {
        if (isSuccessfulConnect(requestMethod, responseStatus)) {
            return true;
        }
        if (requestMethod == Method.HEAD) {
            return false;
        }
        if (!statusAllowsEntity(responseStatus)) {
            return false;
        }
        if (responseHeaders.contains(HeaderNames.TRANSFER_ENCODING)) {
            return true;
        }
        if (responseHeaders.contains(HeaderValues.CONTENT_LENGTH_ZERO)) {
            return false;
        }
        // if we decide to support HTTP/1.0, we may have an entity without any headers
        // in HTTP/1.1, we should have a content encoding
        return true;
    }

    private static InputStream inputStream(HttpClientConfig clientConfig,
                                           Http1ConnectionListener recvListener,
                                           ClientConnection connection,
                                           AtomicReference<WebClientServiceResponse> response,
                                           ClientResponseHeaders responseHeaders,
                                           CompletableFuture<WebClientServiceResponse> whenComplete,
                                           Http1TransportObservation transportObservation) {
        ContentEncodingContext encodingSupport = clientConfig.contentEncoding();
        HelidonSocket helidonSocket = connection.helidonSocket();
        DataReader reader = connection.reader();

        ContentDecoder decoder;

        if (encodingSupport.contentDecodingEnabled() && responseHeaders.contains(HeaderNames.CONTENT_ENCODING)) {
            String contentEncoding = responseHeaders.get(HeaderNames.CONTENT_ENCODING).get();
            if (encodingSupport.contentDecodingSupported(contentEncoding)) {
                decoder = encodingSupport.decoder(contentEncoding);
            } else {
                decoder = ContentDecoder.NO_OP;
            }
        } else {
            decoder = ContentDecoder.NO_OP;
        }
        if (isChunkedFinalTransferCoding(responseHeaders)) {
            var chunkedInputStream = new ChunkedInputStream(connection,
                                                          reader,
                                                          whenComplete,
                                                          response,
                                                          recvListener,
                                                          transportObservation);
            InputStream decodedStream;
            try {
                decodedStream = decoder.apply(chunkedInputStream);
            } catch (RuntimeException e) {
                if (chunkedInputStream.failure == null) {
                    throw chunkedInputStream.fail(e);
                }
                throw e;
            }
            if (transportObservation != null) {
                decodedStream = transportObservation.inputStream(decodedStream);
            }
            return new CloseOnceInputStream(decodedStream, chunkedInputStream);
        }

        InputStream wireStream;
        if (!responseHeaders.contains(HeaderNames.TRANSFER_ENCODING)
                && responseHeaders.contains(HeaderNames.CONTENT_LENGTH)) {
            long length = responseHeaders.contentLength().getAsLong();
            wireStream = new ContentLengthInputStream(helidonSocket,
                                                      reader,
                                                      whenComplete,
                                                      response,
                                                      length,
                                                      recvListener,
                                                      transportObservation);
        } else {
            // A close-delimited entity occupies the rest of the connection.
            wireStream = new EverythingInputStream(helidonSocket, reader, whenComplete, response, recvListener,
                                                   transportObservation);
        }
        InputStream decodedStream = decoder.apply(wireStream);
        if (decodedStream == wireStream && transportObservation == null) {
            return wireStream;
        }
        return new CloseOnceInputStream(transportObservation == null
                                                ? decodedStream : transportObservation.inputStream(decodedStream),
                                        wireStream);
    }

    static int readChunkSize(DataReader reader) {
        int endOfChunkSize = reader.findNewLine(256);
        if (endOfChunkSize == 256) {
            throw new IllegalStateException("Cannot read chunked entity, end of line not found within 256 bytes");
        }
        String chunkSizeLine = reader.readAsciiString(endOfChunkSize);
        reader.skip(2); // CRLF
        return parseChunkSizeLine(chunkSizeLine);
    }

    static int parseChunkSizeLine(String chunkSizeLine) {
        int extension = chunkSizeLine.indexOf(';');
        String hex = (extension == -1 ? chunkSizeLine : chunkSizeLine.substring(0, extension)).strip();
        try {
            return ParserHelper.parseNonNegative(hex, 16, INVALID_SIZE_EXCEPTION_SUPPLIER);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Chunk size is not a number");
        }
    }

    static boolean consumeBufferedFinalChunk(DataReader reader) {
        int available = reader.available();
        if (available < 5) {
            return false;
        }
        BufferData bufferData = reader.getBuffer(available);
        int endOfChunkSize = bufferData.indexOf(Bytes.CR_BYTE);
        if (endOfChunkSize == -1 || endOfChunkSize >= 256 || endOfChunkSize + 4 != available) {
            return false;
        }
        if (bufferData.get(endOfChunkSize + 1) != Bytes.LF_BYTE
                || bufferData.get(endOfChunkSize + 2) != Bytes.CR_BYTE
                || bufferData.get(endOfChunkSize + 3) != Bytes.LF_BYTE) {
            return false;
        }
        try {
            if (parseChunkSizeLine(bufferData.readString(endOfChunkSize, StandardCharsets.US_ASCII)) != 0) {
                return false;
            }
        } catch (RuntimeException _) {
            return false;
        }
        reader.skip(available);
        return true;
    }

    private static void completeResponse(CompletableFuture<WebClientServiceResponse> whenComplete,
                                         AtomicReference<WebClientServiceResponse> response) {
        WebClientServiceResponse serviceResponse = response.get();
        if (serviceResponse != null) {
            whenComplete.complete(serviceResponse);
        }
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

    private WebClientProtocolResponse takeProtocolResponse() {
        WebClientProtocolResponse response = pendingProtocolResponse;
        pendingProtocolResponse = null;
        return response;
    }

    private ClientConnection obtainConnection(ClientConnectionTarget connectionTarget,
                                              ClientConnectionTarget.LookupKey connectionLookupKey,
                                              ClientRequestHeaders headers,
                                              UnixDomainSocketAddress udsAddress) {
        if (udsAddress == null) {
            if (connectionLookupKey != null) {
                return http1Client.connectionCache()
                        .connection(http1Client,
                                    connectionLookupKey,
                                    headers,
                                    keepAlive);
            }
            return http1Client.connectionCache()
                    .connection(http1Client,
                                connectionTarget,
                                headers,
                                keepAlive);
        } else {
            return http1Client.connectionCache()
                    .connection(http1Client,
                                connectionTarget,
                                headers,
                                keepAlive,
                                udsAddress);
        }
    }

    static class ContentLengthInputStream extends InputStream {
        private final DataReader reader;
        private final Runnable entityProcessedRunnable;
        private final HelidonSocket socket;
        private final Http1ConnectionListener recvListener;
        private final Http1TransportObservation transportObservation;

        private BufferData currentBuffer;
        private boolean finished;
        private boolean discarded;
        private long remainingLength;

        ContentLengthInputStream(HelidonSocket socket,
                                 DataReader reader,
                                 CompletableFuture<WebClientServiceResponse> whenComplete,
                                 AtomicReference<WebClientServiceResponse> response,
                                 long length,
                                 Http1ConnectionListener recvListener,
                                 Http1TransportObservation transportObservation) {
            this.socket = socket;
            this.reader = reader;
            this.remainingLength = length;
            this.recvListener = recvListener;
            this.transportObservation = transportObservation;

            // we can only get the response at the time of completion, as the instance is created after this constructor
            // returns
            this.entityProcessedRunnable = () -> completeResponse(whenComplete, response);
        }

        @Override
        public int read() {
            if (finished) {
                return -1;
            }
            int maxRemaining = maxRemaining(512);
            ensureBuffer(maxRemaining);
            if (finished || currentBuffer == null) {
                return -1;
            }
            int read = currentBuffer.read();
            if (read != -1) {
                remainingLength--;
            }
            observeCompletion();
            return read;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            Objects.checkFromIndexSize(off, len, b.length);
            if (len == 0) {
                return 0;
            }
            if (finished) {
                return -1;
            }
            int maxRemaining = maxRemaining(len);
            ensureBuffer(maxRemaining);
            if (finished || currentBuffer == null) {
                return -1;
            }
            int read = currentBuffer.read(b, off, len);
            remainingLength -= read;
            observeCompletion();
            return read;
        }

        private void observeCompletion() {
            if (remainingLength == 0 && transportObservation != null) {
                transportObservation.bodyComplete(false);
            }
        }

        private int maxRemaining(int estimate) {
            return Integer.min(estimate, (int) Long.min(Integer.MAX_VALUE, remainingLength));
        }

        private void ensureBuffer(int estimate) {
            if (remainingLength == 0) {
                observeCompletion();
                entityProcessedRunnable.run();
                // we have fully read the entity
                finished = true;
                currentBuffer = null;
                return;
            }

            if (currentBuffer != null && !currentBuffer.consumed()) {
                return;
            }

            reader.ensureAvailable();
            int toRead = Math.min(reader.available(), estimate);

            // read between 0 and available bytes (or estimate, which is the number of requested bytes)
            currentBuffer = reader.readBuffer(toRead);
            if (currentBuffer == null || currentBuffer == BufferData.empty()) {
                entityProcessedRunnable.run();
                finished = true;
            } else {
                recvListener.data(socket, currentBuffer);
            }
        }
    }

    static class EverythingInputStream extends InputStream {
        private final HelidonSocket helidonSocket;
        private final DataReader reader;
        private final Http1ConnectionListener recvListener;
        private final Runnable entityProcessedRunnable;
        private final Http1TransportObservation transportObservation;

        private BufferData currentBuffer;
        private boolean finished;
        private boolean discarded;

        EverythingInputStream(HelidonSocket helidonSocket,
                              DataReader reader,
                              CompletableFuture<WebClientServiceResponse> whenComplete,
                              AtomicReference<WebClientServiceResponse> response,
                              Http1ConnectionListener recvListener,
                              Http1TransportObservation transportObservation) {
            this.helidonSocket = helidonSocket;
            this.reader = reader;
            this.recvListener = recvListener;
            this.transportObservation = transportObservation;

            // we can only get the response at the time of completion, as the instance is created after this constructor
            // returns
            this.entityProcessedRunnable = () -> completeResponse(whenComplete, response);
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
            return currentBuffer.read();
        }

        @Override
        public int read(byte[] b, int off, int len) {
            Objects.checkFromIndexSize(off, len, b.length);
            if (len == 0) {
                return 0;
            }
            if (finished) {
                return -1;
            }
            ensureBuffer(len);
            if (finished || currentBuffer == null) {
                return -1;
            }
            return currentBuffer.read(b, off, len);
        }

        private void ensureBuffer(int estimate) {
            if (currentBuffer != null && currentBuffer.available() > 0) {
                // we did not read the previous buffer fully
                return;
            }

            try {
                reader.ensureAvailable();
            } catch (DataReader.InsufficientDataAvailableException e) {
                if (transportObservation != null) {
                    transportObservation.remoteComplete();
                }
                // The peer closing the connection marks the end of a close-delimited stream.
                finished = true;
                entityProcessedRunnable.run();
                return;
            }
            int toRead = Math.min(reader.available(), estimate);
            currentBuffer = reader.readBuffer(toRead);
            recvListener.data(helidonSocket, currentBuffer);
        }
    }

    static class ChunkedInputStream extends InputStream {
        private final ClientConnection connection;
        private final HelidonSocket helidonSocket;
        private final DataReader reader;
        private final Http1ConnectionListener recvListener;
        private final Http1TransportObservation transportObservation;
        private final CompletableFuture<WebClientServiceResponse> whenComplete;
        private final AtomicReference<WebClientServiceResponse> response;
        private CompletableFuture<Void> responseCompletion;

        private BufferData currentBuffer;
        private RuntimeException failure;
        private boolean finished;
        private int chunkRemaining;
        private boolean chunkTerminatorPending;
        private boolean bufferedTerminatorValidated;
        private boolean payloadRead;

        private boolean discarded;

        ChunkedInputStream(ClientConnection connection,
                           DataReader reader,
                           CompletableFuture<WebClientServiceResponse> whenComplete,
                           AtomicReference<WebClientServiceResponse> response,
                           Http1ConnectionListener recvListener,
                           Http1TransportObservation transportObservation) {
            this.connection = connection;
            this.helidonSocket = connection.helidonSocket();
            this.reader = reader;
            this.recvListener = recvListener;
            this.whenComplete = whenComplete;
            this.response = response;
            this.transportObservation = transportObservation;
        }

        @Override
        public int read() {
            if (finished) {
                return -1;
            }
            ensureBuffer();
            if (finished || currentBuffer == null) {
                return -1;
            }
            return currentBuffer.read();
        }

        @Override
        public int read(byte[] b, int off, int len) {
            Objects.checkFromIndexSize(off, len, b.length);
            if (len == 0) {
                return 0;
            }
            if (finished) {
                return -1;
            }
            ensureBuffer();
            if (finished || currentBuffer == null) {
                return -1;
            }
            return currentBuffer.read(b, off, len);
        }

        @Override
        public void close() throws IOException {
            if (!finished && failure == null) {
                if ((currentBuffer != null && currentBuffer.consumed() && chunkRemaining == 0)
                        || (!payloadRead && canCompleteWithoutReading())) {
                    try {
                        consumeChunkTerminator();
                    } catch (RuntimeException e) {
                        throw fail(e);
                    }
                    consumeExpectedFinalChunk();
                    finish();
                    return;
                }
                finished = true;
                discarded = true;
                currentBuffer = null;
                try {
                    connection.closeResource();
                } catch (RuntimeException | Error e) {
                    try {
                        completeResponse(whenComplete, response);
                    } catch (RuntimeException | Error suppressed) {
                        e.addSuppressed(suppressed);
                    }
                    throw e;
                }
                completeResponse(whenComplete, response);
            }
        }

        private boolean canCompleteWithoutReading() {
            if (hasPendingPayloadOrFailure()) {
                return false;
            }
            int available = reader.available();
            if (available == 0) {
                return false;
            }
            BufferData buffered = reader.getBuffer(available);
            if (!finished && chunkTerminatorPending) {
                if (buffered.available() < 2 || buffered.read() != Bytes.CR_BYTE || buffered.read() != Bytes.LF_BYTE) {
                    return false;
                }
            }
            if (!finished) {
                int sizeLineLength = buffered.indexOf(Bytes.CR_BYTE);
                if (sizeLineLength < 0 || sizeLineLength >= 256 || buffered.available() < sizeLineLength + 2) {
                    return false;
                }
                try {
                    if (parseChunkSizeLine(buffered.readString(sizeLineLength, StandardCharsets.US_ASCII)) != 0) {
                        return false;
                    }
                } catch (RuntimeException _) {
                    return false;
                }
                if (buffered.read() != Bytes.CR_BYTE || buffered.read() != Bytes.LF_BYTE) {
                    return false;
                }
            }
            int ending = 0x0D0A;
            while (buffered.available() > 0) {
                ending = (ending << 8) | buffered.read();
                if (ending == 0x0D0A0D0A) {
                    return true;
                }
            }
            return false;
        }

        private boolean readPendingFinalChunk() {
            // The streaming reader may have completed a replacement body supplied by a service.
            if (!payloadRead || hasPendingPayloadOrFailure()) {
                return false;
            }
            if (finished) {
                return true;
            }
            consumeChunkTerminator();
            chunkRemaining = readChunkSize(reader);
            if (chunkRemaining != 0) {
                return false;
            }
            finish();
            return true;
        }

        private boolean hasPendingPayloadOrFailure() {
            return failure != null || discarded || chunkRemaining != 0 || (currentBuffer != null && !currentBuffer.consumed());
        }

        private void consumeExpectedFinalChunk() {
            try {
                if (readChunkSize(reader) != 0) {
                    throw new IllegalStateException("HTTP content decoder completed before the final response chunk");
                }
            } catch (RuntimeException e) {
                throw fail(new IllegalStateException("HTTP response chunked transfer coding is incomplete", e));
            }
        }

        private void ensureBuffer() {
            if (failure != null) {
                throw new IllegalStateException(failure.getMessage());
            }
            if (currentBuffer != null && currentBuffer.available() > 0) {
                // we did not read the previous buffer fully
                return;
            }
            try {
                if (chunkRemaining == 0) {
                    consumeChunkTerminator();
                    chunkRemaining = readChunkSize(reader);
                    bufferedTerminatorValidated = false;
                    if (chunkRemaining == 0) {
                        // The response lifecycle consumes trailers before releasing the connection.
                        finish();
                        return;
                    }
                }
                // Deliver a bounded slice without waiting for the remainder of a wire chunk or its terminator.
                reader.ensureAvailable();
                int available = reader.available();
                int toRead = Math.min(chunkRemaining, Math.min(available, 8192));
                if (!bufferedTerminatorValidated && toRead < chunkRemaining && available - chunkRemaining >= 2) {
                    BufferData bufferedChunk = reader.getBuffer(chunkRemaining + 2);
                    bufferedChunk.skip(chunkRemaining);
                    if (bufferedChunk.read() != Bytes.CR_BYTE || bufferedChunk.read() != Bytes.LF_BYTE) {
                        throw new IllegalStateException("HTTP response chunk data is not followed by CRLF");
                    }
                    bufferedTerminatorValidated = true;
                }
                currentBuffer = reader.readBuffer(toRead);
                payloadRead = true;
                chunkRemaining -= toRead;
                chunkTerminatorPending = chunkRemaining == 0;
                if (chunkTerminatorPending && reader.available() >= 2) {
                    consumeChunkTerminator();
                }
                recvListener.data(helidonSocket, currentBuffer);
            } catch (RuntimeException e) {
                throw fail(e);
            }
        }

        private void consumeChunkTerminator() {
            if (chunkTerminatorPending) {
                if (reader.read() != Bytes.CR_BYTE || reader.read() != Bytes.LF_BYTE) {
                    throw new IllegalStateException("HTTP response chunk data is not followed by CRLF");
                }
                chunkTerminatorPending = false;
            }
        }

        private void finish() {
            if (transportObservation != null) {
                transportObservation.bodyComplete(true);
            }
            recvListener.data(helidonSocket, BufferData.empty());
            finished = true;
            currentBuffer = null;
            if (responseCompletion == null) {
                completeResponse(whenComplete, response);
            } else {
                responseCompletion.thenRun(() -> completeResponse(whenComplete, response));
            }
        }

        private RuntimeException fail(RuntimeException failure) {
            this.failure = failure;
            if (transportObservation != null) {
                transportObservation.fail(failure);
            }
            try {
                connection.closeResource();
            } catch (RuntimeException | Error e) {
                failure.addSuppressed(e);
            }
            try {
                WebClientServiceResponse serviceResponse = response.get();
                if (serviceResponse == null) {
                    whenComplete.completeExceptionally(failure);
                } else {
                    whenComplete.complete(serviceResponse);
                }
            } catch (RuntimeException | Error e) {
                failure.addSuppressed(e);
            }
            return failure;
        }
    }

    private static final class CloseOnceInputStream extends FilterInputStream {
        private final AtomicBoolean closed = new AtomicBoolean();
        private final InputStream delegate;
        private final InputStream wireInputStream;

        private CloseOnceInputStream(InputStream inputStream, InputStream wireInputStream) {
            super(inputStream);
            this.delegate = inputStream;
            this.wireInputStream = wireInputStream;
        }

        @Override
        public void close() throws IOException {
            if (closed.compareAndSet(false, true)) {
                delegate.close();
            }
        }

        private EntityReadTrackingStream trackReads() {
            // Count reads through the selected service stream, excluding any earlier service prefetch.
            if (in instanceof EntityReadTrackingStream tracker) {
                return tracker;
            }
            var tracker = new EntityReadTrackingStream(in);
            in = tracker;
            return tracker;
        }

        private void discard() {
            discardEntity(wireInputStream);
            // Cancellation exposes EOF without asking an unfinished decoder to read more compressed bytes.
            in = InputStream.nullInputStream();
        }
    }

    private static final class SingleReleaseClientConnection implements ClientConnection, ConnectionObservationContext {
        private final ClientConnection delegate;
        private final AtomicBoolean released = new AtomicBoolean();

        private SingleReleaseClientConnection(ClientConnection delegate) {
            this.delegate = delegate;
        }

        @Override
        public DataReader reader() {
            return delegate.reader();
        }

        @Override
        public DataWriter writer() {
            return delegate.writer();
        }

        @Override
        public String channelId() {
            return delegate.channelId();
        }

        @Override
        public HelidonSocket helidonSocket() {
            return delegate.helidonSocket();
        }

        @Override
        public void readTimeout(Duration readTimeout) {
            delegate.readTimeout(readTimeout);
        }

        @Override
        public boolean allowExpectContinue() {
            return delegate.allowExpectContinue();
        }

        @Override
        public void allowExpectContinue(boolean allowExpectContinue) {
            delegate.allowExpectContinue(allowExpectContinue);
        }

        @Override
        public boolean isConnected() {
            return delegate.isConnected();
        }

        @Override
        public ClientConnection connect() {
            delegate.connect();
            return this;
        }

        @Override
        public void releaseResource() {
            if (released.compareAndSet(false, true)) {
                delegate.releaseResource();
            }
        }

        @Override
        public void closeResource() {
            if (released.compareAndSet(false, true)) {
                delegate.closeResource();
            }
        }

        @Override
        public void httpTransportObserver(HttpTransportObserver observer) {
            HttpTransportObserverSupport.observe(delegate, observer);
        }

        @Override
        public ConnectionObservation httpTransportObservation() {
            return HttpTransportObserverSupport.connection(delegate);
        }

        @Override
        public void httpTransportOutcome(ConnectionOutcome outcome) {
            HttpTransportObserverSupport.connectionOutcome(delegate, outcome);
        }
    }
}
