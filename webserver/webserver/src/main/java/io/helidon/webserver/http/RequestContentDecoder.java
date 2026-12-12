/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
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

package io.helidon.webserver.http;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Objects;
import java.util.function.UnaryOperator;

import io.helidon.common.Api;
import io.helidon.http.HttpException;
import io.helidon.http.Status;
import io.helidon.http.encoding.TrailingDataHandler;

/**
 * Decodes request content while distinguishing malformed content from transport failures.
 */
@Api.Internal
public final class RequestContentDecoder {
    private RequestContentDecoder() {
    }

    /**
     * Apply a request decoder. Decoder I/O failures become bad requests, while failures
     * originating in the transport retain their original classification. Closing the
     * decoded stream, or rejecting malformed content, releases the decoder without
     * consuming or closing the transport.
     *
     * @param stream transport stream
     * @param decoder request content decoder
     * @return decoded request stream
     */
    public static InputStream decode(InputStream stream, UnaryOperator<InputStream> decoder) {
        Objects.requireNonNull(stream);
        Objects.requireNonNull(decoder);
        var transport = new TransportInputStream(stream);
        try {
            InputStream decoded = decoder.apply(transport);
            return decoded == transport ? transport : new DecodedInputStream(decoded, transport);
        } catch (UncheckedIOException e) {
            throw transport.classify(e);
        }
    }

    private static final class TransportInputStream extends FilterInputStream implements TrailingDataHandler {
        private Exception failure;

        private TransportInputStream(InputStream stream) {
            super(stream);
        }

        @Override
        public int read() throws IOException {
            try {
                return in.read();
            } catch (IOException | RuntimeException e) {
                failure = e;
                throw e;
            }
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            try {
                return in.read(bytes, offset, length);
            } catch (IOException | RuntimeException e) {
                failure = e;
                throw e;
            }
        }

        @Override
        public long skip(long length) throws IOException {
            try {
                return in.skip(length);
            } catch (IOException | RuntimeException e) {
                failure = e;
                throw e;
            }
        }

        @Override
        public int available() throws IOException {
            try {
                return in.available();
            } catch (IOException | RuntimeException e) {
                failure = e;
                throw e;
            }
        }

        @Override
        public void close() {
            // The HTTP transport owns raw cleanup; closing it can request more body bytes.
        }

        @Override
        public void onTrailingData() throws IOException {
            if (in instanceof TrailingDataHandler handler) {
                handler.onTrailingData();
            }
        }

        private RuntimeException classify(Exception decodingFailure) {
            if (failure instanceof RuntimeException e) {
                return e;
            }
            if (failure instanceof IOException e) {
                return new UncheckedIOException(e);
            }
            return new HttpException("Invalid request content encoding", Status.BAD_REQUEST_400, decodingFailure, false);
        }
    }

    private static final class DecodedInputStream extends InputStream {
        private final InputStream delegate;
        private final TransportInputStream transport;
        private boolean closed;

        private DecodedInputStream(InputStream delegate, TransportInputStream transport) {
            this.delegate = delegate;
            this.transport = transport;
        }

        @Override
        public int read() throws IOException {
            ensureOpen();
            try {
                return delegate.read();
            } catch (IOException | UncheckedIOException e) {
                throw classify(e);
            }
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            ensureOpen();
            try {
                return delegate.read(bytes, offset, length);
            } catch (IOException | UncheckedIOException e) {
                throw classify(e);
            }
        }

        @Override
        public long skip(long length) throws IOException {
            ensureOpen();
            try {
                return delegate.skip(length);
            } catch (IOException | UncheckedIOException e) {
                throw classify(e);
            }
        }

        @Override
        public int available() throws IOException {
            ensureOpen();
            try {
                return delegate.available();
            } catch (IOException | UncheckedIOException e) {
                throw classify(e);
            }
        }

        @Override
        public void close() throws IOException {
            if (!closed) {
                closed = true;
                delegate.close();
            }
        }

        @Override
        public void mark(int readLimit) {
            delegate.mark(readLimit);
        }

        @Override
        public void reset() throws IOException {
            ensureOpen();
            delegate.reset();
        }

        @Override
        public boolean markSupported() {
            return delegate.markSupported();
        }

        private RuntimeException classify(Exception failure) throws IOException {
            if (transport.failure instanceof IOException e) {
                throw e;
            }
            RuntimeException classified = transport.classify(failure);
            if (transport.failure == null) {
                try {
                    close();
                } catch (IOException | RuntimeException e) {
                    classified.addSuppressed(e);
                }
            }
            return classified;
        }

        private void ensureOpen() throws IOException {
            if (closed) {
                throw new IOException("Stream closed");
            }
        }
    }
}
