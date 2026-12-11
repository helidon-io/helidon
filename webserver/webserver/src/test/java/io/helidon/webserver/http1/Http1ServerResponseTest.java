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

package io.helidon.webserver.http1;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

import javax.net.ssl.SSLException;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.SocketWriterException;
import io.helidon.http.DirectHandler;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.Headers;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Method;
import io.helidon.http.RequestException;
import io.helidon.http.ServerRequestHeaders;
import io.helidon.http.ServerResponseHeaders;
import io.helidon.http.ServerResponseTrailers;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentEncoder;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.encoding.gzip.GzipEncoding;
import io.helidon.http.media.MediaContext;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ListenerConfig;
import io.helidon.webserver.ListenerContext;
import io.helidon.webserver.ServerConnectionException;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.DirectHandlers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.startsWith;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class Http1ServerResponseTest {
    private static final List<Status> NO_ENTITY_STATUSES = List.of(Status.NO_CONTENT_204,
                                                                  Status.RESET_CONTENT_205,
                                                                  Status.NOT_MODIFIED_304);

    @ParameterizedTest
    @MethodSource("directResponseBodies")
    void directWritesSendExactArraySlice(boolean useNio, int writeQueueLength, int length) {
        DataWriter writer = mock(DataWriter.class);
        var wire = new ByteArrayOutputStream();
        var staging = ByteBuffer.allocate(8192);
        doAnswer(invocation -> {
            BufferData buffer = invocation.getArgument(0);
            if (useNio) {
                while (!buffer.consumed()) {
                    staging.clear();
                    int written = buffer.writeTo(staging, buffer.available());
                    assertThat("Response buffer must make progress", written, greaterThan(0));
                    wire.write(staging.array(), 0, written);
                }
            } else {
                buffer.writeTo(wire);
            }
            return null;
        }).when(writer).write(any(BufferData.class));
        var config = WebServer.builder().useNio(useNio).writeQueueLength(writeQueueLength).buildPrototype();
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create(), config);
        String expected = "abcdefghij".repeat((length + 9) / 10).substring(0, length);
        byte[] reusable = ("ignored-prefix" + expected + "ignored-suffix").getBytes(StandardCharsets.US_ASCII);

        response.send(reusable, "ignored-prefix".length(), length);
        Arrays.fill(reusable, (byte) 'x');

        String text = wire.toString(StandardCharsets.ISO_8859_1);
        assertAll(
                () -> assertThat(text, startsWith("HTTP/1.1 200 OK\r\n")),
                () -> assertThat(text, containsString("\r\nContent-Length: " + length + "\r\n")),
                () -> assertThat(responseEntity(text, true), is(expected)),
                () -> assertThat(response.bytesWritten(), is((long) wire.size()))
        );
        verify(writer).write(any(BufferData.class));
    }

    @ParameterizedTest
    @CsvSource({"true,2,false", "true,8,true", "false,2,false", "false,8,true"})
    void queuedSendsOwnReusableCallerArray(boolean useNio, int writeQueueLength, boolean smartAsyncWrites) {
        DataWriter writer = mock(DataWriter.class);
        var config = WebServer.builder()
                .useNio(useNio)
                .writeQueueLength(writeQueueLength)
                .smartAsyncWrites(smartAsyncWrites)
                .buildPrototype();
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create(), config);
        String expected = "abcdefghij".repeat(27000);
        byte[] reusable = ("ignored-prefix" + expected + "ignored-suffix").getBytes(StandardCharsets.US_ASCII);

        response.send(reusable, "ignored-prefix".length(), expected.length());
        Arrays.fill(reusable, (byte) 'x');

        var queued = ArgumentCaptor.forClass(BufferData.class);
        verify(writer).write(queued.capture());
        assertThat(responseEntity(responseText(queued), true), is(expected));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void directResponseSliceStaysBoundedForSendListener(boolean rewind) {
        DataWriter writer = mock(DataWriter.class);
        var debugData = new StringBuilder();
        Http1ConnectionListener listener = new Http1ConnectionListener() {
            @Override
            public void data(ConnectionContext ctx, BufferData data) {
                debugData.append(data.debugDataHex(true));
                if (rewind) {
                    data.readString(data.available(), StandardCharsets.ISO_8859_1);
                    data.rewind();
                }
            }
        };
        var config = WebServer.builder().useNio(true).writeQueueLength(0).buildPrototype();
        Http1ServerResponse response = createResponse(writer,
                                                      Method.GET,
                                                      ContentEncodingContext.create(),
                                                      config,
                                                      ServerRequestHeaders.create(WritableHeaders.create()),
                                                      listener);
        String prefix = "P".repeat(32);
        String expected = "B".repeat(10240);
        String suffix = "Z".repeat(32);
        byte[] bytes = (prefix + expected + suffix).getBytes(StandardCharsets.US_ASCII);

        response.send(bytes, prefix.length(), expected.length());

        var sent = ArgumentCaptor.forClass(BufferData.class);
        verify(writer).write(sent.capture());
        String text = responseText(sent);
        assertAll(
                () -> assertThat(debugData.toString(), containsString("BBBBBBBB")),
                () -> assertThat(debugData.toString(), not(containsString("PPPPPPPP"))),
                () -> assertThat(debugData.toString(), not(containsString("ZZZZZZZZ"))),
                () -> assertThat(text, containsString("\r\nContent-Length: " + expected.length() + "\r\n")),
                () -> assertThat(responseEntity(text, true), is(expected)),
                () -> assertThat(response.bytesWritten(), is((long) text.length()))
        );
    }

    @ParameterizedTest
    @CsvSource({"1024,0,1025", "65536,0,65537", "1024,-1,1024", "1024,1,1024", "1024,2147483647,1024"})
    void invalidDirectResponseSlicesFailBeforeSending(int arrayLength, int position, int length) {
        DataWriter writer = mock(DataWriter.class);
        var config = WebServer.builder().useNio(true).writeQueueLength(0).buildPrototype();
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create(), config);
        byte[] bytes = new byte[arrayLength];

        assertThrows(IndexOutOfBoundsException.class, () -> response.send(bytes, position, length));

        assertThat(response.isSent(), is(false));
        verifyNoInteractions(writer);
    }

    @ParameterizedTest
    @MethodSource("failedFirstWritePaths")
    void failedFirstWriteDoesNotCountBytesOrAllowReplacement(FirstWrite path, boolean writerError) {
        DataWriter writer = mock(DataWriter.class);
        Throwable failure = writerError
                ? new AssertionError("Synthetic writer error after partial progress")
                : new UncheckedIOException(new IOException("Synthetic write failure after partial progress"));
        var handoffs = new AtomicInteger();
        doAnswer(invocation -> {
            handoffs.incrementAndGet();
            invocation.<BufferData>getArgument(0).skip(1);
            throw failure;
        }).when(writer).write(any(BufferData.class));
        doAnswer(invocation -> {
            handoffs.incrementAndGet();
            invocation.<BufferData>getArgument(0).skip(1);
            throw failure;
        }).when(writer).writeNow(any(BufferData.class));
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create());

        ServerConnectionException thrown = assertThrows(ServerConnectionException.class, () -> path.send(response));
        Status originalStatus = path == FirstWrite.UPGRADE ? Status.SWITCHING_PROTOCOLS_101 : Status.OK_200;
        assertAll(
                () -> assertThat(thrown.getCause(), sameInstance(failure)),
                () -> assertThat(response.bytesWritten(), is(0L)),
                () -> assertThat(response.reset(), is(false)),
                () -> assertThat(response.resetStream(), is(false)),
                () -> assertThat(response.resetEntity(), is(false)),
                () -> assertThrows(IllegalStateException.class, () -> response.status(Status.INTERNAL_SERVER_ERROR_500)),
                () -> assertThat(response.status(), is(originalStatus)),
                () -> assertThat(handoffs.get(), is(1)));
    }

    @ParameterizedTest
    @EnumSource(value = FirstWrite.class, names = {"BUFFERED", "HEADERS", "CLOSE"})
    void runtimeFailureAfterWriterAdmissionRejectsFurtherWrites(FirstWrite path) {
        DataWriter writer = mock(DataWriter.class);
        var failure = new IllegalStateException("Synthetic interrupted writer flush after admission");
        doAnswer(invocation -> {
            invocation.<BufferData>getArgument(0).skip(1);
            throw failure;
        }).when(writer).write(any(BufferData.class));
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create());

        ServerConnectionException thrown = assertThrows(ServerConnectionException.class, () -> path.send(response));
        assertAll(
                () -> assertThat(thrown.getCause(), sameInstance(failure)),
                () -> assertThat(response.bytesWritten(), is(0L)),
                () -> assertThat(response.reset(), is(false)),
                () -> assertThat(response.resetStream(), is(false)),
                () -> assertThat(response.resetEntity(), is(false)));
        assertThat(assertThrows(ServerConnectionException.class, response::flushHeaders), sameInstance(thrown));
        assertThat(assertThrows(ServerConnectionException.class, response::commit), sameInstance(thrown));
        verify(writer).write(any(BufferData.class));
    }

    @ParameterizedTest
    @EnumSource(value = FirstWrite.class, names = {"HEADERS", "CLOSE"})
    void terminalFailureDuringStreamCompletionPreventsReplacement(FirstWrite path) {
        DataWriter writer = mock(DataWriter.class);
        var failure = new CloseConnectionException("Synthetic terminal failure during response publication");
        var listener = mock(Http1ConnectionListener.class);
        doThrow(failure).when(listener).status(any(), any());
        Http1ServerResponse response = createResponse(writer,
                                                      Method.GET,
                                                      ContentEncodingContext.create(),
                                                      WebServer.builder().buildPrototype(),
                                                      ServerRequestHeaders.create(WritableHeaders.create()),
                                                      listener);

        assertThat(assertThrows(CloseConnectionException.class, () -> path.send(response)), sameInstance(failure));
        assertAll(
                () -> assertThat(response.bytesWritten(), is(0L)),
                () -> assertThat(response.resetStream(), is(false)),
                () -> assertThat(response.reset(), is(false)),
                () -> assertThat(response.resetEntity(), is(false)),
                () -> assertThat(assertThrows(CloseConnectionException.class, response::flushHeaders), sameInstance(failure)),
                () -> assertThat(assertThrows(CloseConnectionException.class, response::commit), sameInstance(failure)),
                () -> verifyNoInteractions(writer));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedStreamingWritePreservesPreviouslyAcceptedBytes(boolean chunked) throws IOException {
        DataWriter writer = mock(DataWriter.class);
        var accepted = new ByteArrayOutputStream();
        var fail = new AtomicBoolean();
        doAnswer(invocation -> {
            BufferData buffer = invocation.getArgument(0);
            if (fail.get()) {
                buffer.skip(1);
                throw new UncheckedIOException(new IOException("Synthetic later write failure"));
            }
            buffer.writeTo(accepted);
            return null;
        }).when(writer).write(any(BufferData.class));
        var config = WebServer.builder().writeBufferSize(0).buildPrototype();
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create(), config);
        if (!chunked) {
            response.contentLength(2);
        }
        OutputStream output = response.outputStream();
        response.flushHeaders();
        output.write('a');
        assertThat(response.bytesWritten(), is((long) accepted.size()));
        assertThat(accepted.size(), greaterThan(1));

        fail.set(true);
        assertThrows(ServerConnectionException.class, () -> output.write('b'));
        assertThat(response.bytesWritten(), is((long) accepted.size()));
    }

    @Test
    void switchingProtocolsCountsAcceptedBytesWithConsumingWriter() {
        DataWriter writer = mock(DataWriter.class);
        var accepted = new ByteArrayOutputStream();
        doAnswer(invocation -> {
            invocation.<BufferData>getArgument(0).writeTo(accepted);
            return null;
        }).when(writer).writeNow(any(BufferData.class));
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create());

        response.sendSwitchingProtocols(WritableHeaders.create());

        assertAll(
                () -> assertThat(accepted.toString(StandardCharsets.ISO_8859_1), startsWith("HTTP/1.1 101 ")),
                () -> assertThat(response.bytesWritten(), is((long) accepted.size())));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void queuedStreamingWritesOwnReusableCallerBuffer(boolean fixedLength) throws IOException {
        DataWriter writer = mock(DataWriter.class);
        var config = WebServer.builder().writeBufferSize(0).buildPrototype();
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create(), config);
        String expected = "abcdefghij".repeat(7000);
        int offset = "ignored-prefix".length();
        if (fixedLength) {
            response.contentLength(2 * expected.length());
        }
        OutputStream output = response.outputStream();
        byte[] reusable = ("ignored-prefix" + expected + "ignored-suffix").getBytes(StandardCharsets.US_ASCII);
        output.write(reusable, offset, expected.length());
        Arrays.fill(reusable, (byte) 'g');
        output.write(reusable, offset, expected.length());
        Arrays.fill(reusable, (byte) 'x');
        response.commit();

        // The mock retains queued buffers without consuming them until after the application reuses its array.
        var queued = ArgumentCaptor.forClass(BufferData.class);
        verify(writer, atLeastOnce()).write(queued.capture());
        assertThat(responseEntity(responseText(queued), fixedLength), is(expected + "g".repeat(expected.length())));
    }

    @ParameterizedTest
    @CsvSource({"false,65535", "false,65536", "false,65537", "false,131073",
                "true,65535", "true,65536", "true,65537", "true,131073"})
    void largeStreamingWritesQueueBoundedOwnedBuffers(boolean fixedLength, int entityLength) throws IOException {
        DataWriter writer = mock(DataWriter.class);
        var config = WebServer.builder().writeBufferSize(0).buildPrototype();
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create(), config);
        String expected = "abcdefghij".repeat((entityLength + 9) / 10).substring(0, entityLength);
        if (fixedLength) {
            response.contentLength(expected.length());
        }
        byte[] reusable = ("ignored-prefix" + expected + "ignored-suffix").getBytes(StandardCharsets.US_ASCII);
        response.outputStream().write(reusable, "ignored-prefix".length(), expected.length());
        Arrays.fill(reusable, (byte) 'x');
        response.commit();

        var queued = ArgumentCaptor.forClass(BufferData.class);
        verify(writer, atLeastOnce()).write(queued.capture());
        for (BufferData buffer : queued.getAllValues()) {
            assertThat("Each queued body slice must stay bounded, allowing for response headers or chunk framing",
                       buffer.available(), lessThanOrEqualTo(65536 + 256));
        }
        assertThat(responseEntity(responseText(queued), fixedLength), is(expected));
    }

    @ParameterizedTest
    @ValueSource(ints = {8192, 65536})
    void oversizedFixedLengthWriteIsRejectedBeforeAnySliceIsQueued(int contentLength) throws IOException {
        DataWriter writer = mock(DataWriter.class);
        var config = WebServer.builder().writeBufferSize(0).buildPrototype();
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create(), config);
        response.contentLength(contentLength);
        OutputStream output = response.outputStream();

        IOException exception = assertThrows(IOException.class, () -> output.write(new byte[contentLength + 1]));
        assertThat(exception.getMessage(), containsString("additional 1 bytes"));
        verifyNoInteractions(writer);
    }

    @Test
    void initialChunkedWriteLargerThanEightKiBEmitsBodyBeforeAnotherWriteOrFlush() throws IOException {
        DataWriter writer = mock(DataWriter.class);
        var wire = new StringBuilder();
        doAnswer(invocation -> {
            BufferData buffer = invocation.getArgument(0);
            wire.append(new String(buffer.readBytes(), StandardCharsets.ISO_8859_1));
            return null;
        }).when(writer).write(any(BufferData.class));
        var config = WebServer.builder().writeBufferSize(0).buildPrototype();
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create(), config);
        String expected = "a".repeat(8193);

        response.outputStream().write(expected.getBytes(StandardCharsets.US_ASCII));

        assertThat("First write did not send chunked response headers", wire.toString(),
                   containsString("Transfer-Encoding: chunked\r\n"));
        assertThat("First write buffered entity bytes until another write, flush, or commit",
                   incompleteChunkedResponseEntity(wire.toString()), is(expected));

        response.commit();
        assertThat(responseEntity(wire.toString(), false), is(expected));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 8192})
    void smallInitialWriteRemainsBufferedAndOwnsCallerArray(int entityLength) throws IOException {
        DataWriter writer = mock(DataWriter.class);
        var config = WebServer.builder().writeBufferSize(0).buildPrototype();
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create(), config);
        String expected = "a".repeat(entityLength);
        byte[] reusable = expected.getBytes(StandardCharsets.US_ASCII);

        response.outputStream().write(reusable);
        verifyNoInteractions(writer);
        Arrays.fill(reusable, (byte) 'x');
        response.commit();

        var queued = ArgumentCaptor.forClass(BufferData.class);
        verify(writer, atLeastOnce()).write(queued.capture());
        String wire = responseText(queued);
        assertThat(wire, containsString("Transfer-Encoding: chunked\r\n"));
        assertThat(responseEntity(wire, false), is(expected));
    }

    @Test
    void resetEntityBeforeAccessingTrailers() {
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create());

        assertThat(response.resetEntity(), is(true));
        response.send("hello".getBytes(StandardCharsets.UTF_8));

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer).write(responseBuffer.capture());
        String responseText = new String(responseBuffer.getValue().readBytes(), StandardCharsets.ISO_8859_1);
        assertThat(responseText, endsWith("\r\n\r\nhello"));
    }

    @Test
    void trailersRetainIdentityButRequireNegotiationAfterReset() {
        Http1ServerResponse response = createResponse(new IllegalStateException("not used"));
        var trailerName = HeaderNames.create("x-test-trailer");

        assertThrows(IllegalStateException.class, response::trailers);
        response.header(HeaderNames.TRAILER, trailerName.defaultCase());
        ServerResponseTrailers trailers = response.trailers();
        trailers.set(trailerName, "stale");
        assertThat(response.trailers(), sameInstance(trailers));

        assertThat(response.resetEntity(), is(true));
        assertThrows(IllegalStateException.class, response::trailers);
        response.header(HeaderNames.TRAILER, trailerName.defaultCase());
        assertAll(
                () -> assertThat(response.trailers(), sameInstance(trailers)),
                () -> assertThat(trailers.contains(trailerName), is(false))
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void trailersAddedAfterOpeningStreamAreSent(boolean requestNegotiatesTrailers) throws IOException {
        DataWriter writer = mock(DataWriter.class);
        StringBuilder responseText = new StringBuilder();
        doAnswer(invocation -> {
            BufferData data = invocation.getArgument(0);
            responseText.append(new String(data.readBytes(), StandardCharsets.ISO_8859_1));
            return null;
        }).when(writer).write(any(BufferData.class));
        var requestHeaders = WritableHeaders.create();
        if (requestNegotiatesTrailers) {
            requestHeaders.set(HeaderValues.TE_TRAILERS);
        }
        Http1ServerResponse response = createResponse(writer,
                                                      Method.GET,
                                                      ContentEncodingContext.create(),
                                                      WebServer.builder().buildPrototype(),
                                                      ServerRequestHeaders.create(requestHeaders));
        var trailerName = HeaderNames.create("x-test-trailer");
        var callbackTrailerName = HeaderNames.create("x-callback-trailer");
        if (!requestNegotiatesTrailers) {
            response.header(HeaderNames.TRAILER, trailerName.defaultCase() + ", " + callbackTrailerName.defaultCase());
        }
        response.header(HeaderValues.TRANSFER_ENCODING_CHUNKED);
        response.beforeTrailers(trailers -> {
            assertThat(trailers.get(trailerName).get(), is("late"));
            response.trailers().set(callbackTrailerName, "callback");
        });

        try (OutputStream stream = response.outputStream()) {
            response.trailers().set(trailerName, "late");
            stream.write("hello".getBytes(StandardCharsets.UTF_8));
        }
        response.commit();

        assertAll(
                () -> assertThat(responseText.toString(), containsString("\r\n5\r\nhello\r\n0\r\n")),
                () -> assertThat(responseText.toString(), containsString("x-test-trailer: late\r\n")),
                () -> assertThat(responseText.toString(), containsString("x-callback-trailer: callback\r\n")),
                () -> assertThat(responseText.toString(), endsWith("\r\n\r\n")),
                () -> assertThat(response.bytesWritten(), is((long) responseText.indexOf("\r\n0\r\n") + 2))
        );
    }

    @Test
    void resetEntityPreservesPublicBeforeSendListeners() {
        Http1ServerResponse response = createResponse(new IllegalStateException("not used"));
        List<String> invokedListeners = new ArrayList<>();

        response.beforeSend(() -> invokedListeners.add("public-1"));
        response.beforeSend(() -> invokedListeners.add("public-2"));
        response.entityBeforeSend(() -> invokedListeners.add("entity"));

        response.outputStream();
        assertThat(invokedListeners, is(List.of("public-1", "public-2", "entity")));

        assertThat(response.resetEntity(), is(true));
        invokedListeners.clear();
        response.outputStream();

        assertThat(invokedListeners, is(List.of("public-1", "public-2")));
    }

    @Test
    void resetEntityPreservesPublicStreamFilters() {
        Http1ServerResponse response = createResponse(new IllegalStateException("not used"));
        List<String> appliedFilters = new ArrayList<>();

        response.streamFilter(outputStream -> {
            appliedFilters.add("public");
            return outputStream;
        });
        response.entityStreamFilter(outputStream -> {
            appliedFilters.add("entity");
            return outputStream;
        });

        response.outputStream();
        assertThat(appliedFilters, is(List.of("public", "entity")));

        assertThat(response.resetEntity(), is(true));
        appliedFilters.clear();
        response.outputStream();

        assertThat(appliedFilters, is(List.of("public")));
    }

    @Test
    void resetEntityClearsEntityMetadata() {
        Http1ServerResponse response = createResponse(new IllegalStateException("not used"));
        var staleTrailer = HeaderNames.create("x-stale-trailer");
        var contentDigest = HeaderNames.create("Content-Digest");
        var contentMd5 = HeaderNames.create("Content-MD5");
        var digest = HeaderNames.create("Digest");
        var reprDigest = HeaderNames.create("Repr-Digest");

        response.status(Status.PARTIAL_CONTENT_206);
        response.header(HeaderNames.CONTENT_LENGTH, "1");
        response.header(HeaderNames.TRANSFER_ENCODING, "chunked");
        response.header(HeaderNames.TRAILER, staleTrailer.defaultCase());
        response.header(HeaderNames.CONTENT_RANGE, "bytes 0-0/1");
        response.header(HeaderNames.CONTENT_TYPE, "text/plain");
        response.header(HeaderNames.CONTENT_ENCODING, "br");
        response.header(HeaderNames.CONTENT_LANGUAGE, "en");
        response.header(HeaderNames.CONTENT_LOCATION, "/stale");
        response.header(HeaderNames.CONTENT_DISPOSITION, "attachment");
        response.header(contentDigest, "sha-256=:YWJjZA==:");
        response.header(contentMd5, "YWJjZA==");
        response.header(digest, "SHA-256=YWJjZA==");
        response.header(reprDigest, "sha-256=:YWJjZA==:");
        response.header(HeaderNames.ETAG, "\"stale\"");
        response.header(HeaderNames.LAST_MODIFIED, "stale");
        response.header(HeaderNames.ACCEPT_RANGES, "bytes");
        response.header(HeaderNames.CACHE_CONTROL, "no-store");
        response.header(HeaderNames.VARY, "Origin");
        ServerResponseTrailers trailers = response.trailers();
        trailers.set(staleTrailer, "stale");

        assertThat(response.resetEntity(), is(true));

        assertAll(
                () -> assertThat(response.status(), is(Status.PARTIAL_CONTENT_206)),
                () -> assertThat(HeaderNames.CONTENT_LENGTH.defaultCase(),
                                 response.headers().contains(HeaderNames.CONTENT_LENGTH), is(false)),
                () -> assertThat(HeaderNames.TRANSFER_ENCODING.defaultCase(),
                                 response.headers().contains(HeaderNames.TRANSFER_ENCODING), is(false)),
                () -> assertThat(HeaderNames.TRAILER.defaultCase(),
                                 response.headers().contains(HeaderNames.TRAILER), is(false)),
                () -> assertThat(HeaderNames.CONTENT_RANGE.defaultCase(),
                                 response.headers().contains(HeaderNames.CONTENT_RANGE), is(false)),
                () -> assertThat(HeaderNames.CONTENT_TYPE.defaultCase(),
                                 response.headers().contains(HeaderNames.CONTENT_TYPE), is(false)),
                () -> assertThat(HeaderNames.CONTENT_ENCODING.defaultCase(),
                                 response.headers().contains(HeaderNames.CONTENT_ENCODING), is(false)),
                () -> assertThat(HeaderNames.CONTENT_LANGUAGE.defaultCase(),
                                 response.headers().contains(HeaderNames.CONTENT_LANGUAGE), is(false)),
                () -> assertThat(HeaderNames.CONTENT_LOCATION.defaultCase(),
                                 response.headers().contains(HeaderNames.CONTENT_LOCATION), is(false)),
                () -> assertThat(HeaderNames.CONTENT_DISPOSITION.defaultCase(),
                                 response.headers().contains(HeaderNames.CONTENT_DISPOSITION), is(false)),
                () -> assertThat(contentDigest.defaultCase(), response.headers().contains(contentDigest), is(false)),
                () -> assertThat(contentMd5.defaultCase(), response.headers().contains(contentMd5), is(false)),
                () -> assertThat(digest.defaultCase(), response.headers().contains(digest), is(false)),
                () -> assertThat(reprDigest.defaultCase(), response.headers().contains(reprDigest), is(false)),
                () -> assertThat(HeaderNames.ETAG.defaultCase(),
                                 response.headers().contains(HeaderNames.ETAG), is(false)),
                () -> assertThat(HeaderNames.LAST_MODIFIED.defaultCase(),
                                 response.headers().contains(HeaderNames.LAST_MODIFIED), is(false)),
                () -> assertThat(HeaderNames.ACCEPT_RANGES.defaultCase(),
                                 response.headers().contains(HeaderNames.ACCEPT_RANGES), is(false)),
                () -> assertThat(response.headers().get(HeaderNames.CACHE_CONTROL).get(), is("no-store")),
                () -> assertThat(response.headers().get(HeaderNames.VARY).get(), is("Origin")),
                () -> assertThat(staleTrailer.defaultCase(), trailers.contains(staleTrailer), is(false))
        );
    }

    @Test
    void resetEntityRemovesInvalidResponseHeaders() {
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create());
        response.header("invalid\nname", "value");
        response.header("invalid-value", "value\r\ninjected: true");
        response.header("unencodable-value", "\u0100");
        response.header("x-preserved", "value");
        response.header(HeaderNames.VARY, "Origin");
        response.header(HeaderNames.SET_COOKIE, "session=preserved");

        assertThrows(IllegalArgumentException.class,
                     () -> response.send("original".getBytes(StandardCharsets.UTF_8)));
        verifyNoInteractions(writer);
        assertThat(response.resetEntity(), is(true));
        response.status(Status.INTERNAL_SERVER_ERROR_500);
        response.send("recovered".getBytes(StandardCharsets.UTF_8));

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer).write(responseBuffer.capture());
        String responseText = responseText(responseBuffer);
        assertAll(
                () -> assertThat(responseText, startsWith("HTTP/1.1 500 Internal Server Error\r\n")),
                () -> assertThat(responseText, containsString("x-preserved: value\r\n")),
                () -> assertThat(responseText, containsString("Vary: Origin\r\n")),
                () -> assertThat(responseText, containsString("Set-Cookie: session=preserved\r\n")),
                () -> assertThat(responseText, not(containsString("invalid"))),
                () -> assertThat(responseText, not(containsString("unencodable"))),
                () -> assertThat(responseText, endsWith("\r\n\r\nrecovered"))
        );
    }

    @Test
    void resetEntityRemovesUnencodableResponseHeaderWithoutValidation() {
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer,
                                                     Method.GET,
                                                     ContentEncodingContext.create(),
                                                     WebServer.builder().buildPrototype(),
                                                     false);
        response.header("unencodable-value", "\u0100");
        response.header("x-preserved", "value");

        assertThrows(IllegalArgumentException.class,
                     () -> response.send("original".getBytes(StandardCharsets.UTF_8)));
        verifyNoInteractions(writer);
        assertThat(response.resetEntity(), is(true));
        response.status(Status.INTERNAL_SERVER_ERROR_500);
        response.send("recovered".getBytes(StandardCharsets.UTF_8));

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer).write(responseBuffer.capture());
        String responseText = responseText(responseBuffer);
        assertAll(
                () -> assertThat(responseText, startsWith("HTTP/1.1 500 Internal Server Error\r\n")),
                () -> assertThat(responseText, containsString("x-preserved: value\r\n")),
                () -> assertThat(responseText, not(containsString("unencodable"))),
                () -> assertThat(responseText, endsWith("\r\n\r\nrecovered"))
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void invalidBufferedTrailerCanRecoverBeforeCommit(boolean closeOutput) throws IOException {
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create());
        response.header(HeaderNames.TRAILER, "x-trailer");
        response.beforeTrailers(trailers -> trailers.set(HeaderNames.create("x-trailer"), "bad\r\ninjected: true"));
        OutputStream output = response.outputStream();
        output.write("original".getBytes(StandardCharsets.UTF_8));
        if (closeOutput) {
            output.close();
        }

        assertThrows(IllegalArgumentException.class, response::commit);
        output.close();
        verifyNoInteractions(writer);
        assertThat(response.bytesWritten(), is(0L));
        assertThat(response.resetEntity(), is(true));
        response.status(Status.INTERNAL_SERVER_ERROR_500);
        response.send("recovered".getBytes(StandardCharsets.UTF_8));

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer).write(responseBuffer.capture());
        String responseText = responseText(responseBuffer);
        assertAll(
                () -> assertThat(responseText, startsWith("HTTP/1.1 500 Internal Server Error\r\n")),
                () -> assertThat(responseText, not(containsString("Trailer:"))),
                () -> assertThat(responseText, not(containsString("original"))),
                () -> assertThat(responseText, endsWith("\r\n\r\nrecovered"))
        );
    }

    @Test
    void invalidCommittedTrailerDoesNotTerminateResponse() throws IOException {
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create());
        response.header(HeaderNames.TRAILER, "x-trailer");
        response.trailers().set(HeaderNames.create("x-trailer"), "bad\r\ninjected: true");
        OutputStream output = response.outputStream();
        response.flushHeaders();
        output.write("hello".getBytes(StandardCharsets.UTF_8));
        output.flush();

        assertThrows(IllegalArgumentException.class, response::commit);
        assertThat(response.resetEntity(), is(false));

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer, atLeastOnce()).write(responseBuffer.capture());
        String responseText = responseText(responseBuffer);
        assertAll(
                () -> assertThat(responseText, startsWith("HTTP/1.1 200 OK\r\n")),
                () -> assertThat(responseText, endsWith("\r\n5\r\nhello\r\n")),
                () -> assertThat(responseText, not(containsString("\r\n0\r\n"))),
                () -> assertThat(responseText, not(containsString("injected")))
        );
    }

    @Test
    void emptyForcedChunkedResponseWritesTrailersAfterTerminalChunk() throws IOException {
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create());
        AtomicInteger beforeTrailersCalls = new AtomicInteger();
        response.header(HeaderNames.TRAILER, "x-trailer");
        response.beforeTrailers(trailers -> {
            beforeTrailersCalls.incrementAndGet();
            trailers.set(HeaderNames.create("x-trailer"), "value");
        });
        response.outputStream().close();
        response.commit();

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer, atLeastOnce()).write(responseBuffer.capture());
        String responseText = responseText(responseBuffer);
        assertAll(
                () -> assertThat(beforeTrailersCalls.get(), is(1)),
                () -> assertThat(responseText, containsString("Transfer-Encoding: chunked\r\n")),
                () -> assertThat(responseText, not(containsString("Content-Length:"))),
                () -> assertThat(responseText, containsString("\r\n\r\n0\r\n")),
                () -> assertThat(responseText, containsString("x-trailer: value\r\n")),
                () -> assertThat(responseText, endsWith("\r\n\r\n"))
        );
    }

    @Test
    void customReasonPhrasePreservesObsText() {
        BufferData buffer = BufferData.growing(128);

        Http1ServerResponse.nonEntityBytes(ServerResponseHeaders.create(),
                                           Status.create(400, "Caf\u00e9"),
                                           buffer,
                                           true,
                                           true);

        String response = new String(buffer.readBytes(), StandardCharsets.ISO_8859_1);
        assertThat(response, startsWith("HTTP/1.1 400 Caf\u00e9\r\n"));
    }

    @Test
    void directSendWrapsUncheckedIOException() {
        Http1ServerResponse response = createResponse(new UncheckedIOException(new SocketException("Broken pipe")));

        ServerConnectionException exception = assertThrows(ServerConnectionException.class,
                                                           () -> response.send("hello".getBytes(StandardCharsets.UTF_8)));

        assertAll(
                () -> assertThat(exception.getCause(), instanceOf(UncheckedIOException.class)),
                () -> assertThat(exception.getCause().getCause(), instanceOf(SocketException.class))
        );
    }

    @Test
    void directSendWrapsSocketWriterException() {
        Http1ServerResponse response =
                createResponse(new SocketWriterException(new UncheckedIOException(new SSLException("Engine is closed"))));

        ServerConnectionException exception = assertThrows(ServerConnectionException.class,
                                                           () -> response.send("hello".getBytes(StandardCharsets.UTF_8)));

        assertAll(
                () -> assertThat(exception.getCause(), instanceOf(SocketWriterException.class)),
                () -> assertThat(exception.getCause().getCause(), instanceOf(UncheckedIOException.class)),
                () -> assertThat(exception.getCause().getCause().getCause(), instanceOf(SSLException.class))
        );
    }

    @Test
    void streamingCommitWrapsSocketWriterException() throws Exception {
        Http1ServerResponse response = createResponse(
                new SocketWriterException(new UncheckedIOException(new SocketException("Connection reset by peer"))));

        OutputStream outputStream = response.outputStream();
        outputStream.write("hello".getBytes(StandardCharsets.UTF_8));

        ServerConnectionException exception = assertThrows(ServerConnectionException.class, response::commit);

        assertAll(
                () -> assertThat(exception.getCause(), instanceOf(SocketWriterException.class)),
                () -> assertThat(exception.getCause().getCause(), instanceOf(UncheckedIOException.class)),
                () -> assertThat(exception.getCause().getCause().getCause(), instanceOf(SocketException.class))
        );
    }

    @Test
    void failedStreamingWriteDiscardsEncoderCloseBytes() throws IOException {
        AtomicInteger writes = new AtomicInteger();
        DataWriter writer = mock(DataWriter.class);
        doThrowingWrite(writer, writes);

        ContentEncodingContext contentEncodingContext = mock(ContentEncodingContext.class);
        when(contentEncodingContext.contentEncodingEnabled()).thenReturn(true);
        when(contentEncodingContext.encoder(any(Headers.class))).thenReturn(testEncoder(() -> { }, true));

        Http1ServerResponse response = createResponse(writer, Method.GET, contentEncodingContext);
        OutputStream outputStream = response.outputStream();
        response.flushHeaders();
        outputStream.write("hello".getBytes(StandardCharsets.UTF_8));

        ServerConnectionException failure = assertThrows(ServerConnectionException.class, outputStream::flush);
        ServerConnectionException repeatedFailure = assertThrows(ServerConnectionException.class,
                                                                  () -> outputStream.write('y'));
        outputStream.close();
        ServerConnectionException commitFailure = assertThrows(ServerConnectionException.class, response::commit);

        assertAll(
                () -> assertThat(repeatedFailure, sameInstance(failure)),
                () -> assertThat(commitFailure, sameInstance(failure)),
                () -> assertThat(writes.get(), is(2))
        );
    }

    @Test
    void failedFilterWriteDiscardsEncoderCloseBytes() throws IOException {
        AtomicInteger writes = new AtomicInteger();
        DataWriter writer = mock(DataWriter.class);
        doAnswer(_ -> {
            writes.incrementAndGet();
            return null;
        }).when(writer).write(any(BufferData.class));

        ContentEncodingContext contentEncodingContext = mock(ContentEncodingContext.class);
        when(contentEncodingContext.contentEncodingEnabled()).thenReturn(true);
        when(contentEncodingContext.encoder(any(Headers.class))).thenReturn(testEncoder(() -> { }, true));

        Http1ServerResponse response = createResponse(writer, Method.GET, contentEncodingContext);
        IllegalStateException filterFailure = new IllegalStateException("Filter write failed.");
        response.streamFilter(delegate -> new FilterOutputStream(delegate) {
            @Override
            public void write(int value) {
                throw filterFailure;
            }

            @Override
            public void write(byte[] bytes, int offset, int length) {
                throw filterFailure;
            }
        });
        OutputStream outputStream = response.outputStream();
        response.flushHeaders();

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                                                     () -> outputStream.write("hello".getBytes(StandardCharsets.UTF_8)));
        outputStream.close();
        IllegalStateException commitFailure = assertThrows(IllegalStateException.class, response::commit);

        assertAll(
                () -> assertThat(failure, sameInstance(filterFailure)),
                () -> assertThat(commitFailure, sameInstance(filterFailure)),
                () -> assertThat(writes.get(), is(1))
        );
    }

    @Test
    void failedFilterCloseDoesNotCompleteResponse() throws IOException {
        AtomicInteger writes = new AtomicInteger();
        DataWriter writer = mock(DataWriter.class);
        doAnswer(_ -> {
            writes.incrementAndGet();
            return null;
        }).when(writer).write(any(BufferData.class));
        ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();

        Http1ServerResponse response = createResponse(writer, Method.GET, contentEncodingContext);
        IllegalStateException filterFailure = new IllegalStateException("Filter close failed.");
        response.streamFilter(delegate -> new FilterOutputStream(delegate) {
            @Override
            public void close() {
                throw filterFailure;
            }
        });
        OutputStream outputStream = response.outputStream();
        response.flushHeaders();

        IllegalStateException failure = assertThrows(IllegalStateException.class, outputStream::close);
        IllegalStateException commitFailure = assertThrows(IllegalStateException.class, response::commit);

        assertAll(
                () -> assertThat(failure, sameInstance(filterFailure)),
                () -> assertThat(commitFailure, sameInstance(filterFailure)),
                () -> assertThat(writes.get(), is(1))
        );
    }

    @Test
    void lateNoEntityStatusSuppressesBufferedEntity() throws IOException {
        for (Status status : NO_ENTITY_STATUSES) {
            ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
            DataWriter writer = mock(DataWriter.class);
            Http1ServerResponse response = createResponse(writer, Method.GET, contentEncodingContext);
            response.contentLength(23);

            OutputStream output = response.outputStream();
            output.write("entity".getBytes(StandardCharsets.UTF_8));
            response.status(status);
            IllegalStateException exception = assertThrows(IllegalStateException.class, () -> output.write('x'));
            response.commit();

            var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
            verify(writer, atLeastOnce()).write(responseBuffer.capture());
            String responseText = responseText(responseBuffer);
            assertAll(
                    () -> assertThat(exception.getMessage(), containsString(status.toString())),
                    () -> assertThat(responseText, containsString("HTTP/1.1 " + status + "\r\n")),
                    () -> assertNoEntityHeaders(status, responseText),
                    () -> assertThat(responseText.contains("entity"), is(false)),
                    () -> assertThat(responseText, endsWith("\r\n\r\n"))
            );
        }
    }

    @Test
    void lateEntityStatusRecomputesResponseFraming() throws IOException {
        for (Status status : NO_ENTITY_STATUSES) {
            ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
            DataWriter writer = mock(DataWriter.class);
            Http1ServerResponse response = createResponse(writer, Method.GET, contentEncodingContext);
            response.status(status);

            OutputStream output = response.outputStream();
            response.status(Status.OK_200);
            output.write("entity".getBytes(StandardCharsets.UTF_8));
            response.commit();

            var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
            verify(writer, atLeastOnce()).write(responseBuffer.capture());
            String responseText = responseText(responseBuffer);
            assertAll(
                    () -> assertThat(responseText, containsString("HTTP/1.1 200 OK\r\n")),
                    () -> assertThat(responseText, containsString("Transfer-Encoding: chunked\r\n")),
                    () -> assertThat(responseText, containsString("\r\nentity\r\n")),
                    () -> assertThat(responseText, endsWith("0\r\n\r\n"))
            );
        }
    }

    @ParameterizedTest(name = "transientStatus={0}, status={1}, intermediate304={2}, explicitLength={3}")
    @MethodSource("entityStatusTransitions")
    void noEntityToEntityStatusAllowsBufferedEntity(Status transientStatus,
                                                    Status status,
                                                    boolean intermediate304,
                                                    boolean explicitLength) {
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create());
        if (explicitLength) {
            response.contentLength(6);
        }
        response.status(transientStatus);
        if (intermediate304) {
            response.status(Status.NOT_MODIFIED_304);
        }
        response.status(status);
        assertThat(response.headers().contentLength().orElse(-1), is(explicitLength ? 6L : -1L));
        response.send("entity".getBytes(StandardCharsets.UTF_8));

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer).write(responseBuffer.capture());
        String responseText = responseText(responseBuffer);
        assertAll(
                () -> assertThat(responseText, startsWith("HTTP/1.1 " + status + "\r\n")),
                () -> assertThat(responseText, containsString("Content-Length: 6\r\n")),
                () -> assertThat(responseText, not(containsString("Transfer-Encoding:"))),
                () -> assertThat(responseText, endsWith("\r\n\r\nentity"))
        );
    }

    @ParameterizedTest(name = "transientStatus={0}, status={1}, intermediate304={2}, explicitLength={3}")
    @MethodSource("entityStatusTransitions")
    void noEntityToEntityStatusAllowsStreamingEntity(Status transientStatus,
                                                     Status status,
                                                     boolean intermediate304,
                                                     boolean explicitLength) throws IOException {
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create());
        if (explicitLength) {
            response.contentLength(6);
        }
        response.status(transientStatus);
        if (intermediate304) {
            response.status(Status.NOT_MODIFIED_304);
        }
        response.status(status);
        response.outputStream().write("entity".getBytes(StandardCharsets.UTF_8));
        response.commit();

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer, atLeastOnce()).write(responseBuffer.capture());
        String responseText = responseText(responseBuffer);
        assertAll(
                () -> assertThat(responseText, startsWith("HTTP/1.1 " + status + "\r\n")),
                () -> assertThat(responseText, explicitLength
                        ? containsString("Content-Length: 6\r\n") : not(containsString("Content-Length:"))),
                () -> assertThat(responseText, explicitLength
                        ? not(containsString("Transfer-Encoding:")) : containsString("Transfer-Encoding: chunked\r\n")),
                () -> assertThat(responseText, endsWith(explicitLength
                                                              ? "\r\n\r\nentity" : "\r\n\r\n6\r\nentity\r\n0\r\n\r\n"))
        );
    }

    @ParameterizedTest
    @ValueSource(ints = {204, 205, 304})
    void temporaryNoEntityStatusPreservesForcedChunking(int code) {
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create());
        response.header(HeaderValues.TRANSFER_ENCODING_CHUNKED);
        response.status(Status.create(code));
        response.status(Status.OK_200);
        response.send("entity".getBytes(StandardCharsets.UTF_8));

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer).write(responseBuffer.capture());
        String responseText = responseText(responseBuffer);
        assertAll(
                () -> assertThat(responseText, startsWith("HTTP/1.1 200 OK\r\n")),
                () -> assertThat(responseText, containsString("Transfer-Encoding: chunked\r\n")),
                () -> assertThat(responseText, not(containsString("Content-Length:"))),
                () -> assertThat(responseText, endsWith("\r\n\r\n6\r\nentity\r\n0\r\n\r\n"))
        );
    }

    @ParameterizedTest(name = "transientStatus={0}, streamRequested={1}")
    @CsvSource({"204, false", "204, true", "205, false", "205, true", "304, false", "304, true"})
    void temporaryNoEntityStatusPreservesTrailers(int code, boolean streamRequested) throws IOException {
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create());
        response.header(HeaderNames.TRAILER, "test-trailer");
        response.beforeTrailers(trailers -> trailers.set(HeaderNames.create("test-trailer"), "complete"));
        OutputStream output = streamRequested ? response.outputStream() : null;
        response.status(Status.create(code));
        response.status(Status.OK_200);
        byte[] entity = "entity".getBytes(StandardCharsets.UTF_8);
        if (streamRequested) {
            output.write(entity);
        } else {
            response.send(entity);
        }
        response.commit();

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer, atLeastOnce()).write(responseBuffer.capture());
        String responseText = responseText(responseBuffer);
        assertAll(
                () -> assertThat(responseText, startsWith("HTTP/1.1 200 OK\r\n")),
                () -> assertThat(responseText, containsString("Transfer-Encoding: chunked\r\n")),
                () -> assertThat(responseText, containsString("Trailer: test-trailer\r\n")),
                () -> assertThat(responseText, not(containsString("Content-Length:"))),
                () -> assertThat(responseText, containsString("\r\n\r\n6\r\nentity\r\n0\r\n")),
                () -> assertThat(responseText, containsString("\r\ntest-trailer: complete\r\n")),
                () -> assertThat(responseText, endsWith("\r\n\r\n"))
        );
    }

    @ParameterizedTest
    @ValueSource(ints = {204, 205, 304})
    void temporaryNoEntityStatusPreservesStreamingLength(int code) throws IOException {
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create());
        response.contentLength(6);
        OutputStream output = response.outputStream();
        response.status(Status.create(code));
        response.status(Status.OK_200);
        output.write("entity".getBytes(StandardCharsets.UTF_8));
        response.commit();

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer, atLeastOnce()).write(responseBuffer.capture());
        String responseText = responseText(responseBuffer);
        assertAll(
                () -> assertThat(responseText, startsWith("HTTP/1.1 200 OK\r\n")),
                () -> assertThat(responseText, containsString("Content-Length: 6\r\n")),
                () -> assertThat(responseText, not(containsString("Transfer-Encoding:"))),
                () -> assertThat(responseText, endsWith("\r\n\r\nentity"))
        );
    }

    @Test
    void entityStatusAfterResetContentAndNotModifiedAllowsStreamingEntity() throws IOException {
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create());
        response.status(Status.RESET_CONTENT_205);
        response.status(Status.NOT_MODIFIED_304);
        OutputStream output = response.outputStream();
        response.status(Status.OK_200);
        output.write("entity".getBytes(StandardCharsets.UTF_8));
        response.commit();

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer, atLeastOnce()).write(responseBuffer.capture());
        String responseText = responseText(responseBuffer);
        assertAll(
                () -> assertThat(responseText, startsWith("HTTP/1.1 200 OK\r\n")),
                () -> assertThat(responseText, containsString("Transfer-Encoding: chunked\r\n")),
                () -> assertThat(responseText, containsString("\r\nentity\r\n")),
                () -> assertThat(responseText, endsWith("0\r\n\r\n"))
        );
    }

    @ParameterizedTest(name = "streamRequested={0}, intermediate304={1}, contentLength={2}")
    @CsvSource({"false, false, 0", "false, false, 6", "false, true, 0", "false, true, 6",
                "true, false, 0", "true, false, 6", "true, true, 0", "true, true, 6"})
    void resetContentToEntityStatusPreservesExplicitLength(boolean streamRequested, boolean intermediate304, long length)
            throws IOException {
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create());
        response.status(Status.RESET_CONTENT_205);
        OutputStream output = streamRequested ? response.outputStream() : null;
        response.headers().contentLength(length);
        if (intermediate304) {
            response.status(Status.NOT_MODIFIED_304);
        }
        response.status(Status.OK_200);
        assertThat(response.headers().contentLength().orElseThrow(), is(length));
        if (!streamRequested) {
            output = response.outputStream();
        }
        response.flushHeaders();
        String entity = length == 0 ? "" : "entity";
        output.write(entity.getBytes(StandardCharsets.UTF_8));
        response.commit();

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer, atLeastOnce()).write(responseBuffer.capture());
        String responseText = responseText(responseBuffer);
        assertAll(
                () -> assertThat(responseText, startsWith("HTTP/1.1 200 OK\r\n")),
                () -> assertThat(responseText, containsString("Content-Length: " + length + "\r\n")),
                () -> assertThat(responseText, not(containsString("Transfer-Encoding:"))),
                () -> assertThat(responseText, endsWith("\r\n\r\n" + entity))
        );
    }

    @Test
    void resetContentToEntityStatusPreservesExplicitZeroHeader() {
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, ContentEncodingContext.create());
        response.status(Status.RESET_CONTENT_205);
        response.header(HeaderValues.CONTENT_LENGTH_ZERO);
        response.status(Status.OK_200);
        assertThat(response.headers().contentLength().orElseThrow(), is(0L));
        response.send();

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer).write(responseBuffer.capture());
        String responseText = responseText(responseBuffer);
        assertAll(
                () -> assertThat(responseText, startsWith("HTTP/1.1 200 OK\r\n")),
                () -> assertThat(responseText, containsString("Content-Length: 0\r\n")),
                () -> assertThat(responseText, endsWith("\r\n\r\n"))
        );
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 304})
    void temporaryNoEntityStatusesPreserveHeadRepresentationLength(int code) {
        for (Status transientStatus : NO_ENTITY_STATUSES) {
            DataWriter writer = mock(DataWriter.class);
            Http1ServerResponse response = createResponse(writer, Method.HEAD, ContentEncodingContext.create());
            response.contentLength(6);
            response.status(transientStatus);
            Status status = Status.create(code);
            response.status(status);
            response.send();

            var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
            verify(writer).write(responseBuffer.capture());
            String responseText = responseText(responseBuffer);
            assertAll(transientStatus.toString(),
                    () -> assertThat(responseText, startsWith("HTTP/1.1 " + status + "\r\n")),
                    () -> assertThat(responseText, containsString("Content-Length: 6\r\n")),
                    () -> assertThat(responseText, endsWith("\r\n\r\n"))
            );
        }
    }

    @Test
    void lateEntityStatusClearsEarlierResetContentLength() throws IOException {
        ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, contentEncodingContext);
        response.status(Status.RESET_CONTENT_205);

        OutputStream output = response.outputStream();
        response.status(Status.NOT_MODIFIED_304);
        response.status(Status.OK_200);
        output.write("entity".getBytes(StandardCharsets.UTF_8));
        response.commit();

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer, atLeastOnce()).write(responseBuffer.capture());
        String responseText = responseText(responseBuffer);
        assertAll(
                () -> assertThat(responseText, containsString("HTTP/1.1 200 OK\r\n")),
                () -> assertThat(responseText, containsString("Transfer-Encoding: chunked\r\n")),
                () -> assertThat(responseText, containsString("\r\nentity\r\n")),
                () -> assertThat(responseText, endsWith("0\r\n\r\n"))
        );
    }

    @Test
    void lateEntityStatusUsesExplicitEncoder() throws IOException {
        ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, contentEncodingContext);
        response.contentEncoder(testEncoder());
        response.status(Status.NO_CONTENT_204);

        OutputStream output = response.outputStream();
        response.status(Status.OK_200);
        output.write("entity".getBytes(StandardCharsets.UTF_8));
        response.commit();

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer, atLeastOnce()).write(responseBuffer.capture());
        String responseText = responseText(responseBuffer);
        assertAll(
                () -> assertThat(responseText, containsString("HTTP/1.1 200 OK\r\n")),
                () -> assertThat(responseText, containsString("Content-Encoding: test\r\n")),
                () -> assertThat(responseText, containsString("Transfer-Encoding: chunked\r\n")),
                () -> assertThat(responseText, containsString("\r\nxentity\r\n")),
                () -> assertThat(responseText, endsWith("0\r\n\r\n"))
        );
    }

    @Test
    void lateEntityStatusPreservesEagerEncoderHeaderWithoutBuffering() throws IOException {
        ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
        DataWriter writer = mock(DataWriter.class);
        ListenerConfig config = WebServer.builder().writeBufferSize(0).buildPrototype();
        Http1ServerResponse response = createResponse(writer, Method.GET, contentEncodingContext, config);
        response.contentEncoder(GzipEncoding.create().encoder());
        response.status(Status.NO_CONTENT_204);

        OutputStream output = response.outputStream();
        output.write(new byte[0]);
        response.status(Status.OK_200);
        output.write("entity".getBytes(StandardCharsets.UTF_8));
        output.close();
        response.commit();

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer, atLeastOnce()).write(responseBuffer.capture());
        String responseText = responseText(responseBuffer);
        assertAll(
                () -> assertThat(responseText, containsString("HTTP/1.1 200 OK\r\n")),
                () -> assertThat(responseText, containsString("Content-Encoding: gzip\r\n")),
                () -> assertThat(responseText, containsString("\u001f\u008b"))
        );
    }

    @Test
    void noEntityStatusRejectedAfterExplicitEncoderStarts() throws IOException {
        ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, contentEncodingContext);
        response.contentEncoder(GzipEncoding.create().encoder());
        response.status(Status.NO_CONTENT_204);

        OutputStream output = response.outputStream();
        response.status(Status.OK_200);
        output.write("entity".getBytes(StandardCharsets.UTF_8));
        IllegalStateException exception = assertThrows(IllegalStateException.class,
                                                        () -> response.status(Status.NO_CONTENT_204));
        output.close();
        response.commit();

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer, atLeastOnce()).write(responseBuffer.capture());
        String responseText = responseText(responseBuffer);
        int entityStart = responseText.indexOf("\r\n\r\n") + 4;
        String decodedEntity;
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(
                responseText.substring(entityStart).getBytes(StandardCharsets.ISO_8859_1)))) {
            decodedEntity = new String(gzip.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertAll(
                () -> assertThat(exception.getMessage(), containsString("content encoding has started")),
                () -> assertThat(responseText, containsString("HTTP/1.1 200 OK\r\n")),
                () -> assertThat(responseText, containsString("Content-Encoding: gzip\r\n")),
                () -> assertThat(responseText, containsString("\u001f\u008b")),
                () -> assertThat(decodedEntity, is("entity"))
        );
    }

    @Test
    void entityStatusRejectedAfterExplicitEncoderIsDiscarded() throws IOException {
        ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, contentEncodingContext);
        response.contentEncoder(GzipEncoding.create().encoder());

        OutputStream output = response.outputStream();
        response.status(Status.NO_CONTENT_204);
        output.flush();
        IllegalStateException exception = assertThrows(IllegalStateException.class,
                                                        () -> response.status(Status.OK_200));
        output.close();
        response.commit();

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer, atLeastOnce()).write(responseBuffer.capture());
        String responseText = responseText(responseBuffer);
        assertAll(
                () -> assertThat(exception.getMessage(), containsString("content encoding was discarded")),
                () -> assertThat(responseText, containsString("HTTP/1.1 204 No Content\r\n")),
                () -> assertNoEntityHeaders(Status.NO_CONTENT_204, responseText),
                () -> assertThat(responseText, endsWith("\r\n\r\n"))
        );
    }

    @Test
    void entityStatusRejectedAfterDeferredExplicitEncoderIsClosed() throws IOException {
        assertEntityStatusRejectedAfterDeferredEncoderFinalization(true);
    }

    @Test
    void entityStatusRejectedAfterDeferredExplicitEncoderIsFlushed() throws IOException {
        assertEntityStatusRejectedAfterDeferredEncoderFinalization(false);
    }

    @Test
    void flushedFixedLengthResponseRejectsStatusChange() throws IOException {
        assertFlushedResponseRejectsStatusChange(true);
    }

    @Test
    void flushedChunkedResponseRejectsStatusChange() throws IOException {
        assertFlushedResponseRejectsStatusChange(false);
    }

    @Test
    void beforeSendNoEntityStatusSuppressesEntity() {
        for (Status status : NO_ENTITY_STATUSES) {
            ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
            DataWriter writer = mock(DataWriter.class);
            Http1ServerResponse response = createResponse(writer, Method.GET, contentEncodingContext);
            AtomicBoolean filterApplied = new AtomicBoolean();
            response.contentLength(23);
            response.header(HeaderValues.TRANSFER_ENCODING_CHUNKED);
            response.header(HeaderNames.TRAILER, "test-trailer");
            response.streamFilter(outputStream -> {
                filterApplied.set(true);
                return outputStream;
            });
            response.beforeSend(() -> response.status(status));

            response.send("entity".getBytes(StandardCharsets.UTF_8));

            var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
            verify(writer).write(responseBuffer.capture());
            String responseText = responseText(responseBuffer);
            assertAll(
                    () -> assertThat(responseText, containsString("HTTP/1.1 " + status + "\r\n")),
                    () -> assertNoEntityHeaders(status, responseText),
                    () -> assertThat(responseText.contains("entity"), is(false)),
                    () -> assertThat(responseText, endsWith("\r\n\r\n")),
                    () -> assertThat(filterApplied.get(), is(false))
            );
        }
    }

    @Test
    void noEntityStatusWithoutContentLengthUsesRequiredFraming() {
        for (Status status : NO_ENTITY_STATUSES) {
            ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
            DataWriter writer = mock(DataWriter.class);
            Http1ServerResponse response = createResponse(writer, Method.GET, contentEncodingContext);

            response.status(status).send();

            var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
            verify(writer).write(responseBuffer.capture());
            String responseText = responseText(responseBuffer);
            assertAll(
                    () -> assertThat(responseText, containsString("HTTP/1.1 " + status + "\r\n")),
                    () -> {
                        if (status.code() == Status.RESET_CONTENT_205.code()) {
                            assertThat(responseText, containsString("Content-Length: 0\r\n"));
                        } else {
                            assertThat(responseText.contains("Content-Length:"), is(false));
                        }
                    },
                    () -> assertThat(responseText, endsWith("\r\n\r\n"))
            );
        }
    }

    @Test
    void noEntityStatusIgnoresEmptyWritesWithoutBuffering() throws IOException {
        for (Status status : NO_ENTITY_STATUSES) {
            ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
            DataWriter writer = mock(DataWriter.class);
            ListenerConfig config = WebServer.builder().writeBufferSize(0).buildPrototype();
            Http1ServerResponse response = createResponse(writer, Method.GET, contentEncodingContext, config);
            response.contentLength(23);
            response.status(status);

            OutputStream output = response.outputStream();
            output.write(new byte[0]);
            output.write(new byte[0]);
            response.commit();

            var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
            verify(writer, atLeastOnce()).write(responseBuffer.capture());
            String responseText = responseText(responseBuffer);
            assertAll(
                    () -> assertThat(responseText, containsString("HTTP/1.1 " + status + "\r\n")),
                    () -> assertNoEntityHeaders(status, responseText),
                    () -> assertThat(responseText.substring(responseText.indexOf("\r\n\r\n") + 4), is(""))
            );
        }
    }

    @Test
    void eagerlyFlushedNoEntityStatusIsSentOnce() {
        for (Status status : NO_ENTITY_STATUSES) {
            ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
            DataWriter writer = mock(DataWriter.class);
            Http1ServerResponse response = createResponse(writer, Method.GET, contentEncodingContext);
            response.status(status);
            response.contentLength(23);
            response.header(HeaderValues.TRANSFER_ENCODING_CHUNKED);
            response.header(HeaderNames.TRAILER, "test-trailer");

            response.outputStream();
            response.flushHeaders();
            response.commit();

            var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
            verify(writer).write(responseBuffer.capture());
            String responseText = responseText(responseBuffer);
            assertAll(
                    () -> assertThat(responseText, containsString("HTTP/1.1 " + status + "\r\n")),
                    () -> assertNoEntityHeaders(status, responseText),
                    () -> assertThat(responseText, endsWith("\r\n\r\n"))
            );
        }
    }

    @Test
    void headRejectsEntityBeforeSendingResponse() {
        byte[] entity = "entity".getBytes(StandardCharsets.UTF_8);
        ContentEncodingContext contentEncodingContext = mock(ContentEncodingContext.class);
        when(contentEncodingContext.contentEncodingEnabled()).thenReturn(true);
        when(contentEncodingContext.encoder(any(Headers.class))).thenReturn(testEncoder());

        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.HEAD, contentEncodingContext);
        IllegalStateException exception = assertThrows(IllegalStateException.class, () -> response.send(entity));

        assertAll(
                () -> assertThat(exception.getMessage(), containsString("HEAD request")),
                () -> assertThat(response.isSent(), is(false))
        );
        verifyNoInteractions(writer);
    }

    @Test
    void directHandlerReplacesContentLengthWithEncodedLength() {
        ContentEncodingContext contentEncodingContext = mock(ContentEncodingContext.class);
        when(contentEncodingContext.contentEncodingEnabled()).thenReturn(true);
        when(contentEncodingContext.encoder(any(Headers.class))).thenReturn(testEncoder());
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, contentEncodingContext);
        response.contentLength(17);
        DirectHandlers directHandlers = DirectHandlers.builder()
                .addHandler(DirectHandler.EventType.BAD_REQUEST,
                            (_, _, _, _, _) -> DirectHandler.TransportResponse.builder()
                                    .entity("error")
                                    .header(HeaderNames.CONTENT_LENGTH, "23")
                                    .build())
                .build();
        RequestException requestException = RequestException.builder()
                .type(DirectHandler.EventType.BAD_REQUEST)
                .message("bad request")
                .build();

        directHandlers.handle(requestException, response, true);

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer).write(responseBuffer.capture());
        String responseText = new String(responseBuffer.getValue().readBytes(), StandardCharsets.ISO_8859_1);
        assertAll(
                () -> assertThat(responseText, containsString("Content-Length: 6\r\n")),
                () -> assertThat(responseText, endsWith("\r\n\r\nxerror"))
        );
    }

    @Test
    void directHandlerHeadPreservesContentLengthWithoutEntity() {
        ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.HEAD, contentEncodingContext);
        DirectHandler.TransportRequest request = mock(DirectHandler.TransportRequest.class);
        when(request.method()).thenReturn(Method.HEAD_NAME);
        when(request.protocolVersion()).thenReturn("HTTP/1.1");
        DirectHandlers directHandlers = DirectHandlers.builder()
                .addHandler(DirectHandler.EventType.BAD_REQUEST,
                            (_, _, _, _, _) -> DirectHandler.TransportResponse.builder()
                                    .status(Status.BAD_REQUEST_400)
                                    .header(HeaderNames.CONTENT_LENGTH, "23")
                                    .build())
                .build();
        RequestException requestException = RequestException.builder()
                .request(request)
                .type(DirectHandler.EventType.BAD_REQUEST)
                .message("bad request")
                .build();

        directHandlers.handle(requestException, response, true);

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer).write(responseBuffer.capture());
        String responseText = new String(responseBuffer.getValue().readBytes(), StandardCharsets.ISO_8859_1);
        assertAll(
                () -> assertThat(responseText, containsString("HTTP/1.1 400 Bad Request\r\n")),
                () -> assertThat(responseText, containsString("Content-Length: 23\r\n")),
                () -> assertThat(responseText, endsWith("\r\n\r\n"))
        );
    }

    @Test
    void directHandlerHeadUsesEncodedRepresentationMetadata() {
        ContentEncodingContext contentEncodingContext = mock(ContentEncodingContext.class);
        when(contentEncodingContext.contentEncodingEnabled()).thenReturn(true);
        when(contentEncodingContext.encoder(any(Headers.class))).thenReturn(testEncoder());
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.HEAD, contentEncodingContext);
        DirectHandler.TransportRequest request = mock(DirectHandler.TransportRequest.class);
        when(request.method()).thenReturn(Method.HEAD_NAME);
        when(request.protocolVersion()).thenReturn("HTTP/1.1");
        DirectHandlers directHandlers = DirectHandlers.builder()
                .addHandler(DirectHandler.EventType.BAD_REQUEST,
                            (_, _, _, _, _) -> DirectHandler.TransportResponse.builder()
                                    .status(Status.BAD_REQUEST_400)
                                    .entity("error")
                                    .build())
                .build();
        RequestException requestException = RequestException.builder()
                .request(request)
                .type(DirectHandler.EventType.BAD_REQUEST)
                .message("bad request")
                .build();

        directHandlers.handle(requestException, response, true);

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer).write(responseBuffer.capture());
        String responseText = new String(responseBuffer.getValue().readBytes(), StandardCharsets.ISO_8859_1);
        assertAll(
                () -> assertThat(responseText, containsString("HTTP/1.1 400 Bad Request\r\n")),
                () -> assertThat(responseText, containsString("Content-Encoding: test\r\n")),
                () -> assertThat(responseText, containsString("Vary: Accept-Encoding\r\n")),
                () -> assertThat(responseText, containsString("Content-Length: 6\r\n")),
                () -> assertThat(responseText, endsWith("\r\n\r\n"))
        );
    }

    @Test
    void directHandlerFilteredHeadUsesOnlyConfiguredRepresentationLength() {
        for (long configuredLength : List.of(-1L, 10L)) {
            ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
            DataWriter writer = mock(DataWriter.class);
            Http1ServerResponse response = createResponse(writer, Method.HEAD, contentEncodingContext);
            response.streamFilter(output -> new FilterOutputStream(output) {
                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    out.write(bytes, offset, length);
                    out.write(bytes, offset, length);
                }
            });
            if (configuredLength >= 0) {
                response.beforeSend(() -> response.contentLength(configuredLength));
            }
            DirectHandler.TransportRequest request = mock(DirectHandler.TransportRequest.class);
            when(request.method()).thenReturn(Method.HEAD_NAME);
            when(request.protocolVersion()).thenReturn("HTTP/1.1");
            DirectHandlers directHandlers = DirectHandlers.builder()
                    .addHandler(DirectHandler.EventType.BAD_REQUEST,
                                (_, _, _, _, _) -> DirectHandler.TransportResponse.builder()
                                        .status(Status.BAD_REQUEST_400)
                                        .entity("error")
                                        .build())
                    .build();
            RequestException requestException = RequestException.builder()
                    .request(request)
                    .type(DirectHandler.EventType.BAD_REQUEST)
                    .message("bad request")
                    .build();

            directHandlers.handle(requestException, response, true);

            var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
            verify(writer).write(responseBuffer.capture());
            String responseText = new String(responseBuffer.getValue().readBytes(), StandardCharsets.ISO_8859_1);
            assertThat(responseText, endsWith("\r\n\r\n"));
            if (configuredLength < 0) {
                assertThat(responseText.contains("Content-Length:"), is(false));
            } else {
                assertThat(responseText, containsString("Content-Length: " + configuredLength + "\r\n"));
            }
        }
    }

    @Test
    void directHandlerNoContentRemovesContentLength() {
        ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, contentEncodingContext);
        response.contentLength(17);
        DirectHandlers directHandlers = DirectHandlers.builder()
                .addHandler(DirectHandler.EventType.BAD_REQUEST,
                            (_, _, _, _, _) -> DirectHandler.TransportResponse.builder()
                                    .status(Status.NO_CONTENT_204)
                                    .entity("ignored")
                                    .header(HeaderNames.CONTENT_LENGTH, "23")
                                    .header(HeaderValues.TRANSFER_ENCODING_CHUNKED)
                                    .header(HeaderNames.TRAILER, "test-trailer")
                                    .build())
                .build();
        RequestException requestException = RequestException.builder()
                .type(DirectHandler.EventType.BAD_REQUEST)
                .message("bad request")
                .build();

        directHandlers.handle(requestException, response, true);

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer).write(responseBuffer.capture());
        String responseText = new String(responseBuffer.getValue().readBytes(), StandardCharsets.ISO_8859_1);
        assertAll(
                () -> assertThat(responseText, containsString("HTTP/1.1 204 No Content\r\n")),
                () -> assertThat(responseText.contains("Content-Length:"), is(false)),
                () -> assertThat(responseText.contains("Transfer-Encoding:"), is(false)),
                () -> assertThat(responseText.contains("Trailer:"), is(false)),
                () -> assertThat(responseText, endsWith("\r\n\r\n"))
        );
    }

    @Test
    void filteredHeadRejectsEntityBeforeApplyingFilter() {
        byte[] entity = "entity".getBytes(StandardCharsets.UTF_8);
        ContentEncodingContext contentEncodingContext = mock(ContentEncodingContext.class);
        when(contentEncodingContext.contentEncodingEnabled()).thenReturn(true);
        when(contentEncodingContext.encoder(any(Headers.class))).thenReturn(testEncoder());
        AtomicBoolean filterApplied = new AtomicBoolean();
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.HEAD, contentEncodingContext);
        response.streamFilter(network -> {
            filterApplied.set(true);
            return network;
        });
        IllegalStateException exception = assertThrows(IllegalStateException.class, () -> response.send(entity));

        assertAll(
                () -> assertThat(exception.getMessage(), containsString("HEAD request")),
                () -> assertThat(filterApplied.get(), is(false)),
                () -> assertThat(response.isSent(), is(false))
        );
        verifyNoInteractions(writer);
    }

    @Test
    void streamingHeadRejectsEntityBeforeWritingToFilter() throws IOException {
        ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
        AtomicBoolean filterWritten = new AtomicBoolean();
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.HEAD, contentEncodingContext);
        response.streamFilter(network -> new FilterOutputStream(network) {
            @Override
            public void write(int value) throws IOException {
                filterWritten.set(true);
                super.write(value);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                filterWritten.set(true);
                super.write(bytes, offset, length);
            }
        });

        OutputStream output = response.outputStream();
        IllegalStateException exception = assertThrows(IllegalStateException.class,
                                                        () -> output.write("entity".getBytes(StandardCharsets.UTF_8)));

        assertAll(
                () -> assertThat(exception.getMessage(), containsString("HEAD request")),
                () -> assertThat(filterWritten.get(), is(false)),
                () -> assertThat(response.isSent(), is(false))
        );
        verifyNoInteractions(writer);
    }

    @Test
    void streamingHeadRejectsEntityBeforeWritingToEncoder() throws IOException {
        AtomicBoolean encoderWritten = new AtomicBoolean();
        ContentEncodingContext contentEncodingContext = mock(ContentEncodingContext.class);
        when(contentEncodingContext.contentEncodingEnabled()).thenReturn(true);
        when(contentEncodingContext.encoder(any(Headers.class)))
                .thenReturn(testEncoder(() -> encoderWritten.set(true)));
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.HEAD, contentEncodingContext);

        OutputStream output = response.outputStream();
        IllegalStateException exception = assertThrows(IllegalStateException.class,
                                                        () -> output.write("entity".getBytes(StandardCharsets.UTF_8)));

        assertAll(
                () -> assertThat(exception.getMessage(), containsString("HEAD request")),
                () -> assertThat(encoderWritten.get(), is(false)),
                () -> assertThat(response.isSent(), is(false))
        );
        verifyNoInteractions(writer);
    }

    @Test
    void streamingHeadRejectsEntityBeforeSendingResponse() throws IOException {
        byte[] entity = "entity".getBytes(StandardCharsets.UTF_8);
        ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();

        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.HEAD, contentEncodingContext);
        OutputStream output = response.outputStream();
        IllegalStateException exception = assertThrows(IllegalStateException.class, () -> output.write(entity));

        assertAll(
                () -> assertThat(exception.getMessage(), containsString("HEAD request")),
                () -> assertThat(response.isSent(), is(false))
        );
        verifyNoInteractions(writer);
    }

    @Test
    void flushedStreamingHeadRejectsEntityBeforeSendingResponse() throws IOException {
        ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.HEAD, contentEncodingContext);

        OutputStream output = response.outputStream();
        output.flush();
        verifyNoInteractions(writer);

        IllegalStateException exception = assertThrows(IllegalStateException.class,
                                                        () -> output.write("entity".getBytes(StandardCharsets.UTF_8)));

        assertAll(
                () -> assertThat(exception.getMessage(), containsString("HEAD request")),
                () -> assertThat(response.isSent(), is(false))
        );
        verifyNoInteractions(writer);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void flushedStreamingHeadNoEntityStatusSendsHeadersOnce(boolean flushHeaders) throws IOException {
        for (Status status : NO_ENTITY_STATUSES) {
            ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
            DataWriter writer = mock(DataWriter.class);
            Http1ServerResponse response = createResponse(writer, Method.HEAD, contentEncodingContext);
            response.contentLength(23);
            response.header(HeaderValues.TRANSFER_ENCODING_CHUNKED);
            response.header(HeaderNames.TRAILER, "test-trailer");
            response.status(status);

            OutputStream output = response.outputStream();
            if (flushHeaders) {
                response.flushHeaders();
            } else {
                output.flush();
            }
            response.commit();

            var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
            verify(writer).write(responseBuffer.capture());
            String responseText = responseText(responseBuffer);
            assertAll(
                    () -> assertThat(responseText, containsString("HTTP/1.1 " + status + "\r\n")),
                    () -> assertNoEntityHeaders(status, responseText),
                    () -> assertThat(responseText, endsWith("\r\n\r\n"))
            );
        }
    }

    @Test
    void flushedStreamingHeadPreservesExplicitContentLength() throws IOException {
        ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.HEAD, contentEncodingContext);
        response.contentLength(11);

        OutputStream output = response.outputStream();
        output.flush();
        verifyNoInteractions(writer);
        response.commit();

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer).write(responseBuffer.capture());
        String responseText = new String(responseBuffer.getValue().readBytes(), StandardCharsets.ISO_8859_1);
        assertAll(
                () -> assertThat(responseText, containsString("Content-Length: 11\r\n")),
                () -> assertThat(responseText, endsWith("\r\n\r\n"))
        );
    }

    @Test
    void emptyStreamingHeadEvaluatesButDoesNotSendTrailers() throws IOException {
        ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.HEAD, contentEncodingContext);
        AtomicBoolean beforeTrailersCalled = new AtomicBoolean();
        response.header(HeaderValues.create(HeaderNames.TRAILER, "test-trailer"));
        response.beforeTrailers(_ -> beforeTrailersCalled.set(true));

        response.outputStream().close();
        response.commit();

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer).write(responseBuffer.capture());
        String responseText = new String(responseBuffer.getValue().readBytes(), StandardCharsets.ISO_8859_1);
        assertAll(
                () -> assertThat(beforeTrailersCalled.get(), is(true)),
                () -> assertThat(responseText, containsString("Trailer: test-trailer\r\n")),
                () -> assertThat(responseText, endsWith("\r\n\r\n"))
        );
    }

    @Test
    void forcedChunkedHeadSendsHeadersOnly() throws IOException {
        ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.HEAD, contentEncodingContext);
        response.header(HeaderValues.TRANSFER_ENCODING_CHUNKED);

        response.outputStream().close();
        response.commit();

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer).write(responseBuffer.capture());
        String responseText = new String(responseBuffer.getValue().readBytes(), StandardCharsets.ISO_8859_1);
        assertAll(
                () -> assertThat(responseText, containsString("Transfer-Encoding: chunked\r\n")),
                () -> assertThat(responseText, endsWith("\r\n\r\n"))
        );
    }

    private static String responseText(ArgumentCaptor<BufferData> responseBuffer) {
        StringBuilder responseText = new StringBuilder();
        for (BufferData buffer : responseBuffer.getAllValues()) {
            responseText.append(new String(buffer.readBytes(), StandardCharsets.ISO_8859_1));
        }
        return responseText.toString();
    }

    private static String responseEntity(String wire, boolean fixedLength) {
        int offset = wire.indexOf("\r\n\r\n") + 4;
        if (fixedLength) {
            return wire.substring(offset);
        }
        var entity = new StringBuilder();
        while (true) {
            int sizeEnd = wire.indexOf("\r\n", offset);
            int length = Integer.parseInt(wire.substring(offset, sizeEnd), 16);
            offset = sizeEnd + 2;
            if (length == 0) {
                assertThat(wire.substring(offset), is("\r\n"));
                return entity.toString();
            }
            assertThat("Chunk entity exceeds the bounded transfer size", length, lessThanOrEqualTo(65536));
            entity.append(wire, offset, offset + length);
            offset += length;
            assertThat(wire.substring(offset, offset + 2), is("\r\n"));
            offset += 2;
        }
    }

    private static String incompleteChunkedResponseEntity(String wire) {
        int offset = wire.indexOf("\r\n\r\n") + 4;
        var entity = new StringBuilder();
        while (offset < wire.length()) {
            int sizeEnd = wire.indexOf("\r\n", offset);
            int length = Integer.parseInt(wire.substring(offset, sizeEnd), 16);
            assertThat("Response terminated before commit", length, greaterThan(0));
            assertThat("Chunk entity exceeds the bounded transfer size", length, lessThanOrEqualTo(65536));
            offset = sizeEnd + 2;
            entity.append(wire, offset, offset + length);
            offset += length;
            assertThat(wire.substring(offset, offset + 2), is("\r\n"));
            offset += 2;
        }
        return entity.toString();
    }

    private static void assertEntityStatusRejectedAfterDeferredEncoderFinalization(boolean closeOutput)
            throws IOException {
        ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, contentEncodingContext);
        response.contentEncoder(GzipEncoding.create().encoder());
        response.status(Status.NO_CONTENT_204);

        OutputStream output = response.outputStream();
        if (closeOutput) {
            output.close();
        } else {
            output.flush();
        }
        IllegalStateException exception = assertThrows(IllegalStateException.class,
                                                        () -> response.status(Status.OK_200));
        if (!closeOutput) {
            output.close();
        }
        response.commit();

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer, atLeastOnce()).write(responseBuffer.capture());
        String responseText = responseText(responseBuffer);
        assertAll(
                () -> assertThat(exception.getMessage(), containsString("content encoding was discarded")),
                () -> assertThat(responseText, containsString("HTTP/1.1 204 No Content\r\n")),
                () -> assertNoEntityHeaders(Status.NO_CONTENT_204, responseText),
                () -> assertThat(responseText, endsWith("\r\n\r\n"))
        );
    }

    private static void assertFlushedResponseRejectsStatusChange(boolean fixedLength) throws IOException {
        ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();
        DataWriter writer = mock(DataWriter.class);
        Http1ServerResponse response = createResponse(writer, Method.GET, contentEncodingContext);
        byte[] entity = "entity".getBytes(StandardCharsets.UTF_8);
        if (fixedLength) {
            response.contentLength(entity.length);
        }

        OutputStream output = response.outputStream();
        output.write(entity);
        output.flush();

        IllegalStateException exception = assertThrows(IllegalStateException.class,
                                                        () -> response.status(Status.NO_CONTENT_204));
        response.commit();

        var responseBuffer = ArgumentCaptor.forClass(BufferData.class);
        verify(writer, atLeastOnce()).write(responseBuffer.capture());
        String responseText = responseText(responseBuffer);
        int statusStart = responseText.indexOf("HTTP/1.1 ");
        String expectedEnding = fixedLength ? "\r\n\r\nentity" : "0\r\n\r\n";
        assertAll(
                () -> assertThat(exception.getMessage(), containsString("already sent")),
                () -> assertThat(responseText, containsString("HTTP/1.1 200 OK\r\n")),
                () -> assertThat(responseText.indexOf("HTTP/1.1 ", statusStart + 1), is(-1)),
                () -> assertThat(responseText, containsString("entity")),
                () -> assertThat(responseText, endsWith(expectedEnding))
        );
    }

    private static Stream<Arguments> entityStatusTransitions() {
        return NO_ENTITY_STATUSES.stream()
                .flatMap(transientStatus -> Stream.of(Status.OK_200, Status.BAD_REQUEST_400,
                                                     Status.NOT_FOUND_404, Status.INTERNAL_SERVER_ERROR_500)
                        .flatMap(status -> (transientStatus == Status.RESET_CONTENT_205
                                ? Stream.of(false, true) : Stream.of(false))
                                .flatMap(intermediate304 -> Stream.of(false, true)
                                        .map(explicitLength -> Arguments.of(transientStatus, status,
                                                                            intermediate304, explicitLength)))));
    }

    private static void assertNoEntityHeaders(Status status, String responseText) {
        int statusCode = status.code();
        if (statusCode == Status.NO_CONTENT_204.code()) {
            assertThat(responseText.contains("Content-Length:"), is(false));
        } else if (statusCode == Status.RESET_CONTENT_205.code()) {
            assertThat(responseText, containsString("Content-Length: 0\r\n"));
        } else {
            assertThat(responseText, containsString("Content-Length: 23\r\n"));
        }
        assertThat(responseText.contains("Transfer-Encoding:"), is(false));
        assertThat(responseText.contains("Trailer:"), is(false));
    }

    private static Http1ServerResponse createResponse(RuntimeException writerFailure) {
        DataWriter dataWriter = mock(DataWriter.class);
        doThrow(writerFailure).when(dataWriter).write(any(BufferData.class));

        ContentEncodingContext contentEncodingContext = ContentEncodingContext.create();

        return createResponse(dataWriter, Method.GET, contentEncodingContext);
    }

    private static ContentEncoder testEncoder() {
        return testEncoder(() -> { });
    }

    private static ContentEncoder testEncoder(Runnable onWrite) {
        return testEncoder(onWrite, false);
    }

    private static ContentEncoder testEncoder(Runnable onWrite, boolean writeOnClose) {
        return new ContentEncoder() {
            @Override
            public OutputStream apply(OutputStream network) {
                return new OutputStream() {
                    @Override
                    public void write(int value) throws IOException {
                        onWrite.run();
                        network.write('x');
                        network.write(value);
                    }

                    @Override
                    public void write(byte[] bytes, int offset, int length) throws IOException {
                        onWrite.run();
                        network.write('x');
                        network.write(bytes, offset, length);
                    }

                    @Override
                    public void flush() throws IOException {
                        network.flush();
                    }

                    @Override
                    public void close() throws IOException {
                        if (writeOnClose) {
                            network.write('z');
                        }
                        network.close();
                    }
                };
            }

            @Override
            public void headers(WritableHeaders<?> headers) {
                headers.set(HeaderNames.CONTENT_ENCODING, "test");
                headers.remove(HeaderNames.CONTENT_LENGTH);
            }
        };
    }

    private static void doThrowingWrite(DataWriter dataWriter, AtomicInteger writes) {
        doAnswer(_ -> {
            if (writes.incrementAndGet() == 1) {
                return null;
            }
            throw new SocketWriterException(new UncheckedIOException(new SocketException("Connection reset by peer")));
        }).when(dataWriter).write(any(BufferData.class));
    }

    private static Stream<Arguments> failedFirstWritePaths() {
        return Arrays.stream(FirstWrite.values())
                .flatMap(path -> Stream.of(Arguments.of(path, false), Arguments.of(path, true)));
    }

    private static Stream<Arguments> directResponseBodies() {
        return Stream.of(false, true)
                .flatMap(useNio -> Stream.of(0, 1)
                        .flatMap(queueLength -> Stream.of(0, 512, 1023, 1024, 1025, 10240, 262144)
                                .map(length -> Arguments.of(useNio, queueLength, length))));
    }

    private static Http1ServerResponse createResponse(DataWriter dataWriter,
                                                      Method method,
                                                      ContentEncodingContext contentEncodingContext) {
        return createResponse(dataWriter, method, contentEncodingContext, WebServer.builder().buildPrototype());
    }

    private static Http1ServerResponse createResponse(DataWriter dataWriter,
                                                      Method method,
                                                      ContentEncodingContext contentEncodingContext,
                                                      ListenerConfig listenerConfig) {
        return createResponse(dataWriter,
                              method,
                              contentEncodingContext,
                              listenerConfig,
                              ServerRequestHeaders.create(WritableHeaders.create()));
    }

    private static Http1ServerResponse createResponse(DataWriter dataWriter,
                                                      Method method,
                                                      ContentEncodingContext contentEncodingContext,
                                                      ListenerConfig listenerConfig,
                                                      ServerRequestHeaders requestHeaders) {
        return createResponse(dataWriter,
                              method,
                              contentEncodingContext,
                              listenerConfig,
                              requestHeaders,
                              mock(Http1ConnectionListener.class));
    }

    private static Http1ServerResponse createResponse(DataWriter dataWriter,
                                                      Method method,
                                                      ContentEncodingContext contentEncodingContext,
                                                      ListenerConfig listenerConfig,
                                                      ServerRequestHeaders requestHeaders,
                                                      Http1ConnectionListener sendListener) {
        return createResponse(dataWriter, method, contentEncodingContext, listenerConfig, requestHeaders, sendListener, true);
    }

    private static Http1ServerResponse createResponse(DataWriter dataWriter,
                                                      Method method,
                                                      ContentEncodingContext contentEncodingContext,
                                                      ListenerConfig listenerConfig,
                                                      boolean validateHeaders) {
        return createResponse(dataWriter,
                              method,
                              contentEncodingContext,
                              listenerConfig,
                              ServerRequestHeaders.create(WritableHeaders.create()),
                              mock(Http1ConnectionListener.class),
                              validateHeaders);
    }

    private static Http1ServerResponse createResponse(DataWriter dataWriter,
                                                      Method method,
                                                      ContentEncodingContext contentEncodingContext,
                                                      ListenerConfig listenerConfig,
                                                      ServerRequestHeaders requestHeaders,
                                                      Http1ConnectionListener sendListener,
                                                      boolean validateHeaders) {
        Http1ServerRequest request = mock(Http1ServerRequest.class);
        HttpPrologue prologue = mock(HttpPrologue.class);
        when(prologue.method()).thenReturn(method);
        when(request.headers()).thenReturn(requestHeaders);
        when(request.prologue()).thenReturn(prologue);

        ListenerContext listenerContext = mock(ListenerContext.class);
        when(listenerContext.contentEncodingContext()).thenReturn(contentEncodingContext);
        when(listenerContext.mediaContext()).thenReturn(MediaContext.create());
        when(listenerContext.config()).thenReturn(listenerConfig);

        ConnectionContext ctx = mock(ConnectionContext.class);
        when(ctx.listenerContext()).thenReturn(listenerContext);

        return new Http1ServerResponse(ctx,
                                       sendListener,
                                       dataWriter,
                                       request,
                                       true,
                                       validateHeaders);
    }

    private enum FirstWrite {
        DIRECT,
        BUFFERED,
        HEADERS,
        CLOSE,
        UPGRADE;

        void send(Http1ServerResponse response) throws IOException {
            switch (this) {
            case DIRECT -> response.send(new byte[] {'x'});
            case BUFFERED -> {
                try (var output = response.outputStream()) {
                    output.write('x');
                }
                response.commit();
            }
            case HEADERS -> {
                response.outputStream();
                response.flushHeaders();
            }
            case CLOSE -> {
                response.contentLength(1);
                try (var output = response.outputStream()) {
                    output.write('x');
                }
            }
            case UPGRADE -> response.sendSwitchingProtocols(WritableHeaders.create());
            }
        }
    }
}
