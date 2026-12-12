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
import io.helidon.http.encoding.TrailingDataHandler;
import io.helidon.http.media.EntityReader;
import io.helidon.http.media.MediaContext;
import io.helidon.http.media.ReadableEntity;
import io.helidon.http.media.ReadableEntityBase;
import io.helidon.webserver.http.DecodedLimiter;
import io.helidon.webserver.http.RequestContentDecoder;

/**
 * Server request entity.
 */
public final class Http2ServerRequestEntity extends ReadableEntityBase implements ReadableEntity {
    private final ServerRequestHeaders requestHeaders;
    private final MediaContext mediaContext;
    private final UnaryOperator<InputStream> decoder;
    private final UnaryOperator<InputStream> streamFilter;
    private final long maxPayloadSize;

    private InputStream decodedInputStream;
    private InputStream rawInputStream;
    private DecoderTransportInputStream decoderTransportInputStream;
    private boolean decodedInputStreamClosed;

    @SuppressWarnings("checkstyle:ParameterNumber")
    private Http2ServerRequestEntity(UnaryOperator<InputStream> streamFilter,
                                     UnaryOperator<InputStream> decoder,
                                     Function<Integer, BufferData> readEntityFunction,
                                     Runnable entityProcessedRunnable,
                                     ServerRequestHeaders requestHeaders,
                                     MediaContext mediaContext,
                                     long maxPayloadSize,
                                     long maxBufferedEntitySize) {
        super(readEntityFunction, entityProcessedRunnable, maxBufferedEntitySize);

        this.streamFilter = streamFilter;
        this.decoder = decoder;
        this.requestHeaders = requestHeaders;
        this.mediaContext = mediaContext;
        this.maxPayloadSize = maxPayloadSize;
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
        return new Http2ServerRequestEntity(streamFilter,
                                            decoder,
                                            readEntityFunction,
                                            entityProcessedRunnable,
                                            requestHeaders,
                                            mediaContext,
                                            maxPayloadSize,
                                            maxBufferedEntitySize);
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
                                            maxBufferedEntitySize());
    }

    @Override
    public InputStream inputStream() {
        InputStream stream = super.inputStream();
        if (bufferedEntityAvailable()) {
            return stream;
        }
        rawInputStream = stream;
        decoderTransportInputStream = new DecoderTransportInputStream(stream);
        var decoded = RequestContentDecoder.decode(decoderTransportInputStream, this::decode);
        decodedInputStream = new FilterInputStream(streamFilter.apply(DecodedLimiter.limit(decoded, maxPayloadSize))) {
            @Override
            public void close() throws IOException {
                if (!decodedInputStreamClosed) {
                    decodedInputStreamClosed = true;
                    // A decoder or user filter may read while closing. Never request more upload data during cleanup.
                    decoderTransportInputStream.detach();
                    super.close();
                }
            }
        };
        if (maxPayloadSize < 0) {
            return decodedInputStream;
        }
        return new FilterInputStream(decodedInputStream) {
            @Override
            public int read() throws IOException {
                try {
                    int value = in.read();
                    if (value == -1) {
                        releaseDecoder();
                        in = InputStream.nullInputStream();
                    }
                    return value;
                } catch (IOException | RuntimeException | Error e) {
                    releaseDecoderAfterFailure(e);
                    throw e;
                }
            }

            @Override
            public int read(byte[] bytes, int offset, int length) throws IOException {
                try {
                    int count = in.read(bytes, offset, length);
                    if (count == -1) {
                        releaseDecoder();
                        in = InputStream.nullInputStream();
                    }
                    return count;
                } catch (IOException | RuntimeException | Error e) {
                    releaseDecoderAfterFailure(e);
                    throw e;
                }
            }

            @Override
            public void close() {
                // Application close must not destroy the decoder or its cumulative payload count.
                // Decoded EOF releases it above; otherwise transport cleanup owns the remaining input.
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
        if (decodedInputStream == null) {
            inputStream();
        }
        decoderTransportInputStream.consuming = true;
        // Reuse the decoder and its byte count when the handler has already read part of the entity.
        InputStream stream = decodedInputStreamClosed ? InputStream.nullInputStream() : decodedInputStream;
        InputStream raw = rawInputStream;
        return new FilterInputStream(stream) {
            @Override
            public void close() throws IOException {
                try {
                    super.close();
                } finally {
                    // Only transport cleanup may perform the existing bounded raw EOF/trailer probe.
                    raw.close();
                }
            }
        };
    }

    void releaseDecoder() {
        if (decodedInputStream != null) {
            try {
                decodedInputStream.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    void releaseDecoderAfterFailure(Throwable failure) {
        try {
            releaseDecoder();
        } catch (RuntimeException | Error cleanupFailure) {
            if (cleanupFailure != failure) {
                failure.addSuppressed(cleanupFailure);
            }
        }
    }

    @Override
    protected RuntimeException bufferedEntityLimitExceeded() {
        var failure = new HttpException("Maximum buffered entity length exceeded", Status.REQUEST_ENTITY_TOO_LARGE_413, false);
        releaseDecoderAfterFailure(failure);
        return failure;
    }

    @Override
    protected RuntimeException materializedEntityLimitExceeded() {
        var failure = new HttpException("Maximum materialized entity size exceeded", Status.REQUEST_ENTITY_TOO_LARGE_413, false);
        releaseDecoderAfterFailure(failure);
        return failure;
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
        InputStream decoded = decoder.apply(input);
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

    private static final class DecoderTransportInputStream extends FilterInputStream implements TrailingDataHandler {
        private boolean consuming;

        private DecoderTransportInputStream(InputStream input) {
            super(input);
        }

        @Override
        public void onTrailingData() throws IOException {
            if (consuming) {
                throw new IOException("Trailing encoded request data during HTTP/2 cleanup");
            }
        }

        private void detach() {
            in = InputStream.nullInputStream();
        }
    }
}
