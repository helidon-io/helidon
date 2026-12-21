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

package io.helidon.webclient.http1;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.List;
import java.util.OptionalLong;
import java.util.ServiceLoader;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import io.helidon.common.GenericType;
import io.helidon.common.HelidonServiceLoader;
import io.helidon.common.LazyValue;
import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.media.type.ParserMode;
import io.helidon.common.socket.HelidonSocket;
import io.helidon.http.ClientRequestHeaders;
import io.helidon.http.ClientResponseHeaders;
import io.helidon.http.ClientResponseTrailers;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.Headers;
import io.helidon.http.Http1HeadersParser;
import io.helidon.http.HttpTransportObserver;
import io.helidon.http.HttpTransportObserver.ConnectionObservation;
import io.helidon.http.HttpTransportObserver.ConnectionOutcome;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.media.MediaContext;
import io.helidon.http.media.ReadableEntity;
import io.helidon.http.media.ReadableEntityBase;
import io.helidon.webclient.api.ClientConnection;
import io.helidon.webclient.api.ClientResponseEntity;
import io.helidon.webclient.api.ClientUri;
import io.helidon.webclient.api.HttpClientConfig;
import io.helidon.webclient.api.HttpTransportObserverSupport;
import io.helidon.webclient.api.HttpTransportObserverSupport.ConnectionObservationContext;
import io.helidon.webclient.api.WebClientServiceResponse;
import io.helidon.webclient.spi.Source;
import io.helidon.webclient.spi.SourceHandlerProvider;

class Http1ClientResponseImpl implements Http1ClientResponse, ClientResponseEntity.StreamingResponse {
    private static final System.Logger LOGGER = System.getLogger(Http1ClientResponseImpl.class.getName());

    @SuppressWarnings("rawtypes")
    private static final List<SourceHandlerProvider> SOURCE_HANDLERS
            = HelidonServiceLoader.builder(ServiceLoader.load(SourceHandlerProvider.class)).build().asList();
    private static final long ENTITY_LENGTH_CHUNKED = -1;
    private static final long ENTITY_LENGTH_CLOSE_DELIMITED = -2;
    private static final int MAX_STAGING_SIZE = 8 * 1024;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean inputStreamClosed = new AtomicBoolean();

    private final HttpClientConfig clientConfig;
    private final Http1ClientProtocolConfig protocolConfig;
    private final Status responseStatus;
    private final ClientRequestHeaders requestHeaders;
    private final ClientResponseHeaders responseHeaders;
    private final InputStream inputStream;
    private final InputStream wireInputStream;
    private final EntityReadTrackingStream originalEntityStream;
    private final MediaContext mediaContext;
    private final CompletableFuture<Void> whenComplete;
    private final Http1TransportObservation transportObservation;
    private final boolean hasTrailers;
    private final List<String> trailerNames;
    private final boolean entityAllowed;
    private final boolean wireEntityAllowed;
    private final int wireStatusCode;
    private final boolean headerTerminated;
    // Media type parsing mode configured on client.
    private final ParserMode parserMode;
    private final ClientUri lastEndpointUri;

    private final ClientConnection connection;
    private final LazyValue<Headers> trailers;
    private boolean entityRequested;
    private boolean originalEntityRead;
    private long entityLength;
    private boolean entityFullyRead = false;
    private boolean invalidNoEntityChunkedFraming;
    private boolean closeConnectionOnClose;
    private RuntimeException entityFailure;
    private byte[] stagingBytes;
    private BufferData stagingBuffer;

    Http1ClientResponseImpl(HttpClientConfig clientConfig,
                            Http1ClientProtocolConfig protocolConfig,
                            Status responseStatus,
                            Method requestMethod,
                            ClientRequestHeaders requestHeaders,
                            ClientResponseHeaders responseHeaders,
                            ClientConnection connection,
                            InputStream inputStream, // can be null if no entity
                            MediaContext mediaContext,
                            ClientUri lastEndpointUri,
                            CompletableFuture<Void> whenComplete,
                            WebClientServiceResponse transportResponse,
                            Http1TransportObservation transportObservation) {
        this.clientConfig = clientConfig;
        this.protocolConfig = protocolConfig;
        this.responseStatus = responseStatus;
        this.requestHeaders = requestHeaders;
        this.responseHeaders = responseHeaders;
        this.connection = connection;
        this.inputStream = inputStream;
        this.mediaContext = mediaContext;
        this.parserMode = clientConfig.mediaTypeParserMode();
        this.lastEndpointUri = lastEndpointUri;
        this.whenComplete = whenComplete;
        this.transportObservation = transportObservation;
        boolean successfulConnect = Http1CallChainBase.isSuccessfulConnect(requestMethod, responseStatus);
        this.entityAllowed = successfulConnect || Http1CallChainBase.statusAllowsEntity(responseStatus);
        this.trailers = LazyValue.create(this::readTrailers);

        // Services may replace the representation, but connection reuse is governed by the original wire response.
        ClientResponseHeaders wireHeaders = transportResponse == null ? responseHeaders : transportResponse.headers();
        Status wireStatus = transportResponse == null ? responseStatus : transportResponse.status();
        Method wireMethod = transportResponse == null ? requestMethod : transportResponse.serviceRequest().method();
        this.wireInputStream = transportResponse == null ? inputStream : transportResponse.inputStream().orElse(null);
        this.wireStatusCode = wireStatus.code();
        boolean wireConnect = Http1CallChainBase.isSuccessfulConnect(wireMethod, wireStatus);
        this.wireEntityAllowed = wireConnect || Http1CallChainBase.statusAllowsEntity(wireStatus);
        this.closeConnectionOnClose = wireHeaders.containsToken(HeaderValues.CONNECTION_CLOSE);
        boolean transferEncoded = wireHeaders.contains(HeaderNames.TRANSFER_ENCODING);
        boolean chunked = Http1CallChainBase.isChunkedFinalTransferCoding(wireHeaders);
        OptionalLong contentLength = transferEncoded ? OptionalLong.empty() : wireHeaders.contentLength();
        this.headerTerminated = wireMethod == Method.HEAD
                || wireStatus.family() == Status.Family.INFORMATIONAL
                || wireStatusCode == Status.NO_CONTENT_204.code()
                || wireStatusCode == Status.NOT_MODIFIED_304.code();
        if (wireConnect) {
            this.entityLength = ENTITY_LENGTH_CLOSE_DELIMITED;
        } else if (headerTerminated) {
            this.entityLength = 0;
        } else if (wireStatusCode == Status.RESET_CONTENT_205.code()) {
            if (chunked) {
                this.entityLength = ENTITY_LENGTH_CHUNKED;
            } else if (transferEncoded) {
                this.entityLength = ENTITY_LENGTH_CLOSE_DELIMITED;
            } else if (contentLength.isPresent()) {
                this.entityLength = contentLength.getAsLong();
            } else {
                this.entityLength = ENTITY_LENGTH_CLOSE_DELIMITED;
            }
        } else if (wireInputStream == null) {
            this.entityLength = 0;
        } else if (chunked) {
            this.entityLength = ENTITY_LENGTH_CHUNKED;
        } else if (transferEncoded) {
            this.entityLength = ENTITY_LENGTH_CLOSE_DELIMITED;
        } else if (contentLength.isPresent()) {
            this.entityLength = contentLength.getAsLong();
        } else {
            this.entityLength = ENTITY_LENGTH_CLOSE_DELIMITED;
        }

        if (!wireConnect && wireHeaders.contains(HeaderNames.TRAILER)) {
            this.hasTrailers = true;
            this.trailerNames = wireHeaders.get(HeaderNames.TRAILER).allValues(true);
        } else {
            this.hasTrailers = false;
            this.trailerNames = List.of();
        }
        this.originalEntityStream = entityLength == ENTITY_LENGTH_CHUNKED && inputStream != wireInputStream
                ? Http1CallChainBase.trackEntityReads(wireInputStream) : null;
    }

    static ClientConnection closeOnRelease(ClientConnection connection) {
        return new CloseOnReleaseClientConnection(connection);
    }

    @Override
    public Status status() {
        return responseStatus;
    }

    @Override
    public ClientResponseHeaders headers() {
        return responseHeaders;
    }

    @Override
    public ClientResponseTrailers trailers() {
        if (hasTrailers && !this.entityRequested) {
            throw new IllegalStateException("Trailers requested before reading entity.");
        }
        if (headerTerminated) {
            return ClientResponseTrailers.create();
        }
        boolean readableChunkedTrailers = entityLength == ENTITY_LENGTH_CHUNKED
                && (entityFullyRead || (!wireEntityAllowed && entityRequested));
        if (hasTrailers || readableChunkedTrailers) {
            return ClientResponseTrailers.create(this.trailers.get());
        } else {
            return ClientResponseTrailers.create();
        }
    }

    @Override
    public ReadableEntity entity() {
        this.entityRequested = true;
        return entity(requestHeaders, responseHeaders);
    }

    @Override
    public void closeStreaming(Runnable checkEof) {
        if (closed.get()) {
            return;
        }
        if (entityLength == ENTITY_LENGTH_CHUNKED) {
            finishStreaming(checkEof);
        } else {
            abandonStreaming();
        }
    }

    @Override
    public void finishStreaming(Runnable checkEof) {
        if (closed.get() || !finishFraming()) {
            discardStreamingEntity();
            return;
        }
        try (Closeable _ = this::finishResponse) {
            // Buffered wire trailers do not establish EOF on an independent replacement body.
            if (originalEntityStream == null || originalEntityRead) {
                checkEof.run();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void abandonStreaming() {
        if (!closed.get() && Http1CallChainBase.canCompleteEntityWithoutReading(wireInputStream)) {
            entityFullyRead();
        } else {
            discardStreamingEntity();
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            try {
                if (closeConnectionOnClose
                        || headers().containsToken(HeaderValues.CONNECTION_CLOSE)
                        || Http1CallChainBase.isEntityDiscarded(wireInputStream)
                        || entityLength == ENTITY_LENGTH_CLOSE_DELIMITED) {
                    closeConnection();
                } else {
                    if (inputStream == null
                            && entityLength == ENTITY_LENGTH_CHUNKED
                            && hasTrailers
                            && !trailers.isLoaded()) {
                        closeConnection();
                    } else if (entityFullyRead || consumeUnreadEntity()) {
                        releaseConnection();
                    } else if (inputStream == null && connection.reader().available() > 0) {
                        // No-body response bytes that cannot be consumed as safe framing make reuse unsafe.
                        closeConnection();
                    } else if (entityLength == 0) {
                        releaseConnection();
                    } else {
                        closeConnection();
                    }
                }
            } finally {
                clearStagingBuffer();
                whenComplete.complete(null);
            }
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T extends Source<?>> void source(GenericType<T> sourceType, T source) {
        for (SourceHandlerProvider p : SOURCE_HANDLERS) {
            if (p.supports(sourceType, this)) {
                p.handle(source, this, mediaContext);
                return;
            }
        }
        throw new UnsupportedOperationException("No source available for " + sourceType);
    }

    @Override
    public ClientUri lastEndpointUri() {
        return lastEndpointUri;
    }

    ClientConnection connection() {
        return closeConnectionOnClose ? closeOnRelease(connection) : connection;
    }

    void closeConnectionOnClose() {
        closeConnectionOnClose = true;
    }

    Http1TransportObservation transportObservation() {
        return transportObservation;
    }

    private void closeConnection() {
        if (transportObservation != null) {
            transportObservation.cancel();
            if (headers().containsToken(HeaderValues.CONNECTION_CLOSE)) {
                HttpTransportObserverSupport.connectionOutcome(connection, ConnectionOutcome.REMOTE_CLOSE);
            }
        }
        connection.closeResource();
    }

    private void releaseConnection() {
        if (transportObservation != null) {
            // Releasing a response also ends ownership of any unread body or trailers.
            transportObservation.cancel();
        }
        connection.releaseResource();
    }

    private Headers readTrailers() {
        try {
            Headers result = doReadTrailers();
            if (transportObservation != null) {
                transportObservation.complete();
            }
            return result;
        } catch (RuntimeException e) {
            if (transportObservation != null) {
                transportObservation.fail(e);
            }
            throw e;
        }
    }

    private Headers doReadTrailers() {
        if (Http1CallChainBase.isEntityDiscarded(wireInputStream)) {
            // A service discarded the upstream body; its retired connection has no readable trailer section.
            return ClientResponseTrailers.create();
        }
        if (!wireEntityAllowed && entityLength != ENTITY_LENGTH_CHUNKED) {
            throw new IllegalStateException("Response trailers require chunked transfer coding");
        }
        if (entityFullyRead) {
            // The buffered empty final chunk, including its empty trailer section, was consumed during close.
            return ClientResponseTrailers.create();
        }
        boolean consumeNoEntityFraming = !wireEntityAllowed
                && entityLength == ENTITY_LENGTH_CHUNKED
                && !entityFullyRead;
        if (consumeNoEntityFraming) {
            if (invalidNoEntityChunkedFraming) {
                throw new IllegalStateException("Response framing cannot be read after a previous failure");
            }
            invalidNoEntityChunkedFraming = true;
            readNoEntityChunkedFraming();
        }
        DataReader reader = connection.reader();
        Headers result;
        try {
            if (!hasTrailers && reader.startsWithNewLine()) {
                // Preserve the empty-trailer fast path while retaining ownership through the final CRLF.
                reader.skip(2);
                result = ClientResponseTrailers.create();
            } else {
                result = Http1HeadersParser.readHeaders(
                        reader,
                        Http1ClientConfigSupport.maxHeadersSize(protocolConfig),
                        protocolConfig.validateResponseHeaders()
                );
            }
        } catch (RuntimeException e) {
            throw new IllegalStateException("HTTP response chunked transfer coding is incomplete", e);
        }
        // RFC 9112, section 6.3: buffered data after a final response must not be processed as another response.
        if (reader.available() > 0) {
            if (hasTrailers || !wireEntityAllowed) {
                throw new IllegalStateException("Unexpected data after response trailers");
            }
            closeConnectionOnClose = true;
        }
        entityFullyRead = true;
        invalidNoEntityChunkedFraming = false;
        return result;
    }

    private void readNoEntityChunkedFraming() {
        if (entityFullyRead) {
            return;
        }
        DataReader reader = connection.reader();
        int length = Http1CallChainBase.readChunkSize(reader);
        if (length != 0) {
            throw new IllegalStateException("Response status " + wireStatusCode + " must not have content");
        }
    }

    /**
     * Attempts to consume an unread entity for the purpose of re-using a cached
     * connection. Only works for length-prefixed responses or untouched chunked
     * responses with an already-buffered empty final chunk. This method shall never
     * block on a read operation.
     *
     * @return {@code true} if consumed, {@code false} otherwise
     */
    private boolean consumeUnreadEntity() {
        if (entityLength == ENTITY_LENGTH_CLOSE_DELIMITED || (!wireEntityAllowed && entityLength > 0)) {
            return false;
        }
        if (entityLength == ENTITY_LENGTH_CHUNKED) {
            if ((wireEntityAllowed && entityRequested) || hasTrailers || invalidNoEntityChunkedFraming) {
                return false;
            }
            DataReader reader = connection.reader();
            if (Http1CallChainBase.consumeBufferedFinalChunk(reader)) {
                entityFullyRead = true;
                if (transportObservation != null) {
                    transportObservation.complete();
                }
                return true;
            }
            return false;
        }
        DataReader reader = connection.reader();
        if (reader.available() != entityLength) {
            return false;
        }
        try {
            reader.skip((int) entityLength);
            entityFullyRead = true;
            if (transportObservation != null) {
                transportObservation.complete();
            }
            return true;
        } catch (RuntimeException e) {
            LOGGER.log(Level.DEBUG, "Exception while consuming entity", e);
            return false;
        }
    }

    private ReadableEntity entity(ClientRequestHeaders requestHeaders,
                                  ClientResponseHeaders responseHeaders) {
        if (inputStream == null || !entityAllowed) {
            return ReadableEntityBase.empty();
        }
        return ClientResponseEntity.create(
                this::readBytes,
                this::entityFullyRead,
                requestHeaders,
                responseHeaders,
                mediaContext,
                protocolConfig.maxBufferedEntitySize().toBytes(),
                this);
    }

    private void finishResponse() {
        if (!closed.get()) {
            entityFullyRead();
        }
    }

    private boolean finishFraming() {
        // A service callback can close this response inline. Keep ownership through the EOF check and trailers.
        if (entityLength == ENTITY_LENGTH_CHUNKED) {
            Http1CallChainBase.deferChunkedCompletion(wireInputStream, whenComplete);
        }
        if (Http1CallChainBase.canCompleteEntityWithoutReading(wireInputStream)) {
            return true;
        }
        if (entityLength != ENTITY_LENGTH_CHUNKED) {
            return false;
        }
        // A replacement or fully buffered decorator can finish without reading the original decoded entity.
        if (inputStream != wireInputStream && !originalEntityRead) {
            return false;
        }
        try {
            return Http1CallChainBase.readPendingFinalChunk(wireInputStream);
        } catch (RuntimeException | Error failure) {
            try (Closeable _ = this::discardStreamingEntity) {
                if (transportObservation != null) {
                    transportObservation.fail(failure);
                }
            } catch (IOException | RuntimeException | Error closeFailure) {
                if (closeFailure != failure) {
                    failure.addSuppressed(closeFailure);
                }
            }
            throw failure;
        }
    }

    private void discardStreamingEntity() {
        try (InputStream _ = wireInputStream == inputStream ? null : wireInputStream;
             Closeable _ = this::closeInputStream) {
            Http1CallChainBase.discardEntity(wireInputStream);
            close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void entityFullyRead() {
        try {
            closeInputStream();
            if (wireInputStream != null && wireInputStream != inputStream) {
                wireInputStream.close();
            }
            if (hasTrailers || entityLength == ENTITY_LENGTH_CHUNKED) {
                trailers.get();
            }
            this.entityFullyRead = true;
            this.close();
        } catch (IOException e) {
            RuntimeException failure = new RuntimeException(e);
            closeAfterEntityFailure(failure);
            throw failure;
        } catch (RuntimeException e) {
            closeAfterEntityFailure(e);
            throw e;
        }
    }

    private void closeInputStream() throws IOException {
        if (inputStream != null && inputStreamClosed.compareAndSet(false, true)) {
            inputStream.close();
        }
    }

    private void closeAfterEntityFailure(RuntimeException failure) {
        entityFailure = failure;
        closed.set(true);
        try {
            // Cancel transport before closing the decoder, which may inspect remaining chunk framing.
            closeConnection();
        } catch (RuntimeException closeFailure) {
            if (closeFailure != failure) {
                failure.addSuppressed(closeFailure);
            }
        } finally {
            try {
                closeInputStream();
            } catch (IOException | RuntimeException closeFailure) {
                if (closeFailure != failure) {
                    failure.addSuppressed(closeFailure);
                }
            } finally {
                clearStagingBuffer();
                whenComplete.complete(null);
            }
        }
    }

    private BufferData readBytes(int estimate) {
        if (closed.get()) {
            if (entityFailure != null) {
                throw new IllegalStateException(entityFailure.getMessage(), entityFailure);
            }
            throw new IllegalStateException("Response is closed");
        }
        try {
            int length = Math.min(estimate, MAX_STAGING_SIZE);
            byte[] bytes = stagingBytes;
            BufferData previous = stagingBuffer;
            if (bytes == null || previous == null || bytes.length < length || !previous.consumed()) {
                bytes = new byte[length];
            }
            // Copies have independent cursors; never revive an older stream's consumed buffer.
            BufferData bufferData = BufferData.create(bytes, 0, length).clear();
            stagingBytes = bytes;
            stagingBuffer = bufferData;
            EntityReadTrackingStream tracked = originalEntityRead ? null : originalEntityStream;
            long originalBytes = tracked == null ? 0 : tracked.bytesRead();
            int bytesRead = bufferData.readFrom(inputStream);
            if (tracked != null && tracked.bytesRead() != originalBytes) {
                originalEntityRead = true;
            }
            if (bytesRead == -1) {
                clearStagingBuffer();
                return null;
            }
            return bufferData;
        } catch (RuntimeException e) {
            closeAfterEntityFailure(e);
            throw e;
        }
    }

    private void clearStagingBuffer() {
        stagingBytes = null;
        stagingBuffer = null;
    }

    private record CloseOnReleaseClientConnection(ClientConnection delegate)
            implements ClientConnection, ConnectionObservationContext {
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
            delegate.closeResource();
        }

        @Override
        public void closeResource() {
            delegate.closeResource();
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
