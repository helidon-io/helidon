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

package io.helidon.webclient.http1;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.io.UncheckedIOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.InflaterInputStream;

import io.helidon.common.GenericType;
import io.helidon.common.Size;
import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.context.Context;
import io.helidon.common.socket.HelidonSocket;
import io.helidon.common.socket.PeerInfo;
import io.helidon.config.Config;
import io.helidon.http.ClientRequestHeaders;
import io.helidon.http.ClientResponseHeaders;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.Headers;
import io.helidon.http.HttpTransportObserver;
import io.helidon.http.HttpTransportObserver.ConnectionObservation;
import io.helidon.http.HttpTransportObserver.ConnectionOutcome;
import io.helidon.http.HttpTransportObserver.Direction;
import io.helidon.http.HttpTransportObserver.HandshakeObservation;
import io.helidon.http.HttpTransportObserver.Initiator;
import io.helidon.http.HttpTransportObserver.StreamObservation;
import io.helidon.http.HttpTransportObserver.StreamOutcome;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http1.Http1ConnectionListener;
import io.helidon.http.media.EntityReader;
import io.helidon.http.media.MediaContext;
import io.helidon.http.media.MediaSupport;
import io.helidon.http.media.ReadableEntity;
import io.helidon.http.media.multipart.MultiPart;
import io.helidon.http.media.multipart.MultiPartSupport;
import io.helidon.webclient.api.ClientConnection;
import io.helidon.webclient.api.ClientUri;
import io.helidon.webclient.api.HttpClientConfig;
import io.helidon.webclient.api.HttpTransportObserverSupport.ConnectionObservationContext;
import io.helidon.webclient.api.WebClientServiceRequest;
import io.helidon.webclient.api.WebClientServiceResponse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static io.helidon.common.testing.http.junit5.HttpHeaderMatcher.hasHeader;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.junit.jupiter.api.Assertions.assertThrows;

class Http1ClientResponseImplTest {
    private static final String MULTIPART_BOUNDARY = "test-boundary";
    private static final String MULTIPART_CONTENT_TYPE = "multipart/form-data; boundary=" + MULTIPART_BOUNDARY;
    private static final String MULTIPART_PAYLOAD = "--" + MULTIPART_BOUNDARY + "\r\n"
            + "Content-Disposition: form-data; name=part\r\n"
            + "Content-Type: text/plain\r\n\r\n"
            + "OK\r\n"
            + "--" + MULTIPART_BOUNDARY + "--\r\n";
    private static final String MULTIPART_CHUNK = Integer.toHexString(MULTIPART_PAYLOAD.length())
            + "\r\n" + MULTIPART_PAYLOAD + "\r\n";
    private static final MediaContext MULTIPART_CONTEXT = MediaContext.builder()
            .mediaSupportsDiscoverServices(false)
            .addMediaSupport(MultiPartSupport.create(Config.empty()))
            .build();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interleavedEntityReadersKeepIndependentStagedBytes(boolean repeatedEntity) throws IOException {
        byte[] content = ("a".repeat(512)
                + "b".repeat(512)
                + "c".repeat(512)
                + "d".repeat(512)
                + "e".repeat(512)).getBytes(StandardCharsets.UTF_8);
        var connection = new TestConnection();
        var response = response(contentLengthHeaders(content.length), new ByteArrayInputStream(content), connection);
        var firstEntity = response.entity();
        var secondEntity = repeatedEntity ? response.entity() : firstEntity.copy(() -> { });
        InputStream first = firstEntity.inputStream();
        InputStream second = secondEntity.inputStream();
        byte[] target = new byte[512];

        assertThat(first.read(), is((int) 'a'));
        assertThat(second.read(target), is(target.length));
        assertThat(target, is("b".repeat(512).getBytes(StandardCharsets.UTF_8)));
        assertThat(second.read(target), is(target.length));
        assertThat(target, is("c".repeat(512).getBytes(StandardCharsets.UTF_8)));
        assertThat(first.readNBytes(511), is("a".repeat(511).getBytes(StandardCharsets.UTF_8)));

        // The first reader refills while the second still retains its consumed old cursor.
        assertThat(first.read(), is((int) 'd'));
        assertThat(second.read(), is((int) 'e'));
        assertThat(first.readNBytes(511), is("d".repeat(511).getBytes(StandardCharsets.UTF_8)));
        assertThat(second.readNBytes(511), is("e".repeat(511).getBytes(StandardCharsets.UTF_8)));
        assertThat(first.read(), is(-1));
        response.close();
        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @Test
    void preservesOutstandingStagingWhenAnotherReaderCompletesResponse() throws IOException {
        byte[] content = ("a".repeat(512) + "b".repeat(512)).getBytes(StandardCharsets.UTF_8);
        var connection = new TestConnection();
        var response = response(contentLengthHeaders(content.length), new ByteArrayInputStream(content), connection);
        InputStream first = response.entity().inputStream();
        InputStream second = response.entity().inputStream();

        assertThat(first.read(), is((int) 'a'));
        assertThat(second.readNBytes(512), is("b".repeat(512).getBytes(StandardCharsets.UTF_8)));
        assertThat(second.read(), is(-1));
        assertThat(connection.releaseCount(), is(1));
        assertThat(first.readNBytes(511), is("a".repeat(511).getBytes(StandardCharsets.UTF_8)));
        assertThat(assertThrows(IllegalStateException.class, first::read).getMessage(), is("Response is closed"));
        response.close();
        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @Test
    void boundsStagingReadsAcrossSizeChangesPartialReadsAndZeroProgress() throws IOException {
        byte[] content = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789+-".getBytes(StandardCharsets.UTF_8);
        var requestedLengths = new ArrayList<Integer>();
        var source = new ByteArrayInputStream(content) {
            private boolean zeroReturned;

            @Override
            public int read(byte[] bytes, int offset, int length) {
                requestedLengths.add(length);
                if (!zeroReturned) {
                    zeroReturned = true;
                    return 0;
                }
                return super.read(bytes, offset, Math.min(length, 7));
            }
        };
        var connection = new TestConnection();
        var response = response(contentLengthHeaders(content.length), source, connection);
        InputStream stream = response.inputStream();
        byte[] target = new byte[65536];

        assertThat(stream.read(target, 0, 0), is(0));
        assertThat(requestedLengths, is(List.of()));
        assertThat(stream.read(target, 0, 64), is(0));
        int position = 0;
        for (int length : new int[] {1, 64, 512, 8192, 65536, 64}) {
            int count = Math.min(length, 7);
            assertThat(stream.read(target, 0, length), is(count));
            assertThat(Arrays.copyOf(target, count), is(Arrays.copyOfRange(content, position, position + count)));
            position += count;
        }
        stream.close();
        response.close();

        assertThat(requestedLengths, is(List.of(64, 1, 64, 512, 8192, 8192, 64, 1)));
        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void keepsCloseProbeAtOneByteAfterAnEightKiBLease(int remaining) throws IOException {
        byte[] content = new byte[8192 + remaining];
        Arrays.fill(content, (byte) 'x');
        var requestedLengths = new ArrayList<Integer>();
        var source = new ByteArrayInputStream(content) {
            @Override
            public int read(byte[] bytes, int offset, int length) {
                requestedLengths.add(length);
                return super.read(bytes, offset, length);
            }
        };
        var connection = new TestConnection();
        var response = response(contentLengthHeaders(content.length), source, connection);
        InputStream stream = response.inputStream();

        assertThat(stream.read(new byte[65536]), is(8192));
        stream.close();
        response.close();

        assertThat(requestedLengths, is(List.of(8192, 1)));
        assertThat(connection.releaseCount(), is(remaining == 0 ? 1 : 0));
        assertThat(connection.closeCount(), is(remaining == 0 ? 0 : 1));
        if (remaining == 1) {
            assertThat(stream.read(), is((int) 'x'));
            assertThrows(IllegalStateException.class, stream::read);
        }
    }

    @Test
    void stagedReadFailurePreservesOutstandingBytesAndCleanupFailures() throws IOException {
        var readFailure = new IOException("read failed");
        var decoderCloseFailure = new IOException("decoder close failed");
        var connectionCloseFailure = new IllegalStateException("connection close failed");
        var decoderCloses = new AtomicInteger();
        var source = new ByteArrayInputStream("data".getBytes(StandardCharsets.UTF_8)) {
            @Override
            public int read(byte[] bytes, int offset, int length) {
                if (available() == 0) {
                    throw new UncheckedIOException(readFailure);
                }
                return super.read(bytes, offset, length);
            }

            @Override
            public void close() throws IOException {
                decoderCloses.incrementAndGet();
                throw decoderCloseFailure;
            }
        };
        var connection = new TestConnection(DataReader.create(() -> null), connectionCloseFailure);
        var response = response(contentLengthHeaders(), source, connection);
        InputStream first = response.entity().inputStream();
        InputStream second = response.entity().inputStream();

        assertThat(first.read(), is((int) 'd'));
        var failure = assertThrows(UncheckedIOException.class, second::read);

        assertThat(failure.getCause(), sameInstance(readFailure));
        assertThat(failure.getSuppressed().length, is(2));
        assertThat(failure.getSuppressed()[0], sameInstance(connectionCloseFailure));
        assertThat(failure.getSuppressed()[1], sameInstance(decoderCloseFailure));
        assertThat(first.readNBytes(3), is("ata".getBytes(StandardCharsets.UTF_8)));
        assertThat(assertThrows(IllegalStateException.class, first::read).getCause(), sameInstance(failure));
        response.close();
        assertThat(decoderCloses.get(), is(1));
        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @Test
    void exactChunkedReadThenCloseConsumesAdvertisedTrailers() throws IOException {
        var connection = new TestConnection(dataReader("4\r\ndata\r\n0\r\nX-Result: done\r\n\r\n"));
        var source = new Http1CallChainBase.ChunkedInputStream(connection,
                                                             connection.reader(),
                                                             new CompletableFuture<>(),
                                                             new AtomicReference<>(),
                                                             new Http1ConnectionListener() { },
                                                             null);
        var headers = WritableHeaders.create();
        headers.add(HeaderValues.TRANSFER_ENCODING_CHUNKED);
        headers.add(HeaderNames.TRAILER, "X-Result");
        var response = response(ClientResponseHeaders.create(headers), source, connection);

        try (InputStream stream = response.inputStream()) {
            assertThat(stream.readNBytes(4), is("data".getBytes(StandardCharsets.UTF_8)));
            assertThat(connection.releaseCount(), is(0));
        }

        assertThat(response.trailers().get(HeaderNames.create("X-Result")).get(), is("done"));
        assertThat(connection.reader().available(), is(0));
        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @ParameterizedTest(name = "split={0}, advertised={1}")
    @CsvSource({"false, true", "true, true", "false, false", "true, false"})
    void lazyReaderCloseCompletesChunkedTrailersAndReleasesConnection(boolean split, boolean advertised) throws IOException {
        String chunk = "2\r\nOK\r\n";
        String trailers = "0\r\nX-Test: value\r\n\r\n";
        var fragments = (split ? List.of(chunk, trailers) : List.of(chunk + trailers)).iterator();
        var connection = new TestConnection(DataReader.create(() -> fragments.next().getBytes(StandardCharsets.US_ASCII)));
        try (var response = chunkedResponse(connection, advertised, Http1ClientProtocolConfig.create(), lazyReaderContext())) {
            try (FilterInputStream lazy = response.as(FilterInputStream.class)) {
                assertThat(lazy.readNBytes(2), is("OK".getBytes(StandardCharsets.US_ASCII)));
                assertThat("Separate framing is still pending before close", fragments.hasNext(), is(split));
                assertThat("Response remains owned before the lazy result closes", connection.releaseCount(), is(0));
            }
            assertThat(response.trailers(), hasHeader(HeaderNames.create("X-Test"), "value"));
            assertThat(connection.reader().available(), is(0));
            assertThat("Complete terminal framing permits reuse", connection.releaseCount(), is(1));
            assertThat(connection.closeCount(), is(0));
        }
        assertThat(connection.releaseCount(), is(1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "extra\r\n"})
    void fullMultipartIterationCompletesFixedLengthCopy(String epilogue) {
        String body = MULTIPART_PAYLOAD + epilogue;
        var connection = new TestConnection(bufferedReaderWithoutFurtherReads(body));
        var headers = ClientResponseHeaders.create(WritableHeaders.create()
                .set(HeaderNames.CONTENT_TYPE, MULTIPART_CONTENT_TYPE)
                .set(HeaderNames.CONTENT_LENGTH, Integer.toString(body.length())));
        var completions = new AtomicInteger();
        try (var response = networkResponse(connection,
                                            new TestServiceRequest(Method.GET),
                                            headers,
                                            headers,
                                            Http1ClientProtocolConfig.create(),
                                            MULTIPART_CONTEXT)) {
            var copy = response.entity().copy(completions::incrementAndGet);
            try (MultiPart parts = copy.as(MultiPart.class)) {
                assertThat(parts.next().as(String.class), is("OK"));
                assertThat(completions.get(), is(0));
                assertThat(parts.hasNext(), is(false));
                assertThat(copy.consumed(), is(true));
                assertThat(completions.get(), is(1));
                assertThat(connection.releaseCount(), is(1));
            }
        }
        assertThat("Repeated close preserves single completion", completions.get(), is(1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "extra\r\n"})
    void fullMultipartIterationReadsAdvertisedChunkedTrailersFromNextFragment(String epilogue) {
        String body = MULTIPART_PAYLOAD + epilogue;
        String chunk = Integer.toHexString(body.length()) + "\r\n" + body + "\r\n";
        var fragments = List.of(chunk, "0\r\nX-Test: value\r\n\r\n");
        var reads = new AtomicInteger();
        DataReader reader = DataReader.create(() -> {
            int index = reads.getAndIncrement();
            return index < fragments.size() ? fragments.get(index).getBytes(StandardCharsets.US_ASCII) : null;
        });
        var connection = new TestConnection(reader);
        try (var response = chunkedResponse(connection,
                                            advertisedMultipartTrailers(),
                                            Http1ClientProtocolConfig.create(),
                                            MULTIPART_CONTEXT);
             MultiPart parts = response.as(MultiPart.class)) {
            assertThat(parts.next().as(String.class), is("OK"));
            assertThat("The terminal chunk remains unread until multipart iteration ends", reads.get(), is(1));
            assertThat(parts.hasNext(), is(false));
            assertThat(response.trailers(), hasHeader(HeaderNames.create("X-Test"), "value"));
            assertThat(reads.get(), is(fragments.size()));
            assertThat(connection.releaseCount(), is(1));
            assertThat(connection.closeCount(), is(0));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fullMultipartIterationReadsSeparateFinalChunkWithoutTrailerHeader(boolean withTrailer) {
        var reads = new AtomicInteger();
        String terminal = withTrailer ? "0\r\nX-Test: done\r\n\r\n" : "0\r\n\r\n";
        var connection = new TestConnection(DataReader.create(() -> switch (reads.getAndIncrement()) {
            case 0 -> MULTIPART_CHUNK.getBytes(StandardCharsets.US_ASCII);
            case 1 -> terminal.getBytes(StandardCharsets.US_ASCII);
            default -> throw new AssertionError("Read past the final chunk");
        }));
        try (var response = chunkedResponse(connection,
                                            multipartHeaders(false),
                                            Http1ClientProtocolConfig.create(),
                                            MULTIPART_CONTEXT);
             MultiPart parts = response.as(MultiPart.class)) {
            assertThat(parts.next().as(String.class), is("OK"));
            assertThat("Only the payload chunk has arrived", reads.get(), is(1));
            assertThat(parts.hasNext(), is(false));
            if (withTrailer) {
                assertThat(response.trailers(), hasHeader(HeaderNames.create("X-Test"), "done"));
            } else {
                assertThat(response.trailers().size(), is(0));
            }
            assertThat("The connection is available for reuse", connection.releaseCount(), is(1));
            assertThat(connection.closeCount(), is(0));
            assertThat(reads.get(), is(2));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fullMultipartIterationFinishesTrailersBeforeServiceCallbackClosesResponse(boolean split) {
        String trailers = "0\r\nX-Test: value\r\n\r\n";
        var fragments = (split ? List.of(MULTIPART_CHUNK, trailers) : List.of(MULTIPART_CHUNK + trailers)).iterator();
        var connection = new TestConnection(DataReader.create(() -> fragments.next().getBytes(StandardCharsets.US_ASCII)));
        var request = new TestServiceRequest(Method.GET);
        var headers = advertisedMultipartTrailers();
        try (var response = networkResponse(connection,
                                            request,
                                            headers,
                                            headers,
                                            Http1ClientProtocolConfig.create(),
                                            MULTIPART_CONTEXT);
             MultiPart parts = response.as(MultiPart.class)) {
            var callback = request.whenComplete().thenApply(ignored -> {
                int releases = connection.releaseCount();
                response.close();
                return releases;
            }).toCompletableFuture();

            assertThat(parts.next().as(String.class), is("OK"));
            assertThat(callback.isDone(), is(false));
            assertThat(parts.hasNext(), is(false));
            assertThat("Connection released before service completion", callback.getNow(-1), is(1));
            assertThat(response.trailers(), hasHeader(HeaderNames.create("X-Test"), "value"));
            assertThat(connection.releaseCount(), is(1));
            assertThat(connection.closeCount(), is(0));
        }
    }

    @ParameterizedTest(name = "{0}, advertised={1}")
    @MethodSource("multipartBodies")
    void fullMultipartIterationReadsTrailersOnlyAfterConsumingWireEntity(MultipartBody body, boolean advertised)
            throws IOException {
        String trailers = "0\r\nX-Test: value\r\n\r\n";
        List<String> fragments = switch (body) {
            case REPLACEMENT -> List.of();
            case REPLACEMENT_AFTER_PREFIX -> List.of("1\r\nX\r\n");
            case REPLACEMENT_WITH_BUFFERED_TRAILERS -> List.of("1\r\nX\r\n" + trailers);
            case REPLACEMENT_WITH_EMPTY_WIRE_BODY -> List.of(trailers);
            case FORWARDING -> List.of(MULTIPART_CHUNK, trailers);
            case PREBUFFERED_WITH_DELAYED_TRAILERS -> List.of(MULTIPART_CHUNK);
            case PREBUFFERED_WITH_BUFFERED_TRAILERS -> List.of(MULTIPART_CHUNK + trailers);
        };
        var reads = new AtomicInteger();
        DataReader reader = DataReader.create(() -> {
            int next = reads.getAndIncrement();
            if (next >= fragments.size()) {
                throw new AssertionError("Unexpected transport read for " + body);
            }
            return fragments.get(next).getBytes(StandardCharsets.US_ASCII);
        });
        if (body == MultipartBody.REPLACEMENT_WITH_EMPTY_WIRE_BODY) {
            reader.pullData();
        }
        var connection = new TestConnection(reader);
        var serviceRequest = new TestServiceRequest(Method.GET);
        var wireHeaders = multipartHeaders(advertised);
        var serviceResponse = Http1CallChainBase.createServiceResponse(
                new Http1ClientImpl(null, Http1ClientConfig.builder().buildPrototype()),
                serviceRequest,
                connection,
                Status.OK_200,
                wireHeaders,
                new CompletableFuture<>(),
                null);
        InputStream original = serviceResponse.inputStream().orElseThrow();
        if (body == MultipartBody.REPLACEMENT_AFTER_PREFIX || body == MultipartBody.REPLACEMENT_WITH_BUFFERED_TRAILERS) {
            assertThat(original.read(), is((int) 'X'));
        }
        var responseHeaders = wireHeaders;
        InputStream entityStream = switch (body) {
            case REPLACEMENT, REPLACEMENT_AFTER_PREFIX, REPLACEMENT_WITH_BUFFERED_TRAILERS, REPLACEMENT_WITH_EMPTY_WIRE_BODY -> {
                responseHeaders = ClientResponseHeaders.create(WritableHeaders.create()
                        .set(HeaderNames.CONTENT_TYPE, MULTIPART_CONTENT_TYPE)
                        .set(HeaderNames.CONTENT_LENGTH, Integer.toString(MULTIPART_PAYLOAD.length())));
                yield new ByteArrayInputStream(MULTIPART_PAYLOAD.getBytes(StandardCharsets.US_ASCII)) {
                    @Override
                    public int read(byte[] bytes, int offset, int length) {
                        if (length > 0 && available() == 0) {
                            throw new AssertionError("Read past the replacement's closing multipart delimiter");
                        }
                        return super.read(bytes, offset, length);
                    }
                };
            }
            case FORWARDING -> original;
            case PREBUFFERED_WITH_DELAYED_TRAILERS, PREBUFFERED_WITH_BUFFERED_TRAILERS -> {
                byte[] prefetched = original.readNBytes(MULTIPART_PAYLOAD.length());
                assertThat(new String(prefetched, StandardCharsets.US_ASCII), is(MULTIPART_PAYLOAD));
                yield new SequenceInputStream(new ByteArrayInputStream(prefetched), original);
            }
        };
        boolean expectTrailers = body == MultipartBody.FORWARDING
                || body == MultipartBody.PREBUFFERED_WITH_BUFFERED_TRAILERS
                || body == MultipartBody.REPLACEMENT_WITH_BUFFERED_TRAILERS
                || body == MultipartBody.REPLACEMENT_WITH_EMPTY_WIRE_BODY;
        var representationCloses = new AtomicInteger();
        var representation = new FilterInputStream(entityStream) {
            @Override
            public void close() throws IOException {
                representationCloses.incrementAndGet();
                super.close();
            }
        };
        var complete = new CompletableFuture<Void>();
        try (var response = new Http1ClientResponseImpl(HttpClientConfig.builder().build(),
                                                        Http1ClientProtocolConfig.create(),
                                                        Status.OK_200,
                                                        Method.GET,
                                                        serviceRequest.headers(),
                                                        responseHeaders,
                                                        (ClientConnection) serviceResponse.connection(),
                                                        representation,
                                                        MULTIPART_CONTEXT,
                                                        ClientUri.create(URI.create("http://localhost/test")),
                                                        complete,
                                                        serviceResponse,
                                                        null);
             MultiPart parts = response.as(MultiPart.class)) {
            assertThat(parts.next().as(String.class), is("OK"));
            assertThat(parts.hasNext(), is(false));
            assertThat("Full MIME iteration completes the response", complete.isDone(), is(true));
            if (expectTrailers) {
                assertThat(response.trailers(), hasHeader(HeaderNames.create("X-Test"), "value"));
            } else {
                assertThat("Completing the multipart body leaves delayed trailers unread", response.trailers().size(), is(0));
            }
        }
        assertThat(reads.get(), is(fragments.size()));
        assertThat(representationCloses.get(), is(1));
        assertThat(connection.closeCount(), is(expectTrailers ? 0 : 1));
        assertThat(connection.releaseCount(), is(expectTrailers ? 1 : 0));
    }

    @ParameterizedTest
    @CsvSource({"GET, ''", "GET, 'chunked, gzip'", "CONNECT, chunked"})
    void fullMultipartIterationUsesWireFramingForTrailerCompletion(String method, String transferEncoding) {
        var connection = new TestConnection(bufferedReaderWithoutFurtherReads(MULTIPART_PAYLOAD));
        var wireHeaders = WritableHeaders.create();
        if (!transferEncoding.isEmpty()) {
            wireHeaders.add(HeaderNames.TRANSFER_ENCODING, transferEncoding);
            wireHeaders.add(HeaderNames.TRAILER, "X-Test");
        }
        try (var response = networkResponse(connection,
                                            new TestServiceRequest(Method.create(method)),
                                            ClientResponseHeaders.create(wireHeaders),
                                            advertisedMultipartTrailers(),
                                            Http1ClientProtocolConfig.create(),
                                            MULTIPART_CONTEXT);
             MultiPart parts = response.as(MultiPart.class)) {
            assertThat(parts.next().as(String.class), is("OK"));
            assertThat(parts.hasNext(), is(false));
            assertThat("Non-chunked wire framing retires the connection on multipart completion",
                       connection.closeCount(), is(1));
            assertThat(connection.releaseCount(), is(0));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "epi"})
    void fullMultipartIterationRetiresChunkedResponseWithUnreadEpilogue(String bufferedSuffix) {
        // Some or all of the epilogue is still on the wire.
        String prefix = Integer.toHexString(MULTIPART_PAYLOAD.length() + "epilogue".length())
                + "\r\n" + MULTIPART_PAYLOAD + bufferedSuffix;
        var connection = new TestConnection(bufferedReaderWithoutFurtherReads(prefix));
        try (var response = chunkedResponse(connection,
                                            advertisedMultipartTrailers(),
                                            Http1ClientProtocolConfig.create(),
                                            MULTIPART_CONTEXT);
             MultiPart parts = response.as(MultiPart.class)) {
            assertThat(parts.next().as(String.class), is("OK"));
            assertThat(parts.hasNext(), is(false));
            assertThat("Closing before terminal framing arrives retires the connection", connection.releaseCount(), is(0));
            assertThat(connection.closeCount(), is(1));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fullMultipartIterationRetiresChunkedResponseBeforeReadingNextChunkPayload(boolean advertised) {
        var reads = new AtomicInteger();
        DataReader reader = DataReader.create(() -> switch (reads.getAndIncrement()) {
            case 0 -> MULTIPART_CHUNK.getBytes(StandardCharsets.US_ASCII);
            case 1 -> "8\r\n".getBytes(StandardCharsets.US_ASCII);
            default -> throw new AssertionError("Multipart completion must not read the next chunk payload");
        });
        var connection = new TestConnection(reader);
        try (var response = chunkedResponse(connection,
                                            multipartHeaders(advertised),
                                            Http1ClientProtocolConfig.create(),
                                            MULTIPART_CONTEXT);
             MultiPart parts = response.as(MultiPart.class)) {
            assertThat(parts.next().as(String.class), is("OK"));
            assertThat("The next chunk header is in a separate fragment", reads.get(), is(1));
            assertThat(parts.hasNext(), is(false));
            assertThat("Multipart completion reads only the next chunk size", reads.get(), is(2));
            assertThat("Multipart completion retires the connection", connection.closeCount(), is(1));
        }
        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @ParameterizedTest(name = "truncated={0}, observed={1}")
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void fullMultipartIterationRetiresChunkedResponseWhenNextChunkSizeIsInvalid(boolean truncated, boolean observed) {
        var reads = new AtomicInteger();
        DataReader reader = DataReader.create(() -> switch (reads.getAndIncrement()) {
            case 0 -> MULTIPART_CHUNK.getBytes(StandardCharsets.US_ASCII);
            case 1 -> (truncated ? "0\r" : "invalid\r\n").getBytes(StandardCharsets.US_ASCII);
            case 2 -> {
                if (truncated) {
                    yield null;
                }
                throw new AssertionError("Multipart completion read past the invalid size line");
            }
            default -> throw new AssertionError("Multipart completion read past the truncated size line");
        });
        var connection = new TestConnection(reader);
        var transport = new TestConnectionObservation();
        if (observed) {
            connection.httpTransportObserver((_, _, _) -> transport);
        }
        try (var response = chunkedResponse(connection,
                                            advertisedMultipartTrailers(),
                                            Http1ClientProtocolConfig.create(),
                                            MULTIPART_CONTEXT);
             MultiPart parts = response.as(MultiPart.class)) {
            assertThat(parts.next().as(String.class), is("OK"));
            assertThat("The next chunk header is in a separate fragment", reads.get(), is(1));
            Class<? extends RuntimeException> expectedFailure = truncated
                    ? DataReader.InsufficientDataAvailableException.class
                    : IllegalArgumentException.class;
            assertThrows(expectedFailure, parts::hasNext);
            assertThat("Invalid chunk framing retires the connection", connection.closeCount(), is(1));
        }
        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
        assertThat(transport.streamOutcomes, is(observed ? List.of(StreamOutcome.ERROR) : List.of()));
        assertThat(transport.connectionOutcomes, is(observed ? List.of(ConnectionOutcome.ERROR) : List.of()));
    }

    @Test
    void explicitMultipartCloseDoesNotWaitForNextChunk() {
        var connection = new TestConnection(bufferedReaderWithoutFurtherReads(MULTIPART_CHUNK));
        try (var response = chunkedResponse(connection,
                                            advertisedMultipartTrailers(),
                                            Http1ClientProtocolConfig.create(),
                                            MULTIPART_CONTEXT)) {
            try (MultiPart parts = response.as(MultiPart.class)) {
                assertThat(parts.next().as(String.class), is("OK"));
            }
            assertThat(connection.closeCount(), is(1));
            assertThat(connection.releaseCount(), is(0));
        }
    }

    @Test
    void lazyReaderClosePropagatesFinalChunkTimeout() throws IOException {
        var timeout = new UncheckedIOException(new SocketTimeoutException("Waiting for the final chunk"));
        var reads = new AtomicInteger();
        var connection = new TestConnection(DataReader.create(() -> switch (reads.getAndIncrement()) {
            case 0 -> "2\r\nOK\r\n".getBytes(StandardCharsets.US_ASCII);
            case 1 -> throw timeout;
            default -> throw new AssertionError("Retried the timed-out read");
        }));
        try (var response = chunkedResponse(connection, true, Http1ClientProtocolConfig.create(), lazyReaderContext())) {
            try (FilterInputStream lazy = response.as(FilterInputStream.class)) {
                assertThat(lazy.readNBytes(2), is("OK".getBytes(StandardCharsets.US_ASCII)));
                assertThat(assertThrows(UncheckedIOException.class, lazy::close), sameInstance(timeout));
            }
        }
        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"3\r\nOK", "2\r\nOK\r\n1\r\n"})
    void lazyReaderCloseDoesNotReadRemainingChunkPayload(String prefix) throws IOException {
        var connection = new TestConnection(bufferedReaderWithoutFurtherReads(prefix));
        try (var response = chunkedResponse(connection, true, Http1ClientProtocolConfig.create(), lazyReaderContext())) {
            try (FilterInputStream lazy = response.as(FilterInputStream.class)) {
                assertThat(lazy.readNBytes(2), is("OK".getBytes(StandardCharsets.US_ASCII)));
                assertThat(connection.releaseCount(), is(0));
                assertThat(connection.closeCount(), is(0));
            }
            assertThat("Unread payload prevents reuse", connection.releaseCount(), is(0));
            assertThat("Lazy cleanup retires the connection without reading more payload",
                       connection.closeCount(), is(1));
        }
        assertThat(connection.closeCount(), is(1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"data", "da", ""})
    void lazyReaderCloseDiscardsFixedLengthInputBeforeDrainingDecorator(String buffered) throws IOException {
        var connection = new TestConnection(bufferedReaderWithoutFurtherReads(buffered));
        var serviceRequest = new TestServiceRequest(Method.GET);
        var headers = contentLengthHeaders();
        var serviceResponse = Http1CallChainBase.createServiceResponse(
                new Http1ClientImpl(null, Http1ClientConfig.builder().buildPrototype()),
                serviceRequest,
                connection,
                Status.OK_200,
                headers,
                new CompletableFuture<>(),
                null);
        var decoratorCloses = new AtomicInteger();
        InputStream decorated = new FilterInputStream(serviceResponse.inputStream().orElseThrow()) {
            @Override
            public void close() throws IOException {
                decoratorCloses.incrementAndGet();
                assertThat("The connection is retired before decorator cleanup", connection.closeCount(), is(1));
                assertThat("The decorator retains no pooled connection", connection.releaseCount(), is(0));
                assertThat("Discarded wire input is exhausted before decorator cleanup", in.read(), is(-1));
                super.close();
            }
        };
        var completed = new CompletableFuture<Void>();
        try (var response = new Http1ClientResponseImpl(HttpClientConfig.builder().build(),
                                                        Http1ClientProtocolConfig.create(),
                                                        Status.OK_200,
                                                        Method.GET,
                                                        serviceRequest.headers(),
                                                        headers,
                                                        (ClientConnection) serviceResponse.connection(),
                                                        decorated,
                                                        lazyReaderContext(),
                                                        ClientUri.create(URI.create("http://localhost/test")),
                                                        completed,
                                                        serviceResponse,
                                                        null)) {
            try (FilterInputStream _ = response.as(FilterInputStream.class)) {
                assertThat("An untouched lazy reader retains the response", completed.isDone(), is(false));
            }
            assertThat(completed.isDone(), is(true));
            assertThat("Unread fixed-length response is retired", connection.closeCount(), is(1));
            assertThat("The connection is never returned to the pool", connection.releaseCount(), is(0));
        }
        assertThat(decoratorCloses.get(), is(1));
        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closingUniteratedCloseDelimitedMultipartDiscardsWireBeforeDecoratorCleanup(boolean observed) {
        var connection = new TestConnection(DataReader.create(() -> {
            throw new AssertionError("Closing an uniterated multipart must not read from the transport");
        }));
        if (observed) {
            connection.httpTransportObserver((_, _, _) -> new TestConnectionObservation());
        }
        var observation = Http1TransportObservation.open(connection);
        var serviceRequest = new TestServiceRequest(Method.GET);
        var headers = ClientResponseHeaders.create(WritableHeaders.create()
                .set(HeaderNames.CONTENT_TYPE, "multipart/form-data; boundary=test-boundary"));
        var serviceResponse = Http1CallChainBase.createServiceResponse(
                new Http1ClientImpl(null, Http1ClientConfig.builder().buildPrototype()),
                serviceRequest,
                connection,
                Status.OK_200,
                headers,
                new CompletableFuture<>(),
                observation);
        var decoratorCloses = new AtomicInteger();
        InputStream decorated = new FilterInputStream(serviceResponse.inputStream().orElseThrow()) {
            @Override
            public void close() throws IOException {
                decoratorCloses.incrementAndGet();
                assertThat("The decorator sees EOF on the discarded wire input",
                           in.transferTo(OutputStream.nullOutputStream()), is(0L));
                super.close();
            }
        };
        var context = MediaContext.builder()
                .mediaSupportsDiscoverServices(false)
                .addMediaSupport(MultiPartSupport.create(Config.empty()))
                .build();
        var completed = new CompletableFuture<Void>();
        try (var response = new Http1ClientResponseImpl(HttpClientConfig.builder().build(),
                                                        Http1ClientProtocolConfig.create(),
                                                        Status.OK_200,
                                                        Method.GET,
                                                        serviceRequest.headers(),
                                                        headers,
                                                        connection,
                                                        decorated,
                                                        context,
                                                        ClientUri.create(URI.create("http://localhost/test")),
                                                        completed,
                                                        serviceResponse,
                                                        observation);
             MultiPart parts = response.as(MultiPart.class)) {
            assertThat("Creating a lazy multipart retains the response", completed.isDone(), is(false));
            parts.close();
            assertThat("Closing the multipart completes the response", completed.isDone(), is(true));
        }
        assertThat(decoratorCloses.get(), is(1));
        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @Test
    void trailerFailurePreservesOutstandingStagingAndRetiresConnection() throws IOException {
        var connection = new TestConnection(dataReader("X-Result: done\r\n\r\nunexpected"));
        var decoderCloses = new AtomicInteger();
        var source = new ByteArrayInputStream("a".repeat(512).getBytes(StandardCharsets.UTF_8)) {
            @Override
            public void close() {
                decoderCloses.incrementAndGet();
            }
        };
        var headers = WritableHeaders.create();
        headers.add(HeaderValues.TRANSFER_ENCODING_CHUNKED);
        headers.add(HeaderNames.TRAILER, "X-Result");
        var response = response(ClientResponseHeaders.create(headers), source, connection);
        InputStream first = response.entity().inputStream();
        InputStream second = response.entity().inputStream();

        assertThat(first.read(), is((int) 'a'));
        var failure = assertThrows(IllegalStateException.class, second::read);

        assertThat(failure.getMessage(), is("Unexpected data after response trailers"));
        assertThat(first.readNBytes(511), is("a".repeat(511).getBytes(StandardCharsets.UTF_8)));
        assertThat(assertThrows(IllegalStateException.class, first::read).getCause(), sameInstance(failure));
        response.close();
        assertThat(decoderCloses.get(), is(1));
        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void decodedBufferLimitStillCountsAcrossStagingLeases(boolean gzip) throws IOException {
        var decoderCloses = new AtomicInteger();
        InputStream decoder = decoder(gzip, false, decoderCloses::incrementAndGet, "a".repeat(16384));
        var connection = new TestConnection();
        var protocolConfig = Http1ClientProtocolConfig.builder()
                .maxBufferedEntitySize(Size.create(8192))
                .build();
        var response = response(contentLengthHeaders(), decoder, connection, protocolConfig);

        var failure = assertThrows(IllegalStateException.class, () -> response.entity().buffer());

        assertThat(failure.getMessage(), is("Maximum buffered entity length exceeded"));
        assertThat(decoderCloses.get(), is(1));
        assertThat(assertThrows(IOException.class, decoder::read).getMessage(), is("Stream closed"));
        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closesDecoderAfterByteArrayConversion(boolean gzip) throws IOException {
        InputStream decoder = decoder(gzip, false, () -> { });
        TestConnection connection = new TestConnection();
        Http1ClientResponseImpl response = response(contentLengthHeaders(), decoder, connection);

        assertThat(response.entity().as(byte[].class), is("data".getBytes(StandardCharsets.UTF_8)));

        assertThat(assertThrows(IOException.class, decoder::read).getMessage(), is("Stream closed"));
        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closesDecoderAfterByteArrayConversionFails(boolean gzip) throws IOException {
        TestConnection connection = new TestConnection();
        var transportClosesAtDecoderClose = new AtomicInteger(-1);
        InputStream decoder = decoder(gzip, true, () -> transportClosesAtDecoderClose.set(connection.closeCount()));
        Http1ClientResponseImpl response = response(contentLengthHeaders(), decoder, connection);

        assertThrows(UncheckedIOException.class, () -> response.entity().as(byte[].class));

        assertThat(assertThrows(IOException.class, decoder::read).getMessage(), is("Stream closed"));
        assertThat(transportClosesAtDecoderClose.get(), is(1));
        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void keepsLazyDecoderOpenAfterPartialRead(boolean gzip) throws IOException {
        InputStream decoder = decoder(gzip, false, () -> { });
        TestConnection connection = new TestConnection();
        Http1ClientResponseImpl response = response(contentLengthHeaders(), decoder, connection);

        InputStream entityStream = response.entity().inputStream();
        assertThat(entityStream.read(), is((int) 'd'));
        assertThat(entityStream.read(), is((int) 'a'));
        assertThat(connection.releaseCount(), is(0));
        decoder.close();
        response.close();
    }

    @Test
    void preservesReadFailureAndClosesTransportWhenDecoderCloseFails() {
        var readFailure = new IOException("read failed");
        var closeFailure = new IOException("close failed");
        var reads = new AtomicInteger();
        var connection = new TestConnection();
        var response = response(contentLengthHeaders(), new InputStream() {
            @Override
            public int read() throws IOException {
                reads.incrementAndGet();
                throw readFailure;
            }

            @Override
            public void close() throws IOException {
                throw closeFailure;
            }
        }, connection);

        var failure = assertThrows(UncheckedIOException.class, () -> response.entity().as(byte[].class));

        assertThat(failure.getCause(), sameInstance(readFailure));
        assertThat(failure.getSuppressed().length, is(1));
        assertThat(failure.getSuppressed()[0], sameInstance(closeFailure));
        assertThat(reads.get(), is(1));
        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @Test
    void propagatesReadErrorWithoutFailureCleanup() {
        var readError = new OutOfMemoryError("read failed");
        var decoderCloses = new AtomicInteger();
        var connection = new TestConnection();
        var response = response(contentLengthHeaders(), new InputStream() {
            @Override
            public int read() {
                throw readError;
            }

            @Override
            public void close() {
                decoderCloses.incrementAndGet();
            }
        }, connection);

        var failure = assertThrows(OutOfMemoryError.class, () -> response.entity().inputStream().read());

        assertThat(failure, sameInstance(readError));
        assertThat(decoderCloses.get(), is(0));
        assertThat(connection.closeCount(), is(0));
        assertThat(connection.releaseCount(), is(0));
        response.close();
    }

    @Test
    void propagatesDecoderCloseErrorDuringFailureCleanup() {
        var closeError = new OutOfMemoryError("close failed");
        var connection = new TestConnection();
        var response = response(contentLengthHeaders(), new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("read failed");
            }

            @Override
            public void close() {
                throw closeError;
            }
        }, connection);

        var failure = assertThrows(OutOfMemoryError.class, () -> response.entity().inputStream().read());

        assertThat(failure, sameInstance(closeError));
        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @Test
    void chunkedMustBeFinalTransferCoding() {
        WritableHeaders<?> headers = WritableHeaders.create();
        headers.add(HeaderValues.create(HeaderNames.TRANSFER_ENCODING, "chunked, gzip"));
        assertThat(Http1CallChainBase.isChunkedFinalTransferCoding(headers), is(false));

        headers = WritableHeaders.create();
        headers.add(HeaderValues.create(HeaderNames.TRANSFER_ENCODING, "gzip, chunked"));
        assertThat(Http1CallChainBase.isChunkedFinalTransferCoding(headers), is(true));
    }

    @Test
    void doesNotCreateEntityStreamForHeadResponseWithoutFraming() {
        WebClientServiceResponse response = serviceResponse(Method.HEAD,
                                                            Status.OK_200,
                                                            ClientResponseHeaders.create(WritableHeaders.create()));

        assertThat(response.inputStream().isEmpty(), is(true));
    }

    @Test
    void doesNotCreateEntityStreamForHeadResponseWithContentLength() {
        WebClientServiceResponse response = serviceResponse(Method.HEAD,
                                                            Status.OK_200,
                                                            contentLengthHeaders());

        assertThat(response.inputStream().isEmpty(), is(true));
    }

    @Test
    void doesNotCreateEntityStreamForNotModifiedWithoutFraming() {
        WebClientServiceResponse response = serviceResponse(Method.GET,
                                                            Status.NOT_MODIFIED_304,
                                                            ClientResponseHeaders.create(WritableHeaders.create()));

        assertThat(response.inputStream().isEmpty(), is(true));
    }

    @Test
    void doesNotCreateEntityStreamForResetContentWithoutFraming() {
        WebClientServiceResponse response = serviceResponse(Method.GET,
                                                            Status.RESET_CONTENT_205,
                                                            ClientResponseHeaders.create(WritableHeaders.create()));

        assertThat(response.inputStream().isEmpty(), is(true));
    }

    @Test
    void createsEntityStreamForUnframedGetResponse() {
        WebClientServiceResponse response = serviceResponse(Method.GET,
                                                            Status.OK_200,
                                                            ClientResponseHeaders.create(WritableHeaders.create()));

        assertThat(response.inputStream().isPresent(), is(true));
    }

    @Test
    void successfulConnectIgnoresFramingHeadersAndClosesTunnel() throws IOException {
        String tunnelData = "4\r\ndata\r\n0\r\n\r\n";
        WritableHeaders<?> headers = WritableHeaders.create();
        headers.add(HeaderValues.TRANSFER_ENCODING_CHUNKED);
        headers.add(HeaderValues.CONTENT_LENGTH_ZERO);
        ClientResponseHeaders responseHeaders = ClientResponseHeaders.create(headers);
        TestServiceRequest serviceRequest = new TestServiceRequest(Method.CONNECT);
        TestConnection connection = new TestConnection(dataReader(tunnelData));
        WebClientServiceResponse serviceResponse = Http1CallChainBase.createServiceResponse(
                new Http1ClientImpl(null, Http1ClientConfig.builder().buildPrototype()),
                serviceRequest,
                connection,
                Status.NO_CONTENT_204,
                responseHeaders,
                new CompletableFuture<>(),
                null);
        InputStream serviceStream = serviceResponse.inputStream().orElseThrow();
        Http1ClientResponseImpl response = new Http1ClientResponseImpl(HttpClientConfig.builder().build(),
                                                                       Http1ClientProtocolConfig.create(),
                                                                       Status.NO_CONTENT_204,
                                                                       Method.CONNECT,
                                                                       serviceRequest.headers(),
                                                                       responseHeaders,
                                                                       connection,
                                                                       serviceStream,
                                                                       MediaContext.create(),
                                                                       ClientUri.create(URI.create("http://localhost/test")),
                                                                       new CompletableFuture<>(),
                                                                       serviceResponse,
                                                                       null);
        InputStream tunnelStream = response.inputStream();

        byte[] actual = new byte[tunnelData.length()];
        assertThat(tunnelStream.read(actual), is(actual.length));
        assertThat(new String(actual, StandardCharsets.US_ASCII), is(tunnelData));
        response.close();
        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void closesCloseDelimitedResponseAfterEntityRead() {
        TestConnection connection = new TestConnection();
        Http1ClientResponseImpl response = response(ClientResponseHeaders.create(WritableHeaders.create()),
                                                    inputStream("data"),
                                                    connection);

        assertThat(response.entity().as(String.class), is("data"));

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void closesUnreadCloseDelimitedResponse() {
        TestConnection connection = new TestConnection();
        Http1ClientResponseImpl response = response(ClientResponseHeaders.create(WritableHeaders.create()),
                                                    inputStream("data"),
                                                    connection);

        response.close();

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void releasesNoEntityResponseWithContentLength() {
        TestConnection connection = new TestConnection();
        Http1ClientResponseImpl response = response(contentLengthHeaders(),
                                                    null,
                                                    connection);

        response.close();

        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @Test
    void closesNoEntityResponseWithUnexpectedBufferedData() {
        TestConnection connection = new TestConnection(dataReader("head"));
        Http1ClientResponseImpl response = response(ClientResponseHeaders.create(WritableHeaders.create()),
                                                    null,
                                                    connection);

        response.close();

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void releasesLengthDelimitedResponseAfterEntityRead() {
        TestConnection connection = new TestConnection();
        Http1ClientResponseImpl response = response(contentLengthHeaders(),
                                                    inputStream("data"),
                                                    connection);

        assertThat(response.entity().as(String.class), is("data"));

        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @ParameterizedTest
    @CsvSource({"64, false", "512, false", "8192, false", "64, true", "512, true", "8192, true"})
    void boundsResponseBufferAllocationsForFragmentedChunks(int fragmentSize, boolean bufferEntity) {
        String payload = "0123456789abcdef".repeat(4096);
        byte[] payloadBytes = payload.getBytes(StandardCharsets.US_ASCII);
        byte[] chunkHeader = (Integer.toHexString(payloadBytes.length) + ";test=true\r\n")
                .getBytes(StandardCharsets.US_ASCII);
        byte[] chunkEnd = "\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        int payloadFragments = payloadBytes.length / fragmentSize;
        AtomicInteger pulls = new AtomicInteger();
        DataReader reader = DataReader.create(() -> {
            int fragment = pulls.getAndIncrement();
            if (fragment == 0) {
                return chunkHeader;
            }
            if (fragment <= payloadFragments) {
                int offset = (fragment - 1) * fragmentSize;
                return Arrays.copyOfRange(payloadBytes, offset, offset + fragmentSize);
            }
            if (fragment == payloadFragments + 1) {
                return chunkEnd;
            }
            throw new AssertionError("Read beyond the final chunk");
        });
        TestConnection connection = new TestConnection(reader);
        InputStream chunked = new Http1CallChainBase.ChunkedInputStream(connection,
                                                                        reader,
                                                                        new CompletableFuture<>(),
                                                                        new AtomicReference<>(),
                                                                        new Http1ConnectionListener() {
                                                                        }, null);
        ReadBufferTrackingInputStream inputStream = new ReadBufferTrackingInputStream(chunked);
        WritableHeaders<?> headers = WritableHeaders.create();
        headers.add(HeaderValues.TRANSFER_ENCODING_CHUNKED);

        try (Http1ClientResponseImpl response = response(ClientResponseHeaders.create(headers), inputStream, connection)) {
            ReadableEntity entity = response.entity();
            if (bufferEntity) {
                entity.buffer();
            }

            assertThat(entity.as(String.class), is(payload));
            assertThat(pulls.get(), is(payloadFragments + 2));
            assertThat(inputStream.allocatedBytes(), lessThanOrEqualTo(payloadBytes.length));
        }

        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @Test
    void returnsEntityWindowWithoutPullingRemainingChunk() throws IOException {
        AtomicInteger pulls = new AtomicInteger();
        DataReader reader = DataReader.create(() -> {
            if (pulls.incrementAndGet() != 1) {
                throw new AssertionError("An entity read must return the available payload without waiting for more data");
            }
            return "7fffffff\r\nABC".getBytes(StandardCharsets.US_ASCII);
        });
        TestConnection connection = new TestConnection(reader);
        InputStream inputStream = new Http1CallChainBase.ChunkedInputStream(connection,
                                                                           reader,
                                                                           new CompletableFuture<>(),
                                                                           new AtomicReference<>(),
                                                                           new Http1ConnectionListener() {
                                                                           }, null);
        WritableHeaders<?> headers = WritableHeaders.create();
        headers.add(HeaderValues.TRANSFER_ENCODING_CHUNKED);

        try (Http1ClientResponseImpl response = response(ClientResponseHeaders.create(headers), inputStream, connection)) {
            byte[] bytes = new byte[8192];
            assertThat(response.entity().inputStream().read(bytes), is(3));
            assertThat(new String(bytes, 0, 3, StandardCharsets.US_ASCII), is("ABC"));
            assertThat(pulls.get(), is(1));
        }

        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void preservesChangingEntityReadSizes() throws IOException {
        byte[] payload = "0123456789abcdef".repeat(1024).getBytes(StandardCharsets.US_ASCII);
        ReadBufferTrackingInputStream inputStream = new ReadBufferTrackingInputStream(new ByteArrayInputStream(payload));
        TestConnection connection = new TestConnection();

        try (Http1ClientResponseImpl response = response(ClientResponseHeaders.create(WritableHeaders.create()),
                                                         inputStream,
                                                         connection)) {
            InputStream entityStream = response.entity().inputStream();
            int offset = 0;
            for (int readSize : new int[] {64, 8192, 1, 512, 512}) {
                byte[] bytes = new byte[readSize];
                assertThat(entityStream.read(bytes), is(readSize));
                assertThat(bytes, is(Arrays.copyOfRange(payload, offset, offset + readSize)));
                assertThat(inputStream.requestedSize(), is(readSize));
                offset += readSize;
            }
            assertThat(entityStream.readAllBytes(), is(Arrays.copyOfRange(payload, offset, payload.length)));
        }

        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void preservesUnreadBuffersWhenEntityCopiesAreReadAlternately() throws IOException {
        String payload = "A".repeat(512) + "B".repeat(512) + "C".repeat(512) + "D".repeat(512);
        TestConnection connection = new TestConnection();

        try (Http1ClientResponseImpl response = response(ClientResponseHeaders.create(WritableHeaders.create()),
                                                         inputStream(payload),
                                                         connection)) {
            ReadableEntity entity = response.entity();
            InputStream first = entity.inputStream();
            InputStream second = entity.copy(() -> { }).inputStream();

            assertThat(first.read(), is((int) 'A'));
            assertThat(second.read(), is((int) 'B'));
            assertThat(new String(first.readNBytes(511), StandardCharsets.US_ASCII), is("A".repeat(511)));
            assertThat(new String(second.readNBytes(511), StandardCharsets.US_ASCII), is("B".repeat(511)));
            assertThat(first.read(), is((int) 'C'));
            assertThat(second.read(), is((int) 'D'));
            assertThat(new String(first.readNBytes(511), StandardCharsets.US_ASCII), is("C".repeat(511)));
            assertThat(new String(second.readNBytes(511), StandardCharsets.US_ASCII), is("D".repeat(511)));
            assertThat(first.read(), is(-1));
        }

        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void closesChunkedResponseDuringEntityCleanup() throws Exception {
        CountDownLatch closeStarted = new CountDownLatch(1);
        CountDownLatch continueClose = new CountDownLatch(1);
        InputStream inputStream = new InputStream() {
            @Override
            public int read() {
                return -1;
            }

            @Override
            public void close() throws IOException {
                closeStarted.countDown();
                try {
                    if (!continueClose.await(5, TimeUnit.SECONDS)) {
                        throw new IOException("Timed out waiting to continue entity cleanup");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Entity cleanup interrupted", e);
                }
            }
        };
        WritableHeaders<?> headers = WritableHeaders.create();
        headers.add(HeaderValues.TRANSFER_ENCODING_CHUNKED);
        TestConnection connection = new TestConnection(dataReader("\r\n"));
        Http1ClientResponseImpl response = response(ClientResponseHeaders.create(headers), inputStream, connection);
        ExecutorService executor = Executors.newSingleThreadExecutor();

        try {
            Future<Integer> entityRead = executor.submit(() -> response.entity().inputStream().read());
            assertThat(closeStarted.await(5, TimeUnit.SECONDS), is(true));

            response.close();

            assertThat(connection.releaseCount(), is(0));
            assertThat(connection.closeCount(), is(1));
            continueClose.countDown();
            assertThat(entityRead.get(5, TimeUnit.SECONDS), is(-1));
        } finally {
            continueClose.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void closesConnectionWhenChunkedStreamClosesBeforeFinalChunk() throws IOException {
        TestConnection connection = new TestConnection(dataReader("2\r\nOK\r\n"));
        InputStream inputStream = new Http1CallChainBase.ChunkedInputStream(connection,
                                                                           connection.reader(),
                                                                           new CompletableFuture<>(),
                                                                           new AtomicReference<>(),
                                                                           new Http1ConnectionListener() {
                                                                           }, null);

        inputStream.close();

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void completesResponseWhenPrematureChunkedCloseFails() {
        IllegalStateException closeFailure = new IllegalStateException("Connection close failed");
        TestConnection connection = new TestConnection(dataReader("2\r\nOK\r\n"), closeFailure);
        CompletableFuture<WebClientServiceResponse> whenComplete = new CompletableFuture<>();
        WebClientServiceResponse serviceResponse = serviceResponse(Method.HEAD, Status.OK_200, contentLengthHeaders());
        InputStream inputStream = new Http1CallChainBase.ChunkedInputStream(connection,
                                                                           connection.reader(),
                                                                           whenComplete,
                                                                           new AtomicReference<>(serviceResponse),
                                                                           new Http1ConnectionListener() {
                                                                           }, null);

        IllegalStateException actualFailure = assertThrows(IllegalStateException.class, inputStream::close);

        assertThat(actualFailure, sameInstance(closeFailure));
        assertThat(whenComplete.isDone(), is(true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"content-length", "close-delimited", "chunked"})
    void zeroLengthReadDoesNotReadOrCompleteResponse(String framing) throws IOException {
        DataReader reader = DataReader.create(() -> {
            throw new AssertionError("Zero-length read requested network data");
        });
        var whenComplete = new CompletableFuture<WebClientServiceResponse>();
        InputStream stream = responseStream(framing, new TestConnection(reader), whenComplete);

        assertThat(stream.read(new byte[1], 1, 0), is(0));
        assertThat(whenComplete.isDone(), is(false));
    }

    @ParameterizedTest
    @ValueSource(strings = {"content-length", "close-delimited", "chunked"})
    void zeroLengthReadReturnsZeroAfterEndOfResponse(String framing) throws IOException {
        String data = framing.equals("chunked") ? "1\r\na\r\n0\r\n\r\n" : "a";
        var whenComplete = new CompletableFuture<WebClientServiceResponse>();
        InputStream stream = responseStream(framing, new TestConnection(dataReader(data)), whenComplete);

        assertThat(new String(stream.readAllBytes(), StandardCharsets.US_ASCII), is("a"));
        assertThat(whenComplete.isDone(), is(true));
        assertThat(stream.read(new byte[0], 0, 0), is(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"content-length", "close-delimited", "chunked"})
    void zeroLengthReadValidatesArgumentsBeforeReading(String framing) {
        DataReader reader = DataReader.create(() -> {
            throw new AssertionError("Invalid read requested network data");
        });
        InputStream stream = responseStream(framing, new TestConnection(reader), new CompletableFuture<>());

        assertThrows(NullPointerException.class, () -> stream.read(null, 0, 0));
        assertThrows(IndexOutOfBoundsException.class, () -> stream.read(new byte[1], -1, 0));
        assertThrows(IndexOutOfBoundsException.class, () -> stream.read(new byte[1], 2, 0));
        assertThrows(IndexOutOfBoundsException.class, () -> stream.read(new byte[1], 0, -1));
    }

    @Test
    void rejectsFirstChunkDelimiterByteWithoutReadingAgain() throws IOException {
        AtomicInteger reads = new AtomicInteger();
        DataReader reader = DataReader.create(() -> {
            if (reads.getAndIncrement() == 0) {
                return "1\r\naX".getBytes(StandardCharsets.US_ASCII);
            }
            throw new IllegalStateException("Unexpected network read after invalid first delimiter byte");
        });
        TestConnection connection = new TestConnection(reader);
        var whenComplete = new CompletableFuture<WebClientServiceResponse>();
        InputStream stream = responseStream("chunked", connection, whenComplete);

        assertThat(stream.read(), is((int) 'a'));
        IllegalStateException failure = assertThrows(IllegalStateException.class, stream::read);

        assertThat(failure.getMessage(), containsString("chunk data is not followed by CRLF"));
        assertThat(reads.get(), is(1));
        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
        assertThat(whenComplete.isDone(), is(true));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void consumesChunkedTrailersBeforeReleasingConnection(boolean advertised) {
        TestConnection connection = new TestConnection(dataReader("2\r\nOK\r\n0\r\nX-Test: value\r\n\r\n"));
        Http1ClientResponseImpl response = chunkedResponse(connection, advertised, Http1ClientProtocolConfig.create());

        assertThat(response.entity().as(String.class), is("OK"));

        assertThat(response.trailers(), hasHeader(HeaderNames.create("X-Test"), "value"));
        assertThat(connection.reader().available(), is(0));
        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
        response.close();
        assertThat(connection.releaseCount(), is(1));
    }

    @Test
    void returnsEmptyUnadvertisedTrailersBeforeReadingEntity() {
        AtomicInteger reads = new AtomicInteger();
        DataReader reader = DataReader.create(() -> {
            if (reads.getAndIncrement() != 0) {
                throw new AssertionError("Unexpected read beyond complete chunked response");
            }
            return "2\r\nOK\r\n0\r\nX-Test: value\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        });
        TestConnection connection = new TestConnection(reader);
        Http1ClientResponseImpl response = chunkedResponse(connection, false, Http1ClientProtocolConfig.create());

        assertThat(response.trailers().size(), is(0));
        var entity = response.entity();
        assertThat(response.trailers().size(), is(0));
        assertThat(reads.get(), is(0));
        assertThat(connection.releaseCount(), is(0));
        assertThat(entity.as(String.class), is("OK"));

        assertThat(response.trailers(), hasHeader(HeaderNames.create("X-Test"), "value"));
        assertThat(reads.get(), is(1));
        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0\r\n\r\n", "0;extension=value\r\n\r\n"})
    void releasesUntouchedChunkedResponseWithBufferedEmptyFraming(String framing) {
        TestConnection connection = new TestConnection(bufferedReaderWithoutFurtherReads(framing));
        Http1ClientResponseImpl response = chunkedResponse(connection, false, Http1ClientProtocolConfig.create());

        response.close();

        assertThat(connection.reader().available(), is(0));
        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
        assertThat(response.trailers().size(), is(0));
        response.close();
        assertThat(connection.releaseCount(), is(1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0\r\n", "0\r\nX-Test: value\r\n\r\n", "0\r\n\r\nstale",
            "1\r\nX\r\n0\r\n\r\n", "1\r\n0\r\n\r\n"})
    void closesUntouchedChunkedResponseWhenBufferedFramingCannotBeDrained(String framing) {
        TestConnection connection = new TestConnection(bufferedReaderWithoutFurtherReads(framing));
        Http1ClientResponseImpl response = chunkedResponse(connection, false, Http1ClientProtocolConfig.create());

        response.close();

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void closesPartiallyReadChunkedResponseWithBufferedFinalChunk() throws IOException {
        TestConnection connection = new TestConnection(bufferedReaderWithoutFurtherReads("2\r\nOK\r\n0\r\n\r\n"));
        Http1ClientResponseImpl response = chunkedResponse(connection, false, Http1ClientProtocolConfig.create());

        assertThat(response.inputStream().read(), is((int) 'O'));
        response.close();

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void retainsConnectionUntilCompleteUnadvertisedTrailerSectionArrives() {
        String[] fragments = {"2\r\nOK\r\n0\r\n", "X-Test: val", "ue\r\n", "\r\n"};
        AtomicInteger reads = new AtomicInteger();
        var currentConnection = new AtomicReference<TestConnection>();
        DataReader reader = DataReader.create(() -> {
            assertThat("Connection released before complete trailers arrived",
                       currentConnection.get().releaseCount(), is(0));
            assertThat("Connection closed while receiving valid trailers", currentConnection.get().closeCount(), is(0));
            int index = reads.getAndIncrement();
            return index < fragments.length ? fragments[index].getBytes(StandardCharsets.US_ASCII) : null;
        });
        TestConnection connection = new TestConnection(reader);
        currentConnection.set(connection);
        Http1ClientResponseImpl response = chunkedResponse(connection, false, Http1ClientProtocolConfig.create());

        assertThat(response.entity().as(String.class), is("OK"));

        assertThat(response.trailers(), hasHeader(HeaderNames.create("X-Test"), "value"));
        assertThat(reads.get(), is(fragments.length));
        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void consumesTrailersWhenClosingAfterExactPayloadRead(boolean advertised) throws IOException {
        TestConnection connection = new TestConnection(dataReader("2\r\nOK\r\n0\r\nX-Test: value\r\n\r\n"));
        Http1ClientResponseImpl response = chunkedResponse(connection, advertised, Http1ClientProtocolConfig.create());

        try (InputStream stream = response.inputStream()) {
            byte[] bytes = new byte[2];
            assertThat(stream.read(bytes), is(2));
            assertThat(new String(bytes, StandardCharsets.US_ASCII), is("OK"));
            assertThat(connection.releaseCount(), is(0));
        }

        assertThat(response.trailers(), hasHeader(HeaderNames.create("X-Test"), "value"));
        assertThat(connection.reader().available(), is(0));
        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closesConnectionWhenTrailersExceedHeaderLimit(boolean advertised) {
        TestConnection connection = new TestConnection(dataReader("2\r\nOK\r\n0\r\nX-Test: "
                                                                        + "a".repeat(64) + "\r\n\r\n"));
        Http1ClientResponseImpl response = chunkedResponse(connection,
                                                           advertised,
                                                           Http1ClientProtocolConfig.builder().maxHeadersSize(32).build());

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> response.entity().as(String.class));
        assertThat(failure.getCause().getMessage(), is("Header size exceeded"));
        response.close();

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void closesConnectionWhenUnadvertisedTrailersAreIncomplete() {
        TestConnection connection = new TestConnection(dataReader("2\r\nOK\r\n0\r\nX-Test: value\r\n"));
        Http1ClientResponseImpl response = chunkedResponse(connection, false, Http1ClientProtocolConfig.create());

        assertThrows(IllegalStateException.class, () -> response.entity().as(String.class));
        response.close();

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void closesConnectionAfterUnadvertisedTrailersFollowedByData() {
        TestConnection connection = new TestConnection(dataReader("2\r\nOK\r\n0\r\nX-Test: value\r\n\r\nstale"));
        Http1ClientResponseImpl response = chunkedResponse(connection, false, Http1ClientProtocolConfig.create());

        assertThat(response.entity().as(String.class), is("OK"));
        assertThat(response.trailers(), hasHeader(HeaderNames.create("X-Test"), "value"));
        response.close();

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void readsResetContentTrailersWithoutExposingEntity(boolean advertised) {
        TestConnection connection = new TestConnection(dataReader("0\r\nX-Test: value\r\n\r\n"));
        Http1ClientResponseImpl response = resetContentResponse(connection, advertised);

        assertThat(response.entity().hasEntity(), is(false));
        assertThat(response.trailers(), hasHeader(HeaderNames.create("X-Test"), "value"));
        response.close();

        assertThat(connection.reader().available(), is(0));
        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @Test
    void emptyResetContentTrailersRemainReadableAfterConnectionRelease() {
        AtomicInteger reads = new AtomicInteger();
        DataReader reader = DataReader.create(() -> {
            if (reads.getAndIncrement() == 0) {
                return "0\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
            }
            throw new AssertionError("Trailer access read from a released connection");
        });
        reader.pullData();
        TestConnection connection = new TestConnection(reader);
        Http1ClientResponseImpl response = resetContentResponse(connection, false);

        assertThat(response.entity().hasEntity(), is(false));
        response.close();

        assertThat(connection.releaseCount(), is(1));
        assertThat(response.trailers().size(), is(0));
        assertThat(reads.get(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @Test
    void closesResetContentConnectionAfterUnadvertisedFramingFailure() {
        TestConnection connection = new TestConnection(dataReader("1\r\n0\r\n\r\n"));
        Http1ClientResponseImpl response = resetContentResponse(connection, false);

        assertThat(response.entity().hasEntity(), is(false));
        assertThrows(IllegalStateException.class, response::trailers);
        response.close();

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    private static Http1ClientResponseImpl resetContentResponse(TestConnection connection, boolean advertised) {
        WritableHeaders<?> headers = WritableHeaders.create();
        headers.add(HeaderValues.TRANSFER_ENCODING_CHUNKED);
        if (advertised) {
            headers.add(HeaderNames.TRAILER, "X-Test");
        }
        return new Http1ClientResponseImpl(HttpClientConfig.builder().build(),
                                           Http1ClientProtocolConfig.create(),
                                           Status.RESET_CONTENT_205,
                                           Method.GET,
                                           ClientRequestHeaders.create(WritableHeaders.create()),
                                           ClientResponseHeaders.create(headers),
                                           connection,
                                           null,
                                           MediaContext.create(),
                                           ClientUri.create(URI.create("http://localhost/test")),
                                           new CompletableFuture<>(),
                                           null,
                                           null);
    }

    private static InputStream responseStream(String framing,
                                              TestConnection connection,
                                              CompletableFuture<WebClientServiceResponse> whenComplete) {
        var listener = new Http1ConnectionListener() {
        };
        var response = new AtomicReference<>(serviceResponse(Method.HEAD, Status.OK_200, contentLengthHeaders()));
        return switch (framing) {
            case "content-length" -> new Http1CallChainBase.ContentLengthInputStream(connection.helidonSocket(),
                                                                                     connection.reader(),
                                                                                     whenComplete,
                                                                                     response,
                                                                                     1,
                                                                                     listener, null);
            case "close-delimited" -> new Http1CallChainBase.EverythingInputStream(connection.helidonSocket(),
                                                                                  connection.reader(),
                                                                                  whenComplete,
                                                                                  response,
                                                                                  listener, null);
            case "chunked" -> new Http1CallChainBase.ChunkedInputStream(connection,
                                                                       connection.reader(),
                                                                       whenComplete,
                                                                       response,
                                                                       listener, null);
            default -> throw new IllegalArgumentException("Unexpected framing: " + framing);
        };
    }

    private static Http1ClientResponseImpl chunkedResponse(TestConnection connection,
                                                          boolean advertised,
                                                          Http1ClientProtocolConfig protocolConfig) {
        return chunkedResponse(connection, advertised, protocolConfig, MediaContext.create());
    }

    private static Http1ClientResponseImpl chunkedResponse(TestConnection connection,
                                                          boolean advertised,
                                                          Http1ClientProtocolConfig protocolConfig,
                                                          MediaContext context) {
        WritableHeaders<?> headers = WritableHeaders.create();
        headers.add(HeaderValues.TRANSFER_ENCODING_CHUNKED);
        if (advertised) {
            headers.add(HeaderNames.TRAILER, "X-Test");
        }
        return chunkedResponse(connection, ClientResponseHeaders.create(headers), protocolConfig, context);
    }

    private static Http1ClientResponseImpl chunkedResponse(TestConnection connection,
                                                          ClientResponseHeaders responseHeaders,
                                                          Http1ClientProtocolConfig protocolConfig,
                                                          MediaContext context) {
        return networkResponse(connection, new TestServiceRequest(Method.GET), responseHeaders, responseHeaders,
                               protocolConfig, context);
    }

    private static Http1ClientResponseImpl networkResponse(TestConnection connection,
                                                          TestServiceRequest serviceRequest,
                                                          ClientResponseHeaders wireHeaders,
                                                          ClientResponseHeaders responseHeaders,
                                                          Http1ClientProtocolConfig protocolConfig,
                                                          MediaContext context) {
        var observation = Http1TransportObservation.open(connection);
        WebClientServiceResponse serviceResponse = Http1CallChainBase.createServiceResponse(
                new Http1ClientImpl(null, Http1ClientConfig.builder().buildPrototype()),
                serviceRequest,
                connection,
                Status.OK_200,
                wireHeaders,
                serviceRequest.whenComplete,
                observation);
        var complete = new CompletableFuture<Void>();
        complete.thenAccept(ignored -> serviceResponse.whenComplete().complete(serviceResponse));
        return new Http1ClientResponseImpl(HttpClientConfig.builder().build(),
                                           protocolConfig,
                                           Status.OK_200,
                                           serviceRequest.method(),
                                           serviceRequest.headers(),
                                           responseHeaders,
                                           (ClientConnection) serviceResponse.connection(),
                                           serviceResponse.inputStream().orElseThrow(),
                                           context,
                                           ClientUri.create(URI.create("http://localhost/test")),
                                           complete,
                                           serviceResponse,
                                           observation);
    }

    private static MediaContext lazyReaderContext() {
        return MediaContext.builder()
                .mediaSupportsDiscoverServices(false)
                .addMediaSupport(new LazyStreamSupport())
                .build();
    }

    private static Stream<Arguments> multipartBodies() {
        return Arrays.stream(MultipartBody.values())
                .flatMap(body -> Stream.of(Arguments.of(body, false), Arguments.of(body, true)));
    }

    private static ClientResponseHeaders advertisedMultipartTrailers() {
        return multipartHeaders(true);
    }

    private static ClientResponseHeaders multipartHeaders(boolean advertised) {
        var headers = WritableHeaders.create();
        headers.add(HeaderValues.TRANSFER_ENCODING_CHUNKED);
        if (advertised) {
            headers.add(HeaderNames.TRAILER, "X-Test");
        }
        headers.add(HeaderNames.CONTENT_TYPE, MULTIPART_CONTENT_TYPE);
        return ClientResponseHeaders.create(headers);
    }

    private static InputStream decoder(boolean gzip, boolean truncated, Runnable whenSourceCloses) throws IOException {
        return decoder(gzip, truncated, whenSourceCloses, "data");
    }

    private static InputStream decoder(boolean gzip, boolean truncated, Runnable whenSourceCloses, String content)
            throws IOException {
        var encoded = new ByteArrayOutputStream();
        try (var encoder = gzip ? new GZIPOutputStream(encoded) : new DeflaterOutputStream(encoded)) {
            encoder.write(content.getBytes(StandardCharsets.UTF_8));
        }
        byte[] bytes = encoded.toByteArray();
        var source = new ByteArrayInputStream(bytes, 0, truncated ? bytes.length - 3 : bytes.length) {
            @Override
            public void close() {
                whenSourceCloses.run();
            }
        };
        return gzip ? new GZIPInputStream(source) : new InflaterInputStream(source);
    }

    private static WebClientServiceResponse serviceResponse(Method method,
                                                            Status status,
                                                            ClientResponseHeaders headers) {
        return Http1CallChainBase.createServiceResponse(new Http1ClientImpl(null,
                                                                            Http1ClientConfig.builder().buildPrototype()),
                                                        new TestServiceRequest(method),
                                                        new TestConnection(),
                                                        status,
                                                        headers,
                                                        new CompletableFuture<>(),
                                                        null);
    }

    private static Http1ClientResponseImpl response(ClientResponseHeaders headers,
                                                    InputStream inputStream,
                                                    TestConnection connection) {
        return response(headers, inputStream, connection, Http1ClientProtocolConfig.create());
    }

    private static Http1ClientResponseImpl response(ClientResponseHeaders headers,
                                                    InputStream inputStream,
                                                    TestConnection connection,
                                                    Http1ClientProtocolConfig protocolConfig) {
        return new Http1ClientResponseImpl(HttpClientConfig.builder().build(),
                                           protocolConfig,
                                           Status.OK_200,
                                           Method.GET,
                                           ClientRequestHeaders.create(WritableHeaders.create()),
                                           headers,
                                           connection,
                                           inputStream,
                                           MediaContext.create(),
                                           ClientUri.create(URI.create("http://localhost/test")),
                                           new CompletableFuture<>(),
                                           null,
                                           null);
    }

    private static InputStream inputStream(String entity) {
        return new ByteArrayInputStream(entity.getBytes(StandardCharsets.UTF_8));
    }

    private static DataReader dataReader(String entity) {
        AtomicReference<byte[]> bytes = new AtomicReference<>(entity.getBytes(StandardCharsets.UTF_8));
        DataReader reader = DataReader.create(() -> bytes.getAndSet(null));
        reader.pullData();
        return reader;
    }

    private static DataReader bufferedReaderWithoutFurtherReads(String data) {
        var bytes = new AtomicReference<>(data.getBytes(StandardCharsets.US_ASCII));
        DataReader reader = DataReader.create(() -> {
            byte[] result = bytes.getAndSet(null);
            if (result == null) {
                throw new AssertionError("Unexpected network read while closing a response or reading consumed trailers");
            }
            return result;
        });
        reader.pullData();
        return reader;
    }

    private static ClientResponseHeaders contentLengthHeaders() {
        return contentLengthHeaders(4);
    }

    private static ClientResponseHeaders contentLengthHeaders(int length) {
        WritableHeaders<?> headers = WritableHeaders.create();
        headers.add(HeaderNames.CONTENT_LENGTH, Integer.toString(length));
        return ClientResponseHeaders.create(headers);
    }

    private enum MultipartBody {
        REPLACEMENT,
        REPLACEMENT_AFTER_PREFIX,
        REPLACEMENT_WITH_BUFFERED_TRAILERS,
        REPLACEMENT_WITH_EMPTY_WIRE_BODY,
        FORWARDING,
        PREBUFFERED_WITH_DELAYED_TRAILERS,
        PREBUFFERED_WITH_BUFFERED_TRAILERS
    }

    private static final class LazyStreamSupport implements MediaSupport {
        @Override
        public String name() {
            return "lazy-stream";
        }

        @Override
        public String type() {
            return "lazy-stream";
        }

        @Override
        public <T> ReaderResponse<T> reader(GenericType<T> type, Headers requestHeaders, Headers responseHeaders) {
            if (type.rawType() != FilterInputStream.class) {
                return ReaderResponse.unsupported();
            }
            return new ReaderResponse<>(SupportLevel.SUPPORTED, () -> new EntityReader<>() {
                @Override
                public boolean streaming() {
                    return true;
                }

                @Override
                public T read(GenericType<T> type, InputStream stream, Headers headers) {
                    return type.cast(new FilterInputStream(stream) { });
                }

                @Override
                public T read(GenericType<T> type, InputStream stream, Headers requestHeaders, Headers responseHeaders) {
                    return read(type, stream, responseHeaders);
                }
            });
        }
    }

    private static final class ReadBufferTrackingInputStream extends FilterInputStream {
        private final Set<byte[]> buffers = Collections.newSetFromMap(new IdentityHashMap<>());
        private int requestedSize;

        private ReadBufferTrackingInputStream(InputStream inputStream) {
            super(inputStream);
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            requestedSize = length;
            int read = in.read(bytes, offset, length);
            if (read > 0) {
                buffers.add(bytes);
            }
            return read;
        }

        private int allocatedBytes() {
            return buffers.stream().mapToInt(bytes -> bytes.length).sum();
        }

        private int requestedSize() {
            return requestedSize;
        }
    }

    static final class TestServiceRequest implements WebClientServiceRequest {
        private final Method method;
        private final ClientRequestHeaders headers = ClientRequestHeaders.create(WritableHeaders.create());
        private final Context context = Context.create();
        private final Map<String, String> properties = new HashMap<>();
        private final CompletableFuture<WebClientServiceRequest> whenSent = new CompletableFuture<>();
        private final CompletableFuture<WebClientServiceResponse> whenComplete = new CompletableFuture<>();
        private String requestId = "test";

        TestServiceRequest(Method method) {
            this.method = method;
        }

        @Override
        public ClientUri uri() {
            return ClientUri.create(URI.create("http://localhost/test"));
        }

        @Override
        public Method method() {
            return method;
        }

        @Override
        public String protocolId() {
            return "http/1.1";
        }

        @Override
        public ClientRequestHeaders headers() {
            return headers;
        }

        @Override
        public Context context() {
            return context;
        }

        @Override
        public String requestId() {
            return requestId;
        }

        @Override
        public void requestId(String requestId) {
            this.requestId = requestId;
        }

        @Override
        public CompletionStage<WebClientServiceRequest> whenSent() {
            return whenSent;
        }

        @Override
        public CompletionStage<WebClientServiceResponse> whenComplete() {
            return whenComplete;
        }

        @Override
        public Map<String, String> properties() {
            return properties;
        }
    }

    private static final class TestConnection implements ClientConnection, ConnectionObservationContext {
        private final AtomicInteger releaseCount = new AtomicInteger();
        private final AtomicInteger closeCount = new AtomicInteger();
        private final DataReader reader;
        private final RuntimeException closeFailure;
        private ConnectionObservation observation = ConnectionObservation.noop();

        private TestConnection() {
            this(DataReader.create(() -> null), null);
        }

        private TestConnection(DataReader reader) {
            this(reader, null);
        }

        private TestConnection(DataReader reader, RuntimeException closeFailure) {
            this.reader = reader;
            this.closeFailure = closeFailure;
        }

        @Override
        public DataReader reader() {
            return reader;
        }

        @Override
        public DataWriter writer() {
            return new NoopDataWriter();
        }

        @Override
        public String channelId() {
            return "test";
        }

        @Override
        public HelidonSocket helidonSocket() {
            return new TestSocket();
        }

        @Override
        public void readTimeout(Duration readTimeout) {
        }

        @Override
        public void releaseResource() {
            releaseCount.incrementAndGet();
        }

        @Override
        public void closeResource() {
            closeCount.incrementAndGet();
            if (closeFailure != null) {
                throw closeFailure;
            }
        }

        @Override
        public void httpTransportObserver(HttpTransportObserver observer) {
            observation = observer.connectionOpened(HttpTransportObserver.Role.CLIENT,
                                                    HttpTransportObserver.TRANSPORT_TCP,
                                                    HttpTransportObserver.Handshake.NONE);
        }

        @Override
        public ConnectionObservation httpTransportObservation() {
            return observation;
        }

        @Override
        public void httpTransportOutcome(ConnectionOutcome outcome) {
            observation.close(outcome);
        }

        private int releaseCount() {
            return releaseCount.get();
        }

        private int closeCount() {
            return closeCount.get();
        }
    }

    private static final class TestConnectionObservation implements ConnectionObservation {
        private final List<StreamOutcome> streamOutcomes = new ArrayList<>();
        private final List<ConnectionOutcome> connectionOutcomes = new ArrayList<>();

        @Override
        public HandshakeObservation handshakeStarted() {
            return HandshakeObservation.noop();
        }

        @Override
        public void protocolSelected(String protocol) {
        }

        @Override
        public StreamObservation streamOpened(Direction direction, Initiator initiator) {
            return streamOutcomes::add;
        }

        @Override
        public void close(ConnectionOutcome outcome) {
            connectionOutcomes.add(outcome);
        }
    }

    private static final class NoopDataWriter implements DataWriter {
        @Override
        public void write(BufferData... buffers) {
        }

        @Override
        public void write(BufferData buffer) {
        }

        @Override
        public void writeNow(BufferData... buffers) {
        }

        @Override
        public void writeNow(BufferData buffer) {
        }
    }

    private static final class TestSocket implements HelidonSocket {
        @Override
        public void close() {
        }

        @Override
        public void idle() {
        }

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public void write(BufferData buffer) {
        }

        @Override
        public PeerInfo remotePeer() {
            return null;
        }

        @Override
        public PeerInfo localPeer() {
            return null;
        }

        @Override
        public boolean isSecure() {
            return false;
        }

        @Override
        public String socketId() {
            return "test";
        }

        @Override
        public String childSocketId() {
            return "test";
        }

        @Override
        public byte[] get() {
            return new byte[0];
        }
    }
}
