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

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

import io.helidon.common.GenericType;
import io.helidon.common.buffers.BufferData;
import io.helidon.http.DateTime;
import io.helidon.http.Header;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.Method;
import io.helidon.http.ServerResponseHeaders;
import io.helidon.http.ServerResponseTrailers;
import io.helidon.http.Status;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.http2.Http2Headers;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ServerConnectionException;
import io.helidon.webserver.http.ServerResponseBase;
import io.helidon.webserver.http.spi.Sink;

class Http2ServerResponse extends ServerResponseBase<Http2ServerResponse> {
    private static final System.Logger LOGGER = System.getLogger(Http2ServerResponse.class.getName());
    private final ConnectionContext ctx;
    private final ServerResponseHeaders headers;
    private final ServerResponseTrailers trailers;
    private final Http2ServerRequest request;
    private final Http2ServerStream stream;
    private final boolean validateResponseHeaders;

    private boolean isSent;
    private boolean streamingEntity;
    private boolean preparingResponse;
    private long bytesWritten;
    private BlockingOutputStream outputStream;
    private String streamResult = null;

    Http2ServerResponse(Http2ServerStream stream,
                        Http2ServerRequest request,
                        boolean validateResponseHeaders) {
        super(stream.connectionContext(), request);
        this.ctx = stream.connectionContext();
        this.request = request;
        this.stream = stream;
        this.validateResponseHeaders = validateResponseHeaders;
        this.headers = ServerResponseHeaders.create();
        this.trailers = ServerResponseTrailers.create();
    }

    @Override
    public Http2ServerResponse status(Status status) {
        if (outputStream != null) {
            throw new IllegalStateException("Cannot set response status after requesting output stream.");
        }
        return super.status(status);
    }

    @Override
    public Http2ServerResponse header(Header header) {
        if (streamingEntity) {
            throw new IllegalStateException("Cannot set response header after requesting output stream.");
        }
        if (isSent()) {
            throw new IllegalStateException("Cannot set response header after response was already sent.");
        }
        headers.set(header);
        return this;
    }

    @Override
    public <X extends Sink<?>> X sink(GenericType<X> sinkType) {
        return createSink(findSinkProvider(sinkType, request),
                          request,
                          ctx,
                          responsePreparation -> Optional.of(outputStream(responsePreparation)),
                          this::commit,
                          this::flushHeaders);
    }

    @Override
    public void send(byte[] entityBytes) {
        send(entityBytes, 0, entityBytes.length);
    }


    @Override
    public void send(byte[] entityBytes, int position, int length) {
        if (preparingResponse) {
            throw new IllegalStateException("Response preparation already in progress");
        }
        boolean headRequest = request.prologue().method() == Method.HEAD;
        if (headRequest && length > 0) {
            throw new IllegalStateException("Cannot send response entity for a HEAD request");
        }
        if (headRequest && hasStreamFilter()) {
            prepareFilteredHeadResponse();
        }
        try {
            if (hasStreamFilter()) {
                // in this case we must honor user's request to filter the stream
                // automatic encoders are skipped for an empty entity, but an explicit encoder still applies
                boolean allowAutomaticEncoding = length > 0;
                try (OutputStream os = outputStream(allowAutomaticEncoding)) {
                    if (!outputStream.noEntityResponse) {
                        os.write(entityBytes, position, length);
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                return;
            }

            if (isSent) {
                throw new IllegalStateException("Response already sent");
            }
            if (streamingEntity) {
                throw new IllegalStateException("When output stream is used, response is completed by closing the output stream"
                                                        + ", do not call send().");
            }

            headers.setIfAbsent(HeaderValues.create(HeaderNames.DATE, true,
                                                    false,
                                                    DateTime.rfc1123String()));

            boolean noEntityResponse = prepareResponse();

            int actualLength = length;
            int actualPosition = position;
            byte[] actualBytes = entityBytes;

            Status responseStatus = status();
            long configuredHeadLength;
            if (noEntityResponse) {
                normalizeNoEntityHeaders(headers, responseStatus);
                configuredHeadLength = headRequest ? headers.contentLength().orElse(-1) : -1;
                entityBytes(BufferData.EMPTY_BYTES);
            } else {
                configuredHeadLength = headRequest ? headers.contentLength().orElse(-1) : -1;
                // handle content encoding
                actualBytes = entityBytes(entityBytes, position, length);
                if (entityBytes != actualBytes) {       // encoding happened, new byte array
                    actualPosition = 0;
                    actualLength = actualBytes.length;
                }
                if (configuredHeadLength >= 0) {
                    headers.contentLength(configuredHeadLength);
                }
                if (!headRequest || !suppressImplicitContentLength(actualLength)) {
                    headers.setIfAbsent(HeaderValues.create(HeaderNames.CONTENT_LENGTH,
                                                            true,
                                                            false,
                                                            String.valueOf(actualLength)));
                }
            }
            if (noEntityResponse) {
                if (configuredHeadLength >= 0) {
                    headers.contentLength(configuredHeadLength);
                }
                normalizeNoEntityHeaders(headers, responseStatus);
            }
            isSent = true;

            Http2Headers http2Headers = Http2Headers.create(headers);
            http2Headers.status(status());
            headers.remove(Http2Headers.STATUS_NAME, it -> ctx.log(LOGGER,
                                                                   System.Logger.Level.WARNING,
                                                                   "Status must be configured on response, "
                                                                           + "do not set HTTP/2 pseudo headers"));

            // we only send trailers if they are present in the response headers, as this indicate there will be
            // trailers set later on
            // even when client sends "te: trailers", we do not send trailers unless we have them
            boolean sendTrailers = sendTrailers(headers);

            validateResponse(http2Headers);
            if (noEntityResponse) {
                bytesWritten += stream.writeHeaders(http2Headers, true);
                afterSend();
                return;
            }
            if (headRequest) {
                bytesWritten += stream.writeHeaders(http2Headers, !sendTrailers);
            } else {
                bytesWritten += stream.writeHeadersWithData(http2Headers, actualLength,
                                                            BufferData.createReadOnly(actualBytes, actualPosition, actualLength),
                                                            !sendTrailers);
            }

            if (sendTrailers) {
                Consumer<ServerResponseTrailers> beforeTrailers = beforeTrailers();
                if (beforeTrailers != null) {
                    beforeTrailers.accept(trailers);
                }
                bytesWritten += stream.writeTrailers(Http2Headers.create(trailers));
            }

            afterSend();
        } catch (Http2Exception e) {
            throw new CloseConnectionException("Failed writing entity", e);
        } catch (UncheckedIOException e) {
            throw new ServerConnectionException("Failed writing entity", e);
        }
    }

    @Override
    public boolean isSent() {
        return isSent;
    }

    @Override
    public OutputStream outputStream() {
        return outputStream(true);
    }

    private OutputStream outputStream(Runnable responsePreparation) {
        return outputStream(responsePreparation, true);
    }

    private OutputStream outputStream(boolean allowAutomaticEncoding) {
        return outputStream(() -> { }, allowAutomaticEncoding);
    }

    private OutputStream outputStream(Runnable responsePreparation, boolean allowAutomaticEncoding) {
        Objects.requireNonNull(responsePreparation);
        if (preparingResponse) {
            throw new IllegalStateException("Response preparation already in progress");
        }
        if (isSent) {
            throw new IllegalStateException("Response already sent");
        }
        if (streamingEntity) {
            throw new IllegalStateException("OutputStream already obtained");
        }

        if (request.headers().containsToken(HeaderValues.TE_TRAILERS)) {
            headers.add(STREAM_TRAILERS);
        }

        boolean noEntityResponse = prepareResponse(responsePreparation);
        streamingEntity = true;

        outputStream = new BlockingOutputStream(request, this, () -> this.isSent = true, () -> {
            this.isSent = true;
            afterSend();
        }, beforeTrailers(), noEntityResponse);
        if (noEntityResponse) {
            if (isNoEntityStatus(status())) {
                contentEncode(outputStream, false);
            }
            return new ApplicationOutputStream(outputStream, outputStream);
        }
        OutputStream encodedOutputStream = contentEncode(outputStream, allowAutomaticEncoding);
        OutputStream applicationOutputStream = applyStreamFilters(encodedOutputStream);
        return new ApplicationOutputStream(applicationOutputStream, outputStream);
    }

    private boolean prepareResponse() {
        return prepareResponse(() -> { });
    }

    private boolean prepareResponse(Runnable responsePreparation) {
        preparingResponse = true;
        try {
            beforeSend();
            responsePreparation.run();
        } finally {
            preparingResponse = false;
        }
        if (status().family() == Status.Family.INFORMATIONAL) {
            ctx.listenerContext().logError(LOGGER, System.Logger.Level.ERROR,
                       "Attempt to send a final informational response. "
                               + "Server responded with Internal Server Error.");
            status(Status.INTERNAL_SERVER_ERROR_500);
            headers.set(HeaderValues.CONTENT_LENGTH_ZERO);
            headers.remove(HeaderNames.TRANSFER_ENCODING);
            headers.remove(HeaderNames.TRAILER);
            return true;
        }
        return isNoEntityStatus(status());
    }

    @Override
    public long bytesWritten() {
        return streamingEntity && outputStream != null ? outputStream.bytesWritten : bytesWritten;
    }

    @Override
    public ServerResponseHeaders headers() {
        return headers;
    }

    @Override
    public ServerResponseTrailers trailers() {
        if (sendTrailers(headers)) {
            return trailers;
        }
        throw new IllegalStateException(
                "Trailers are supported only when response headers have trailer names definition 'Trailer: <trailer-name>'");
    }

    @Override
    public void streamResult(String result) {
        this.streamResult = result;
    }

    @Override
    public boolean hasEntity() {
        return isSent || streamingEntity;
    }

    @Override
    public boolean reset() {
        if (isSent || outputStream != null && outputStream.bytesWritten > 0) {
            return false;
        }
        headers.clear();
        streamingEntity = false;
        outputStream = null;
        resetContentEncoding();
        return true;
    }

    @Override
    public boolean resetStream() {
        if (isSent || outputStream != null && outputStream.bytesWritten > 0) {
            return false;
        }
        streamingEntity = false;
        outputStream = null;
        resetAutomaticContentEncoding();
        return true;
    }

    @Override
    public boolean resetEntity() {
        if (!super.resetEntity()) {
            return false;
        }
        streamResult = null;
        trailers.clear();
        return true;
    }

    @Override
    public void commit() {
        if (outputStream != null) {
            outputStream.commit();
        }
    }

    void flushHeaders() {
        if (outputStream != null) {
            outputStream.flushHeaders();
        }
    }

    private static boolean sendTrailers(ServerResponseHeaders headers) {
        return headers.contains(HeaderNames.TRAILER);
    }

    private void validateResponse(Http2Headers http2Headers) {
        http2Headers.validateResponse();
        if (validateResponseHeaders) {
            for (var header : http2Headers.httpHeaders()) {
                try {
                    header.validate();
                } catch (IllegalArgumentException e) {
                    throw new Http2Exception(Http2ErrorCode.PROTOCOL, e.getMessage(), e);
                }
            }
        }
    }

    private static boolean isNoEntityStatus(Status status) {
        int statusCode = status.code();
        return statusCode == Status.NO_CONTENT_204.code()
                || statusCode == Status.RESET_CONTENT_205.code()
                || statusCode == Status.NOT_MODIFIED_304.code();
    }

    private static void normalizeNoEntityHeaders(ServerResponseHeaders headers, Status status) {
        int statusCode = status.code();
        if (statusCode == Status.NO_CONTENT_204.code()) {
            headers.remove(HeaderNames.CONTENT_LENGTH);
        } else if (statusCode == Status.RESET_CONTENT_205.code()) {
            headers.set(HeaderValues.CONTENT_LENGTH_ZERO);
        }
        headers.remove(HeaderNames.TRANSFER_ENCODING);
        headers.remove(HeaderNames.TRAILER);
    }

    private static class BlockingOutputStream extends OutputStream {

        private final Http2ServerRequest request;
        private final ServerResponseHeaders headers;
        private final ServerResponseTrailers trailers;
        private final Status status;
        private final Runnable responseSentRunnable;
        private final Runnable responseCloseRunnable;
        private final Http2ServerResponse response;
        private final Http2ServerStream stream;
        private final boolean headRequest;
        private final boolean noEntityResponse;

        private BufferData firstBuffer;
        private boolean closed;
        private boolean firstByte = true;
        private boolean headResponseSent;
        private long bytesWritten;
        private long headRepresentationLength;
        private boolean discardWrites;
        private RuntimeException writeFailure;
        private final Consumer<ServerResponseTrailers> beforeTrailers;

        private BlockingOutputStream(Http2ServerRequest request,
                                     Http2ServerResponse response,
                                     Runnable responseSentRunnable,
                                     Runnable responseCloseRunnable,
                                     Consumer<ServerResponseTrailers> beforeTrailers,
                                     boolean noEntityResponse) {
            this.request = request;
            this.response = response;
            this.headers = response.headers;
            this.trailers = response.trailers;
            this.stream = response.stream;
            this.status = response.status();
            this.responseSentRunnable = responseSentRunnable;
            this.responseCloseRunnable = responseCloseRunnable;
            this.beforeTrailers = beforeTrailers;
            this.headRequest = request.prologue().method() == Method.HEAD;
            this.noEntityResponse = noEntityResponse;
        }

        @Override
        public void write(int b) throws IOException {
            if (discardWrites) {
                return;
            }
            try {
                write(BufferData.create(1).write(b));
            } catch (IOException e) {
                failedWrite(e);
                throw e;
            } catch (RuntimeException e) {
                failedWrite(e);
                throw e;
            }
        }

        @Override
        public void write(byte[] b) throws IOException {
            if (discardWrites) {
                return;
            }
            try {
                write(BufferData.create(b));
            } catch (IOException e) {
                failedWrite(e);
                throw e;
            } catch (RuntimeException e) {
                failedWrite(e);
                throw e;
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (discardWrites) {
                return;
            }
            try {
                write(BufferData.create(b, off, len));
            } catch (IOException e) {
                failedWrite(e);
                throw e;
            } catch (RuntimeException e) {
                failedWrite(e);
                throw e;
            }
        }

        @Override
        public void flush() throws IOException {
            if (discardWrites) {
                return;
            }
            if (headRequest) {
                return;
            }
            if (firstByte && firstBuffer != null) {
                try {
                    write(BufferData.empty());
                } catch (IOException e) {
                    failedWrite(e);
                    throw e;
                } catch (RuntimeException e) {
                    failedWrite(e);
                    throw e;
                }
            }
        }

        @Override
        public void close() {
            // does nothing, we expect commit(), so we can reset response when no bytes were written to response
        }

        void commit() {
            if (closed) {
                return;
            }
            if (discardWrites) {
                if (writeFailure != null) {
                    throw resetByClient(writeFailure);
                }
                return;
            }
            this.closed = true;
            try {
                sendRemaining();
            } catch (IllegalStateException e) {
                throw resetByClient(e);
            }
            responseCloseRunnable.run();
            try {
                super.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /**
         * A write refused because the client reset the stream is not a server error: nothing can be sent any more,
         * and nothing failed on the server. It is reported as {@link CloseConnectionException}, which routing passes
         * on without logging and the stream ends without answering the reset. Any other failure is returned as is.
         */
        private RuntimeException resetByClient(RuntimeException failure) {
            if (failure instanceof IllegalStateException && stream.remoteResetReceived()) {
                return new CloseConnectionException("Stream " + stream.streamId() + " was reset by the client", failure);
            }
            return failure;
        }

        private void sendRemaining() {
            if (noEntityResponse) {
                normalizeNoEntityHeaders(headers, status);
            }
            boolean sendTrailers = Http2ServerResponse.sendTrailers(headers);

            if (noEntityResponse) {
                if (!headResponseSent) {
                    sendNoEntityHeaders();
                }
            } else if (headRequest) {
                if (!headResponseSent) {
                    headers.setIfAbsent(HeaderValues.create(HeaderNames.CONTENT_LENGTH,
                                                            true,
                                                            false,
                                                            String.valueOf(headRepresentationLength)));
                    sendHeadHeaders(!sendTrailers);
                    if (sendTrailers) {
                        sendTrailers();
                    }
                } else if (sendTrailers) {
                    sendTrailers();
                }
            } else if (firstByte) {
                // if sendTrailers, will not send end-of-stream
                sendFirstChunkOnly(sendTrailers);
                if (sendTrailers) {
                    // send trailers and end-of-stream
                    sendTrailers();
                }
            } else if (sendTrailers) {
                // send trailers and end-of-stream
                sendTrailers();
            } else {
                // just send end-of-stream
                bytesWritten += stream.writeData(BufferData.empty(), true);
            }
        }

        void flushHeaders() {
            if (closed) {
                return;
            }
            if (discardWrites) {
                return;
            }
            if (!firstByte) {
                responseSentRunnable.run();
                return;
            }
            if (noEntityResponse) {
                normalizeNoEntityHeaders(headers, status);
                sendNoEntityHeaders();
                firstByte = false;
                responseSentRunnable.run();
                return;
            }
            if (headRequest) {
                sendHeadHeaders(!Http2ServerResponse.sendTrailers(headers));
                firstByte = false;
                responseSentRunnable.run();
                return;
            }
            if (firstBuffer != null) {
                try {
                    write(BufferData.empty());
                } catch (IOException e) {
                    UncheckedIOException failure = new UncheckedIOException(e);
                    failedWrite(failure);
                    throw failure;
                } catch (RuntimeException e) {
                    failedWrite(e);
                    throw e;
                }
                responseSentRunnable.run();
                return;
            }
            sendHeadersAndPrepare();
            firstByte = false;
            responseSentRunnable.run();
        }

        private void sendNoEntityHeaders() {
            headers.setIfAbsent(HeaderValues.create(HeaderNames.DATE, true, false, DateTime.rfc1123String()));

            Http2Headers http2Headers = Http2Headers.create(headers);
            http2Headers.status(status);
            response.validateResponse(http2Headers);
            bytesWritten += stream.writeHeaders(http2Headers, true);
            headResponseSent = true;
        }

        private void write(BufferData buffer) throws IOException {
            if (discardWrites) {
                return;
            }
            if (closed) {
                throw new IOException("Stream already closed");
            }
            if (headResponseSent) {
                // Encoder and filter finalization after an early HEAD flush must not produce content.
                return;
            }
            if (noEntityResponse) {
                if (buffer.available() > 0) {
                    throw new IllegalStateException("Attempting to write data on a response with status " + status);
                }
                return;
            }
            if (headRequest) {
                headRepresentationLength += buffer.available();
                return;
            }
            if (firstByte && firstBuffer == null) {
                // if somebody re-uses the byte buffer sent to us, we must copy it
                firstBuffer = buffer.copy();
                return;
            }

            if (firstByte) {
                sendHeadersAndPrepare();
                firstByte = false;
                bytesWritten += stream.writeData(BufferData.create(firstBuffer, buffer), false);
            } else {
                bytesWritten += stream.writeData(buffer, false);
            }
        }

        private void sendHeadHeaders(boolean endStream) {
            headers.setIfAbsent(HeaderValues.create(HeaderNames.DATE, true, false, DateTime.rfc1123String()));

            Http2Headers http2Headers = Http2Headers.create(headers);
            http2Headers.status(status);
            response.validateResponse(http2Headers);
            bytesWritten += stream.writeHeaders(http2Headers, endStream);
            headResponseSent = true;
        }

        private void sendFirstChunkOnly(boolean sendTrailers) {
            int contentLength;
            if (firstBuffer == null) {
                headers.set(HeaderValues.CONTENT_LENGTH_ZERO);
                contentLength = 0;
            } else {
                headers.set(HeaderValues.create(HeaderNames.CONTENT_LENGTH,
                                                true,
                                                false,
                                                String.valueOf(firstBuffer.available())));
                contentLength = firstBuffer.available();
            }
            headers.setIfAbsent(HeaderValues.create(HeaderNames.DATE, true, false, DateTime.rfc1123String()));

            Http2Headers http2Headers = Http2Headers.create(headers);
            http2Headers.status(status);
            response.validateResponse(http2Headers);

            // at this moment, we must send headers
            if (contentLength == 0) {
                bytesWritten += stream.writeHeaders(http2Headers, !sendTrailers);
            } else {
                bytesWritten += stream.writeHeadersWithData(http2Headers, contentLength, firstBuffer, !sendTrailers);
            }
        }

        private void sendHeadersAndPrepare() {
            headers.setIfAbsent(HeaderValues.create(HeaderNames.DATE, true, false, DateTime.rfc1123String()));

            Http2Headers http2Headers = Http2Headers.create(headers);
            http2Headers.status(status);
            response.validateResponse(http2Headers);

            bytesWritten += stream.writeHeaders(http2Headers, false);
        }

        private void sendTrailers() {
            if (headers.contains(HeaderNames.TRAILER)
                    && headers.get(HeaderNames.TRAILER).allValues().contains("stream-result")) {
                // only send if configured
                if (response.streamResult == null) {
                    // we must set the trailer, as we announced it
                    trailers.set(STREAM_RESULT_OK);
                } else {
                    trailers.set(STREAM_RESULT_NAME, response.streamResult);
                }
            }
            if (beforeTrailers != null) {
                beforeTrailers.accept(ServerResponseTrailers.wrap(trailers));
            }

            Http2Headers http2Headers = Http2Headers.create(trailers);
            bytesWritten += stream.writeTrailers(http2Headers);
        }

        private void checkWriteAllowed(int length) throws IOException {
            if (discardWrites) {
                if (writeFailure != null) {
                    throw writeFailure;
                }
                return;
            }
            if (length > 0 && headRequest) {
                throw new IllegalStateException("Cannot write response entity for a HEAD request");
            }
            if (length > 0 && noEntityResponse) {
                throw new IllegalStateException("Attempting to write data on a response with status " + status);
            }
        }

        private void failedWrite(IOException e) {
            if (!discardWrites) {
                discardWrites = true;
                writeFailure = new UncheckedIOException(e);
            }
        }

        private void failedWrite(RuntimeException e) {
            if (!discardWrites) {
                discardWrites = true;
                writeFailure = e;
            }
        }
    }

    private static class ApplicationOutputStream extends OutputStream {
        private final OutputStream delegate;
        private final BlockingOutputStream blockingOutputStream;

        private ApplicationOutputStream(OutputStream delegate, BlockingOutputStream blockingOutputStream) {
            this.delegate = delegate;
            this.blockingOutputStream = blockingOutputStream;
        }

        @Override
        public void write(int b) throws IOException {
            blockingOutputStream.checkWriteAllowed(1);
            try {
                delegate.write(b);
            } catch (IOException e) {
                blockingOutputStream.failedWrite(e);
                throw e;
            } catch (RuntimeException e) {
                blockingOutputStream.failedWrite(e);
                throw e;
            }
        }

        @Override
        public void write(byte[] b) throws IOException {
            blockingOutputStream.checkWriteAllowed(b.length);
            try {
                delegate.write(b);
            } catch (IOException e) {
                blockingOutputStream.failedWrite(e);
                throw e;
            } catch (RuntimeException e) {
                blockingOutputStream.failedWrite(e);
                throw e;
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            blockingOutputStream.checkWriteAllowed(len);
            try {
                delegate.write(b, off, len);
            } catch (IOException e) {
                blockingOutputStream.failedWrite(e);
                throw e;
            } catch (RuntimeException e) {
                blockingOutputStream.failedWrite(e);
                throw e;
            }
        }

        @Override
        public void flush() throws IOException {
            blockingOutputStream.checkWriteAllowed(0);
            try {
                delegate.flush();
            } catch (IOException e) {
                blockingOutputStream.failedWrite(e);
                throw e;
            } catch (RuntimeException e) {
                blockingOutputStream.failedWrite(e);
                throw e;
            }
        }

        @Override
        public void close() throws IOException {
            try {
                delegate.close();
            } catch (IOException e) {
                blockingOutputStream.failedWrite(e);
                throw e;
            } catch (RuntimeException e) {
                blockingOutputStream.failedWrite(e);
                throw e;
            }
        }
    }

}
