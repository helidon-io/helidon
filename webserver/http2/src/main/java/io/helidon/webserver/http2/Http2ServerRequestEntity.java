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

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import io.helidon.common.Api;
import io.helidon.common.GenericType;
import io.helidon.common.buffers.BufferData;
import io.helidon.http.HttpException;
import io.helidon.http.ServerRequestHeaders;
import io.helidon.http.Status;
import io.helidon.http.encoding.ContentDecoder;
import io.helidon.http.media.EntityReader;
import io.helidon.http.media.MediaContext;
import io.helidon.http.media.ReadableEntity;
import io.helidon.http.media.ReadableEntityBase;
import io.helidon.webserver.http.DecodedLimiter;
import io.helidon.webserver.http.RequestContentDecoder;

/**
 * Server request entity.
 */
@Api.Internal
public final class Http2ServerRequestEntity extends ReadableEntityBase implements ReadableEntity {
    private final ServerRequestHeaders requestHeaders;
    private final MediaContext mediaContext;
    private final ContentDecoder decoder;
    private final UnaryOperator<InputStream> streamFilter;
    private final long maxPayloadSize;
    private final long exactLength;

    private InputStream transportInputStream;
    private DecoderTransportInputStream decoderTransportInputStream;
    private InputStream decodedInputStream;
    private boolean decodedInputStreamClosed;
    private boolean consuming;

    @SuppressWarnings("checkstyle:ParameterNumber")
    Http2ServerRequestEntity(UnaryOperator<InputStream> streamFilter,
                             ContentDecoder decoder,
                             Function<Integer, BufferData> readEntityFunction,
                             Runnable entityProcessedRunnable,
                             ServerRequestHeaders requestHeaders,
                             MediaContext mediaContext,
                             long maxPayloadSize,
                             long maxBufferedEntitySize,
                             long exactLength) {
        super(readEntityFunction, entityProcessedRunnable, maxBufferedEntitySize);

        this.streamFilter = streamFilter;
        this.decoder = decoder;
        this.requestHeaders = requestHeaders;
        this.mediaContext = mediaContext;
        this.maxPayloadSize = maxPayloadSize;
        this.exactLength = decoder == ContentDecoder.NO_OP
                && (maxPayloadSize == -1 || exactLength <= maxPayloadSize) ? exactLength : -1;
    }

    /**
     * Create a new entity.
     *
     * @param streamFilter            stream filter to apply to the stream, provided by user
     * @param decoder                 content decoder
     * @param readEntityFunction      function to read buffer from entity (int is an estimated number of bytes needed, buffer
     *                                will contain at least 1 byte)
     * @param entityProcessedRunnable runnable to run once the entity is fully read
     * @param requestHeaders          request headers
     * @param mediaContext            media context to map to correct types
     * @param maxBufferedEntitySize   max size of an entity that is buffered
     * @return a new entity
     * @deprecated use {@link #create(UnaryOperator, UnaryOperator, Function, Runnable, ServerRequestHeaders,
     * MediaContext, long, long)} instead
     */
    @Deprecated(since = "4.4.2")
    @SuppressWarnings("checkstyle:ParameterNumber")
    public static Http2ServerRequestEntity create(UnaryOperator<InputStream> streamFilter,
                                                  UnaryOperator<InputStream> decoder,
                                                  Function<Integer, BufferData> readEntityFunction,
                                                  Runnable entityProcessedRunnable,
                                                  ServerRequestHeaders requestHeaders,
                                                  MediaContext mediaContext,
                                                  long maxBufferedEntitySize) {
        return create(streamFilter,
                      decoder,
                      readEntityFunction,
                      entityProcessedRunnable,
                      requestHeaders,
                      mediaContext,
                      -1,
                      maxBufferedEntitySize);
    }

    /**
     * Create a new entity.
     *
     * @param streamFilter            stream filter to apply to the stream, provided by user
     * @param decoder                 content decoder
     * @param readEntityFunction      function to read buffer from entity (int is an estimated number of bytes needed, buffer
     *                                will contain at least 1 byte)
     * @param entityProcessedRunnable runnable to run once the entity is fully read
     * @param requestHeaders          request headers
     * @param mediaContext            media context to map to correct types
     * @param maxPayloadSize          maximum size of a decoded entity
     * @param maxBufferedEntitySize   max size of an entity that is buffered
     * @return a new entity
     */
    @Api.Internal
    @SuppressWarnings("checkstyle:ParameterNumber")
    public static Http2ServerRequestEntity create(UnaryOperator<InputStream> streamFilter,
                                                  UnaryOperator<InputStream> decoder,
                                                  Function<Integer, BufferData> readEntityFunction,
                                                  Runnable entityProcessedRunnable,
                                                  ServerRequestHeaders requestHeaders,
                                                  MediaContext mediaContext,
                                                  long maxPayloadSize,
                                                  long maxBufferedEntitySize) {
        return create(streamFilter,
                      decoder,
                      readEntityFunction,
                      entityProcessedRunnable,
                      requestHeaders,
                      mediaContext,
                      maxPayloadSize,
                      maxBufferedEntitySize,
                      -1);
    }

    /**
     * Create a new entity with an exact transport length when no stream filter is registered.
     * The length is ignored when a content decoder is active or it exceeds the payload limit.
     *
     * @param streamFilter            stream filter to apply to the stream, provided by user
     * @param decoder                 content decoder
     * @param readEntityFunction      function to read buffer from entity (int is an estimated number of bytes needed, buffer
     *                                will contain at least 1 byte)
     * @param entityProcessedRunnable runnable to run once the entity is fully read
     * @param requestHeaders          request headers
     * @param mediaContext            media context to map to correct types
     * @param maxPayloadSize          maximum size of a decoded entity
     * @param maxBufferedEntitySize   max size of an entity that is buffered
     * @param exactLength             exact entity length, or a negative value when unknown or a stream filter is registered
     * @return a new entity
     */
    @Api.Internal
    @SuppressWarnings("checkstyle:ParameterNumber")
    public static Http2ServerRequestEntity create(UnaryOperator<InputStream> streamFilter,
                                                  UnaryOperator<InputStream> decoder,
                                                  Function<Integer, BufferData> readEntityFunction,
                                                  Runnable entityProcessedRunnable,
                                                  ServerRequestHeaders requestHeaders,
                                                  MediaContext mediaContext,
                                                  long maxPayloadSize,
                                                  long maxBufferedEntitySize,
                                                  long exactLength) {
        return new Http2ServerRequestEntity(streamFilter,
                                            decoder == ContentDecoder.NO_OP ? ContentDecoder.NO_OP : decoder::apply,
                                            readEntityFunction,
                                            entityProcessedRunnable,
                                            requestHeaders,
                                            mediaContext,
                                            maxPayloadSize,
                                            maxBufferedEntitySize,
                                            exactLength);
    }

    @Override
    public ReadableEntity copy(Runnable entityProcessedRunnable) {
        return new Http2ServerRequestEntity(streamFilter,
                                            decoder,
                                            readEntityFunction(), () -> {
                                                entityProcessedRunnable.run();
                                                entityProcessedRunnable().run();
                                            },
                                            requestHeaders,
                                            mediaContext,
                                            maxPayloadSize,
                                            maxBufferedEntitySize(),
                                            exactLength);
    }

    @Override
    public InputStream inputStream() {
        InputStream stream = super.inputStream();
        if (bufferedEntityAvailable()) {
            return stream;
        }
        transportInputStream = stream;
        decoderTransportInputStream = new DecoderTransportInputStream(stream);
        var decoded = RequestContentDecoder.decode(decoderTransportInputStream, this::decode);
        decodedInputStream = streamFilter.apply(DecodedLimiter.limit(decoded, maxPayloadSize));
        if (maxPayloadSize < 0) {
            return new FilterInputStream(decodedInputStream) {
                @Override
                public void close() throws IOException {
                    closeDecodedInputStream();
                }
            };
        }
        // The transport must resume the same decoder and limit counter after an early response.
        return new FilterInputStream(decodedInputStream) {
            @Override
            public void close() {
                in = InputStream.nullInputStream();
            }
        };
    }

    @Override
    public void consume() {
        try {
            super.consume();
        } catch (RuntimeException | Error e) {
            releaseDecoderAfterFailure(e);
            throw e;
        }
        releaseDecoder();
    }

    InputStream inputStreamForConsumption() {
        consuming = true;
        if (decodedInputStreamClosed) {
            return InputStream.nullInputStream();
        }
        if (decodedInputStream == null) {
            InputStream stream = inputStream();
            if (decodedInputStream == null) {
                return stream;
            }
        }
        return new FilterInputStream(decodedInputStream) {
            @Override
            public void close() throws IOException {
                closeDecodedInputStream();
            }
        };
    }

    void releaseDecoder() {
        if (decodedInputStream != null) {
            try {
                closeDecodedInputStream();
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
        }
    }

    void finishTransportConsumption() {
        if (transportInputStream != null) {
            // After decoded EOF, observe at most one more transport buffer to distinguish trailers from extra DATA.
            try {
                transportInputStream.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    @Override
    protected byte[] readAllBytes() {
        byte[] result;
        try {
            result = super.readAllBytes(exactLength);
        } catch (RuntimeException | Error e) {
            releaseDecoderAfterFailure(e);
            throw e;
        }
        releaseDecoder();
        return result;
    }

    @Override
    protected RuntimeException bufferedEntityLimitExceeded() {
        return new HttpException("Maximum buffered entity length exceeded", Status.REQUEST_ENTITY_TOO_LARGE_413, false);
    }

    @Override
    protected RuntimeException materializedEntityLimitExceeded() {
        return new HttpException("Maximum materialized entity size exceeded", Status.REQUEST_ENTITY_TOO_LARGE_413, false);
    }

    @Override
    protected <T> T entityAs(GenericType<T> type) {
        EntityReader<T> reader = mediaContext.reader(type, requestHeaders);
        try {
            return readEntity(reader, type, requestHeaders);
        } catch (RuntimeException | Error e) {
            releaseDecoderAfterFailure(e);
            throw e;
        }
    }

    private InputStream decode(InputStream input) {
        InputStream decoded = decoder.decode(input, this::onTrailingData);
        if (decoded == input) {
            return input;
        }
        return new FilterInputStream(decoded) {
            @Override
            public void close() throws IOException {
                // RequestContentDecoder can close a malformed decoder before entity cleanup is reached.
                decoderTransportInputStream.detach();
                super.close();
            }
        };
    }

    private void onTrailingData() throws IOException {
        if (consuming) {
            throw new IOException("Trailing encoded request data during HTTP/2 cleanup");
        }
    }

    private void releaseDecoderAfterFailure(Throwable failure) {
        try {
            releaseDecoder();
        } catch (RuntimeException | Error cleanupFailure) {
            if (cleanupFailure != failure) {
                failure.addSuppressed(cleanupFailure);
            }
        }
    }

    private void closeDecodedInputStream() throws IOException {
        if (!decodedInputStreamClosed) {
            decodedInputStreamClosed = true;
            // A decoder or user filter may read while closing. Never request more upload data during cleanup.
            decoderTransportInputStream.detach();
            decodedInputStream.close();
        }
    }

    private static final class DecoderTransportInputStream extends FilterInputStream {
        private DecoderTransportInputStream(InputStream input) {
            super(input);
        }

        private void detach() {
            in = InputStream.nullInputStream();
        }
    }
}
