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

package io.helidon.webserver.tests.http2;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.io.SequenceInputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;

import io.helidon.common.GenericType;
import io.helidon.common.Size;
import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.HelidonSocket;
import io.helidon.common.socket.PeerInfo;
import io.helidon.common.socket.SocketWriter;
import io.helidon.config.Config;
import io.helidon.http.ClientResponseHeaders;
import io.helidon.http.HeaderName;
import io.helidon.http.HeaderNames;
import io.helidon.http.Headers;
import io.helidon.http.HttpTransportObserver;
import io.helidon.http.HttpTransportObserver.ConnectionObservation;
import io.helidon.http.HttpTransportObserver.ConnectionOutcome;
import io.helidon.http.HttpTransportObserver.Direction;
import io.helidon.http.HttpTransportObserver.HandshakeObservation;
import io.helidon.http.HttpTransportObserver.Initiator;
import io.helidon.http.HttpTransportObserver.StreamObservation;
import io.helidon.http.HttpTransportObserver.StreamOutcome;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.encoding.deflate.DeflateEncoding;
import io.helidon.http.encoding.gzip.GzipEncoding;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.media.EntityReader;
import io.helidon.http.media.MediaContext;
import io.helidon.http.media.MediaSupport;
import io.helidon.http.media.ReadableEntity;
import io.helidon.http.media.jackson.JacksonSupport;
import io.helidon.http.media.jsonb.JsonbSupport;
import io.helidon.http.media.multipart.MultiPart;
import io.helidon.http.media.multipart.MultiPartSupport;
import io.helidon.http.media.multipart.ReadablePart;
import io.helidon.webclient.api.ClientConnection;
import io.helidon.webclient.api.HttpTransportObserverSupport.ObserverLifecycle;
import io.helidon.webclient.api.HttpTransportObserverSupport.ObserverProvider;
import io.helidon.webclient.api.WebClientServiceRequest;
import io.helidon.webclient.api.WebClientServiceResponse;
import io.helidon.webclient.http2.Http2Client;
import io.helidon.webclient.http2.Http2ClientProtocolConfig;
import io.helidon.webclient.spi.WebClientService;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.ServerResponse;
import io.helidon.webserver.http1.Http1Config;
import io.helidon.webserver.http1.Http1ConnectionSelector;
import io.helidon.webserver.http2.Http2Config;
import io.helidon.webserver.sse.SseSink;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MultipartMaterializationLimitTest {
    private static final int PART_LIMIT = 1024;
    private static final String BOUNDARY = "materialization-boundary";
    private static final String CONTENT_TYPE = "multipart/form-data; boundary=" + BOUNDARY;
    private static final String REPLACEMENT_PATH = "/replacement-multipart";
    private static final String REPLACEMENT_AFTER_DATA_PATH = "/replacement-multipart-after-data";
    private static final String REPLACEMENT_WITH_TRAILERS_PATH = "/replacement-multipart-with-trailers";
    private static final String REPLACEMENT_AFTER_END_PATH = "/replacement-multipart-after-end";
    private static final String REPLACEMENT_AFTER_END_WITH_TRAILERS_PATH = "/replacement-multipart-after-end-with-trailers";
    private static final String FORWARDED_PATH = "/forwarded-multipart";
    private static final String DRAIN_ON_CLOSE_PATH = "/multipart-drain-on-close";
    private static final String PREBUFFERED_PATH = "/prebuffered-multipart";
    private static final String KNOWN_LENGTH_TRAILERS_PATH = "/multipart-known-length-trailers";
    private static final String DELAYED_EPILOGUE_PATH = "/multipart-delayed-epilogue";
    private static final byte[] EPILOGUE = "epilogue".getBytes(StandardCharsets.US_ASCII);
    private static final HeaderName CONNECTION_ID = HeaderNames.create("X-Connection-Id");
    private static final HeaderName RESULT_TRAILER = HeaderNames.create("X-Multipart-Result");

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = {"STRING", "JSON_B", "JACKSON", "CUSTOM"})
    void serverUsesConfiguredLimitForPartMaterialization(Kind kind) {
        try (var connection = new Connection(kind)) {
            connection.assertRequest(multipart(kind, PART_LIMIT), Status.OK_200, valueLength(kind, PART_LIMIT));
            connection.assertRequest(multipart(kind, PART_LIMIT + 1), Status.REQUEST_ENTITY_TOO_LARGE_413, 0);
        }
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = {"STRING", "JSON_B", "JACKSON", "CUSTOM"})
    void clientUsesConfiguredLimitForPartMaterialization(Kind kind) {
        try (var connection = new Connection(kind)) {
            try (var response = connection.client.get("/accepted").request()) {
                assertThat(response.status(), is(Status.OK_200));
                assertThat(readParts(response.as(MultiPart.class), kind), is(valueLength(kind, PART_LIMIT)));
            }
            try (var response = connection.client.get("/rejected").request()) {
                assertThat(response.status(), is(Status.OK_200));
                MultiPart parts = response.as(MultiPart.class);
                assertThat(parts.hasNext(), is(true));
                ReadablePart part = parts.next();
                IllegalStateException exception = assertThrows(IllegalStateException.class,
                                                               () -> readPart(part, kind));
                assertThat(exception.getMessage(), containsString("Maximum materialized entity size exceeded"));
                assertThat(response.status(), is(Status.OK_200));
            }
        }
    }

    @Test
    void separatePartsHaveIndependentBudgets() {
        try (var connection = new Connection(Kind.STRING)) {
            byte[] payload = multipart(Kind.STRING, PART_LIMIT, PART_LIMIT);
            connection.assertRequest(payload, Status.OK_200, 2L * PART_LIMIT);
            try (var response = connection.client.get("/multiple").request()) {
                assertThat(response.status(), is(Status.OK_200));
                assertThat(readParts(response.as(MultiPart.class), Kind.STRING), is(2L * PART_LIMIT));
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void multipartCleanupCompletesClientResponse(boolean decorated, boolean readerFailure) throws IOException {
        try (var connection = new Connection(Kind.STRING, decorated)) {
            MultiPart parts = connection.client.get("/streamed").requestEntity(MultiPart.class);
            CompletableFuture<?> completed = connection.completed.get();
            try (parts) {
                ReadablePart first = parts.next();
                assertThat("Lazy reader retains the response", completed.isDone(), is(false));
                if (readerFailure) {
                    IllegalStateException failure = assertThrows(IllegalStateException.class,
                                                                () -> first.as(String.class));
                    assertThat(failure.getMessage(), containsString("Maximum materialized entity size exceeded"));
                } else {
                    assertThat(first.inputStream().read(), is((int) 'A'));
                }
            }
            assertThat("Multipart cleanup completes a response obtained through requestEntity",
                       completed.isDone(), is(true));
            try (var next = connection.client.get("/accepted").request()) {
                assertThat(next.status(), is(Status.OK_200));
                assertThat(readParts(next.as(MultiPart.class), Kind.STRING), is((long) PART_LIMIT));
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false, identity", "true, identity", "false, gzip", "true, gzip", "false, deflate", "true, deflate"})
    void earlyMultipartCloseStopsDrainingDecorator(boolean partialRead, String encoding) throws Exception {
        var observer = new StreamEndObserver();
        try (var connection = new Connection(Kind.STRING, true, false, observer)) {
            String socket;
            try (var response = connection.client.get(DRAIN_ON_CLOSE_PATH)
                    .header(HeaderNames.ACCEPT_ENCODING, encoding)
                    .readTimeout(Duration.ofSeconds(5))
                    .request()) {
                assertThat(response.protocolId(), is("h2"));
                assertThat(response.headers().contains(HeaderNames.TRAILER), is(false));
                if (!encoding.equals("identity")) {
                    assertThat(response.headers().get(HeaderNames.CONTENT_ENCODING).get(), is(encoding));
                }
                socket = response.headers().get(CONNECTION_ID).get();
                var completed = connection.completed.get();
                try (MultiPart parts = response.as(MultiPart.class)) {
                    connection.partialBodySent.get(5, TimeUnit.SECONDS);
                    if (partialRead) {
                        assertThat(parts.next().inputStream().read(), is((int) 'A'));
                    }
                    assertThat(completed.isDone(), is(false));
                }
                assertThat("The server still withholds END_STREAM", connection.releasePendingResponse.isDone(), is(false));
                assertThat("Closing multipart completes the response", completed.isDone(), is(true));
                assertThat("Cancellation sends a stream reset", observer.outcome.get(5, TimeUnit.SECONDS),
                           is(StreamOutcome.RESET));
            }
            assertThat("Repeated cleanup closes the decorator once", connection.forwardedCloses.get(), is(1));
            try (var next = connection.client.get("/accepted").request()) {
                assertThat("The next stream uses the same connection", next.headers().get(CONNECTION_ID).get(), is(socket));
                assertThat(readParts(next.as(MultiPart.class), Kind.STRING), is((long) PART_LIMIT));
            }
        }
    }

    @Test
    void fullMultipartIterationCompletesClientResponseBeforeHttpEpilogue() {
        try (var connection = new Connection(Kind.STRING);
             MultiPart parts = connection.client.get("/epilogue").requestEntity(MultiPart.class)) {
            CompletableFuture<?> completed = connection.completed.get();
            assertThat("Lazy reader retains the response", completed.isDone(), is(false));
            assertThat(readParts(parts, Kind.STRING), is((long) PART_LIMIT));
            assertThat("MIME completion releases the response with unread HTTP epilogue",
                       completed.isDone(), is(true));
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false", "true, false", "false, true", "true, true"})
    void fullMultipartIterationPreservesNativeHttp2Trailers(boolean decorated, boolean streamingUpload) {
        try (var connection = new Connection(Kind.STRING, decorated);
             var response = streamingUpload
                     ? connection.client.post("/multipart-trailers").outputStream(output -> {
                         output.write('A');
                         output.close();
                     })
                     : connection.client.get("/multipart-trailers").request();
             MultiPart parts = response.as(MultiPart.class)) {
            assertThat(response.protocolId(), is("h2"));
            assertThat(readParts(parts, Kind.STRING), is((long) PART_LIMIT));
            assertThat("Full multipart iteration finishes the response", connection.completed.get().isDone(), is(true));
            assertThat(response.trailers().get(RESULT_TRAILER).get(), is("complete"));
        }
    }

    @Test
    void trailerCallbackCanCloseResponseDuringFinalMultipartIteration() {
        try (var connection = new Connection(Kind.STRING);
             var response = connection.client.get("/multipart-trailers").request();
             MultiPart parts = response.as(MultiPart.class)) {
            assertThat(response.protocolId(), is("h2"));
            var callback = connection.trailers.get().thenRun(response::close);
            assertThat(readPart(parts.next(), Kind.STRING), is((long) PART_LIMIT));
            assertThat("Trailers are pending before final iteration", callback.isDone(), is(false));

            assertThat(parts.hasNext(), is(false));

            assertThat("Final iteration invoked the trailer callback", callback.isDone(), is(true));
            callback.join();
            assertThat(connection.completed.get().isDone(), is(true));
            assertThat(response.trailers().get(RESULT_TRAILER).get(), is("complete"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nativeHttp2MultipartCompletionUsesContentLength(boolean delayedEpilogue) {
        String path = delayedEpilogue ? DELAYED_EPILOGUE_PATH : KNOWN_LENGTH_TRAILERS_PATH;
        long contentLength = multipart(Kind.STRING, PART_LIMIT).length + (delayedEpilogue ? EPILOGUE.length : 0);
        try (var connection = new Connection(Kind.STRING, true);
             var response = connection.client.get(path).readTimeout(Duration.ofSeconds(5)).request()) {
            assertThat(response.protocolId(), is("h2"));
            assertThat("Response status for " + path, response.status(), is(Status.OK_200));
            assertThat(response.headers().get(HeaderNames.CONTENT_TYPE).get(), is(CONTENT_TYPE));
            assertThat(response.headers().contentLength().orElseThrow(), is(contentLength));
            assertThat(response.headers().get(HeaderNames.TRAILER).get(), is(RESULT_TRAILER.defaultCase()));

            try (MultiPart parts = response.as(MultiPart.class)) {
                assertThat(readParts(parts, Kind.STRING), is((long) PART_LIMIT));

                var completed = connection.completed.get();
                assertThat("Full multipart iteration completes the response", completed.isDone(), is(true));
                if (delayedEpilogue) {
                    assertThat("The server still withholds epilogue DATA",
                               connection.releasePendingResponse.isDone(), is(false));
                    var failure = assertThrows(IllegalStateException.class, response::trailers).getCause();
                    assertThat(failure, instanceOf(Http2Exception.class));
                    assertThat(((Http2Exception) failure).code(), is(Http2ErrorCode.CANCEL));
                } else {
                    assertThat(response.trailers().get(RESULT_TRAILER).get(), is("complete"));
                }
            }
        }
    }

    @Test
    void earlyMultipartCloseCancelsAdvertisedTrailersBeforeResponseCompletion() {
        try (var connection = new Connection(Kind.STRING);
             var response = connection.client.get("/multipart-pending-trailers").request();
             MultiPart parts = response.as(MultiPart.class)) {
            assertThat(response.protocolId(), is("h2"));
            assertThat(response.headers().get(HeaderNames.TRAILER).get(), is(RESULT_TRAILER.defaultCase()));
            var observed = connection.completed.get().thenApply(serviceResponse -> {
                var trailers = serviceResponse.trailers();
                assertThat("The completion callback can inspect the trailer failure without waiting",
                           trailers.isCompletedExceptionally(), is(true));
                return assertThrows(CompletionException.class, trailers::join).getCause();
            });

            parts.close();
            assertThat("Closing the uniterated multipart invokes the completion callback", observed.isDone(), is(true));
            Throwable failure = observed.join();
            assertThat(failure, instanceOf(Http2Exception.class));
            assertThat(((Http2Exception) failure).code(), is(Http2ErrorCode.CANCEL));

            parts.close();
            response.close();
            var trailerFailure = assertThrows(IllegalStateException.class, response::trailers);
            assertThat(trailerFailure.getCause(), is(failure));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void multipartCleanupDoesNotDrainTowardPendingNativeHttp2Trailers(boolean exhaust) {
        try (var connection = new Connection(Kind.STRING, true);
             var response = connection.client.get("/multipart-pending-trailers").request()) {
            assertThat(response.protocolId(), is("h2"));
            try (MultiPart parts = response.as(MultiPart.class)) {
                if (exhaust) {
                    assertThat(readParts(parts, Kind.STRING), is((long) PART_LIMIT));
                }
            }
            assertThat("Multipart cleanup completes while the server still withholds trailers",
                       connection.completed.get().isDone(), is(true));
            assertThat("Cleanup does not read the remaining entity through the service input",
                       connection.entityBytesRead.get(), is(exhaust ? multipart(Kind.STRING, PART_LIMIT).length : 0));
        }
    }

    @ParameterizedTest(name = "service reads initial DATA: {0}")
    @ValueSource(booleans = {false, true})
    void replacementMultipartCompletesBeforeNativeHttp2DataOrTrailers(boolean serviceReadsInitialData) {
        String path = serviceReadsInitialData ? REPLACEMENT_AFTER_DATA_PATH : REPLACEMENT_PATH;
        try (var connection = new Connection(Kind.STRING);
             var response = connection.client.get(path).readTimeout(Duration.ofSeconds(5)).request();
             MultiPart parts = response.as(MultiPart.class)) {
            assertThat(response.protocolId(), is("h2"));
            assertThat(response.headers().get(HeaderNames.TRAILER).get(), is(RESULT_TRAILER.defaultCase()));
            var completed = connection.completed.get();
            assertThat("The lazy multipart retains the response", completed.isDone(), is(false));
            assertThat("The service consumes the complete initial DATA when present",
                       connection.entityBytesRead.get(), is(serviceReadsInitialData ? EPILOGUE.length : 0));

            assertThat(readParts(parts, Kind.STRING), is(31L));

            assertThat("The server still withholds stream completion", connection.releasePendingResponse.isDone(), is(false));
            assertThat("Finishing the replacement multipart completes the response", completed.isDone(), is(true));
            var trailers = completed.join().trailers();
            assertThat("Cancellation settles the advertised trailer future", trailers.isCompletedExceptionally(), is(true));
            Throwable failure = assertThrows(CompletionException.class, trailers::join).getCause();
            assertThat(failure, instanceOf(Http2Exception.class));
            assertThat(((Http2Exception) failure).code(), is(Http2ErrorCode.CANCEL));
        }
    }

    @Test
    void replacementMultipartPreservesQueuedNativeTrailersWithoutReadingPastDelimiter() throws Exception {
        var observer = new StreamEndObserver();
        try (var connection = new Connection(Kind.STRING, false, false, observer);
             var response = connection.client.get(REPLACEMENT_WITH_TRAILERS_PATH).request();
             MultiPart parts = response.as(MultiPart.class)) {
            assertThat(response.protocolId(), is("h2"));
            assertThat(response.headers().get(HeaderNames.TRAILER).get(), is(RESULT_TRAILER.defaultCase()));
            var completed = connection.completed.get();
            assertThat("The native source receives END_STREAM", observer.outcome.get(5, TimeUnit.SECONDS),
                       is(StreamOutcome.COMPLETED));
            assertThat("Transport completion leaves the lazy response open", completed.isDone(), is(false));

            assertThat(readParts(parts, Kind.STRING), is(31L));

            assertThat("The replacement multipart completes the owning response", completed.isDone(), is(true));
            assertThat(response.trailers().get(RESULT_TRAILER).get(), is("complete"));
            assertThat("Final iteration closes the replacement body", connection.replacementCloses.get(), is(1));
            parts.close();
            response.close();
            assertThat("Repeated cleanup preserves a single close", connection.replacementCloses.get(), is(1));
        }
    }

    @ParameterizedTest(name = "{0}, advertises trailers: {1}")
    @CsvSource({"identity, false", "identity, true", "gzip, false", "deflate, false"})
    void replacementMultipartAfterOriginalDataFinishesWithoutReadingPastDelimiter(String encoding,
                                                                                   boolean advertisedTrailers) throws Exception {
        var observer = new StreamEndObserver();
        String path = advertisedTrailers ? REPLACEMENT_AFTER_END_WITH_TRAILERS_PATH : REPLACEMENT_AFTER_END_PATH;
        try (var connection = new Connection(Kind.STRING, false, false, observer);
             var response = connection.client.get(path).header(HeaderNames.ACCEPT_ENCODING, encoding).request();
             MultiPart parts = response.as(MultiPart.class)) {
            assertThat(response.protocolId(), is("h2"));
            assertThat(response.headers().contains(HeaderNames.TRAILER), is(advertisedTrailers));
            if (!encoding.equals("identity")) {
                assertThat(response.headers().get(HeaderNames.CONTENT_ENCODING).get(), is(encoding));
            }
            assertThat("The service consumed the original DATA before replacing it",
                       connection.entityBytesRead.get(), is(EPILOGUE.length));
            assertThat("The native source receives END_STREAM", observer.outcome.get(5, TimeUnit.SECONDS),
                       is(StreamOutcome.COMPLETED));
            var completed = connection.completed.get();
            assertThat("Transport completion leaves the lazy response open", completed.isDone(), is(false));

            assertThat(readParts(parts, Kind.STRING), is(31L));

            assertThat("Final iteration completes the response", completed.isDone(), is(true));
            if (advertisedTrailers) {
                assertThat(response.trailers().get(RESULT_TRAILER).get(), is("complete"));
            }
            assertThat("Final iteration closes the replacement body", connection.replacementCloses.get(), is(1));
            parts.close();
            response.close();
            assertThat("Repeated cleanup preserves a single close", connection.replacementCloses.get(), is(1));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"identity", "gzip", "deflate"})
    void forwardedMultipartCopyChecksForOriginalEof(String encoding) throws Exception {
        var observer = new StreamEndObserver();
        try (var connection = new Connection(Kind.STRING, true, false, observer);
             var response = connection.client.get(FORWARDED_PATH).header(HeaderNames.ACCEPT_ENCODING, encoding).request()) {
            assertThat(response.protocolId(), is("h2"));
            assertThat(response.headers().contains(HeaderNames.TRAILER), is(false));
            if (!encoding.equals("identity")) {
                assertThat(response.headers().get(HeaderNames.CONTENT_ENCODING).get(), is(encoding));
            }
            assertThat("The native source receives END_STREAM", observer.outcome.get(5, TimeUnit.SECONDS),
                       is(StreamOutcome.COMPLETED));
            var completed = connection.completed.get();
            ReadableEntity original = response.entity();
            var completions = new AtomicInteger();
            ReadableEntity copy = original.copy(completions::incrementAndGet);
            try (MultiPart parts = copy.as(MultiPart.class)) {
                assertThat("Transport completion leaves the lazy response open", completed.isDone(), is(false));
                assertThat(parts.next().as(String.class), is("A".repeat(PART_LIMIT)));
                assertThat(parts.hasNext(), is(false));

                assertThat("The service forwarded the whole decoded body",
                           connection.entityBytesRead.get(), is(multipart(Kind.STRING, PART_LIMIT).length));
                assertThat("Final iteration checks EOF through the forwarding service", connection.entityEofReads.get(), is(1));
                assertThat("Final iteration completes the response", completed.isDone(), is(true));
                assertThat(original.consumed(), is(true));
                assertThat(copy.consumed(), is(true));
                original.consume();
                copy.consume();
            }
            assertThat("The copied entity completes once", completions.get(), is(1));
            assertThat("Final iteration closes the forwarding stream once", connection.forwardedCloses.get(), is(1));
        }
    }

    @ParameterizedTest(name = "HTTP/1 fallback: {0}")
    @ValueSource(booleans = {false, true})
    void prebufferedMultipartCompletesWithoutWaitingForDelayedTrailers(boolean http1Fallback) {
        try (var connection = new Connection(Kind.STRING, false, http1Fallback);
             var response = connection.client.get(PREBUFFERED_PATH).readTimeout(Duration.ofSeconds(5)).request();
             MultiPart parts = response.as(MultiPart.class)) {
            assertThat(response.protocolId(), is(http1Fallback ? "http/1.1" : "h2"));
            assertThat(readParts(parts, Kind.STRING), is((long) PART_LIMIT));
            assertThat("The server still withholds trailers", connection.releasePendingResponse.isDone(), is(false));
            var completed = connection.completed.get();
            assertThat("Full multipart iteration finishes the response", completed.isDone(), is(true));
            if (!http1Fallback) {
                var trailers = completed.join().trailers();
                assertThat("Cancellation settles the advertised trailer future", trailers.isCompletedExceptionally(), is(true));
                Throwable failure = assertThrows(CompletionException.class, trailers::join).getCause();
                assertThat(failure, instanceOf(Http2Exception.class));
                assertThat(((Http2Exception) failure).code(), is(Http2ErrorCode.CANCEL));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fullyConsumedMultipartCompletesRetainedEntityAndCopyOnce(boolean decorated) {
        try (var connection = new Connection(Kind.STRING, decorated);
             var response = connection.client.get("/accepted").request()) {
            ReadableEntity original = response.entity();
            var completions = new AtomicInteger();
            ReadableEntity copy = original.copy(completions::incrementAndGet);
            try (MultiPart parts = copy.as(MultiPart.class)) {
                assertThat(original.consumed(), is(false));
                assertThat(copy.consumed(), is(false));
                assertThat(readParts(parts, Kind.STRING), is((long) PART_LIMIT));
                assertThat("Full multipart iteration completes the retained entity", original.consumed(), is(true));
                assertThat("Full multipart iteration completes its copy", copy.consumed(), is(true));
                assertThat(completions.get(), is(1));
                original.consume();
                copy.consume();
                assertThat("Repeated consumption preserves single completion", completions.get(), is(1));
            }
            assertThat("Closing the completed multipart preserves single completion", completions.get(), is(1));
        }
    }

    @Test
    void http1FallbackMultipartCompletesCopiesAndPreservesConnectionReuse() {
        try (var connection = new Connection(Kind.STRING, false, true)) {
            String firstConnection = null;
            for (int request = 0; request < 2; request++) {
                try (var response = connection.client.get("/accepted").request()) {
                    assertThat("H1-only server selects the HTTP/1.1 fallback", response.protocolId(), is("http/1.1"));
                    String socket = response.headers().get(CONNECTION_ID).get();
                    if (request == 0) {
                        firstConnection = socket;
                    } else {
                        assertThat("Full fallback consumption preserves H1 keep-alive", socket, is(firstConnection));
                    }
                    ReadableEntity original = response.entity();
                    var completions = new AtomicInteger();
                    ReadableEntity copy = original.copy(completions::incrementAndGet);
                    try (MultiPart parts = copy.as(MultiPart.class)) {
                        assertThat(readParts(parts, Kind.STRING), is((long) PART_LIMIT));
                        assertThat(original.consumed(), is(true));
                        assertThat(copy.consumed(), is(true));
                        assertThat(completions.get(), is(1));
                        original.consume();
                        copy.consume();
                        assertThat(completions.get(), is(1));
                    }
                    assertThat("Closing completed fallback multipart preserves single completion", completions.get(), is(1));
                }
            }
        }
    }

    @Test
    void replacementMultipartCompletesHttp1FallbackWithoutReadingPastDelimiter() {
        String terminal = "0\r\nX-Multipart-Result: complete\r\n\r\n";
        String wireResponse = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nTrailer: "
                + RESULT_TRAILER.defaultCase() + "\r\n\r\n" + terminal;
        var connection = new BufferedHttp1Connection(wireResponse);
        var completions = new AtomicInteger();
        var replacementCloses = new AtomicInteger();
        var client = Http2Client.builder()
                .baseUri("http://localhost")
                .mediaContext(mediaContext(Kind.STRING))
                .shareConnectionCache(false)
                .addService((chain, request) -> {
                    request.whenComplete().thenRun(completions::incrementAndGet);
                    return replaceWithMultipart(chain.proceed(request), replacementCloses);
                })
                .protocolConfig(Http2ClientProtocolConfig.builder().priorKnowledge(false).build())
                .build();
        try (var response = client.get("/replacement").connection(connection).request();
             MultiPart parts = response.as(MultiPart.class)) {
            assertThat(response.protocolId(), is("http/1.1"));
            assertThat(response.status(), is(Status.OK_200));
            assertThat("The HTTP/1 final chunk and trailers are buffered", connection.reader().available(), is(terminal.length()));
            assertThat("The lazy multipart retains the response", completions.get(), is(0));

            assertThat(readParts(parts, Kind.STRING), is(31L));

            assertThat("Final iteration completes the response", completions.get(), is(1));
            assertThat("Final iteration closes the replacement body", replacementCloses.get(), is(1));
            assertThat("Fallback cleanup consumes the buffered HTTP/1 trailers", connection.reader().available(), is(0));
            parts.close();
            response.close();
            assertThat("Repeated cleanup preserves a single completion", completions.get(), is(1));
            assertThat("Repeated cleanup preserves a single close", replacementCloses.get(), is(1));
        } finally {
            client.closeResource();
        }
    }

    @ParameterizedTest(name = "Decorated HTTP/1 fallback: {0}")
    @ValueSource(booleans = {false, true})
    void http1FallbackPartialMultipartCloseCompletesResponse(boolean decorated) throws IOException {
        try (var connection = new Connection(Kind.STRING, decorated, true)) {
            try (var response = connection.client.get("/streamed").request()) {
                assertThat(response.protocolId(), is("http/1.1"));
                CompletableFuture<?> completed = connection.completed.get();
                try (MultiPart parts = response.as(MultiPart.class)) {
                    assertThat(parts.next().inputStream().read(), is((int) 'A'));
                    assertThat(completed.isDone(), is(false));
                }
                assertThat("Partial multipart cleanup completes the fallback response", completed.isDone(), is(true));
                assertThat("Multipart cleanup closes the service decorator", connection.forwardedCloses.get(),
                           is(decorated ? 1 : 0));
            }
            assertThat("Closing the response does not close the decorator again", connection.forwardedCloses.get(),
                       is(decorated ? 1 : 0));
            try (var response = connection.client.get("/accepted").request()) {
                assertThat(response.protocolId(), is("http/1.1"));
                assertThat(readParts(response.as(MultiPart.class), Kind.STRING), is((long) PART_LIMIT));
            }
        }
    }

    @Test
    void redirectAfterOutputStreamUploadCompletesMultipartCopiesOnce() {
        try (var connection = new Connection(Kind.STRING);
             var response = connection.client.post("/multipart-redirect")
                     .followRedirects(true)
                     .outputStream(output -> {
                         output.write("upload".getBytes(StandardCharsets.US_ASCII));
                         output.close();
                     })) {
            assertThat(response.protocolId(), is("h2"));
            assertThat(response.status(), is(Status.OK_200));
            assertThat(response.headers().contentLength().orElseThrow(),
                       is((long) multipart(Kind.STRING, PART_LIMIT).length));
            ReadableEntity original = response.entity();
            var completions = new AtomicInteger();
            ReadableEntity copy = original.copy(completions::incrementAndGet);
            try (MultiPart parts = copy.as(MultiPart.class)) {
                assertThat(readParts(parts, Kind.STRING), is((long) PART_LIMIT));
                assertThat(original.consumed(), is(true));
                assertThat(copy.consumed(), is(true));
                assertThat(completions.get(), is(1));
                original.consume();
                copy.consume();
                assertThat(completions.get(), is(1));
            }
            assertThat("Closing redirected multipart preserves single completion", completions.get(), is(1));
        }
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = {"INPUT_STREAM", "CUSTOM_STREAM"})
    void streamingPartsCanExceedConfiguredLimit(Kind kind) {
        try (var connection = new Connection(kind)) {
            byte[] payload = multipart(kind, 3 * PART_LIMIT, 31);
            connection.assertRequest(payload, Status.OK_200, 3L * PART_LIMIT + 31);
            try (var response = connection.client.get("/streamed").request()) {
                assertThat(response.status(), is(Status.OK_200));
                assertThat(readParts(response.as(MultiPart.class), kind), is(3L * PART_LIMIT + 31));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"gzip", "deflate"})
    void compressedMultipartUsesDecodedPartSize(String encoding) throws IOException {
        try (var connection = new Connection(Kind.STRING)) {
            for (int length : new int[] {PART_LIMIT, PART_LIMIT + 1}) {
                try (var response = connection.client.post("/parts")
                        .header(HeaderNames.CONTENT_TYPE, CONTENT_TYPE)
                        .header(HeaderNames.CONTENT_ENCODING, encoding)
                        .submit(encode(multipart(Kind.STRING, length), encoding))) {
                    assertThat(response.status(),
                               is(length == PART_LIMIT ? Status.OK_200 : Status.REQUEST_ENTITY_TOO_LARGE_413));
                    if (length == PART_LIMIT) {
                        assertThat(response.as(String.class), is(Integer.toString(PART_LIMIT)));
                    }
                }
            }
        }
    }

    private static byte[] encode(byte[] payload, String encoding) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (OutputStream encoder = switch (encoding) {
            case "gzip" -> new GZIPOutputStream(bytes);
            case "deflate" -> new DeflaterOutputStream(bytes);
            default -> throw new IllegalArgumentException("Unexpected encoding: " + encoding);
        }) {
            encoder.write(payload);
        }
        return bytes.toByteArray();
    }

    private static void sendEncoded(ServerResponse response, byte[] payload, String encoding) throws IOException {
        if (encoding.equals("identity")) {
            response.send(payload);
        } else {
            response.headers().set(HeaderNames.CONTENT_ENCODING, encoding);
            response.send(encode(payload, encoding));
        }
    }

    private static long readParts(MultiPart parts, Kind kind) {
        long count = 0;
        while (parts.hasNext()) {
            count += readPart(parts.next(), kind);
        }
        return count;
    }

    private static WebClientServiceResponse replaceWithMultipart(WebClientServiceResponse response,
                                                                 AtomicInteger replacementCloses) {
        var headers = WritableHeaders.create(response.headers()).set(HeaderNames.CONTENT_TYPE, CONTENT_TYPE);
        return WebClientServiceResponse.builder(response)
                .headers(ClientResponseHeaders.create(headers))
                .inputStream(new FilterInputStream(new ByteArrayInputStream(multipart(Kind.STRING, 31))) {
                    @Override
                    public int read(byte[] bytes, int offset, int length) throws IOException {
                        int read = super.read(bytes, offset, length);
                        assertThat("Do not read the replacement beyond the MIME delimiter", read, is(greaterThan(0)));
                        return read;
                    }

                    @Override
                    public void close() throws IOException {
                        replacementCloses.incrementAndGet();
                        super.close();
                    }
                })
                .build();
    }

    private static long readPart(ReadablePart part, Kind kind) {
        return switch (kind) {
            case STRING -> part.as(String.class).length();
            case JSON_B, JACKSON -> part.as(Payload.class).value.length();
            case CUSTOM, CUSTOM_STREAM -> part.as(PartSize.class).bytes;
            case INPUT_STREAM -> {
                try (InputStream stream = part.inputStream()) {
                    yield stream.transferTo(OutputStream.nullOutputStream());
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        };
    }

    private static long valueLength(Kind kind, int partBytes) {
        return switch (kind) {
            case JSON_B, JACKSON -> partBytes - 12L;
            default -> partBytes;
        };
    }

    private static byte[] multipart(Kind kind, int... partSizes) {
        StringBuilder payload = new StringBuilder();
        for (int i = 0; i < partSizes.length; i++) {
            boolean json = kind == Kind.JSON_B || kind == Kind.JACKSON;
            String value = "A".repeat(partSizes[i] - (json ? 12 : 0));
            String content = json ? "{\"value\":\"" + value + "\"}" : value;
            assertThat(content.getBytes(StandardCharsets.US_ASCII).length, is(partSizes[i]));
            payload.append("--").append(BOUNDARY).append("\r\n")
                    .append("Content-Disposition: form-data; name=part-").append(i).append("\r\n")
                    .append("Content-Type: ").append(json ? "application/json" : "text/plain").append("\r\n\r\n")
                    .append(content).append("\r\n");
        }
        payload.append("--").append(BOUNDARY).append("--\r\n");
        return payload.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static MediaContext mediaContext(Kind kind) {
        var builder = MediaContext.builder()
                .mediaSupportsDiscoverServices(false)
                .addMediaSupport(MultiPartSupport.create(Config.empty()));
        switch (kind) {
            case JSON_B -> builder.addMediaSupport(JsonbSupport.create());
            case JACKSON -> builder.addMediaSupport(JacksonSupport.create());
            case CUSTOM, CUSTOM_STREAM -> builder.addMediaSupport(new PartSizeSupport(kind == Kind.CUSTOM_STREAM));
            default -> { }
        }
        return builder.build();
    }

    private enum Kind {
        STRING,
        JSON_B,
        JACKSON,
        CUSTOM,
        INPUT_STREAM,
        CUSTOM_STREAM
    }

    public static final class Payload {
        public String value;
    }

    private static final class StreamEndObserver implements WebClientService, ObserverProvider {
        private final CompletableFuture<StreamOutcome> outcome = new CompletableFuture<>();

        @Override
        public boolean enabled() {
            return true;
        }

        @Override
        public Object scope() {
            return this;
        }

        @Override
        public WebClientServiceResponse handle(Chain chain, WebClientServiceRequest request) {
            return chain.proceed(request);
        }

        @Override
        public ObserverLifecycle createObserver() {
            return new ObserverLifecycle() {
                @Override
                public HttpTransportObserver start() {
                    return (_, _, _) -> new ConnectionObservation() {
                        @Override
                        public HandshakeObservation handshakeStarted() {
                            return HandshakeObservation.noop();
                        }

                        @Override
                        public void protocolSelected(String protocol) {
                        }

                        @Override
                        public StreamObservation streamOpened(Direction direction, Initiator initiator) {
                            return outcome::complete;
                        }

                        @Override
                        public void close(ConnectionOutcome connectionOutcome) {
                        }
                    };
                }

                @Override
                public CompletionStage<Void> stop() {
                    return CompletableFuture.completedStage(null);
                }
            };
        }
    }

    private static final class BufferedHttp1Connection implements ClientConnection, HelidonSocket {
        private final DataReader reader;
        private final DataWriter writer = SocketWriter.create(this);
        private byte[] response;

        private BufferedHttp1Connection(String response) {
            this.response = response.getBytes(StandardCharsets.US_ASCII);
            this.reader = DataReader.create(this);
        }

        @Override
        public byte[] get() {
            byte[] bytes = response;
            response = null;
            return bytes;
        }

        @Override
        public DataReader reader() {
            return reader;
        }

        @Override
        public DataWriter writer() {
            return writer;
        }

        @Override
        public String channelId() {
            return socketId();
        }

        @Override
        public HelidonSocket helidonSocket() {
            return this;
        }

        @Override
        public void readTimeout(Duration readTimeout) {
        }

        @Override
        public void closeResource() {
        }

        @Override
        public boolean protocolNegotiated() {
            return true;
        }

        @Override
        public String protocol() {
            return "http/1.1";
        }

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
            return "buffered-http1";
        }

        @Override
        public String childSocketId() {
            return socketId();
        }
    }

    private static final class Connection implements AutoCloseable {
        private final WebServer server;
        private final Http2Client client;
        private final AtomicReference<CompletableFuture<WebClientServiceResponse>> completed = new AtomicReference<>();
        private final AtomicReference<CompletableFuture<?>> trailers = new AtomicReference<>();
        private final CompletableFuture<Void> partialBodySent = new CompletableFuture<>();
        private final CompletableFuture<Void> releasePendingResponse = new CompletableFuture<>();
        private final AtomicInteger entityBytesRead = new AtomicInteger();
        private final AtomicInteger entityEofReads = new AtomicInteger();
        private final AtomicInteger forwardedCloses = new AtomicInteger();
        private final AtomicInteger replacementCloses = new AtomicInteger();

        private Connection(Kind kind) {
            this(kind, false);
        }

        private Connection(Kind kind, boolean decorated) {
            this(kind, decorated, false);
        }

        private Connection(Kind kind, boolean decorated, boolean http1Fallback) {
            this(kind, decorated, http1Fallback, null);
        }

        private Connection(Kind kind, boolean decorated, boolean http1Fallback, StreamEndObserver observer) {
            MediaContext context = mediaContext(kind);
            var builder = WebServer.builder()
                    .host("127.0.0.1")
                    .port(0)
                    .mediaContext(context)
                    .contentEncoding(ContentEncodingContext.builder()
                            .addContentEncoding(GzipEncoding.create())
                            .addContentEncoding(DeflateEncoding.create())
                            .build());
            if (http1Fallback) {
                builder.protocolsDiscoverServices(false)
                        .addConnectionSelector(Http1ConnectionSelector.builder()
                                .config(Http1Config.create())
                                .build());
            } else {
                builder.addProtocol(Http2Config.builder().maxBufferedEntitySize(Size.create(PART_LIMIT)).build());
            }
            server = builder.routing(rules -> rules
                            .post("/multipart-redirect", (req, res) -> {
                                req.content().consume();
                                res.status(Status.SEE_OTHER_303).header(HeaderNames.LOCATION, "/accepted").send();
                            })
                            .post("/parts",
                                  (req, res) -> res.send(Long.toString(readParts(req.content().as(MultiPart.class), kind))))
                            .get("/accepted", (req, res) -> {
                                res.headers().set(HeaderNames.CONTENT_TYPE, CONTENT_TYPE);
                                res.headers().set(CONNECTION_ID, req.socketId());
                                res.send(multipart(kind, PART_LIMIT));
                            })
                            .get("/rejected", (_, res) -> {
                                res.headers().set(HeaderNames.CONTENT_TYPE, CONTENT_TYPE);
                                res.send(multipart(kind, PART_LIMIT + 1));
                            })
                            .get("/multiple", (_, res) -> {
                                res.headers().set(HeaderNames.CONTENT_TYPE, CONTENT_TYPE);
                                res.send(multipart(kind, PART_LIMIT, PART_LIMIT));
                            })
                            .get("/streamed", (_, res) -> {
                                res.headers().set(HeaderNames.CONTENT_TYPE, CONTENT_TYPE);
                                res.send(multipart(kind, 3 * PART_LIMIT, 31));
                            })
                            .get(DRAIN_ON_CLOSE_PATH, (req, res) -> {
                                res.headers().set(HeaderNames.CONTENT_TYPE, CONTENT_TYPE);
                                res.headers().set(CONNECTION_ID, req.socketId());
                                String encoding = req.headers().get(HeaderNames.ACCEPT_ENCODING).get();
                                byte[] prefix = Arrays.copyOf(multipart(kind, 3 * PART_LIMIT), 2 * PART_LIMIT);
                                if (!encoding.equals("identity")) {
                                    res.headers().set(HeaderNames.CONTENT_ENCODING, encoding);
                                    prefix = encode(prefix, encoding);
                                }
                                try (OutputStream output = res.outputStream()) {
                                    output.write(prefix);
                                    output.flush();
                                    partialBodySent.complete(null);
                                    releasePendingResponse.join();
                                }
                            })
                            .get("/multipart-trailers", (_, res) -> sendMultipartWithTrailers(res, false))
                            .post("/multipart-trailers", (req, res) -> {
                                req.content().consume();
                                sendMultipartWithTrailers(res, false);
                            })
                            .get("/multipart-pending-trailers", (_, res) -> sendMultipartWithTrailers(res, true))
                            .get(KNOWN_LENGTH_TRAILERS_PATH, (_, res) -> sendKnownLengthMultipartWithTrailers(res, false))
                            .get(DELAYED_EPILOGUE_PATH, (_, res) -> sendKnownLengthMultipartWithTrailers(res, true))
                            .get(REPLACEMENT_PATH, (_, res) -> {
                                res.headers().set(HeaderNames.TRAILER, RESULT_TRAILER.defaultCase());
                                res.trailers().set(RESULT_TRAILER, "complete");
                                try (SseSink _ = res.sink(SseSink.TYPE)) {
                                    // Opening the sink flushes HTTP/2 headers before any DATA.
                                    releasePendingResponse.join();
                                }
                            })
                            .get(REPLACEMENT_AFTER_DATA_PATH, (_, res) -> {
                                res.headers().set(HeaderNames.TRAILER, RESULT_TRAILER.defaultCase());
                                res.trailers().set(RESULT_TRAILER, "complete");
                                try (OutputStream output = res.outputStream()) {
                                    output.write(EPILOGUE);
                                    output.flush();
                                    releasePendingResponse.join();
                                    output.write(EPILOGUE);
                                }
                            })
                            .get(REPLACEMENT_WITH_TRAILERS_PATH, (_, res) -> {
                                res.headers().set(HeaderNames.TRAILER, RESULT_TRAILER.defaultCase());
                                res.trailers().set(RESULT_TRAILER, "complete");
                                try (SseSink _ = res.sink(SseSink.TYPE)) {
                                    // Flush initial HEADERS separately from the trailing HEADERS.
                                }
                            })
                            .get(REPLACEMENT_AFTER_END_PATH, (req, res) ->
                                    sendEncoded(res, EPILOGUE, req.headers().get(HeaderNames.ACCEPT_ENCODING).get()))
                            .get(REPLACEMENT_AFTER_END_WITH_TRAILERS_PATH, (_, res) -> {
                                res.headers().set(HeaderNames.TRAILER, RESULT_TRAILER.defaultCase());
                                res.trailers().set(RESULT_TRAILER, "complete");
                                res.send(EPILOGUE);
                            })
                            .get(FORWARDED_PATH, (req, res) -> {
                                res.headers().set(HeaderNames.CONTENT_TYPE, CONTENT_TYPE);
                                sendEncoded(res, multipart(Kind.STRING, PART_LIMIT),
                                            req.headers().get(HeaderNames.ACCEPT_ENCODING).get());
                            })
                            .get(PREBUFFERED_PATH, (_, res) -> {
                                res.headers().set(HeaderNames.CONTENT_TYPE, CONTENT_TYPE);
                                res.headers().set(HeaderNames.TRAILER, RESULT_TRAILER.defaultCase());
                                res.trailers().set(RESULT_TRAILER, "complete");
                                try (OutputStream output = res.outputStream()) {
                                    output.write(multipart(Kind.STRING, PART_LIMIT));
                                    output.flush();
                                    releasePendingResponse.join();
                                }
                            })
                            .get("/epilogue", (_, res) -> {
                                res.headers().set(HeaderNames.CONTENT_TYPE, CONTENT_TYPE);
                                byte[] parts = multipart(kind, PART_LIMIT);
                                byte[] body = Arrays.copyOf(parts, parts.length + 3 * PART_LIMIT);
                                Arrays.fill(body, parts.length, body.length, (byte) 'E');
                                res.send(body);
                            }))
                    .build()
                    .start();
            var clientBuilder = Http2Client.builder()
                    .baseUri("http://127.0.0.1:" + server.port())
                    .mediaContext(context)
                    .addService((chain, request) -> {
                        completed.set(request.whenComplete().toCompletableFuture());
                        var response = chain.proceed(request);
                        trailers.set(response.trailers());
                        String path = request.uri().path().path();
                        if (path.equals(REPLACEMENT_WITH_TRAILERS_PATH)) {
                            return replaceWithMultipart(response, replacementCloses);
                        }
                        if (path.equals(REPLACEMENT_AFTER_END_PATH) || path.equals(REPLACEMENT_AFTER_END_WITH_TRAILERS_PATH)) {
                            try {
                                byte[] original = new byte[EPILOGUE.length];
                                int read = response.inputStream().orElseThrow().readNBytes(original, 0, original.length);
                                assertThat(original, is(EPILOGUE));
                                entityBytesRead.set(read);
                            } catch (IOException e) {
                                throw new UncheckedIOException(e);
                            }
                            return replaceWithMultipart(response, replacementCloses);
                        }
                        if (path.equals(PREBUFFERED_PATH)) {
                            InputStream original = response.inputStream().orElseThrow();
                            byte[] prefetched = new byte[multipart(Kind.STRING, PART_LIMIT).length];
                            try {
                                assertThat(original.readNBytes(prefetched, 0, prefetched.length), is(prefetched.length));
                            } catch (IOException e) {
                                throw new UncheckedIOException(e);
                            }
                            return WebClientServiceResponse.builder(response)
                                    .inputStream(new SequenceInputStream(new ByteArrayInputStream(prefetched), original))
                                    .build();
                        }
                        if (path.equals(REPLACEMENT_PATH) || path.equals(REPLACEMENT_AFTER_DATA_PATH)) {
                            if (path.equals(REPLACEMENT_AFTER_DATA_PATH)) {
                                try {
                                    byte[] initial = new byte[EPILOGUE.length];
                                    int read = response.inputStream().orElseThrow().read(initial);
                                    assertThat(read, is(initial.length));
                                    assertThat(initial, is(EPILOGUE));
                                    entityBytesRead.addAndGet(read);
                                } catch (IOException e) {
                                    throw new UncheckedIOException(e);
                                }
                            }
                            var headers = WritableHeaders.create(response.headers());
                            headers.set(HeaderNames.CONTENT_TYPE, CONTENT_TYPE);
                            return WebClientServiceResponse.builder(response)
                                    .headers(ClientResponseHeaders.create(headers))
                                    .inputStream(new ByteArrayInputStream(multipart(Kind.STRING, 31)))
                                    .build();
                        }
                        if (decorated) {
                            InputStream input = response.inputStream().orElseThrow();
                            if (path.equals(FORWARDED_PATH) && response.headers().contains(HeaderNames.CONTENT_ENCODING)) {
                                // The decoder can finish reading the wire body before the service returns.
                                var replay = new PushbackInputStream(input);
                                try {
                                    int firstByte = replay.read();
                                    assertThat(firstByte, is((int) '-'));
                                    replay.unread(firstByte);
                                } catch (IOException e) {
                                    throw new UncheckedIOException(e);
                                }
                                input = replay;
                            }
                            return WebClientServiceResponse.builder(response)
                                    .inputStream(new FilterInputStream(input) {
                                        @Override
                                        public int read(byte[] bytes, int offset, int length) throws IOException {
                                            int read = super.read(bytes, offset, length);
                                            if (read > 0) {
                                                entityBytesRead.addAndGet(read);
                                            } else if (read == -1) {
                                                entityEofReads.incrementAndGet();
                                            }
                                            return read;
                                        }

                                        @Override
                                        public void close() throws IOException {
                                            forwardedCloses.incrementAndGet();
                                            if (path.equals(DRAIN_ON_CLOSE_PATH)) {
                                                try (InputStream delegate = in) {
                                                    assertThat("Abandonment prevents draining more DATA",
                                                               delegate.transferTo(OutputStream.nullOutputStream()), is(0L));
                                                }
                                                return;
                                            }
                                            if (http1Fallback) {
                                                assertThat("Fallback decorator cleanup sees EOF", in.read(), is(-1));
                                            }
                                            super.close();
                                        }
                                    })
                                    .build();
                        }
                        return response;
                    })
                    .protocolConfig(Http2ClientProtocolConfig.builder()
                            .priorKnowledge(!http1Fallback)
                            .maxBufferedEntitySize(Size.create(PART_LIMIT))
                            .build())
                    .shareConnectionCache(false);
            if (observer != null) {
                clientBuilder.addService(observer);
            }
            client = clientBuilder.build();
        }

        @Override
        public void close() {
            releasePendingResponse.complete(null);
            try {
                client.closeResource();
            } finally {
                server.stop();
            }
        }

        private void sendMultipartWithTrailers(ServerResponse response, boolean pending) throws IOException {
            response.headers().set(HeaderNames.CONTENT_TYPE, CONTENT_TYPE);
            response.headers().set(HeaderNames.TRAILER, RESULT_TRAILER.defaultCase());
            response.trailers().set(RESULT_TRAILER, "complete");
            try (OutputStream output = response.outputStream()) {
                output.write(multipart(Kind.STRING, PART_LIMIT));
                output.flush();
                if (pending) {
                    output.write(EPILOGUE);
                    output.flush();
                    releasePendingResponse.join();
                }
            }
        }

        private void sendKnownLengthMultipartWithTrailers(ServerResponse response, boolean delayedEpilogue) throws IOException {
            byte[] body = multipart(Kind.STRING, PART_LIMIT);
            response.contentLength(body.length + (delayedEpilogue ? EPILOGUE.length : 0));
            response.headers().set(HeaderNames.CONTENT_TYPE, CONTENT_TYPE);
            response.headers().set(HeaderNames.TRAILER, RESULT_TRAILER.defaultCase());
            response.trailers().set(RESULT_TRAILER, "complete");
            try (OutputStream output = response.outputStream()) {
                output.write(body);
                output.flush();
                if (delayedEpilogue) {
                    releasePendingResponse.join();
                    output.write(EPILOGUE);
                }
            }
        }

        private void assertRequest(byte[] payload, Status status, long count) {
            try (var response = client.post("/parts")
                    .header(HeaderNames.CONTENT_TYPE, CONTENT_TYPE)
                    .submit(payload)) {
                assertThat(response.status(), is(status));
                if (status == Status.OK_200) {
                    assertThat(response.as(String.class), is(Long.toString(count)));
                }
            }
        }
    }

    private static final class PartSize {
        private final long bytes;

        private PartSize(long bytes) {
            this.bytes = bytes;
        }
    }

    private static final class PartSizeSupport implements MediaSupport {
        private final boolean streaming;

        private PartSizeSupport(boolean streaming) {
            this.streaming = streaming;
        }

        @Override
        public String name() {
            return "part-size";
        }

        @Override
        public String type() {
            return "part-size";
        }

        @SuppressWarnings("unchecked")
        @Override
        public <T> ReaderResponse<T> reader(GenericType<T> type, Headers headers) {
            if (type.rawType() == PartSize.class) {
                return new ReaderResponse<>(SupportLevel.SUPPORTED,
                                            () -> (EntityReader<T>) new PartSizeReader(streaming));
            }
            return ReaderResponse.unsupported();
        }

        @Override
        public <T> ReaderResponse<T> reader(GenericType<T> type, Headers requestHeaders, Headers responseHeaders) {
            return reader(type, responseHeaders);
        }
    }

    private static final class PartSizeReader implements EntityReader<PartSize> {
        private final boolean streaming;

        private PartSizeReader(boolean streaming) {
            this.streaming = streaming;
        }

        @Override
        public boolean streaming() {
            return streaming;
        }

        @Override
        public PartSize read(GenericType<PartSize> type, InputStream stream, Headers headers) {
            try (stream) {
                return new PartSize(streaming
                        ? stream.transferTo(OutputStream.nullOutputStream())
                        : stream.readAllBytes().length);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (RuntimeException e) {
                throw new RuntimeException("Custom provider wrapped input failure", e);
            }
        }

        @Override
        public PartSize read(GenericType<PartSize> type, InputStream stream, Headers requestHeaders, Headers responseHeaders) {
            return read(type, stream, responseHeaders);
        }
    }
}
