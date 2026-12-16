/*
 * Copyright (c) 2024, 2026 Oracle and/or its affiliates.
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

package io.helidon.webserver.sse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

import io.helidon.common.GenericType;
import io.helidon.common.buffers.BufferData;
import io.helidon.common.media.type.MediaType;
import io.helidon.common.media.type.MediaTypes;
import io.helidon.http.DateTime;
import io.helidon.http.Header;
import io.helidon.http.HeaderNames;
import io.helidon.http.HttpMediaType;
import io.helidon.http.ServerRequestHeaders;
import io.helidon.http.ServerResponseHeaders;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentEncoder;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.media.EntityWriter;
import io.helidon.http.media.MediaContext;
import io.helidon.http.sse.SseEvent;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ServerConnectionException;
import io.helidon.webserver.http.ServerResponse;
import io.helidon.webserver.http.spi.SinkProviderContext;

import static io.helidon.http.HeaderValues.CONTENT_TYPE_EVENT_STREAM;
import static io.helidon.http.HeaderValues.create;
import static io.helidon.http.HeaderValues.createCached;

/**
 * Implementation of an SSE sink. Emits {@link SseEvent}s.
 */
class DataWriterSseSink implements SseSink {

    /**
     * Type of SSE event sinks.
     */
    public static final GenericType<DataWriterSseSink> TYPE = GenericType.create(DataWriterSseSink.class);

    private static final Header CACHE_NO_CACHE_ONLY = create(HeaderNames.CACHE_CONTROL, "no-cache");
    private static final Header VARY_ACCEPT_ENCODING =
            createCached(HeaderNames.VARY, HeaderNames.ACCEPT_ENCODING_NAME);
    private static final byte[] SSE_NL = "\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SSE_ID = "id:".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SSE_RETRY = "retry:".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SSE_DATA = "data:".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SSE_EVENT = "event:".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SSE_COMMENT = ":".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SSE_EMPTY_COMMENT = ":\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SSE_EMPTY_DATA = "data:\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] OK_200 = "HTTP/1.1 200 OK\r\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] DATE = "Date: ".getBytes(StandardCharsets.UTF_8);
    private static final WritableHeaders<?> EMPTY_HEADERS = WritableHeaders.create();

    private final ServerResponse response;
    private final MediaContext mediaContext;
    private final Runnable closeRunnable;
    private final ConnectionContext ctx;
    private final OutputStream outputStream;
    private final EventBufferedOutputStream bufferedOutputStream;
    private final boolean closeServerSocket;
    private final boolean closeOutputStreamBeforeCommit;
    private boolean emitFailed;
    private RuntimeException emitFailure;

    DataWriterSseSink(SinkProviderContext context) {
        this.response = context.serverResponse();
        this.ctx = context.connectionContext();
        this.mediaContext = ctx.listenerContext().mediaContext();
        this.closeRunnable = context.closeRunnable();

        prepareResponseHeaders(true);
        Optional<OutputStream> entityOutputStream = context.entityOutputStream(() -> prepareResponseHeaders(false));
        if (entityOutputStream.isPresent()) {
            OutputStream protocolOutputStream = entityOutputStream.orElseThrow();
            int writeBufferSize = ctx.listenerContext().config().writeBufferSize();
            EventBufferedOutputStream eventBufferedOutputStream = writeBufferSize > 0
                    ? new EventBufferedOutputStream(protocolOutputStream, writeBufferSize)
                    : null;
            this.outputStream = eventBufferedOutputStream == null ? protocolOutputStream : eventBufferedOutputStream;
            this.bufferedOutputStream = eventBufferedOutputStream;
            this.closeServerSocket = false;
            this.closeOutputStreamBeforeCommit = true;
            context.flushHeaders();
        } else {
            // check for content encoding
            ContentEncoder encoder = null;
            ServerRequestHeaders requestHeaders = context.serverRequest().headers();
            ContentEncodingContext encodingContext = ctx.listenerContext().contentEncodingContext();
            if (encodingContext.contentEncodingEnabled()) {
                response.headers().add(VARY_ACCEPT_ENCODING);
                if (requestHeaders.contains(HeaderNames.ACCEPT_ENCODING)) {
                    encoder = encodingContext.encoder(requestHeaders);
                    encoder.headers(response.headers());        // adds Content-Encoding
                }
            }

            // output stream to write headers
            OutputStream headersOutputStream = new DataWriterOutputStream(ctx.dataWriter());
            writeStatusAndHeaders(headersOutputStream);
            this.outputStream = (encoder != null) ? encoder.apply(headersOutputStream) : headersOutputStream;
            this.bufferedOutputStream = null;
            this.closeServerSocket = true;
            this.closeOutputStreamBeforeCommit = false;
        }
    }

    @Override
    public DataWriterSseSink emit(SseEvent sseEvent) {
        if (emitFailure != null) {
            throw emitFailure;
        }
        boolean completed = false;
        try {
            Optional<String> comment = sseEvent.comment();
            if (comment.isPresent()) {
                writeSseMultiLineField(SSE_COMMENT, SSE_EMPTY_COMMENT, comment.get().getBytes(StandardCharsets.UTF_8));
            }
            Optional<String> id = sseEvent.id();
            if (id.isPresent()) {
                writeSseSingleLineField(SSE_ID, id.get());
            }
            Optional<Duration> reconnect = sseEvent.reconnectMillis();
            if (reconnect.isPresent()) {
                writeSseSingleLineField(SSE_RETRY, Long.toString(reconnect.get().toMillis()));
            }
            Optional<String> name = sseEvent.name();
            if (name.isPresent()) {
                writeSseSingleLineField(SSE_EVENT, name.get());
            }
            Object data = sseEvent.data();
            if (data != SseEvent.NO_DATA) {
                MediaType mediaType = sseEvent.mediaType().orElse(MediaTypes.TEXT_PLAIN);
                writeSseMultiLineField(SSE_DATA, SSE_EMPTY_DATA, serializeData(data, mediaType));
            }
            outputStream.write(SSE_NL);

            // write event to the output
            outputStream.flush();

            completed = true;
            return this;
        } catch (IOException e) {
            UncheckedIOException failure = new UncheckedIOException(e);
            emitFailure = failure;
            throw failure;
        } catch (RuntimeException e) {
            emitFailure = e;
            throw e;
        } finally {
            if (!completed) {
                emitFailed = true;
            }
        }
    }

    @Override
    public void close() {
        try {
            if (closeOutputStreamBeforeCommit) {
                // Protocol responses commit after stream wrappers finish so final bytes are sent before FIN/trailers.
                if (emitFailed) {
                    if (bufferedOutputStream != null) {
                        bufferedOutputStream.discardBuffer();
                    }
                    outputStream.close();
                } else {
                    outputStream.close();
                    closeRunnable.run();
                }
                return;
            }

            closeRunnable.run();
            outputStream.close();
            if (closeServerSocket) {
                ctx.serverSocket().close();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    void writeStatusAndHeaders(OutputStream headersOutputStream) {
        try {
            ServerResponseHeaders headers = prepareResponseHeaders(false);

            // start writing status line
            headersOutputStream.write(OK_200);

            BufferData buffer = BufferData.growing(512);
            // serialize a date header if not included
            if (!headers.contains(HeaderNames.DATE)) {
                buffer.write(DATE);
                DateTime.writeHttp1Bytes(buffer);
            }

            // set up and write headers
            for (Header header : headers) {
                header.writeHttp1Header(buffer);
            }
            buffer.writeTo(headersOutputStream);

            // complete heading
            headersOutputStream.write('\r');        // "\r\n" - empty line after headers
            headersOutputStream.write('\n');

            // write response heading to the output
            headersOutputStream.flush();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private ServerResponseHeaders prepareResponseHeaders(boolean addDateHeader) {
        ServerResponseHeaders headers = response.headers();

        // verify response has no status or content type
        HttpMediaType ct = headers.contentType().orElse(null);
        if (response.status().code() != Status.OK_200.code()
                || ct != null && !CONTENT_TYPE_EVENT_STREAM.values().equals(ct.mediaType().text())) {
            throw new IllegalStateException("ServerResponse instance cannot be used to create SseSink");
        }

        if (ct == null) {
            headers.add(CONTENT_TYPE_EVENT_STREAM);
        }
        headers.remove(HeaderNames.CONTENT_LENGTH);
        headers.set(CACHE_NO_CACHE_ONLY);
        if (addDateHeader && !headers.contains(HeaderNames.DATE)) {
            headers.set(create(HeaderNames.DATE, true, false, DateTime.rfc1123String()));
        }
        return headers;
    }

    private byte[] serializeData(Object object, MediaType mediaType) {
        if (object instanceof byte[] bytes) {
            return bytes;
        } else if (mediaContext != null) {
            try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                if (object instanceof String str && mediaType.equals(MediaTypes.TEXT_PLAIN)) {
                    EntityWriter<String> writer = mediaContext.writer(GenericType.STRING, EMPTY_HEADERS, EMPTY_HEADERS);
                    writer.write(GenericType.STRING, str, baos, EMPTY_HEADERS, EMPTY_HEADERS);
                } else {
                    GenericType<Object> type = GenericType.create(object);
                    WritableHeaders<?> resHeaders = WritableHeaders.create();
                    resHeaders.set(HeaderNames.CONTENT_TYPE, mediaType.text());
                    EntityWriter<Object> writer = mediaContext.writer(type, EMPTY_HEADERS, resHeaders);
                    writer.write(type, object, baos, EMPTY_HEADERS, resHeaders);
                }
                return baos.toByteArray();
            } catch (IOException e) {
                throw new ServerConnectionException("Failed to write SSE event", e);

            }
        }
        throw new IllegalStateException("Unable to serialize SSE event without a media context");
    }

    private void writeSseSingleLineField(byte[] field, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        outputStream.write(field);
        int start = 0;
        for (int i = 0; i < bytes.length; i++) {
            byte b = bytes[i];
            if (b == '\r' || b == '\n') {
                outputStream.write(bytes, start, i - start);
                outputStream.write(' ');
                if (b == '\r' && i + 1 < bytes.length && bytes[i + 1] == '\n') {
                    i++;
                }
                start = i + 1;
            }
        }
        outputStream.write(bytes, start, bytes.length - start);
        outputStream.write(SSE_NL);
    }

    private void writeSseMultiLineField(byte[] field, byte[] emptyLine, byte[] value) throws IOException {
        int start = 0;
        for (int i = 0; i < value.length; i++) {
            byte b = value[i];
            if (b == '\r' || b == '\n') {
                writeFieldLine(field, emptyLine, value, start, i - start);
                if (b == '\r' && i + 1 < value.length && value[i + 1] == '\n') {
                    i++;
                }
                start = i + 1;
            }
        }
        writeFieldLine(field, emptyLine, value, start, value.length - start);
    }

    private void writeFieldLine(byte[] field, byte[] emptyLine, byte[] value, int start, int length) throws IOException {
        if (length == 0) {
            outputStream.write(emptyLine);
            return;
        }
        outputStream.write(field);
        outputStream.write(value, start, length);
        outputStream.write(SSE_NL);
    }

    private static final class EventBufferedOutputStream extends OutputStream {
        private final OutputStream delegate;
        private final byte[] buffer;

        private int count;
        private boolean discardOnClose;
        private boolean closed;

        private EventBufferedOutputStream(OutputStream delegate, int size) {
            this.delegate = Objects.requireNonNull(delegate);
            this.buffer = new byte[size];
        }

        @Override
        public void write(int b) throws IOException {
            ensureOpen();
            if (count >= buffer.length) {
                flushBuffer();
            }
            buffer[count++] = (byte) b;
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            ensureOpen();
            if (length == 0) {
                return;
            }
            if (length >= buffer.length) {
                flushBuffer();
                delegate.write(bytes, offset, length);
                return;
            }
            if (length > buffer.length - count) {
                flushBuffer();
            }
            System.arraycopy(bytes, offset, buffer, count, length);
            count += length;
        }

        @Override
        public void flush() throws IOException {
            ensureOpen();
            flushBuffer();
            delegate.flush();
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            try {
                if (!discardOnClose) {
                    flushBuffer();
                    delegate.flush();
                }
            } finally {
                closed = true;
                delegate.close();
            }
        }

        private void discardBuffer() {
            count = 0;
            discardOnClose = true;
        }

        private void flushBuffer() throws IOException {
            if (count > 0) {
                delegate.write(buffer, 0, count);
                count = 0;
            }
        }

        private void ensureOpen() throws IOException {
            if (closed) {
                throw new IOException("Stream already closed");
            }
        }
    }
}
