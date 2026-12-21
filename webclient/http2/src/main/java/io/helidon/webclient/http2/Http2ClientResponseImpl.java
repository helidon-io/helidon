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

package io.helidon.webclient.http2;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import io.helidon.common.buffers.BufferData;
import io.helidon.http.ClientRequestHeaders;
import io.helidon.http.ClientResponseHeaders;
import io.helidon.http.ClientResponseTrailers;
import io.helidon.http.Status;
import io.helidon.http.media.MediaContext;
import io.helidon.http.media.ReadableEntity;
import io.helidon.webclient.api.ClientResponseEntity;
import io.helidon.webclient.api.ClientUri;
import io.helidon.webclient.api.HttpClientConfig;
import io.helidon.webclient.api.ReleasableResource;
import io.helidon.webclient.api.WebClientServiceRequest;
import io.helidon.webclient.api.WebClientServiceResponse;

class Http2ClientResponseImpl implements Http2ClientResponse, ClientResponseEntity.StreamingResponse {
    private static final System.Logger LOGGER = System.getLogger(Http2ClientResponseImpl.class.getName());

    private final HttpClientConfig httpClientConfig;
    private final String protocolId;
    private final Status responseStatus;
    private final ClientRequestHeaders requestHeaders;
    private final ClientResponseHeaders responseHeaders;
    private final ReleasableResource stream;
    private final CompletableFuture<Void> complete;
    private final Runnable closeResponseRunnable;
    private final CompletableFuture<ClientResponseTrailers> responseTrailers;
    private final InputStream inputStream;
    private final EntityReadTrackingStream decodedInput;
    private final MediaContext mediaContext;
    private final ClientUri lastEndpointUri;
    private final boolean hasRequestEntity;
    private final Object requestEntity;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final long maxBufferedEntitySize;
    private boolean entityRequested;
    private boolean canProbeEntity = true;

    Http2ClientResponseImpl(HttpClientConfig httpClientConfig,
                            String protocolId,
                            Status status,
                            ClientRequestHeaders requestHeaders,
                            ClientResponseHeaders responseHeaders,
                            CompletableFuture<ClientResponseTrailers> responseTrailers,
                            InputStream inputStream, // input stream is nullable - no response entity
                            MediaContext mediaContext,
                            ClientUri lastEndpointUri,
                            ReleasableResource stream,
                            CompletableFuture<Void> complete,
                            Runnable closeResponseRunnable,
                            long maxBufferedEntitySize,
                            boolean hasRequestEntity,
                            Object requestEntity) {
        this.httpClientConfig = httpClientConfig;
        this.protocolId = protocolId;
        this.responseStatus = status;
        this.requestHeaders = requestHeaders;
        this.responseHeaders = responseHeaders;
        this.responseTrailers = responseTrailers;
        this.inputStream = inputStream;
        this.mediaContext = mediaContext;
        this.lastEndpointUri = lastEndpointUri;
        this.stream = stream;
        this.decodedInput = switch (stream) {
            case Http2ClientStream nativeStream -> nativeStream.decodedInputStream();
            case Http2CallChainBase.Http1ResponseResource fallback -> fallback.inputStream();
            case null, default -> null;
        };
        if (decodedInput != null) {
            canProbeEntity = inputStream == decodedInput;
        } else if (stream instanceof Http2ClientStream nativeStream) {
            // Services can consume the wire body before returning an independent multipart input.
            InputStream original = nativeStream.responseInputStream();
            canProbeEntity = inputStream == original || !Http2CallChainBase.canCompleteEntityWithoutReading(original);
        }
        this.complete = complete;
        this.closeResponseRunnable = closeResponseRunnable;
        this.maxBufferedEntitySize = maxBufferedEntitySize;
        this.hasRequestEntity = hasRequestEntity;
        this.requestEntity = requestEntity;
    }

    @Override
    public String protocolId() {
        return protocolId;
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
        // Block until trailers arrive
        Duration timeout = httpClientConfig.readTimeout()
                .orElseGet(() -> httpClientConfig.socketOptions().readTimeout());

        if (!this.entityRequested) {
            throw new IllegalStateException("Trailers requested before reading entity.");
        }

        try {
            return ClientResponseTrailers.create(this.responseTrailers.get(timeout.toMillis(), TimeUnit.MILLISECONDS));
        } catch (TimeoutException e) {
            throw new IllegalStateException("Timeout " + timeout + " reached while waiting for trailers.", e);
        } catch (InterruptedException e) {
            throw new IllegalStateException("Interrupted while waiting for trailers.", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IllegalStateException ise) {
                throw ise;
            } else {
                throw new IllegalStateException(e.getCause());
            }
        }
    }

    @Override
    public ReadableEntity entity() {
        this.entityRequested = true;

        if (inputStream == null) {
            return ClientResponseEntity.empty();
        }

        return ClientResponseEntity.create(
                this::readBytes,
                this::close,
                requestHeaders,
                responseHeaders,
                mediaContext,
                maxBufferedEntitySize,
                this);
    }

    Http2ClientStream stream() {
        return (Http2ClientStream) stream;
    }

    boolean hasRequestEntity() {
        return hasRequestEntity;
    }

    Object requestEntity() {
        return requestEntity;
    }

    WebClientServiceResponse toServiceResponse(WebClientServiceRequest serviceRequest,
                                               CompletableFuture<WebClientServiceResponse> whenComplete) {
        WebClientServiceResponse.Builder builder = WebClientServiceResponse.builder();
        if (inputStream != null) {
            builder.inputStream(inputStream);
        }
        return builder
                .serviceRequest(serviceRequest)
                .whenComplete(whenComplete)
                .status(responseStatus)
                .headers(responseHeaders)
                .trailers(responseTrailers)
                .connection(stream)
                .build();
    }

    @Override
    public void closeStreaming(Runnable checkEof) {
        if (stream instanceof Http2CallChainBase.Http1ResponseResource fallback && canProbeEntity) {
            try (Http2ClientResponse _ = this) {
                if (!closed.get()) {
                    fallback.closeStreaming(checkEof);
                }
            }
        } else {
            abandonStreaming();
        }
    }

    @Override
    public void finishStreaming(Runnable checkEof) {
        if (closed.get()) {
            return;
        }
        try {
            if (stream instanceof Http2CallChainBase.Http1ResponseResource fallback) {
                if (canProbeEntity) {
                    fallback.finishStreaming(checkEof);
                } else {
                    fallback.abandonStreaming();
                }
            } else if (stream instanceof Http2ClientStream http2Stream) {
                InputStream wireInput = http2Stream.responseInputStream();
                boolean wireComplete = Http2CallChainBase.canCompleteEntityWithoutReading(wireInput)
                        || Http2CallChainBase.readPendingTrailers(wireInput, canProbeEntity);
                // A service can replace the entity or close the response from a trailer callback.
                if (wireComplete && canProbeEntity && !closed.get()) {
                    checkEof.run();
                }
            }
        } catch (RuntimeException | Error failure) {
            closeAfterEntityFailure(failure);
            throw failure;
        }
        close();
    }

    @Override
    public void abandonStreaming() {
        if (stream instanceof Http2ClientStream) {
            close(null, true);
            return;
        }
        try (Http2ClientResponse _ = this) {
            if (!closed.get() && stream instanceof Http2CallChainBase.Http1ResponseResource fallback) {
                fallback.abandonStreaming();
            }
        }
    }

    private BufferData readBytes(int estimate) {
        if (closed.get()) {
            throw new IllegalStateException("Response is closed");
        }
        try {
            // Empty buffer is considered as a fully consumed entity
            // so estimate can't be less than 1
            byte[] buffer = new byte[estimate > 0 ? estimate : 16];
            // Count origin reads made by the selected entity. Prefetch in a service can precede an independent replacement.
            long originalBytes = decodedInput == null ? 0 : decodedInput.bytesRead();
            int read = inputStream.read(buffer);
            if (decodedInput != null && decodedInput.bytesRead() != originalBytes) {
                canProbeEntity = true;
            }
            if (read < 1) {
                return BufferData.empty();
            }
            return BufferData.create(buffer, 0, read);
        } catch (IOException e) {
            var failure = new UncheckedIOException(e);
            closeAfterEntityFailure(failure);
            throw failure;
        } catch (RuntimeException e) {
            closeAfterEntityFailure(e);
            throw e;
        }
    }

    @Override
    public ClientUri lastEndpointUri() {
        return lastEndpointUri;
    }

    @Override
    public void close() {
        close(null, false);
    }

    private void close(Throwable entityFailure, boolean abandon) {
        if (closed.getAndSet(true)) {
            return;
        }
        if (stream instanceof Http2ClientStream http2Stream) {
            CompletableFuture<Void> pending;
            try {
                pending = http2Stream.cancelIfTrailersPending(entityFailure);
            } catch (RuntimeException | Error failure) {
                try {
                    closeResources(abandon);
                } catch (RuntimeException | Error closeFailure) {
                    if (closeFailure != failure) {
                        failure.addSuppressed(closeFailure);
                    }
                }
                throw failure;
            }
            if (pending != null) {
                // The reset listener may itself have called close. Let cancellation finish before notifying services.
                pending.handleAsync((_, _) -> {
                    closeResources(abandon);
                    return null;
                }, Thread::startVirtualThread).exceptionally(failure -> {
                    LOGGER.log(System.Logger.Level.WARNING, "Deferred HTTP/2 response close failed", failure);
                    return null;
                });
                return;
            }
        }
        closeResources(abandon);
    }

    private void closeResources(boolean abandon) {
        try {
            // HTTP/1 owns its original input. A service can wrap or replace it on the outer response.
            boolean fallback = stream instanceof Http2CallChainBase.Http1ResponseResource;
            if (inputStream != null && (!fallback || inputStream != decodedInput)) {
                InputStream decoder = null;
                if (fallback && decodedInput != null) {
                    decodedInput.detach();
                } else if (abandon && stream instanceof Http2ClientStream http2Stream) {
                    Http2CallChainBase.discardEntity(http2Stream.responseInputStream());
                    if (decodedInput != null) {
                        // A decoder may still hold payload. Close it once after the decorator has seen EOF.
                        decoder = decodedInput.detach();
                    }
                }
                try (InputStream _ = decoder) {
                    inputStream.close();
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            complete.complete(null);
            closeResponseRunnable.run();
        }
    }

    private void closeAfterEntityFailure(Throwable failure) {
        try {
            close(failure, false);
        } catch (RuntimeException closeFailure) {
            if (closeFailure != failure) {
                failure.addSuppressed(closeFailure);
            }
        }
    }
}
