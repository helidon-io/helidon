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

package io.helidon.webclient.api;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

import io.helidon.common.Api;
import io.helidon.common.GenericType;
import io.helidon.common.buffers.BufferData;
import io.helidon.http.ClientRequestHeaders;
import io.helidon.http.ClientResponseHeaders;
import io.helidon.http.media.EntityReader;
import io.helidon.http.media.MediaContext;
import io.helidon.http.media.ReadableEntity;
import io.helidon.http.media.ReadableEntityBase;

/**
 * Client response entity.
 */
@Api.Internal
public final class ClientResponseEntity extends ReadableEntityBase implements ReadableEntity {
    private final ClientRequestHeaders requestHeaders;
    private final ClientResponseHeaders responseHeaders;
    private final MediaContext mediaContext;
    private final StreamingResponse response;

    private ClientResponseEntity(Function<Integer, BufferData> readEntityFunction,
                                 Runnable entityProcessedRunnable,
                                 ClientRequestHeaders requestHeaders,
                                 ClientResponseHeaders responseHeaders,
                                 MediaContext mediaContext,
                                 long maxBufferedEntitySize,
                                 StreamingResponse response) {
        super(readEntityFunction, entityProcessedRunnable, maxBufferedEntitySize);

        this.requestHeaders = requestHeaders;
        this.responseHeaders = responseHeaders;
        this.mediaContext = mediaContext;
        this.response = response;
    }

    /**
     * Create a new client response entity.
     *
     * @param readEntityFunction      function to read bytes from entity based on suggested buffer length
     * @param entityProcessedRunnable runnable to run when entity processing finishes
     * @param requestHeaders          request headers
     * @param responseHeaders         response headers
     * @param mediaContext            media context to read into specific types
     * @param maxBufferedEntitySize   maximum size of a buffered entity
     * @return client response entity
     */
    public static ClientResponseEntity create(Function<Integer, BufferData> readEntityFunction,
                                              Runnable entityProcessedRunnable,
                                              ClientRequestHeaders requestHeaders,
                                              ClientResponseHeaders responseHeaders,
                                              MediaContext mediaContext,
                                              long maxBufferedEntitySize) {
        return new ClientResponseEntity(readEntityFunction,
                                        entityProcessedRunnable,
                                        requestHeaders,
                                        responseHeaders,
                                        mediaContext,
                                        maxBufferedEntitySize,
                                        null);
    }

    /**
     * Create a client response entity whose streaming readers can close the owning response.
     * The entity completion callback still runs only on EOF. All copies share the same response lifecycle.
     *
     * @param readEntityFunction function to read bytes from the entity based on suggested buffer length
     * @param entityProcessedRunnable runnable to run when entity processing finishes
     * @param requestHeaders request headers
     * @param responseHeaders response headers
     * @param mediaContext media context to read into specific types
     * @param maxBufferedEntitySize maximum size of a buffered entity
     * @param response owner of the streaming entity
     * @return client response entity
     */
    public static ClientResponseEntity create(Function<Integer, BufferData> readEntityFunction,
                                              Runnable entityProcessedRunnable,
                                              ClientRequestHeaders requestHeaders,
                                              ClientResponseHeaders responseHeaders,
                                              MediaContext mediaContext,
                                              long maxBufferedEntitySize,
                                              StreamingResponse response) {
        return new ClientResponseEntity(Objects.requireNonNull(readEntityFunction),
                                        Objects.requireNonNull(entityProcessedRunnable),
                                        Objects.requireNonNull(requestHeaders),
                                        Objects.requireNonNull(responseHeaders),
                                        Objects.requireNonNull(mediaContext),
                                        maxBufferedEntitySize,
                                        Objects.requireNonNull(response));
    }

    /**
     * Return the owner of the streaming entity for clients delegating to another protocol.
     *
     * @return the response lifecycle, if supported
     */
    public Optional<StreamingResponse> streamingResponse() {
        return Optional.ofNullable(response);
    }

    @Override
    public ReadableEntity copy(Runnable entityProcessedRunnable) {
        return new ClientResponseEntity(readEntityFunction(),
                                        () -> {
                                            entityProcessedRunnable.run();
                                            entityProcessedRunnable().run();
                                        },
                                        requestHeaders,
                                        responseHeaders,
                                        mediaContext,
                                        maxBufferedEntitySize(),
                                        response);
    }

    @Override
    protected <T> T entityAs(GenericType<T> type) {
        EntityReader<T> reader = mediaContext.reader(type, requestHeaders, responseHeaders);
        InputStream stream = reader.streaming() && !bufferedEntityAvailable() && response != null
                ? new ResponseInputStream(inputStream(), response)
                : inputStream();
        return readerContext().read(reader, type, stream, requestHeaders, responseHeaders);
    }

    @Override
    protected void streamClosing(InputStream stream, boolean completed) {
        if (stream instanceof ResponseInputStream responseStream) {
            responseStream.completion = completed ? Completion.COMPLETE : Completion.ABANDONED;
        }
    }

    private enum Completion {
        UNSPECIFIED,
        COMPLETE,
        ABANDONED
    }

    /**
     * Owns completion of a streaming response, including its selected input and transport.
     * All operations must tolerate repeated close, including close from a response callback.
     */
    @Api.Internal
    public interface StreamingResponse {
        /**
         * The reader closed its input without reporting completion or abandonment.
         * Check for remaining framing when the transport permits it.
         *
         * @param checkEof close the reader input to observe EOF, only when another read is safe
         */
        void closeStreaming(Runnable checkEof);

        /**
         * The reader reached its logical end. Finish any remaining HTTP framing or abandon the response
         * if payload remains. The reader's end alone does not establish entity EOF.
         *
         * @param checkEof close the reader input to observe EOF, only when another read is safe
         */
        void finishStreaming(Runnable checkEof);

        /**
         * The reader stopped early or failed. Release the response without requesting more payload.
         */
        void abandonStreaming();
    }

    private static final class ResponseInputStream extends FilterInputStream {
        private final StreamingResponse response;
        private Completion completion = Completion.UNSPECIFIED;
        private boolean closed;

        private ResponseInputStream(InputStream delegate, StreamingResponse response) {
            super(delegate);
            this.response = response;
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                switch (completion) {
                case COMPLETE -> response.finishStreaming(this::checkEof);
                case ABANDONED -> response.abandonStreaming();
                default -> response.closeStreaming(this::checkEof);
                }
            }
        }

        private void checkEof() {
            try {
                in.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
