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

package io.helidon.webclient.http2;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.common.Size;
import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.http.ClientRequestHeaders;
import io.helidon.http.ClientResponseHeaders;
import io.helidon.http.HeaderNames;
import io.helidon.http.Headers;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2GoAway;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2HuffmanEncoder;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.http.http2.Http2Setting;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.http.http2.Http2Util;
import io.helidon.http.http2.Http2WindowUpdate;
import io.helidon.webclient.api.ClientConnection;
import io.helidon.webclient.api.ClientRequest;
import io.helidon.webclient.api.ClientUri;
import io.helidon.webclient.api.WebClient;
import io.helidon.webclient.api.WebClientServiceRequest;
import io.helidon.webclient.api.WebClientServiceResponse;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Http2ClientConnectionTest {
    private static final Duration TEST_WAIT_TIMEOUT = Duration.ofSeconds(10);
    private static final io.helidon.http.HeaderName SHARED_HEADER = HeaderNames.create("x-shared");
    private static final io.helidon.http.HeaderName LARGE_HEADER = HeaderNames.create("x-large");
    private static final io.helidon.http.HeaderName GRPC_STATUS_HEADER = HeaderNames.create("grpc-status");
    private static final Http2StreamConfig STREAM_CONFIG = new Http2StreamConfig() {
        @Override
        public boolean priorKnowledge() {
            return true;
        }

        @Override
        public int priority() {
            return 0;
        }

        @Override
        public Duration readTimeout() {
            return Duration.ofSeconds(1);
        }
    };

    @Test
    void pendingInboundHeadersDoNotRetainEmptyContinuations() {
        Http2ClientConnection.PendingInboundHeaders pendingHeaders =
                new Http2ClientConnection.PendingInboundHeaders(16_384);
        Http2FrameHeader headers = Http2FrameHeader.create(0,
                                                           Http2FrameTypes.HEADERS,
                                                           Http2Flag.HeaderFlags.create(0),
                                                           1);
        pendingHeaders.begin(headers, BufferData.empty());

        Http2FrameHeader continuation = Http2FrameHeader.create(0,
                                                                Http2FrameTypes.CONTINUATION,
                                                                Http2Flag.ContinuationFlags.create(0),
                                                                1);
        for (int i = 0; i < 1_000; i++) {
            pendingHeaders.add(continuation, BufferData.empty());
        }

        assertThat(pendingHeaders.frames().length, is(1));
    }

    @Test
    void pendingInboundHeadersLimitsRetainedFragments() {
        Http2ClientConnection.PendingInboundHeaders pendingHeaders =
                new Http2ClientConnection.PendingInboundHeaders(Long.MAX_VALUE);
        Http2FrameHeader headers = Http2FrameHeader.create(1,
                                                           Http2FrameTypes.HEADERS,
                                                           Http2Flag.HeaderFlags.create(0),
                                                           1);
        pendingHeaders.begin(headers, BufferData.create(new byte[1]));

        Http2FrameHeader continuation = Http2FrameHeader.create(1,
                                                                Http2FrameTypes.CONTINUATION,
                                                                Http2Flag.ContinuationFlags.create(0),
                                                                1);
        for (int i = 1; i < 8_192; i++) {
            pendingHeaders.add(continuation, BufferData.create(new byte[1]));
        }

        Http2Exception exception = assertThrows(Http2Exception.class,
                                                () -> pendingHeaders.add(continuation,
                                                                         BufferData.create(new byte[1])));
        assertThat(exception.code(), is(Http2ErrorCode.ENHANCE_YOUR_CALM));
        assertThat(exception.getMessage(), is("Too many header block fragments."));
        assertThat(pendingHeaders.frames().length, is(8_192));
    }

    @Test
    void readHeadersDoNotDependOnCallerDecodeOrder() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream firstStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream secondStream = connection.createStream(STREAM_CONFIG);

            firstStream.writeHeaders(requestHeaders(), false);
            secondStream.writeHeaders(requestHeaders(), false);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            assertHeadersDecodeInArrivalOrder(test,
                                              firstStream,
                                              secondStream,
                                              new Http2FrameData[] {
                                                      encodedHeaderFrame(firstStream.streamId(),
                                                                         encodedResponseHeaders(false),
                                                                         inboundTable,
                                                                         huffman)
                                              },
                                              new Http2FrameData[] {
                                                      encodedHeaderFrame(secondStream.streamId(),
                                                                         encodedResponseHeaders(true),
                                                                         inboundTable,
                                                                         huffman)
                                              });
            firstStream.close();
            secondStream.close();
            connection.close();
        }
    }

    @Test
    void splitHeadersDoNotDependOnCallerDecodeOrder() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream firstStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream secondStream = connection.createStream(STREAM_CONFIG);

            firstStream.writeHeaders(requestHeaders(), false);
            secondStream.writeHeaders(requestHeaders(), false);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            assertHeadersDecodeInArrivalOrder(test,
                                              firstStream,
                                              secondStream,
                                              encodedSplitHeaderFrames(firstStream.streamId(),
                                                                      encodedResponseHeaders(false),
                                                                      inboundTable,
                                                                      huffman),
                                              encodedSplitHeaderFrames(secondStream.streamId(),
                                                                      encodedResponseHeaders(true),
                                                                      inboundTable,
                                                                      huffman));
            firstStream.close();
            secondStream.close();
            connection.close();
        }
    }

    @Test
    void decodedResponseHeadersExceedingConfiguredLimitCloseConnection() {
        int maxHeadersSize = 29;
        try (MockedConnectionTestContext test = new MockedConnectionTestContext(maxHeadersSize)) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

            stream.writeHeaders(requestHeaders(), false);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2FrameData[] response = encodedSplitHeaderFrames(stream.streamId(),
                                                                 encodedResponseHeaders(false),
                                                                 inboundTable,
                                                                 Http2HuffmanEncoder.create());
            long encodedSize = response[0].header().length() + response[1].header().length();
            assertThat(encodedSize, lessThan((long) maxHeadersSize));

            try {
                test.offerInbound(response);
                test.assertConnectionClosed();
                Http2Exception exception = assertThrows(Http2Exception.class,
                                                        () -> stream.readHeaders(Duration.ofMillis(100)));
                assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
                assertThat(exception.getMessage(), is("Response Header Fields Too Large"));
            } finally {
                stream.close();
                connection.close();
            }
        }
    }

    @Test
    void rawStatusLengthCountsAgainstConfiguredLimit() {
        int maxHeadersSize = 12;
        try (MockedConnectionTestContext test = new MockedConnectionTestContext(maxHeadersSize)) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

            stream.writeHeaders(requestHeaders(), false);

            byte[] headerBlock = {
                    0x08, 0x0A,
                    '0', '0', '0', '0', '0', '0', '0', '2', '0', '0'
            };
            Http2FrameData response = new Http2FrameData(
                    Http2FrameHeader.create(headerBlock.length,
                                            Http2FrameTypes.HEADERS,
                                            Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                                            stream.streamId()),
                    BufferData.create(headerBlock));

            try {
                test.offerInbound(response);
                test.assertConnectionClosed();
                Http2Exception exception = assertThrows(Http2Exception.class,
                                                        () -> stream.readHeaders(Duration.ofMillis(100)));
                assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
                assertThat(exception.getMessage(), is("Response Header Fields Too Large"));
            } finally {
                stream.close();
                connection.close();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"099, false", "099, true", "600, false", "600, true"})
    void outOfRangeStatusReturnsInternalServerErrorWithBody(String value, boolean literalName) {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            try {
                stream.writeHeaders(requestHeaders(), true);
                BufferData block = BufferData.create(16);
                writePseudoHeader(block, "status", value, literalName);
                block.rewind();
                byte[] body = "error".getBytes(StandardCharsets.UTF_8);
                test.offerInbound(rawHeaderFrame(stream.streamId(), block, Http2Flag.END_OF_HEADERS),
                                  dataFrame(stream.streamId(), body, true));

                assertThat(stream.readHeaders(TEST_WAIT_TIMEOUT).status(), is(Status.INTERNAL_SERVER_ERROR_500));
                assertThat(stream.read().readBytes(), is(body));
                assertThat(stream.read().available(), is(0));
            } finally {
                stream.close();
                connection.close();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"authority, example.com, false", "authority, example.com, true",
            "status, 0200, false", "status, 0200, true", "status, abc, false", "status, abc, true"})
    void invalidResponsePseudoHeaderResetsStreamAndPreservesHpackTable(String name,
                                                                      String value,
                                                                      boolean literalName) throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream invalidStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream siblingStream = connection.createStream(STREAM_CONFIG);
            try {
                invalidStream.writeHeaders(requestHeaders(), true);
                siblingStream.writeHeaders(requestHeaders(), true);

                BufferData block = BufferData.create(128);
                if (name.equals("authority")) {
                    block.write(0x88); // Indexed :status: 200.
                }
                writePseudoHeader(block, name, value, literalName);
                block.write(0x40); // Literal with incremental indexing and a literal name.
                block.write(6);
                block.writeAscii("x-sync");
                block.write(2);
                block.writeAscii("ok");
                block.rewind();
                test.offerInbound(rawHeaderFrame(invalidStream.streamId(), block));

                Http2Exception failure = assertThrows(Http2Exception.class,
                                                      () -> invalidStream.readHeaders(TEST_WAIT_TIMEOUT));
                assertThat(failure.code(), is(Http2ErrorCode.PROTOCOL));
                Http2FrameData reset = test.awaitWrittenFrame(Http2FrameType.RST_STREAM);
                assertThat(reset.header().streamId(), is(invalidStream.streamId()));
                assertThat(Http2RstStream.create(reset.data()).errorCode(), is(Http2ErrorCode.PROTOCOL));

                // Static :status: 200 followed by dynamic table entry 62 (x-sync: ok).
                test.offerInbound(rawHeaderFrame(siblingStream.streamId(), BufferData.create(new byte[] {(byte) 0x88,
                                                                                                       (byte) 0xbe})));
                Http2Headers siblingHeaders = siblingStream.readHeaders(TEST_WAIT_TIMEOUT);
                assertThat(siblingHeaders.status(), is(Status.OK_200));
                assertThat(siblingHeaders.httpHeaders().get(HeaderNames.create("x-sync")).get(), is("ok"));
            } finally {
                invalidStream.close();
                siblingStream.close();
                connection.close();
            }
        }
    }

    @Test
    void decodedResponseHeadersExceedingConfiguredLimitFailSiblingStreams() {
        int maxHeadersSize = 29;
        try (MockedConnectionTestContext test = new MockedConnectionTestContext(maxHeadersSize)) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream firstStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream secondStream = connection.createStream(STREAM_CONFIG);

            firstStream.writeHeaders(requestHeaders(), false);
            secondStream.writeHeaders(requestHeaders(), false);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2FrameData[] response = encodedSplitHeaderFrames(firstStream.streamId(),
                                                                 encodedResponseHeaders(false),
                                                                 inboundTable,
                                                                 Http2HuffmanEncoder.create());
            long encodedSize = response[0].header().length() + response[1].header().length();
            assertThat(encodedSize, lessThan((long) maxHeadersSize));

            try {
                test.offerInbound(response);
                test.assertConnectionClosed();
                Http2Exception firstException = assertThrows(Http2Exception.class,
                                                             () -> firstStream.readHeaders(Duration.ofMillis(100)));
                assertThat(firstException.code(), is(Http2ErrorCode.PROTOCOL));
                assertThat(firstException.getMessage(), is("Response Header Fields Too Large"));
                Http2Exception secondException = assertThrows(Http2Exception.class,
                                                              () -> secondStream.readHeaders(Duration.ofMillis(100)));
                assertThat(secondException.code(), is(Http2ErrorCode.PROTOCOL));
                assertThat(secondException.getMessage(), is("Response Header Fields Too Large"));
            } finally {
                firstStream.close();
                secondStream.close();
                connection.close();
            }
        }
    }

    @Test
    void connectionFailurePropagatesToSiblingBodyAndTrailers() throws Exception {
        int maxHeadersSize = 29;
        ExecutorService readExecutor = Executors.newSingleThreadExecutor();
        try (MockedConnectionTestContext test = new MockedConnectionTestContext(maxHeadersSize)) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream failingStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream siblingStream = connection.createStream(STREAM_CONFIG);

            failingStream.writeHeaders(requestHeaders(), false);
            siblingStream.writeHeaders(requestHeaders(), true);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            WritableHeaders<?> siblingResponseHeaders = WritableHeaders.create();
            siblingResponseHeaders.set(HeaderNames.TRAILER, "grpc-status");
            Http2FrameData siblingResponse = encodedHeaderFrame(siblingStream.streamId(),
                                                                 Http2Headers.create(siblingResponseHeaders)
                                                                         .status(Status.OK_200),
                                                                 inboundTable,
                                                                 huffman);
            Http2FrameData[] failingResponse = encodedSplitHeaderFrames(failingStream.streamId(),
                                                                        encodedResponseHeaders(false),
                                                                        inboundTable,
                                                                        huffman);

            try {
                test.offerInbound(siblingResponse);
                assertThat(siblingStream.readHeaders().status(), is(Status.OK_200));

                CountDownLatch bodyReadStarted = new CountDownLatch(1);
                CompletableFuture<BufferData> bodyRead = CompletableFuture.supplyAsync(() -> {
                    bodyReadStarted.countDown();
                    return siblingStream.read();
                }, readExecutor);
                assertTrue(bodyReadStarted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));

                test.offerInbound(failingResponse);
                test.assertConnectionClosed();

                ExecutionException bodyFailure = assertThrows(ExecutionException.class,
                                                              () -> bodyRead.get(TEST_WAIT_TIMEOUT.toMillis(),
                                                                                 TimeUnit.MILLISECONDS));
                assertTrue(bodyFailure.getCause() instanceof Http2Exception);
                Http2Exception bodyException = (Http2Exception) bodyFailure.getCause();
                assertThat(bodyException.code(), is(Http2ErrorCode.PROTOCOL));
                assertThat(bodyException.getMessage(), is("Response Header Fields Too Large"));

                Http2Exception subsequentBodyException = assertThrows(Http2Exception.class, siblingStream::read);
                assertThat(subsequentBodyException.code(), is(Http2ErrorCode.PROTOCOL));
                assertThat(subsequentBodyException.getMessage(), is("Response Header Fields Too Large"));

                ExecutionException trailersFailure = assertThrows(ExecutionException.class,
                                                                  () -> siblingStream.trailers()
                                                                          .get(TEST_WAIT_TIMEOUT.toMillis(),
                                                                               TimeUnit.MILLISECONDS));
                assertTrue(trailersFailure.getCause() instanceof Http2Exception);
                Http2Exception trailersException = (Http2Exception) trailersFailure.getCause();
                assertThat(trailersException.code(), is(Http2ErrorCode.PROTOCOL));
                assertThat(trailersException.getMessage(), is("Response Header Fields Too Large"));
            } finally {
                failingStream.close();
                siblingStream.close();
                connection.close();
            }
        } finally {
            readExecutor.shutdownNow();
        }
    }

    @Test
    void splitHeaderBlockLimitIsIndependentOfBufferedEntityLimit() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext(Size.create(Long.MAX_VALUE))) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

            stream.writeHeaders(requestHeaders(), false);

            test.offerInbound(new Http2FrameData(Http2FrameHeader.create(16_384,
                                                                         Http2FrameTypes.HEADERS,
                                                                         Http2Flag.HeaderFlags.create(0),
                                                                         stream.streamId()),
                                                 BufferData.create(new byte[16_384])),
                              new Http2FrameData(Http2FrameHeader.create(16_384,
                                                                         Http2FrameTypes.CONTINUATION,
                                                                         Http2Flag.ContinuationFlags.create(0),
                                                                         stream.streamId()),
                                                 BufferData.create(new byte[16_384])),
                              new Http2FrameData(Http2FrameHeader.create(16_384,
                                                                         Http2FrameTypes.CONTINUATION,
                                                                         Http2Flag.ContinuationFlags.create(0),
                                                                         stream.streamId()),
                                                 BufferData.create(new byte[16_384])),
                              new Http2FrameData(Http2FrameHeader.create(16_384,
                                                                         Http2FrameTypes.CONTINUATION,
                                                                         Http2Flag.ContinuationFlags.create(0),
                                                                         stream.streamId()),
                                                 BufferData.create(new byte[16_384])),
                              new Http2FrameData(Http2FrameHeader.create(1,
                                                                         Http2FrameTypes.CONTINUATION,
                                                                         Http2Flag.ContinuationFlags.create(0),
                                                                         stream.streamId()),
                                                 BufferData.create(new byte[1])));

            try {
                test.assertConnectionClosed();
                Http2Exception exception = assertThrows(Http2Exception.class,
                                                        () -> stream.readHeaders(Duration.ofMillis(100)));
                assertThat(exception.code(), is(Http2ErrorCode.ENHANCE_YOUR_CALM));
                assertThat(exception.getMessage(), is("Header block too large."));
            } finally {
                stream.close();
                connection.close();
            }
        }
    }

    @Test
    void connectionFatalHeaderFailureDoesNotWaitForConnectionWriter() throws Exception {
        int maxHeadersSize = 29;
        try (MockedConnectionTestContext test = new MockedConnectionTestContext(maxHeadersSize)) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream failingStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream siblingStream = connection.createStream(STREAM_CONFIG);

            failingStream.writeHeaders(requestHeaders(), false);
            siblingStream.writeHeaders(requestHeaders(), false);

            Http2FrameData[] response = encodedSplitHeaderFrames(failingStream.streamId(),
                                                                 encodedResponseHeaders(false),
                                                                 Http2Headers.DynamicTable.create(
                                                                         Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                                                                 Http2HuffmanEncoder.create());
            MockedConnectionTestContext.BlockedWrite blockedWrite = test.blockNextWriteNow();
            CompletableFuture<Void> activeWrite = CompletableFuture.runAsync(
                    () -> connection.writer().write(dataFrame(failingStream.streamId(), new byte[1024], false)));

            assertTrue(blockedWrite.awaitEntered());
            try {
                test.offerInbound(response);
                verify(test.clientConnection, timeout(1_000)).closeResource();
                assertFalse(activeWrite.isDone());

                Http2Exception failingException = assertThrows(Http2Exception.class,
                                                                () -> failingStream.readHeaders(Duration.ofMillis(100)));
                assertThat(failingException.code(), is(Http2ErrorCode.PROTOCOL));
                assertThat(failingException.getMessage(), is("Response Header Fields Too Large"));
                Http2Exception siblingException = assertThrows(Http2Exception.class,
                                                                () -> siblingStream.readHeaders(Duration.ofMillis(100)));
                assertThat(siblingException.code(), is(Http2ErrorCode.PROTOCOL));
                assertThat(siblingException.getMessage(), is("Response Header Fields Too Large"));
            } finally {
                blockedWrite.release();
            }
            activeWrite.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            failingStream.close();
            siblingStream.close();
        }
    }

    @Test
    void connectionFatalHeaderFailureClosesBeforeFailingStreamFuture() throws Exception {
        int maxHeadersSize = 29;
        try (MockedConnectionTestContext test = new MockedConnectionTestContext(maxHeadersSize)) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

            stream.writeHeaders(requestHeaders(), false);

            CountDownLatch callbackEntered = new CountDownLatch(1);
            CountDownLatch releaseCallback = new CountDownLatch(1);
            stream.trailers().whenComplete((ignoredTrailers, ignoredFailure) -> {
                callbackEntered.countDown();
                boolean interrupted = false;
                while (true) {
                    try {
                        releaseCallback.await();
                        break;
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            });

            Http2FrameData[] response = encodedSplitHeaderFrames(stream.streamId(),
                                                                 encodedResponseHeaders(false),
                                                                 Http2Headers.DynamicTable.create(
                                                                         Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                                                                 Http2HuffmanEncoder.create());
            test.offerInbound(response);

            assertTrue(callbackEntered.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
            try {
                verify(test.clientConnection, timeout(1_000)).closeResource();
            } finally {
                releaseCallback.countDown();
            }
            stream.close();
        }
    }

    @Test
    void connectionFatalHeaderFailureDoesNotSerializeStreamCallbacks() throws Exception {
        int maxHeadersSize = 29;
        try (MockedConnectionTestContext test = new MockedConnectionTestContext(maxHeadersSize)) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream failingStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream siblingStream = connection.createStream(STREAM_CONFIG);

            failingStream.writeHeaders(requestHeaders(), false);
            siblingStream.writeHeaders(requestHeaders(), false);

            CountDownLatch callbackCompleted = new CountDownLatch(1);
            AtomicReference<RuntimeException> siblingFailure = new AtomicReference<>();
            failingStream.trailers().whenComplete((ignoredTrailers, ignoredFailure) -> {
                try {
                    siblingStream.readHeaders(Duration.ofSeconds(1));
                } catch (RuntimeException e) {
                    siblingFailure.set(e);
                } finally {
                    callbackCompleted.countDown();
                }
            });

            Http2FrameData[] response = encodedSplitHeaderFrames(failingStream.streamId(),
                                                                 encodedResponseHeaders(false),
                                                                 Http2Headers.DynamicTable.create(
                                                                         Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                                                                 Http2HuffmanEncoder.create());
            try {
                test.offerInbound(response);

                assertTrue(callbackCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
                test.assertConnectionClosed();
                assertTrue(siblingFailure.get() instanceof Http2Exception,
                           () -> "Expected sibling HTTP/2 failure, got " + siblingFailure.get());
                Http2Exception exception = (Http2Exception) siblingFailure.get();
                assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
                assertThat(exception.getMessage(), is("Response Header Fields Too Large"));
                assertNull(connection.stream(failingStream.streamId()));
                assertNull(connection.stream(siblingStream.streamId()));
            } finally {
                failingStream.close();
                siblingStream.close();
                connection.close();
            }
        }
    }

    @Test
    void inboundFailureDiscardsAlreadyDequeuedTrailers() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

            stream.writeHeaders(requestHeaders(), true);
            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            test.offerInbound(encodedHeaderFrame(stream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 Http2HuffmanEncoder.create()));
            assertThat(stream.readHeaders().status(), is(Status.OK_200));

            Http2Exception failure = new Http2Exception(Http2ErrorCode.PROTOCOL, "Connection failure");
            stream.failInbound(failure);
            var failedState = stream.streamState();

            try {
                // readOne may have dequeued trailers before failInbound marks the buffer as failed.
                stream.trailers(encodedTrailers(), true);

                assertThat(stream.streamState(), is(failedState));
                ExecutionException trailersFailure = assertThrows(ExecutionException.class,
                                                                   () -> stream.trailers()
                                                                           .get(TEST_WAIT_TIMEOUT.toMillis(),
                                                                                TimeUnit.MILLISECONDS));
                assertThat(trailersFailure.getCause(), is(failure));
            } finally {
                stream.close();
                connection.close();
            }
        }
    }

    @Test
    void oversizedFrameIsRejectedBeforePayloadRead() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

            stream.writeHeaders(requestHeaders(), false);

            int maxFrameSize = test.clientConfig.protocolConfig().maxFrameSize();
            Http2FrameHeader oversizedHeader = Http2FrameHeader.create(maxFrameSize + 1,
                                                                        Http2FrameTypes.HEADERS,
                                                                        Http2Flag.HeaderFlags.create(
                                                                                Http2Flag.END_OF_HEADERS),
                                                                        stream.streamId());
            try {
                test.offerInbound(new Http2FrameData(oversizedHeader, BufferData.empty()));

                Http2Exception exception = assertThrows(Http2Exception.class,
                                                        () -> stream.readHeaders(Duration.ofMillis(100)));
                assertThat(exception.code(), is(Http2ErrorCode.FRAME_SIZE));
                test.assertConnectionClosed();
            } finally {
                stream.close();
                connection.close();
            }
        }
    }

    @Test
    void oversizedSettingsFrameIsRejectedBeforePayloadRead() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            int maxFrameSize = test.clientConfig.protocolConfig().maxFrameSize();
            int oversizedFrameSize = maxFrameSize + 6 - maxFrameSize % 6;
            Http2FrameHeader oversizedSettings = Http2FrameHeader.create(oversizedFrameSize,
                                                                          Http2FrameTypes.SETTINGS,
                                                                          Http2Flag.SettingsFlags.create(0),
                                                                          0);
            assertSettingsError(test,
                                new Http2FrameData(oversizedSettings, BufferData.empty()),
                                Http2ErrorCode.FRAME_SIZE,
                                0);
        }
    }

    @Test
    void incompleteSettingsEntryIsRejected() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            BufferData data = BufferData.create(1).write(0);
            Http2FrameHeader header = Http2FrameHeader.create(data.available(),
                                                              Http2FrameTypes.SETTINGS,
                                                              Http2Flag.SettingsFlags.create(0),
                                                              0);
            assertSettingsError(test, new Http2FrameData(header, data), Http2ErrorCode.FRAME_SIZE, 0);
        }
    }

    @Test
    void invalidBooleanSettingIsRejected() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            assertSettingsError(test,
                                rawSettingsFrame(Http2Setting.ENABLE_PUSH.identifier(), 2),
                                Http2ErrorCode.PROTOCOL,
                                6);
        }
    }

    @Test
    void settingsAckWithPayloadIsRejectedBeforePayloadRead() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            Http2FrameData settings = rawSettingsFrame(Http2Setting.HEADER_TABLE_SIZE.identifier(), 1024);
            Http2FrameHeader header = Http2FrameHeader.create(settings.header().length(),
                                                              Http2FrameTypes.SETTINGS,
                                                              Http2Flag.SettingsFlags.create(Http2Flag.ACK),
                                                              0);
            assertSettingsError(test,
                                new Http2FrameData(header, settings.data()),
                                Http2ErrorCode.FRAME_SIZE,
                                0);
        }
    }

    @Test
    void settingsOnStreamIsRejectedBeforePayloadRead() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            Http2FrameData settings = rawSettingsFrame(Http2Setting.HEADER_TABLE_SIZE.identifier(), 1024);
            Http2FrameHeader header = Http2FrameHeader.create(settings.header().length(),
                                                              Http2FrameTypes.SETTINGS,
                                                              Http2Flag.SettingsFlags.create(0),
                                                              1);
            assertSettingsError(test,
                                new Http2FrameData(header, settings.data()),
                                Http2ErrorCode.PROTOCOL,
                                0);
        }
    }

    @Test
    void configuredMaxHeadersSizeAllowsLargerSplitHeaderBlock() {
        int maxHeadersSize = 80_000;
        String largeValue = "a".repeat(40_000);
        try (MockedConnectionTestContext test = new MockedConnectionTestContext(maxHeadersSize)) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

            stream.writeHeaders(requestHeaders(), false);

            WritableHeaders<?> writable = WritableHeaders.create();
            writable.set(LARGE_HEADER, largeValue);
            Http2Headers responseHeaders = Http2Headers.create(writable)
                    .status(Status.OK_200);
            Http2FrameData[] response = encodedSplitHeaderFrames(stream.streamId(),
                                                                 responseHeaders,
                                                                 Http2Headers.DynamicTable.create(
                                                                         Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                                                                 Http2HuffmanEncoder.create(),
                                                                 maxHeadersSize);
            long encodedSize = response[0].header().length() + response[1].header().length();
            assertThat(encodedSize, greaterThan(16_384L));
            assertThat(encodedSize, lessThan((long) maxHeadersSize));

            try {
                test.offerInbound(response);

                Http2Headers headers = stream.readHeaders();
                assertThat(headers.status(), is(Status.OK_200));
                assertThat(headers.httpHeaders().get(LARGE_HEADER).get(), is(largeValue));
            } finally {
                stream.close();
                connection.close();
            }
        }
    }

    @Test
    void headersOnStreamZeroCloseConnection() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            test.createConnection(false);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedSplitHeaderFrames(0, encodedResponseHeaders(false), inboundTable, huffman)[0]);

            test.assertConnectionClosed();
        }
    }

    @Test
    void missingStreamHeadersForNeverOpenedStreamCloseConnection() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            test.createConnection(false);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(1, encodedResponseHeaders(false), inboundTable, huffman));

            test.assertConnectionClosed();
        }
    }

    @Test
    void initialSettingsFailureClosesConnection() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.closeInbound();

            assertThrows(IllegalStateException.class, () -> test.createConnection(false));
            test.assertConnectionClosed();
        }
    }

    @Test
    void dataBeforeResponseHeadersClosesConnection() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

            stream.writeHeaders(requestHeaders(), true);
            test.offerInbound(dataFrame(stream.streamId(), "hello".getBytes(StandardCharsets.UTF_8), false));

            test.assertConnectionClosed();
        }
    }

    @Test
    void dataAfterTrailersClosesConnection() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

            stream.writeHeaders(requestHeaders(), true);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(stream.streamId(), encodedResponseHeaders(false), inboundTable, huffman),
                              encodedHeaderFrame(stream.streamId(), encodedTrailers(), inboundTable, huffman, true),
                              dataFrame(stream.streamId(), "late".getBytes(StandardCharsets.UTF_8), false));

            test.assertConnectionClosed();
        }
    }

    @Test
    void closeBeforeWriteHeadersReleasesReservedStream() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream reservedStream = connection.createStream(STREAM_CONFIG);

            assertNull(connection.tryStream(STREAM_CONFIG));

            reservedStream.close();

            Http2ClientStream recoveredStream = connection.tryStream(STREAM_CONFIG);
            assertNotNull(recoveredStream);
            recoveredStream.close();
            connection.close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancelReleasesReservedStreamAfterRstWrite(boolean requestComplete) throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

            stream.writeHeaders(requestHeaders(), requestComplete);
            assertThat(stream.streamState(),
                       is(requestComplete ? Http2StreamState.HALF_CLOSED_LOCAL : Http2StreamState.OPEN));
            assertThat(connection.tryStream(STREAM_CONFIG), nullValue());

            MockedConnectionTestContext.BlockedWrite blockedWrite = test.blockNextWriteNow();
            CompletableFuture<Void> cancel = CompletableFuture.runAsync(stream::cancel);

            assertThat(blockedWrite.awaitEntered(), is(true));
            try {
                Http2ClientStream unexpectedStream = connection.tryStream(STREAM_CONFIG);
                try {
                    assertThat(unexpectedStream, nullValue());
                } finally {
                    if (unexpectedStream != null) {
                        unexpectedStream.close();
                    }
                }
            } finally {
                blockedWrite.release();
            }
            cancel.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            stream.close();

            Http2ClientStream recoveredStream = connection.tryStream(STREAM_CONFIG);
            assertThat(recoveredStream, notNullValue());
            recoveredStream.close();
            connection.close();
        }
    }

    @Test
    void connectionErrorSendsGoAwayWithErrorCode() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            assertTrue(test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
            clearInvocations(test.dataWriter);
            clearInvocations(test.clientConnection);

            BufferData pingData = BufferData.create(Long.BYTES)
                    .writeInt64(0);
            test.offerInbound(new Http2FrameData(Http2FrameHeader.create(pingData.available(),
                                                                         Http2FrameTypes.PING,
                                                                         Http2Flag.PingFlags.create(0),
                                                                         1),
                                                 pingData));

            ArgumentCaptor<BufferData> frameCaptor = ArgumentCaptor.forClass(BufferData.class);
            InOrder inOrder = inOrder(test.dataWriter, test.clientConnection);
            inOrder.verify(test.dataWriter, timeout(TEST_WAIT_TIMEOUT.toMillis())).writeNow(frameCaptor.capture());
            inOrder.verify(test.clientConnection, timeout(TEST_WAIT_TIMEOUT.toMillis())).closeResource();
            BufferData goAwayData = frameCaptor.getValue().copy();
            Http2FrameHeader frameHeader = Http2FrameHeader.create(goAwayData);
            assertThat(frameHeader.type(), is(Http2FrameType.GO_AWAY));
            assertThat(frameHeader.streamId(), is(0));
            assertThat(Http2GoAway.create(goAwayData).errorCode(), is(Http2ErrorCode.PROTOCOL));
        }
    }

    @RepeatedTest(10)
    void connectionErrorSendsGoAwayAfterContendingWriteCompletes() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            when(test.client.protocolConfig()).thenReturn(Http2ClientProtocolConfig.builder()
                                                                 .from(test.clientConfig.protocolConfig())
                                                                 .ping(false)
                                                                 .build());
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            assertThat("initial connection writes must finish before creating contention",
                       test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
            clearInvocations(test.dataWriter);
            clearInvocations(test.clientConnection);

            MockedConnectionTestContext.BlockedWrite blockedWrite = test.blockNextWriteNow();
            ExecutorService writeExecutor = Executors.newSingleThreadExecutor();
            try {
                Http2FrameData windowUpdate = new Http2WindowUpdate(1)
                        .toFrameData(null, 0, Http2Flag.NoFlags.create());
                CompletableFuture<Void> contendingWrite = CompletableFuture.runAsync(
                        () -> connection.writer().write(windowUpdate), writeExecutor);
                assertThat("another frame must hold the connection writer lock", blockedWrite.awaitEntered(), is(true));

                BufferData pingData = BufferData.create(Long.BYTES).writeInt64(0);
                test.offerInbound(new Http2FrameData(Http2FrameHeader.create(pingData.available(),
                                                                             Http2FrameTypes.PING,
                                                                             Http2Flag.PingFlags.create(0),
                                                                             1),
                                                     pingData));
                // Closing state coordinates release, but does not expose the exact instant of the writer-lock attempt.
                long deadline = System.nanoTime() + TEST_WAIT_TIMEOUT.toNanos();
                while (!connection.closed() && System.nanoTime() < deadline) {
                    Thread.yield();
                }
                boolean closing = connection.closed();
                blockedWrite.release();
                assertThat("the invalid PING must initiate connection closure before the other write is released",
                           closing, is(true));
                contendingWrite.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                test.assertConnectionClosed();

                ArgumentCaptor<BufferData> frameCaptor = ArgumentCaptor.forClass(BufferData.class);
                InOrder writesAndClose = inOrder(test.dataWriter, test.clientConnection);
                writesAndClose.verify(test.dataWriter, times(2)).writeNow(frameCaptor.capture());
                writesAndClose.verify(test.clientConnection).closeResource();
                BufferData updateData = frameCaptor.getAllValues().get(0).copy();
                assertThat("the contending frame must be written first",
                           Http2FrameHeader.create(updateData).type(), is(Http2FrameType.WINDOW_UPDATE));
                assertThat(Http2WindowUpdate.create(updateData).windowSizeIncrement(), is(1));
                BufferData goAwayData = frameCaptor.getAllValues().get(1).copy();
                Http2FrameHeader goAwayHeader = Http2FrameHeader.create(goAwayData);
                assertThat("transient writer contention must not discard GOAWAY",
                           goAwayHeader.type(), is(Http2FrameType.GO_AWAY));
                assertThat(goAwayHeader.streamId(), is(0));
                assertThat(Http2GoAway.create(goAwayData).errorCode(), is(Http2ErrorCode.PROTOCOL));
            } finally {
                blockedWrite.release();
                writeExecutor.shutdownNow();
                test.connectionExecutor.shutdownNow();
                assertAll("both connection and frame writer tasks must terminate",
                          () -> assertThat(writeExecutor.awaitTermination(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                                           is(true)),
                          () -> assertThat(test.connectionExecutor.awaitTermination(TEST_WAIT_TIMEOUT.toMillis(),
                                                                                   TimeUnit.MILLISECONDS), is(true)));
            }
        }
    }

    @Test
    void connectionErrorDoesNotWaitForBlockedGoAwayWrite() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            assertTrue(test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), false);

            MockedConnectionTestContext.BlockedWrite blockedWrite = test.blockNextWriteNow();
            BufferData pingData = BufferData.create(Long.BYTES)
                    .writeInt64(0);
            test.offerInbound(new Http2FrameData(Http2FrameHeader.create(pingData.available(),
                                                                         Http2FrameTypes.PING,
                                                                         Http2Flag.PingFlags.create(0),
                                                                         1),
                                                 pingData));

            assertTrue(blockedWrite.awaitEntered());
            try {
                verify(test.clientConnection, timeout(1_000)).closeResource();
                Http2Exception exception = assertThrows(Http2Exception.class,
                                                        () -> stream.readHeaders(Duration.ofMillis(100)));
                assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
            } finally {
                blockedWrite.release();
            }
            stream.close();
        }
    }

    @Test
    void invalidInitialWindowSizeDoesNotWaitForBlockedGoAwayWrite() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            assertTrue(test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), false);

            MockedConnectionTestContext.BlockedWrite blockedWrite = test.blockNextWriteNow();
            Http2Settings invalidSettings = Http2Settings.builder()
                    .add(Http2Setting.INITIAL_WINDOW_SIZE, Integer.MAX_VALUE + 1L)
                    .build();
            test.offerInbound(invalidSettings.toFrameData(null, 0, Http2Flag.SettingsFlags.create(0)));

            assertTrue(blockedWrite.awaitEntered());
            try {
                verify(test.clientConnection, timeout(1_000)).closeResource();
                Http2Exception exception = assertThrows(Http2Exception.class,
                                                        () -> stream.readHeaders(Duration.ofMillis(100)));
                assertThat(exception.code(), is(Http2ErrorCode.FLOW_CONTROL));
            } finally {
                blockedWrite.release();
            }
            stream.close();
        }
    }

    @Test
    void connectionErrorClosesBeforeFailingStreamFuture() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), false);

            CountDownLatch callbackEntered = new CountDownLatch(1);
            CountDownLatch releaseCallback = new CountDownLatch(1);
            stream.trailers().whenComplete((ignoredTrailers, ignoredFailure) -> {
                callbackEntered.countDown();
                try {
                    releaseCallback.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            BufferData pingData = BufferData.create(Long.BYTES)
                    .writeInt64(0);
            test.offerInbound(new Http2FrameData(Http2FrameHeader.create(pingData.available(),
                                                                         Http2FrameTypes.PING,
                                                                         Http2Flag.PingFlags.create(0),
                                                                         1),
                                                 pingData));

            assertTrue(callbackEntered.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
            try {
                verify(test.clientConnection, timeout(1_000)).closeResource();
            } finally {
                releaseCallback.countDown();
            }
            stream.close();
        }
    }

    @Test
    void connectionErrorRejectsReservedStreamRegistration() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

            BufferData pingData = BufferData.create(Long.BYTES)
                    .writeInt64(0);
            test.offerInbound(new Http2FrameData(Http2FrameHeader.create(pingData.available(),
                                                                         Http2FrameTypes.PING,
                                                                         Http2Flag.PingFlags.create(0),
                                                                         1),
                                                 pingData));
            test.assertConnectionClosed();

            assertThrows(IllegalStateException.class, () -> stream.writeHeaders(requestHeaders(), false));
            stream.close();
        }
    }

    @Test
    void connectionErrorClosesWhileWindowUpdateIsBlocked() throws Exception {
        // Keep this cancellation test on immediate credit updates, independent of default-window batching.
        try (MockedConnectionTestContext test = new MockedConnectionTestContext(-1, null, null, 16_384)) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), true);
            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(stream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman),
                              dataFrame(stream.streamId(), new byte[8_192], false),
                              dataFrame(stream.streamId(), new byte[8_192], false));
            assertThat(stream.readHeaders().status(), is(Status.OK_200));
            stream.readOne(Duration.ofSeconds(1));

            MockedConnectionTestContext.BlockedWrite blockedWrite = test.blockNextWriteNow();
            CompletableFuture<Http2FrameData> secondRead = CompletableFuture.supplyAsync(
                    () -> stream.readOne(Duration.ofSeconds(1)));
            assertThat("consumption reached the blocked WINDOW_UPDATE writer", blockedWrite.awaitEntered(), is(true));
            try {
                BufferData pingData = BufferData.create(Long.BYTES)
                        .writeInt64(0);
                test.offerInbound(new Http2FrameData(Http2FrameHeader.create(pingData.available(),
                                                                             Http2FrameTypes.PING,
                                                                             Http2Flag.PingFlags.create(0),
                                                                             1),
                                                     pingData));
                verify(test.clientConnection, timeout(1_000)).closeResource();
                assertThat("the read must remain blocked until its write is released", secondRead.isDone(), is(false));
            } finally {
                blockedWrite.release();
            }
            secondRead.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            stream.close();
        }
    }

    @ParameterizedTest(name = "completed response payload={0}")
    @ValueSource(ints = {5, 16_384})
    @Timeout(30)
    void deferredWindowUpdateFailurePreservesCompletedResponsesAndWakesReaders(int payloadSize) throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext(-1, null, null, 65_536)) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            assertThat(test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
            Http2ClientStream completedHeadersStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream completedBodyStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream headersStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream bodyStream = connection.createStream(STREAM_CONFIG);
            completedHeadersStream.writeHeaders(requestHeaders(), true);
            completedBodyStream.writeHeaders(requestHeaders(), true);
            headersStream.writeHeaders(requestHeaders(), false);
            bodyStream.writeHeaders(requestHeaders(), true);
            byte[] completedPayload = new byte[payloadSize];
            Arrays.fill(completedPayload, (byte) 42);
            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(completedHeadersStream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman,
                                                 true),
                              encodedHeaderFrame(completedBodyStream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman),
                              dataFrame(completedBodyStream.streamId(), completedPayload, true),
                              encodedHeaderFrame(bodyStream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman));
            // This later response is a receive-order barrier: both completed responses are already fully queued.
            assertThat(bodyStream.readHeaders().status(), is(Status.OK_200));
            assertThat("consume the buffer's initial empty poll before starting its waiter",
                       bodyStream.readOne(Duration.ZERO), nullValue());
            // Previously consumed connection-only DATA leaves credit pending below the 32,768-byte watermark.
            // Five more bytes remain below it; a full frame crosses it and must not write to the closed connection.
            for (int credit : new int[] {16_384, 1}) {
                connection.flowControl().decrementInboundConnectionWindowSize(credit);
                connection.flowControl().incrementInboundConnectionWindowSize(credit);
            }
            clearInvocations(test.dataWriter, test.clientConnection);

            CountDownLatch readersStarted = new CountDownLatch(2);
            AtomicReference<Thread> headersReaderThread = new AtomicReference<>();
            AtomicReference<Thread> bodyReaderThread = new AtomicReference<>();
            ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
            MockedConnectionTestContext.BlockedWrite blockedWrite = test.blockNextWriteNow();
            try {
                CompletableFuture<Http2Headers> headersRead = CompletableFuture.supplyAsync(() -> {
                    headersReaderThread.set(Thread.currentThread());
                    readersStarted.countDown();
                    return headersStream.readHeaders(Duration.ofSeconds(30));
                }, executor);
                CompletableFuture<Http2FrameData> bodyRead = CompletableFuture.supplyAsync(() -> {
                    bodyReaderThread.set(Thread.currentThread());
                    readersStarted.countDown();
                    return bodyStream.readOne(Duration.ofSeconds(30));
                }, executor);
                assertThat(readersStarted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                awaitClientReader(headersReaderThread.get());
                awaitClientReader(bodyReaderThread.get());

                CompletableFuture<Void> activeWrite = CompletableFuture.runAsync(
                        () -> connection.writer().write(dataFrame(headersStream.streamId(), new byte[1024], false)), executor);
                assertThat("DATA must hold the writer before the deferred update is admitted", blockedWrite.awaitEntered(), is(true));
                test.failWrites();
                CompletableFuture<Void> admission = CompletableFuture.runAsync(() -> connection.writer().write(
                        new Http2WindowUpdate(1).toFrameData(null, 0, Http2Flag.NoFlags.create())), executor);
                admission.get(5, TimeUnit.SECONDS);
                blockedWrite.release();
                activeWrite.get(5, TimeUnit.SECONDS);
                test.assertConnectionClosed();

                ExecutionException headersFailure = assertThrows(ExecutionException.class,
                                                                   () -> headersRead.get(5, TimeUnit.SECONDS));
                ExecutionException bodyFailure = assertThrows(ExecutionException.class,
                                                                () -> bodyRead.get(5, TimeUnit.SECONDS));
                assertAll(
                        () -> assertThat("connection failure must wake the header reader before its own timeout",
                                         headersFailure.getCause(), not(instanceOf(StreamTimeoutException.class))),
                        () -> assertThat("connection failure must wake the body reader before its own timeout",
                                         bodyFailure.getCause(), not(instanceOf(StreamTimeoutException.class)))
                );
                for (Http2ClientStream stream : List.of(completedHeadersStream, completedBodyStream, headersStream, bodyStream)) {
                    Http2Exception canceled = awaitOutboundFailure(stream);
                    assertThat("outbound flow control must be canceled even when a completed response is preserved",
                               canceled.code(), is(Http2ErrorCode.INTERNAL));
                }
                assertAll(
                        () -> assertThat("fully received response headers must survive an unrelated outbound failure",
                                         completedHeadersStream.readHeaders().status(), is(Status.OK_200)),
                        () -> {
                            assertThat(completedBodyStream.readHeaders().status(), is(Status.OK_200));
                            assertThat("fully queued END_STREAM DATA must remain readable",
                                       completedBodyStream.read().readBytes(), is(completedPayload));
                        }
                );
                ArgumentCaptor<BufferData> attemptedFrames = ArgumentCaptor.forClass(BufferData.class);
                // Neither body size may submit a new WINDOW_UPDATE after the connection writer fails.
                verify(test.dataWriter, times(2)).writeNow(attemptedFrames.capture());
                assertThat(Http2FrameHeader.create(attemptedFrames.getAllValues().get(0).copy()).type(), is(Http2FrameType.DATA));
                Http2FrameHeader failedUpdate = Http2FrameHeader.create(attemptedFrames.getAllValues().get(1).copy());
                assertThat("failed asynchronous writes must close without a GOAWAY retry",
                           failedUpdate.type(), is(Http2FrameType.WINDOW_UPDATE));
                assertThat(failedUpdate.streamId(), is(0));
                verify(test.clientConnection, times(1)).closeResource();
            } finally {
                blockedWrite.release();
                test.allowWrites();
                completedHeadersStream.close();
                completedBodyStream.close();
                headersStream.close();
                bodyStream.close();
                connection.close();
                executor.shutdownNow();
                test.connectionExecutor.shutdownNow();
                assertAll(
                        () -> assertThat("all reader and writer tasks must terminate",
                                         executor.awaitTermination(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true)),
                        () -> assertThat("the connection task must terminate",
                                         test.connectionExecutor.awaitTermination(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                                         is(true))
                );
            }
        }
    }

    @Test
    void inboundHeadersEndStreamReleasesReservedStreamBeforeApplicationClose() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream firstStream = connection.createStream(STREAM_CONFIG);

            firstStream.writeHeaders(requestHeaders(), true);
            assertNull(connection.tryStream(STREAM_CONFIG));

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(firstStream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman,
                                                 true));

            assertThat(firstStream.readHeaders().status(), is(Status.OK_200));

            Http2ClientStream secondStream = connection.tryStream(STREAM_CONFIG);
            assertNotNull(secondStream);

            secondStream.close();
            firstStream.close();
            connection.close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fragmentedTerminalHeadersAndTrailersRetainEndStream(boolean trailers) throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream next = null;
            try {
                stream.writeHeaders(requestHeaders(), true);
                Http2Headers.DynamicTable inboundTable =
                        Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
                Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
                if (trailers) {
                    Http2FrameData headers = encodedHeaderFrame(stream.streamId(), encodedResponseHeaders(false),
                                                                 inboundTable, huffman, false);
                    assertThat(connection.handle(headers.header(), headers.data()), is(true));
                    Http2FrameData data = dataFrame(stream.streamId(), "hello".getBytes(StandardCharsets.UTF_8), false);
                    assertThat(connection.handle(data.header(), data.data()), is(true));
                }
                Http2FrameData[] fragments = encodedSplitHeaderFrames(stream.streamId(),
                        trailers ? encodedTrailers() : encodedResponseHeaders(false), inboundTable, huffman);
                Http2FrameData first = new Http2FrameData(Http2FrameHeader.create(fragments[0].header().length(),
                        Http2FrameTypes.HEADERS,
                        Http2Flag.HeaderFlags.create(Http2Flag.END_OF_STREAM), stream.streamId()),
                        fragments[0].data());

                assertThat(connection.handle(first.header(), first.data()), is(true));
                assertThat(stream.streamState(), is(Http2StreamState.HALF_CLOSED_LOCAL));
                assertThat("incomplete terminal headers must retain the stream reservation",
                           connection.tryStream(STREAM_CONFIG), nullValue());
                assertThat(stream.trailers().isDone(), is(false));

                // Only HEADERS carried END_STREAM; the final CONTINUATION carries END_HEADERS alone.
                assertThat(connection.handle(fragments[1].header(), fragments[1].data()), is(true));
                next = connection.tryStream(STREAM_CONFIG);
                assertThat("completed terminal block releases the reservation", next, notNullValue());
                assertThat(stream.readHeaders().status(), is(Status.OK_200));
                if (trailers) {
                    assertThat(stream.read().readBytes(), is("hello".getBytes(StandardCharsets.UTF_8)));
                    assertThat("trailers remain behind buffered DATA", stream.trailers().isDone(), is(false));
                }
                assertThat(stream.read().available(), is(0));
                if (trailers) {
                    Headers received = stream.trailers().get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                    assertThat(received.get(GRPC_STATUS_HEADER).get(), is("0"));
                }
                assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
                verify(test.clientConnection, never()).closeResource();
            } finally {
                if (next != null) {
                    next.close();
                }
                stream.close();
                connection.close();
            }
        }
    }

    @Test
    void inboundDataEndStreamReleasesReservedStreamBeforeApplicationClose() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream firstStream = connection.createStream(STREAM_CONFIG);

            firstStream.writeHeaders(requestHeaders(), true);
            assertNull(connection.tryStream(STREAM_CONFIG));

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(firstStream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman),
                              dataFrame(firstStream.streamId(), "done".getBytes(StandardCharsets.UTF_8), true));

            assertThat(firstStream.readHeaders().status(), is(Status.OK_200));
            BufferData data = firstStream.read();
            byte[] entity = new byte[data.available()];
            data.read(entity);
            assertThat(new String(entity, StandardCharsets.UTF_8), is("done"));

            Http2ClientStream secondStream = connection.tryStream(STREAM_CONFIG);
            assertNotNull(secondStream);

            secondStream.close();
            firstStream.close();
            connection.close();
        }
    }

    @ParameterizedTest
    @CsvSource({"headers, false", "headers, true", "data, false", "data, true", "trailers, false", "trailers, true"})
    void noErrorResetPreservesCompletedResponse(String completedBy, boolean requestComplete) throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            try {
                stream.writeHeaders(requestHeaders().method(Method.PUT), requestComplete);
                assertThat(connection.tryStream(STREAM_CONFIG), nullValue());

                Http2Headers.DynamicTable inboundTable =
                        Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
                Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
                Http2FrameData headers = encodedHeaderFrame(stream.streamId(),
                                                             encodedResponseHeaders(false),
                                                             inboundTable,
                                                             huffman,
                                                             completedBy.equals("headers"));
                Http2FrameData[] responseFrames = switch (completedBy) {
                case "headers" -> new Http2FrameData[] {headers};
                case "data" -> new Http2FrameData[] {
                        headers,
                        dataFrame(stream.streamId(), "first".getBytes(StandardCharsets.UTF_8), false),
                        dataFrame(stream.streamId(), "last".getBytes(StandardCharsets.UTF_8), true)
                };
                case "trailers" -> new Http2FrameData[] {
                        headers,
                        dataFrame(stream.streamId(), "first".getBytes(StandardCharsets.UTF_8), false),
                        dataFrame(stream.streamId(), "last".getBytes(StandardCharsets.UTF_8), false),
                        encodedHeaderFrame(stream.streamId(), encodedTrailers(), inboundTable, huffman, true)
                };
                default -> throw new IllegalArgumentException("Unknown response ending: " + completedBy);
                };
                // Process END_STREAM and the reset before the application can consume any response DATA.
                for (Http2FrameData frame : responseFrames) {
                    assertThat(connection.handle(frame.header(), frame.data()), is(true));
                }
                Http2FrameData reset = new Http2RstStream(Http2ErrorCode.NO_ERROR)
                        .toFrameData(Http2Settings.create(), stream.streamId(), Http2Flag.NoFlags.create());
                assertThat(connection.handle(reset.header(), reset.data()), is(true));
                assertThat(stream.streamState(), is(Http2StreamState.CLOSED));

                Http2ClientStream nextStream = connection.tryStream(STREAM_CONFIG);
                assertThat(nextStream, notNullValue());
                try {
                    assertThat(connection.tryStream(STREAM_CONFIG), nullValue());
                    clearInvocations(test.dataWriter);
                    BufferData unusedData = BufferData.create("unused".getBytes(StandardCharsets.UTF_8));
                    Http2UploadResetException writeFailure = assertThrows(Http2UploadResetException.class,
                                                                          () -> stream.writeData(unusedData, false));
                    assertThat(writeFailure.code(), is(Http2ErrorCode.NO_ERROR));
                    verify(test.dataWriter, never()).writeNow(any(BufferData.class));
                    verify(test.dataWriter, never()).writeNow(any(BufferData[].class));

                    assertThat(stream.readHeaders().status(), is(Status.OK_200));
                    if (!completedBy.equals("headers")) {
                        assertThat(stream.read().readBytes(), is("first".getBytes(StandardCharsets.UTF_8)));
                        assertThat(stream.read().readBytes(), is("last".getBytes(StandardCharsets.UTF_8)));
                    }
                    assertThat(stream.read().available(), is(0));
                    if (completedBy.equals("trailers")) {
                        Headers trailers = stream.trailers().get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                        assertThat(trailers.get(GRPC_STATUS_HEADER).get(), is("0"));
                    }
                    assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
                    assertThat(connection.tryStream(STREAM_CONFIG), nullValue());
                    verify(test.clientConnection, never()).closeResource();
                } finally {
                    nextStream.close();
                }
            } finally {
                stream.close();
                connection.close();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"none, NO_ERROR", "headers, NO_ERROR", "partial, NO_ERROR", "complete, CANCEL", "complete, INTERNAL"})
    void unsuccessfulResetFailsResponseReads(String responseStage, Http2ErrorCode errorCode) throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            try {
                stream.writeHeaders(requestHeaders().method(Method.PUT), false);
                if (!responseStage.equals("none")) {
                    Http2FrameData headers = encodedHeaderFrame(stream.streamId(),
                                                                 encodedResponseHeaders(false),
                                                                 Http2Headers.DynamicTable.create(
                                                                         Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                                                                 Http2HuffmanEncoder.create());
                    assertThat(connection.handle(headers.header(), headers.data()), is(true));
                }
                if (responseStage.equals("partial") || responseStage.equals("complete")) {
                    Http2FrameData data = dataFrame(stream.streamId(),
                                                     "response".getBytes(StandardCharsets.UTF_8),
                                                     responseStage.equals("complete"));
                    assertThat(connection.handle(data.header(), data.data()), is(true));
                }
                Http2FrameData reset = new Http2RstStream(errorCode)
                        .toFrameData(Http2Settings.create(), stream.streamId(), Http2Flag.NoFlags.create());
                assertThat(connection.handle(reset.header(), reset.data()), is(true));

                Http2Exception headersFailure = assertThrows(Http2Exception.class, stream::readHeaders);
                assertThat(headersFailure.code(), is(errorCode));
                Http2Exception bodyFailure = assertThrows(Http2Exception.class, stream::read);
                assertThat(bodyFailure.code(), is(errorCode));
                ExecutionException trailersFailure = assertThrows(ExecutionException.class,
                                                                   () -> stream.trailers()
                                                                           .get(TEST_WAIT_TIMEOUT.toMillis(),
                                                                                TimeUnit.MILLISECONDS));
                assertThat(trailersFailure.getCause(), instanceOf(Http2Exception.class));
                assertThat(((Http2Exception) trailersFailure.getCause()).code(), is(errorCode));
                Http2ClientStream nextStream = connection.tryStream(STREAM_CONFIG);
                assertThat(nextStream, notNullValue());
                nextStream.close();
                verify(test.clientConnection, never()).closeResource();
            } finally {
                stream.close();
                connection.close();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"stream", "connection"})
    void noErrorResetStopsFlowControlBlockedUpload(String depletedWindow) throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext();
             ExecutorService uploadExecutor = Executors.newVirtualThreadPerTaskExecutor()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            try {
                stream.writeHeaders(requestHeaders().method(Method.PUT), false);
                if (depletedWindow.equals("stream")) {
                    stream.flowControl().outbound().resetStreamWindowSize(1);
                } else {
                    connection.flowControl().outbound().resetWindowSize(1);
                }
                int connectionCredit = connection.flowControl().outbound().getRemainingWindowSize();
                var upload = uploadExecutor.submit(() -> {
                    Http2UploadResetException failure = assertThrows(Http2UploadResetException.class,
                                                                      () -> stream.writeData(BufferData.create(
                                                                              "ab".getBytes(StandardCharsets.UTF_8)), false));
                    assertThat(Thread.currentThread().isInterrupted(), is(false));
                    return failure;
                });
                Http2FrameData firstData = test.awaitWrittenFrame(Http2FrameType.DATA);
                assertThat(firstData.header().streamId(), is(stream.streamId()));
                assertThat(firstData.data().readBytes(), is("a".getBytes(StandardCharsets.UTF_8)));

                Http2FrameData headers = encodedHeaderFrame(stream.streamId(),
                                                             encodedResponseHeaders(false),
                                                             Http2Headers.DynamicTable.create(
                                                                     Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                                                             Http2HuffmanEncoder.create());
                Http2FrameData data = dataFrame(stream.streamId(), "done".getBytes(StandardCharsets.UTF_8), true);
                Http2FrameData reset = new Http2RstStream(Http2ErrorCode.NO_ERROR)
                        .toFrameData(Http2Settings.create(), stream.streamId(), Http2Flag.NoFlags.create());
                for (Http2FrameData frame : new Http2FrameData[] {headers, data, reset}) {
                    assertThat(connection.handle(frame.header(), frame.data()), is(true));
                }

                Http2UploadResetException failure = upload.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(failure.code(), is(Http2ErrorCode.NO_ERROR));
                assertThat(connection.flowControl().outbound().getRemainingWindowSize(), is(connectionCredit - 1));
                assertThat(stream.readHeaders().status(), is(Status.OK_200));
                assertThat(stream.read().readBytes(), is("done".getBytes(StandardCharsets.UTF_8)));
                assertThat(stream.read().available(), is(0));
                for (BufferData written : test.writtenFrames) {
                    assertThat(Http2FrameHeader.create(written).type(), is(Http2FrameType.WINDOW_UPDATE));
                }
                verify(test.clientConnection, never()).closeResource();
            } finally {
                uploadExecutor.shutdownNow();
                stream.close();
                connection.close();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void noErrorResetPreservesOutputStreamResponse(boolean closeUpload, boolean handlerCatchesReset) throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            try {
                WebClientServiceRequest request = mock(WebClientServiceRequest.class);
                when(request.method()).thenReturn(Method.PUT);
                when(request.uri()).thenReturn(ClientUri.create(URI.create("http://localhost/upload")));
                AtomicBoolean producerContinued = new AtomicBoolean();
                ClientRequest.OutputStreamHandler finalWrite = closeUpload ? OutputStream::close : output -> output.write('b');
                ClientRequest.OutputStreamHandler handler = output -> {
                    output.write('a');
                    completeResponseAndReset(connection, stream.streamId());
                    if (handlerCatchesReset) {
                        assertThrows(Http2UploadResetException.class, () -> finalWrite.handle(output));
                        assertThrows(IOException.class, () -> output.write('c'));
                    } else {
                        finalWrite.handle(output);
                        producerContinued.set(true);
                    }
                };
                Http2ClientRequestImpl clientRequest = mock(Http2ClientRequestImpl.class);
                when(clientRequest.sendExpectContinue()).thenReturn(Optional.of(false));
                Http2CallOutputStreamChain chain = new Http2CallOutputStreamChain(test.client,
                                                                                  clientRequest,
                                                                                  new CompletableFuture<>(),
                                                                                  new CompletableFuture<>(),
                                                                                  handler);

                WebClientServiceResponse response = chain.doProceed(request,
                                                                     ClientRequestHeaders.create(WritableHeaders.create()
                                                                             .set(HeaderNames.HOST, "localhost")),
                                                                     stream);
                assertThat(producerContinued.get(), is(false));
                assertThat(response.status(), is(Status.OK_200));
                try (var input = response.inputStream().orElseThrow()) {
                    assertThat(input.readAllBytes(), is("done".getBytes(StandardCharsets.UTF_8)));
                }
                verify(test.clientConnection, never()).closeResource();
            } finally {
                stream.close();
                connection.close();
            }
        }
    }

    @Test
    void noErrorResetPreservesEntityResponseWhileUploadIsBlocked() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext();
             ExecutorService uploadExecutor = Executors.newVirtualThreadPerTaskExecutor()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            try {
                connection.flowControl().outbound().resetWindowSize(1);
                WebClientServiceRequest request = mock(WebClientServiceRequest.class);
                when(request.method()).thenReturn(Method.PUT);
                when(request.uri()).thenReturn(ClientUri.create(URI.create("http://localhost/upload")));
                Http2CallEntityChain chain = new Http2CallEntityChain(test.client,
                                                                      mock(Http2ClientRequestImpl.class),
                                                                      new CompletableFuture<>(),
                                                                      new CompletableFuture<>(),
                                                                      "ab".getBytes(StandardCharsets.UTF_8));
                var upload = uploadExecutor.submit(() -> chain.doProceed(request,
                                                                          ClientRequestHeaders.create(WritableHeaders.create()
                                                                                  .set(HeaderNames.HOST, "localhost")),
                                                                          stream));
                Http2FrameData firstData = test.awaitWrittenFrame(Http2FrameType.DATA);
                assertThat(firstData.header().streamId(), is(stream.streamId()));
                assertThat(firstData.data().readBytes(), is("a".getBytes(StandardCharsets.UTF_8)));
                completeResponseAndReset(connection, stream.streamId());

                WebClientServiceResponse response = upload.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(response.status(), is(Status.OK_200));
                try (var input = response.inputStream().orElseThrow()) {
                    assertThat(input.readAllBytes(), is("done".getBytes(StandardCharsets.UTF_8)));
                }
                verify(test.clientConnection, never()).closeResource();
            } finally {
                uploadExecutor.shutdownNow();
                stream.close();
                connection.close();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"HEAD, 200, headers, 0", "HEAD, 426, headers, 0", "GET, 304, headers, 0",
                "HEAD, 200, data, 0", "HEAD, 426, data, 0", "GET, 304, data, 0",
                "HEAD, 200, padded, 3", "HEAD, 426, padded, 3", "GET, 304, padded, 3",
                "HEAD, 200, padded, 127", "HEAD, 426, padded, 127", "GET, 304, padded, 127",
                "HEAD, 200, padded, 128", "HEAD, 426, padded, 128", "GET, 304, padded, 128",
                "HEAD, 200, padded, 255", "HEAD, 426, padded, 255", "GET, 304, padded, 255",
                "HEAD, 200, padded-buffer, 127", "HEAD, 426, padded-buffer, 127", "GET, 304, padded-buffer, 127",
                "HEAD, 200, padded-buffer, 128", "HEAD, 426, padded-buffer, 128", "GET, 304, padded-buffer, 128",
                "HEAD, 200, padded-buffer, 255", "HEAD, 426, padded-buffer, 255", "GET, 304, padded-buffer, 255",
                "HEAD, 200, trailers, 0", "HEAD, 426, trailers, 0"})
    void responseWithoutContentPreservesMetadataAndReleasesStream(String methodName,
                                                                 int statusCode,
                                                                 String termination,
                                                                 int padding) {
        Method method = Method.create(methodName);
        Status status = Status.create(statusCode);
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders().method(method), true);
            assertThat(connection.tryStream(STREAM_CONFIG), nullValue());

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            Http2Headers headers = Http2Headers.create(WritableHeaders.create()
                                                             .set(HeaderNames.CONTENT_LENGTH, "123"))
                    .status(status);
            boolean headersEndStream = termination.equals("headers");
            test.offerInbound(encodedHeaderFrame(stream.streamId(), headers, inboundTable, huffman, headersEndStream));
            assertThat(stream.readHeaders().status(), is(status));

            if (!headersEndStream) {
                // Response semantics alone do not release the peer's concurrent-stream slot.
                assertThat(connection.tryStream(STREAM_CONFIG), nullValue());
                switch (termination) {
                case "data" -> test.offerInbound(dataFrame(stream.streamId(), new byte[0], true));
                case "padded" -> test.offerInbound(paddedDataFrame(stream.streamId(), new byte[0], true, padding));
                case "padded-buffer" -> {
                    // Mutable buffers expose signed bytes, unlike the reader's read-only buffers.
                    Http2FrameData frame = paddedDataFrame(stream.streamId(), new byte[0], true, padding);
                    assertThat(connection.handle(frame.header(), frame.data()), is(true));
                }
                case "trailers" -> test.offerInbound(dataFrame(stream.streamId(), new byte[0], false),
                                                     encodedHeaderFrame(stream.streamId(),
                                                                        encodedTrailers(),
                                                                        inboundTable,
                                                                        huffman,
                                                                        true));
                default -> throw new IllegalArgumentException("Unknown response termination: " + termination);
                }
            }

            WebClientServiceRequest request = mock(WebClientServiceRequest.class);
            when(request.method()).thenReturn(method);
            Http2CallEntityChain chain = new Http2CallEntityChain(test.client,
                                                                  mock(Http2ClientRequestImpl.class),
                                                                  new CompletableFuture<>(),
                                                                  new CompletableFuture<>(),
                                                                  BufferData.EMPTY_BYTES);
            WebClientServiceResponse response = chain.readResponse(request, stream);
            assertThat(response.status(), is(status));
            assertThat(response.headers().get(HeaderNames.CONTENT_LENGTH).get(), is("123"));
            assertThat(response.inputStream().isPresent(), is(false));

            WebClientServiceResponse outputStreamResponse =
                    Http2CallChainBase.createServiceResponse(request,
                                                             test.clientConfig,
                                                             stream,
                                                             new CompletableFuture<>(),
                                                             status,
                                                             ClientResponseHeaders.create(headers.httpHeaders()));
            assertThat(outputStreamResponse.headers().get(HeaderNames.CONTENT_LENGTH).get(), is("123"));
            assertThat(outputStreamResponse.inputStream().isPresent(), is(false));

            Http2ClientStream nextStream = connection.tryStream(STREAM_CONFIG);
            assertThat(nextStream, notNullValue());
            nextStream.close();
            stream.close();
            connection.close();
        }
    }

    @ParameterizedTest
    @CsvSource({"GET, false", "GET, true", "HEAD, false", "HEAD, true"})
    void notModifiedTrailersResetOnlyTheirStream(String methodName, boolean emptyData) throws Exception {
        Method method = Method.create(methodName);
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(2));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream malformedStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream siblingStream = connection.createStream(STREAM_CONFIG);
            malformedStream.writeHeaders(requestHeaders().method(method), true);
            siblingStream.writeHeaders(requestHeaders(), true);
            assertThat(connection.tryStream(STREAM_CONFIG), nullValue());

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            Http2Headers headers = Http2Headers.create(WritableHeaders.create()
                                                             .set(HeaderNames.CONTENT_LENGTH, "123"))
                    .status(Status.NOT_MODIFIED_304);
            test.offerInbound(encodedHeaderFrame(malformedStream.streamId(), headers, inboundTable, huffman));
            assertThat(malformedStream.readHeaders().status(), is(Status.NOT_MODIFIED_304));
            if (emptyData) {
                test.offerInbound(dataFrame(malformedStream.streamId(), BufferData.EMPTY_BYTES, false));
            }
            test.offerInbound(encodedHeaderFrame(malformedStream.streamId(), encodedTrailers(), inboundTable, huffman, true),
                              encodedHeaderFrame(siblingStream.streamId(), encodedResponseHeaders(false), inboundTable, huffman),
                              dataFrame(siblingStream.streamId(), "sibling".getBytes(StandardCharsets.UTF_8), false));

            WebClientServiceRequest request = mock(WebClientServiceRequest.class);
            when(request.method()).thenReturn(method);
            Http2CallEntityChain chain = new Http2CallEntityChain(test.client,
                                                                  mock(Http2ClientRequestImpl.class),
                                                                  new CompletableFuture<>(),
                                                                  new CompletableFuture<>(),
                                                                  BufferData.EMPTY_BYTES);
            Http2Exception failure = assertThrows(Http2Exception.class, () -> chain.readResponse(request, malformedStream));
            assertThat(failure.code(), is(Http2ErrorCode.PROTOCOL));

            Http2FrameData reset = test.awaitWrittenFrame(Http2FrameType.RST_STREAM);
            assertThat(reset.header().streamId(), is(malformedStream.streamId()));
            assertThat(Http2RstStream.create(reset.data()).errorCode(), is(Http2ErrorCode.PROTOCOL));
            assertThat(siblingStream.readHeaders().status(), is(Status.OK_200));
            BufferData data = siblingStream.read();
            byte[] entity = new byte[data.available()];
            data.read(entity);
            assertThat(new String(entity, StandardCharsets.UTF_8), is("sibling"));

            Http2ClientStream recoveredStream = connection.tryStream(STREAM_CONFIG);
            assertThat(recoveredStream, notNullValue());
            assertThat(connection.tryStream(STREAM_CONFIG), nullValue());
            recoveredStream.close();
            siblingStream.close();
            malformedStream.close();
            connection.close();
        }
    }

    @ParameterizedTest
    @CsvSource({"malformed, false, false", "malformed, false, true", "malformed, true, false", "malformed, true, true",
                "literal, false, false", "literal, false, true", "literal, true, false", "literal, true, true",
                "indexed, false, false", "indexed, false, true", "indexed, true, false", "indexed, true, true"})
    void invalidMethodTrailersResetStreamAndPreserveConnection(String encoding, boolean continued, boolean consumePriorData)
            throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(2));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream malformedStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream siblingStream = connection.createStream(STREAM_CONFIG);
            try {
                malformedStream.writeHeaders(requestHeaders(), true);
                siblingStream.writeHeaders(requestHeaders(), true);
                assertThat(connection.tryStream(STREAM_CONFIG), nullValue());
                test.offerInbound(rawHeaderFrame(malformedStream.streamId(),
                                                 BufferData.create(new byte[] {(byte) 0x88}),
                                                 Http2Flag.END_OF_HEADERS));
                assertThat(malformedStream.readHeaders().status(), is(Status.OK_200));

                long initialWindow = connection.flowControl().incrementInboundConnectionWindowSize(0);
                Http2FrameData queuedData = paddedDataFrame(malformedStream.streamId(),
                                                            "queued".getBytes(StandardCharsets.UTF_8), false, 255);
                assertThat(connection.handle(queuedData.header(), queuedData.data()), is(true));
                if (consumePriorData) {
                    malformedStream.readOne(TEST_WAIT_TIMEOUT);
                }
                assertThat("Queued DATA consumes connection credit until read or discarded",
                           connection.flowControl().incrementInboundConnectionWindowSize(0),
                           is(initialWindow - (consumePriorData ? 0 : queuedData.header().length())));

                BufferData methodField = switch (encoding) {
                case "malformed" -> BufferData.create(new byte[] {0x42, 3, 'G', '/', 'T'});
                case "literal" -> BufferData.create(new byte[] {0, 7, ':', 'm', 'e', 't', 'h', 'o', 'd', 3, 'G', 'E', 'T'});
                case "indexed" -> BufferData.create(new byte[] {(byte) 0x82}); // Static :method: GET.
                default -> throw new IllegalArgumentException(encoding);
                };
                // Insert a new dynamic entry after the invalid pseudo-header.
                BufferData sharedField = BufferData.create(new byte[] {
                        0x40, 8, 'x', '-', 's', 'h', 'a', 'r', 'e', 'd',
                        12, 't', 'r', 'a', 'i', 'l', 'e', 'r', '-', 's', 'y', 'n', 'c'
                });
                if (continued) {
                    test.offerInbound(rawHeaderFrame(malformedStream.streamId(), methodField, Http2Flag.END_OF_STREAM),
                                      new Http2FrameData(Http2FrameHeader.create(sharedField.available(),
                                                                                Http2FrameTypes.CONTINUATION,
                                                                                Http2Flag.ContinuationFlags.create(
                                                                                        Http2Flag.END_OF_HEADERS),
                                                                                malformedStream.streamId()),
                                                         sharedField));
                } else {
                    test.offerInbound(rawHeaderFrame(malformedStream.streamId(),
                                                     BufferData.create(methodField, sharedField),
                                                     Http2Flag.END_OF_STREAM | Http2Flag.END_OF_HEADERS));
                }
                // Index 62 is x-shared, inserted after the invalid method in the preceding trailer block.
                test.offerInbound(rawHeaderFrame(siblingStream.streamId(),
                                                 BufferData.create(new byte[] {(byte) 0x88, (byte) 0xbe}),
                                                 Http2Flag.END_OF_STREAM | Http2Flag.END_OF_HEADERS));

                Http2FrameData reset = test.awaitWrittenFrame(Http2FrameType.RST_STREAM);
                assertThat(reset.header().streamId(), is(malformedStream.streamId()));
                assertThat(Http2RstStream.create(reset.data()).errorCode(), is(Http2ErrorCode.PROTOCOL));
                Http2Exception bodyFailure = assertThrows(Http2Exception.class, malformedStream::read);
                assertThat(bodyFailure.code(), is(Http2ErrorCode.PROTOCOL));
                ExecutionException trailersFailure = assertThrows(ExecutionException.class,
                                                                  () -> malformedStream.trailers().get(
                                                                          TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
                assertThat(trailersFailure.getCause(), is(bodyFailure));
                Http2Headers siblingHeaders = siblingStream.readHeaders();
                assertThat(siblingHeaders.status(), is(Status.OK_200));
                assertThat(siblingHeaders.httpHeaders().get(SHARED_HEADER).get(), is("trailer-sync"));
                assertThat("Rejected trailer DATA restores connection credit exactly once",
                           connection.flowControl().incrementInboundConnectionWindowSize(0), is(initialWindow));
                Http2ClientStream recoveredStream = connection.tryStream(STREAM_CONFIG);
                assertThat(recoveredStream, notNullValue());
                recoveredStream.close();
            } finally {
                malformedStream.close();
                siblingStream.close();
                connection.close();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"HEAD, 200, false, false, false", "HEAD, 200, true, false, false",
                "HEAD, 426, false, false, false", "HEAD, 426, true, false, false",
                "GET, 304, false, false, false", "GET, 304, true, false, false",
                "HEAD, 200, false, true, false", "HEAD, 200, true, true, false",
                "HEAD, 426, false, true, false", "HEAD, 426, true, true, false",
                "GET, 304, false, true, false", "GET, 304, true, true, false",
                "HEAD, 200, false, false, true", "HEAD, 200, true, false, true",
                "HEAD, 426, false, false, true", "HEAD, 426, true, false, true",
                "GET, 304, false, false, true", "GET, 304, true, false, true",
                "HEAD, 200, false, true, true", "HEAD, 200, true, true, true",
                "HEAD, 426, false, true, true", "HEAD, 426, true, true, true",
                "GET, 304, false, true, true", "GET, 304, true, true, true"})
    void forbiddenResponseContentResetsOnlyItsStream(String methodName,
                                                    int statusCode,
                                                    boolean endOfStream,
                                                    boolean padded,
                                                    boolean consumePriorData)
            throws Exception {
        Method method = Method.create(methodName);
        Status status = Status.create(statusCode);
        // Verify exact on-wire credit using a window that returns credit immediately.
        try (MockedConnectionTestContext test = new MockedConnectionTestContext(-1, null, null, 16_384)) {
            test.offerInbound(settingsFrame(2));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream malformedStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream siblingStream = connection.createStream(STREAM_CONFIG);
            malformedStream.writeHeaders(requestHeaders().method(method), true);
            siblingStream.writeHeaders(requestHeaders(), true);
            assertThat(connection.tryStream(STREAM_CONFIG), nullValue());

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            Http2Headers headers = Http2Headers.create(WritableHeaders.create()
                                                             .set(HeaderNames.CONTENT_LENGTH, "123"))
                    .status(status);
            test.offerInbound(encodedHeaderFrame(malformedStream.streamId(), headers, inboundTable, huffman));
            assertThat(malformedStream.readHeaders().status(), is(status));
            Http2FrameData queuedData = paddedDataFrame(malformedStream.streamId(), BufferData.EMPTY_BYTES, false, 255);
            assertThat(connection.handle(queuedData.header(), queuedData.data()), is(true));
            if (consumePriorData) {
                // Credit already returned by consumption must not be returned again when the stream fails.
                malformedStream.readOne(TEST_WAIT_TIMEOUT);
            }
            byte[] forbiddenContent = "forbidden".getBytes(StandardCharsets.UTF_8);
            Http2FrameData firstData = padded
                    ? paddedDataFrame(malformedStream.streamId(), forbiddenContent, endOfStream, 3)
                    : dataFrame(malformedStream.streamId(), forbiddenContent, endOfStream);
            int discardedLength = (consumePriorData ? 0 : queuedData.header().length()) + firstData.header().length();
            // Process the rejection before response construction can consume the earlier queued padding.
            assertThat(connection.handle(firstData.header(), firstData.data()), is(true));
            if (!endOfStream) {
                // DATA already in flight after the reset still consumes connection credit, including padding.
                Http2FrameData lateData = paddedDataFrame(malformedStream.streamId(), forbiddenContent, false, 255);
                discardedLength += lateData.header().length();
                test.offerInbound(lateData,
                                  dataFrame(malformedStream.streamId(), BufferData.EMPTY_BYTES, true));
            }
            test.offerInbound(encodedHeaderFrame(siblingStream.streamId(), encodedResponseHeaders(false), inboundTable, huffman),
                              dataFrame(siblingStream.streamId(), "sibling".getBytes(StandardCharsets.UTF_8), false));

            WebClientServiceRequest request = mock(WebClientServiceRequest.class);
            when(request.method()).thenReturn(method);
            Http2CallEntityChain chain = new Http2CallEntityChain(test.client,
                                                                  mock(Http2ClientRequestImpl.class),
                                                                  new CompletableFuture<>(),
                                                                  new CompletableFuture<>(),
                                                                  BufferData.EMPTY_BYTES);
            Http2Exception failure = assertThrows(Http2Exception.class, () -> chain.readResponse(request, malformedStream));
            assertThat(failure.code(), is(Http2ErrorCode.PROTOCOL));

            Http2FrameData reset = test.awaitWrittenFrame(Http2FrameType.RST_STREAM);
            assertThat(reset.header().streamId(), is(malformedStream.streamId()));
            assertThat(Http2RstStream.create(reset.data()).errorCode(), is(Http2ErrorCode.PROTOCOL));
            assertThat(siblingStream.readHeaders().status(), is(Status.OK_200));
            BufferData data = siblingStream.read();
            byte[] entity = new byte[data.available()];
            data.read(entity);
            assertThat(new String(entity, StandardCharsets.UTF_8), is("sibling"));

            int connectionCredit = 0;
            for (BufferData written : test.writtenFrames) {
                Http2FrameHeader header = Http2FrameHeader.create(written);
                assertThat("Only credit updates may follow the malformed-stream reset",
                           header.type(), is(Http2FrameType.WINDOW_UPDATE));
                if (header.streamId() == 0) {
                    connectionCredit += Http2WindowUpdate.create(written).windowSizeIncrement();
                }
            }
            assertThat("Discarded DATA and the consumed sibling body must restore exact connection credit",
                       connectionCredit, is(discardedLength + entity.length));

            Http2ClientStream recoveredStream = connection.tryStream(STREAM_CONFIG);
            assertThat(recoveredStream, notNullValue());
            assertThat(connection.tryStream(STREAM_CONFIG), nullValue());
            recoveredStream.close();
            siblingStream.close();
            malformedStream.close();
            connection.close();
        }
    }

    @Test
    void initialZeroMaxConcurrentStreamsClosesUnusableConnection() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(0));
            Http2ClientConnection connection = test.createConnection(false);

            assertThrows(IllegalStateException.class, () -> connection.createStream(STREAM_CONFIG));

            test.assertConnectionClosed();
        }
    }

    @Test
    void missingStreamHeadersStillAdvanceConnectionHpackState() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream abandonedStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream secondStream = connection.createStream(STREAM_CONFIG);

            abandonedStream.writeHeaders(requestHeaders(), false);
            secondStream.writeHeaders(requestHeaders(), false);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            Http2FrameData[] abandonedHeaderBlock =
                    encodedSplitHeaderFrames(abandonedStream.streamId(), encodedResponseHeaders(false), inboundTable, huffman);
            Http2FrameData secondHeaderBlock =
                    encodedHeaderFrame(secondStream.streamId(), encodedResponseHeaders(true), inboundTable, huffman);

            abandonedStream.close();

            test.offerInbound(abandonedHeaderBlock);
            test.offerInbound(secondHeaderBlock);

            Http2Headers secondHeaders = secondStream.readHeaders();
            assertThat(secondHeaders.status(), is(Status.OK_200));
            assertThat(secondHeaders.httpHeaders().get(SHARED_HEADER).get(), is("shared-value"));
            assertThat(secondHeaders.httpHeaders().get(HeaderNames.CACHE_CONTROL).get(), is("no-cache"));

            secondStream.close();
            connection.close();
        }
    }

    @Test
    void lateControlFramesForAbandonedStreamDoNotCloseConnection() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream abandonedStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream secondStream = connection.createStream(STREAM_CONFIG);

            abandonedStream.writeHeaders(requestHeaders(), false);
            secondStream.writeHeaders(requestHeaders(), false);
            abandonedStream.close();

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(windowUpdateFrame(abandonedStream.streamId()),
                              rstStreamFrame(abandonedStream.streamId()),
                              encodedHeaderFrame(secondStream.streamId(),
                                                 encodedResponseHeaders(true),
                                                 inboundTable,
                                                 huffman));

            Http2Headers secondHeaders = secondStream.readHeaders();
            assertThat(secondHeaders.status(), is(Status.OK_200));
            assertThat(secondHeaders.httpHeaders().get(HeaderNames.CACHE_CONTROL).get(), is("no-cache"));

            secondStream.close();
            connection.close();
        }
    }

    @Test
    void controlFrameForNeverOpenedStreamClosesConnection() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            test.createConnection(false);

            test.offerInbound(windowUpdateFrame(1));

            test.assertConnectionClosed();
        }
    }

    @Test
    void rstStreamForNeverOpenedStreamClosesConnection() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            test.createConnection(false);

            test.offerInbound(rstStreamFrame(1));

            test.assertConnectionClosed();
        }
    }

    @Test
    void missingServerInitiatedHeadersCloseConnection() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            stream.writeHeaders(requestHeaders(), false);

            test.offerInbound(encodedHeaderFrame(2, encodedResponseHeaders(false), inboundTable, huffman));

            test.assertConnectionClosed();
        }
    }

    @Test
    void missingFutureClientStreamHeadersCloseConnection() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            stream.writeHeaders(requestHeaders(), false);

            test.offerInbound(encodedHeaderFrame(stream.streamId() + 4,
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman));

            test.assertConnectionClosed();
        }
    }

    @Test
    void closedStreamDoesNotReceiveHeadersWhenClosedAfterDecode() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            AtomicReference<Http2ClientStream> streamToClose = new AtomicReference<>();
            CountDownLatch firstHeadersDecoded = new CountDownLatch(1);
            Http2ClientConnection connection = test.createConnection((client, clientConnection) ->
                                                                             new HookedHttp2ClientConnection(client,
                                                                                                             clientConnection,
                                                                                                             streamToClose,
                                                                                                             () -> {
                                                                                                                 streamToClose.get().close();
                                                                                                                 firstHeadersDecoded.countDown();
                                                                                                             }),
                                                                     false);
            Http2ClientStream firstStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream secondStream = connection.createStream(STREAM_CONFIG);

            firstStream.writeHeaders(requestHeaders(), false);
            secondStream.writeHeaders(requestHeaders(), false);
            streamToClose.set(firstStream);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            Http2FrameData firstHeaderBlock =
                    encodedHeaderFrame(firstStream.streamId(), encodedResponseHeaders(false), inboundTable, huffman);
            Http2FrameData secondHeaderBlock =
                    encodedHeaderFrame(secondStream.streamId(), encodedResponseHeaders(true), inboundTable, huffman);

            try {
                test.offerInbound(firstHeaderBlock);
                assertTrue(firstHeadersDecoded.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));

                test.offerInbound(secondHeaderBlock);

                Http2Headers secondHeaders = secondStream.readHeaders();
                assertThat(secondHeaders.status(), is(Status.OK_200));
                assertThat(secondHeaders.httpHeaders().get(SHARED_HEADER).get(), is("shared-value"));
                assertThat(secondHeaders.httpHeaders().get(HeaderNames.CACHE_CONTROL).get(), is("no-cache"));

                assertThrows(IllegalStateException.class, firstStream::readHeaders);
            } finally {
                secondStream.close();
                connection.close();
            }
        }
    }

    @Test
    void decodedTrailersWaitBehindBufferedData() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            AtomicReference<Http2ClientStream> streamToTrack = new AtomicReference<>();
            CountDownLatch decodedHeaderBlocks = new CountDownLatch(2);
            Http2ClientConnection connection = test.createConnection((client, clientConnection) ->
                                                                             new HookedHttp2ClientConnection(client,
                                                                                                             clientConnection,
                                                                                                             streamToTrack,
                                                                                                             decodedHeaderBlocks::countDown),
                                                                     false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

            stream.writeHeaders(requestHeaders(), true);
            streamToTrack.set(stream);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(stream.streamId(), encodedResponseHeaders(false), inboundTable, huffman),
                              dataFrame(stream.streamId(), "hello".getBytes(StandardCharsets.UTF_8), false),
                              encodedHeaderFrame(stream.streamId(), encodedTrailers(), inboundTable, huffman, true));

            assertTrue(decodedHeaderBlocks.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));

            Http2Headers headers = stream.readHeaders();
            assertThat(headers.status(), is(Status.OK_200));

            BufferData data = stream.read();
            byte[] entity = new byte[data.available()];
            data.read(entity);
            assertThat(new String(entity, StandardCharsets.UTF_8), is("hello"));

            assertThat(stream.read().available(), is(0));
            Headers trailers = stream.trailers().get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(trailers.get(GRPC_STATUS_HEADER).get(), is("0"));

            stream.close();
            connection.close();
        }
    }

    @Test
    void createWaitsForInitialSettingsAndHonorsPeerMaxConcurrentStreams() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            CompletableFuture<Http2ClientConnection> connectionFuture = new CompletableFuture<>();
            Thread.ofPlatform().start(() -> {
                try {
                    connectionFuture.complete(test.createConnection(false));
                } catch (Throwable t) {
                    connectionFuture.completeExceptionally(t);
                }
            });

            assertThrows(TimeoutException.class, () -> connectionFuture.get(200, TimeUnit.MILLISECONDS));

            test.offerInbound(settingsFrame(1));

            Http2ClientConnection connection = connectionFuture.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            Http2ClientStream firstStream = connection.createStream(STREAM_CONFIG);
            assertNotNull(firstStream);
            assertNull(connection.tryStream(STREAM_CONFIG));

            firstStream.close();

            Http2ClientStream secondStream = connection.tryStream(STREAM_CONFIG);
            assertNotNull(secondStream);
            secondStream.close();
            connection.close();
        }
    }

    @Test
    void peerHeaderTableSizeUpdatesOutboundEncoder() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            Http2Settings settings = Http2Settings.builder()
                    .add(Http2Setting.HEADER_TABLE_SIZE, 1024L)
                    .add(Http2Setting.MAX_CONCURRENT_STREAMS, 10L)
                    .build();
            test.offerInbound(settings.toFrameData(null, 0, Http2Flag.SettingsFlags.create(0)));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

            assertThat(test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                       is(true));
            clearInvocations(test.dataWriter);
            stream.writeHeaders(requestHeaders(), true);

            BufferData frameData = capturedHeaderBlock(test.dataWriter);
            int tableSizeUpdate = frameData.read();
            assertThat(tableSizeUpdate & 0b11100000, is(0b00100000));
            assertThat(frameData.readHpackInt(tableSizeUpdate, 5), is(1024));

            stream.close();
            connection.close();
        }
    }

    @Test
    void fragmentedPeerSettingsAreParsedWithoutCompositePayload() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            Http2FrameData settings = rawSettingsFrame(Http2Setting.HEADER_TABLE_SIZE.identifier(), 4096,
                                                       0xF001, 0x00010000,
                                                       Http2Setting.HEADER_TABLE_SIZE.identifier(), 0,
                                                       Http2Setting.HEADER_TABLE_SIZE.identifier(), 2048);
            test.offerInboundFragmented(settings);
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

            verify(test.dataReader, times(settings.header().length())).read();
            verify(test.dataReader, never()).readBuffer(settings.header().length());

            assertThat(test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                       is(true));
            clearInvocations(test.dataWriter);
            stream.writeHeaders(requestHeaders(), true);

            BufferData frameData = capturedHeaderBlock(test.dataWriter);
            int minimumTableSizeUpdate = frameData.read();
            assertThat(minimumTableSizeUpdate & 0b11100000, is(0b00100000));
            assertThat(frameData.readHpackInt(minimumTableSizeUpdate, 5), is(0));
            int finalTableSizeUpdate = frameData.read();
            assertThat(finalTableSizeUpdate & 0b11100000, is(0b00100000));
            assertThat(frameData.readHpackInt(finalTableSizeUpdate, 5), is(2048));

            stream.close();
            connection.close();
        }
    }

    @Test
    void peerHeaderTableSizeDoesNotRaiseInboundDecoderLimit() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            Http2Settings settings = Http2Settings.builder()
                    .add(Http2Setting.HEADER_TABLE_SIZE, 8192L)
                    .add(Http2Setting.MAX_CONCURRENT_STREAMS, 10L)
                    .build();
            test.offerInbound(settings.toFrameData(null, 0, Http2Flag.SettingsFlags.create(0)));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

            stream.writeHeaders(requestHeaders(), true);
            test.offerInbound(headerTableSizeUpdateFrame(stream.streamId(), 8192));

            Http2Exception exception = assertThrows(Http2Exception.class, stream::readHeaders);
            assertThat(exception.code(), is(Http2ErrorCode.COMPRESSION));
            assertThat(exception.getMessage(), is("Attempt to set larger size than protocol max"));

            stream.close();
            connection.close();
        }
    }

    @Test
    void writeHeadersFailureReleasesReservedStream() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            CompletableFuture<Http2ClientConnection> connectionFuture = new CompletableFuture<>();
            Thread.ofPlatform().start(() -> {
                try {
                    connectionFuture.complete(test.createConnection(false));
                } catch (Throwable t) {
                    connectionFuture.completeExceptionally(t);
                }
            });

            test.offerInbound(settingsFrame(1));

            Http2ClientConnection connection = connectionFuture.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertTrue(test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
            Http2ClientStream failingStream = connection.createStream(STREAM_CONFIG);

            test.failWrites();
            assertThrows(UncheckedIOException.class, () -> failingStream.writeHeaders(requestHeaders(), false));
            test.allowWrites();

            Http2ClientStream recoveredStream = connection.tryStream(STREAM_CONFIG);
            assertNotNull(recoveredStream);
            recoveredStream.close();
            connection.close();
        }
    }

    private static Http2FrameData encodedHeaderFrame(int streamId,
                                                     Http2Headers headers,
                                                     Http2Headers.DynamicTable dynamicTable,
                                                     Http2HuffmanEncoder huffman) {
        return encodedHeaderFrame(streamId, headers, dynamicTable, huffman, false);
    }

    private static Http2FrameData encodedHeaderFrame(int streamId,
                                                     Http2Headers headers,
                                                     Http2Headers.DynamicTable dynamicTable,
                                                     Http2HuffmanEncoder huffman,
                                                     boolean endOfStream) {
        BufferData data = BufferData.create(256);
        headers.write(dynamicTable, huffman, data);
        data.rewind();
        int flags = endOfStream ? Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM : Http2Flag.END_OF_HEADERS;
        Http2FrameHeader header = Http2FrameHeader.create(data.available(),
                                                          Http2FrameTypes.HEADERS,
                                                          Http2Flag.HeaderFlags.create(flags),
                                                          streamId);
        return new Http2FrameData(header, data);
    }

    private static Http2FrameData rawHeaderFrame(int streamId, BufferData data, int flags) {
        return new Http2FrameData(Http2FrameHeader.create(data.available(),
                                                         Http2FrameTypes.HEADERS,
                                                         Http2Flag.HeaderFlags.create(flags),
                                                         streamId),
                                 data);
    }

    private static Http2FrameData dataFrame(int streamId, byte[] bytes, boolean endOfStream) {
        Http2FrameHeader header = Http2FrameHeader.create(bytes.length,
                                                          Http2FrameTypes.DATA,
                                                          Http2Flag.DataFlags.create(endOfStream
                                                                                             ? Http2Flag.END_OF_STREAM
                                                                                             : 0),
                                                          streamId);
        return new Http2FrameData(header, BufferData.create(bytes));
    }

    private static Http2FrameData paddedDataFrame(int streamId, byte[] bytes, boolean endOfStream, int padding) {
        byte[] paddedBytes = new byte[1 + bytes.length + padding];
        paddedBytes[0] = (byte) padding;
        System.arraycopy(bytes, 0, paddedBytes, 1, bytes.length);
        Http2FrameHeader header = Http2FrameHeader.create(paddedBytes.length,
                                                          Http2FrameTypes.DATA,
                                                          Http2Flag.DataFlags.create(Http2Flag.PADDED
                                                                                             | (endOfStream
                                                                                                     ? Http2Flag.END_OF_STREAM
                                                                                                     : 0)),
                                                          streamId);
        return new Http2FrameData(header, BufferData.create(paddedBytes));
    }

    private static void awaitClientReader(Thread reader) {
        long deadline = System.nanoTime() + TEST_WAIT_TIMEOUT.toNanos();
        Thread.State observed = reader.getState();
        while (reader.isAlive()
                && observed != Thread.State.WAITING
                && observed != Thread.State.TIMED_WAITING
                && System.nanoTime() < deadline) {
            Thread.yield();
            observed = reader.getState();
        }
        // Assert the observed wait; a spurious wakeup can change the thread's state immediately afterward.
        assertThat("the client reader must enter a wait before connection failure",
                   observed, anyOf(is(Thread.State.WAITING), is(Thread.State.TIMED_WAITING)));
    }

    private static Http2Exception awaitOutboundFailure(Http2ClientStream stream) {
        long deadline = System.nanoTime() + TEST_WAIT_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            try {
                stream.flowControl().outbound().getRemainingWindowSize();
            } catch (Http2Exception e) {
                return e;
            }
            Thread.yield();
        }
        return assertThrows(Http2Exception.class,
                            () -> stream.flowControl().outbound().getRemainingWindowSize(),
                            "outbound flow control must be canceled for stream " + stream.streamId());
    }

    private static BufferData capturedHeaderBlock(DataWriter dataWriter) {
        ArgumentCaptor<BufferData> frameCaptor = ArgumentCaptor.forClass(BufferData.class);
        verify(dataWriter).writeNow(frameCaptor.capture());
        BufferData frameData = frameCaptor.getValue().copy();
        assertThat(Http2FrameHeader.create(frameData).type(), is(Http2FrameType.HEADERS));
        return frameData;
    }

    private static Http2FrameData headerTableSizeUpdateFrame(int streamId, int tableSize) {
        BufferData data = BufferData.create(8);
        data.writeHpackInt(tableSize, 0b00100000, 5);
        data.write(0x88);
        data.rewind();
        Http2FrameHeader header = Http2FrameHeader.create(data.available(),
                                                          Http2FrameTypes.HEADERS,
                                                          Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS
                                                                                               | Http2Flag.END_OF_STREAM),
                                                          streamId);
        return new Http2FrameData(header, data);
    }

    private static void writePseudoHeader(BufferData block, String name, String value, boolean literalName) {
        if (literalName) {
            block.write(0);
            block.write(name.length() + 1);
            block.writeAscii(":" + name);
        } else {
            block.write(name.equals("authority") ? 1 : 8);
        }
        block.write(value.length());
        block.writeAscii(value);
    }

    private static Http2FrameData rawHeaderFrame(int streamId, BufferData data) {
        return rawHeaderFrame(streamId, data, Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM);
    }

    private static Http2FrameData rawSettingsFrame(long... identifierValues) {
        BufferData data = BufferData.create(identifierValues.length / 2 * 6);
        for (int i = 0; i < identifierValues.length; i += 2) {
            data.writeInt16((int) identifierValues[i]);
            data.writeUnsignedInt32(identifierValues[i + 1]);
        }
        data.rewind();
        Http2FrameHeader header = Http2FrameHeader.create(data.available(),
                                                          Http2FrameTypes.SETTINGS,
                                                          Http2Flag.SettingsFlags.create(0),
                                                          0);
        return new Http2FrameData(header, data);
    }

    private static void completeResponseAndReset(Http2ClientConnection connection, int streamId) {
        Http2FrameData headers = encodedHeaderFrame(streamId,
                                                     encodedResponseHeaders(false),
                                                     Http2Headers.DynamicTable.create(
                                                             Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                                                     Http2HuffmanEncoder.create());
        Http2FrameData data = dataFrame(streamId, "done".getBytes(StandardCharsets.UTF_8), true);
        Http2FrameData reset = new Http2RstStream(Http2ErrorCode.NO_ERROR)
                .toFrameData(Http2Settings.create(), streamId, Http2Flag.NoFlags.create());
        for (Http2FrameData frame : new Http2FrameData[] {headers, data, reset}) {
            assertThat(connection.handle(frame.header(), frame.data()), is(true));
        }
    }

    private static void assertSettingsError(MockedConnectionTestContext test,
                                            Http2FrameData invalidSettings,
                                            Http2ErrorCode expectedError,
                                            int expectedPayloadReads) {
        test.offerInbound(settingsFrame(10));
        Http2ClientConnection connection = test.createConnection(false);
        Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

        try {
            stream.writeHeaders(requestHeaders(), false);
            clearInvocations(test.dataReader);
            test.offerInbound(invalidSettings);

            test.assertConnectionClosed();
            Http2Exception exception = assertThrows(Http2Exception.class,
                                                    () -> stream.readHeaders(TEST_WAIT_TIMEOUT));
            assertThat(exception.code(), is(expectedError));
            verify(test.dataReader, times(expectedPayloadReads)).read();
            verify(test.dataReader, never()).readBuffer(invalidSettings.header().length());
        } finally {
            stream.close();
            connection.close();
        }
    }

    private static Http2FrameData windowUpdateFrame(int streamId) {
        return new Http2WindowUpdate(1)
                .toFrameData(null, streamId, Http2Flag.NoFlags.create());
    }

    private static Http2FrameData rstStreamFrame(int streamId) {
        return new Http2RstStream(Http2ErrorCode.CANCEL)
                .toFrameData(null, streamId, Http2Flag.NoFlags.create());
    }

    private static Http2FrameData[] encodedSplitHeaderFrames(int streamId,
                                                             Http2Headers headers,
                                                             Http2Headers.DynamicTable dynamicTable,
                                                             Http2HuffmanEncoder huffman) {
        return encodedSplitHeaderFrames(streamId, headers, dynamicTable, huffman, 256);
    }

    private static Http2FrameData[] encodedSplitHeaderFrames(int streamId,
                                                             Http2Headers headers,
                                                             Http2Headers.DynamicTable dynamicTable,
                                                             Http2HuffmanEncoder huffman,
                                                             int bufferSize) {
        BufferData data = BufferData.create(bufferSize);
        headers.write(dynamicTable, huffman, data);
        data.rewind();

        int splitIndex = Math.min(data.available() - 1, Math.max(1, data.available() / 2));
        byte[] firstPart = new byte[splitIndex];
        data.read(firstPart);
        byte[] secondPart = new byte[data.available()];
        data.read(secondPart);

        Http2FrameData firstFrame = new Http2FrameData(Http2FrameHeader.create(firstPart.length,
                                                                               Http2FrameTypes.HEADERS,
                                                                               Http2Flag.HeaderFlags.create(0),
                                                                               streamId),
                                                       BufferData.create(firstPart));
        Http2FrameData secondFrame = new Http2FrameData(Http2FrameHeader.create(secondPart.length,
                                                                                Http2FrameTypes.CONTINUATION,
                                                                                Http2Flag.ContinuationFlags.create(
                                                                                        Http2Flag.END_OF_HEADERS),
                                                                                streamId),
                                                        BufferData.create(secondPart));
        return new Http2FrameData[] {firstFrame, secondFrame};
    }

    private static Http2FrameData settingsFrame(long maxConcurrentStreams) {
        Http2Settings settings = Http2Settings.builder()
                .add(Http2Setting.MAX_CONCURRENT_STREAMS, maxConcurrentStreams)
                .build();
        return settings.toFrameData(null, 0, Http2Flag.SettingsFlags.create(0));
    }

    private static Http2Headers encodedResponseHeaders(boolean includeCacheControl) {
        WritableHeaders<?> headers = WritableHeaders.create();
        headers.set(SHARED_HEADER, "shared-value");
        if (includeCacheControl) {
            headers.set(HeaderNames.CACHE_CONTROL, "no-cache");
        }
        return Http2Headers.create(headers)
                .status(Status.OK_200);
    }

    private static Http2Headers encodedTrailers() {
        WritableHeaders<?> headers = WritableHeaders.create();
        headers.set(GRPC_STATUS_HEADER, "0");
        return Http2Headers.create(headers);
    }

    private static Http2Headers requestHeaders() {
        return Http2Headers.create(WritableHeaders.create())
                .method(Method.GET)
                .scheme("http")
                .path("/")
                .authority("www.example.com");
    }

    private static void assertHeadersDecodeInArrivalOrder(MockedConnectionTestContext test,
                                                          Http2ClientStream firstStream,
                                                          Http2ClientStream secondStream,
                                                          Http2FrameData[] firstHeaderBlock,
                                                          Http2FrameData[] secondHeaderBlock) throws Exception {
        ExecutorService readExecutor = Executors.newSingleThreadExecutor();
        try {
            CountDownLatch secondReadStarted = new CountDownLatch(1);
            CompletableFuture<Http2Headers> secondRead = CompletableFuture.supplyAsync(() -> {
                secondReadStarted.countDown();
                return secondStream.readHeaders();
            }, readExecutor);

            assertTrue(secondReadStarted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));

            // The later stream must become readable as soon as its frames arrive, even if an earlier stream caller is idle.
            test.offerInbound(firstHeaderBlock);
            test.offerInbound(secondHeaderBlock);

            Http2Headers secondHeaders = secondRead.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(secondHeaders.status(), is(Status.OK_200));
            assertThat(secondHeaders.httpHeaders().get(SHARED_HEADER).get(), is("shared-value"));
            assertThat(secondHeaders.httpHeaders().get(HeaderNames.CACHE_CONTROL).get(), is("no-cache"));

            Http2Headers firstHeaders = firstStream.readHeaders();
            assertThat(firstHeaders.status(), is(Status.OK_200));
            assertThat(firstHeaders.httpHeaders().get(SHARED_HEADER).get(), is("shared-value"));
        } finally {
            readExecutor.shutdownNow();
        }
    }

    private static byte[] serializeFrame(Http2FrameData frameData) {
        BufferData serialized = BufferData.create(frameData.header().write(), frameData.data().copy());
        byte[] bytes = new byte[serialized.available()];
        serialized.read(bytes);
        return bytes;
    }

    private static final class MockedConnectionTestContext implements AutoCloseable {
        private static final byte[] END_INBOUND = new byte[0];

        private final ExecutorService connectionExecutor = Executors.newSingleThreadExecutor();
        private final LinkedBlockingQueue<byte[]> inboundFrames = new LinkedBlockingQueue<>();
        private final LinkedBlockingQueue<BufferData> writtenFrames = new LinkedBlockingQueue<>();
        // The client preface is the first writeNow call; the initial SETTINGS ACK is the second.
        private final CountDownLatch initialWriteNowCallsCompleted = new CountDownLatch(2);
        private final AtomicBoolean failWrites = new AtomicBoolean();
        private final AtomicReference<BlockedWrite> blockedWrite = new AtomicReference<>();
        private final DataWriter dataWriter = mock(DataWriter.class);
        private final DataReader dataReader;
        private final io.helidon.common.socket.HelidonSocket socket = mock(io.helidon.common.socket.HelidonSocket.class);
        private final Http2ClientConfig clientConfig;
        private final Http2ClientImpl client;
        private final ClientConnection clientConnection;

        private MockedConnectionTestContext() {
            this(-1, null, null);
        }

        private MockedConnectionTestContext(int maxHeadersSize) {
            this(-1, maxHeadersSize, null);
        }

        private MockedConnectionTestContext(Size maxBufferedEntitySize) {
            this(-1, null, maxBufferedEntitySize);
        }

        private MockedConnectionTestContext(long maxHeaderListSize, Integer maxHeadersSize) {
            this(maxHeaderListSize, maxHeadersSize, null);
        }

        private MockedConnectionTestContext(long maxHeaderListSize,
                                            Integer maxHeadersSize,
                                            Size maxBufferedEntitySize) {
            this(maxHeaderListSize, maxHeadersSize, maxBufferedEntitySize, null);
        }

        private MockedConnectionTestContext(long maxHeaderListSize,
                                            Integer maxHeadersSize,
                                            Size maxBufferedEntitySize,
                                            Integer initialWindowSize) {
            Http2ClientProtocolConfig.Builder protocolConfigBuilder = Http2ClientProtocolConfig.builder()
                    .ping(true)
                    .pingTimeout(Duration.ofMillis(100))
                    .maxHeaderListSize(maxHeaderListSize);
            if (maxHeadersSize != null) {
                protocolConfigBuilder.maxHeadersSize(maxHeadersSize);
            }
            if (maxBufferedEntitySize != null) {
                protocolConfigBuilder.maxBufferedEntitySize(maxBufferedEntitySize);
            }
            if (initialWindowSize != null) {
                protocolConfigBuilder.initialWindowSize(initialWindowSize);
            }
            Http2ClientProtocolConfig protocolConfig = protocolConfigBuilder.build();

            this.clientConfig = Http2ClientConfig.builder()
                    .protocolConfig(protocolConfig)
                    .buildPrototype();

            this.client = mock(Http2ClientImpl.class);
            this.clientConnection = mock(ClientConnection.class);
            this.dataReader = spy(DataReader.create(this::nextInboundFrame));
            WebClient webClient = mock(WebClient.class);

            doAnswer(invocation -> {
                maybeFailWrites();
                return null;
            }).when(dataWriter).write(any(BufferData.class));
            doAnswer(invocation -> {
                maybeFailWrites();
                return null;
            }).when(dataWriter).write(any(BufferData[].class));
            doAnswer(invocation -> {
                maybeFailWrites();
                maybeBlockWriteNow();
                BufferData frame = invocation.getArgument(0);
                byte[] frameBytes = new byte[frame.available()];
                for (int i = 0; i < frameBytes.length; i++) {
                    frameBytes[i] = (byte) frame.get(i);
                }
                writtenFrames.add(BufferData.create(frameBytes));
                initialWriteNowCallsCompleted.countDown();
                return null;
            }).when(dataWriter).writeNow(any(BufferData.class));
            doAnswer(invocation -> {
                maybeFailWrites();
                maybeBlockWriteNow();
                initialWriteNowCallsCompleted.countDown();
                return null;
            }).when(dataWriter).writeNow(any(BufferData[].class));

            when(client.protocolConfig()).thenReturn(protocolConfig);
            when(client.clientConfig()).thenReturn(clientConfig);
            when(client.webClient()).thenReturn(webClient);
            when(webClient.executor()).thenReturn(connectionExecutor);
            when(clientConnection.reader()).thenReturn(dataReader);
            when(clientConnection.writer()).thenReturn(dataWriter);
            when(clientConnection.helidonSocket()).thenReturn(socket);
            when(socket.socketId()).thenReturn("test-socket");
            when(socket.childSocketId()).thenReturn("0");
        }

        private Http2ClientConnection createConnection(boolean sendSettings) {
            return Http2ClientConnection.create(client, clientConnection, sendSettings);
        }

        private <T extends Http2ClientConnection> T createConnection(ConnectionFactory<T> connectionFactory,
                                                                     boolean sendSettings) {
            return Http2ClientConnection.create(connectionFactory.create(client, clientConnection), client, sendSettings);
        }

        private void offerInbound(Http2FrameData... frameData) {
            for (Http2FrameData oneFrame : frameData) {
                inboundFrames.add(serializeFrame(oneFrame));
            }
        }

        private void offerInboundFragmented(Http2FrameData frameData) {
            byte[] serialized = serializeFrame(frameData);
            for (byte value : serialized) {
                inboundFrames.add(new byte[] {value});
            }
        }

        private void closeInbound() {
            inboundFrames.add(END_INBOUND);
        }

        private Http2FrameData awaitWrittenFrame(Http2FrameType expectedType) throws InterruptedException {
            long deadline = System.nanoTime() + TEST_WAIT_TIMEOUT.toNanos();
            while (true) {
                BufferData data = writtenFrames.poll(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                assertThat("Expected an outbound " + expectedType + " frame", data, notNullValue());
                if (data.available() == Http2Util.PREFACE_LENGTH) {
                    byte[] bytes = new byte[Http2Util.PREFACE_LENGTH];
                    data.read(bytes);
                    data.rewind();
                    if (Http2Util.isPreface(bytes)) {
                        continue;
                    }
                }
                Http2FrameHeader header = Http2FrameHeader.create(data);
                if (header.type() == expectedType) {
                    return new Http2FrameData(header, data);
                }
            }
        }

        private void assertConnectionClosed() {
            verify(clientConnection, timeout(TEST_WAIT_TIMEOUT.toMillis())).closeResource();
        }

        private void failWrites() {
            failWrites.set(true);
        }

        private void allowWrites() {
            failWrites.set(false);
        }

        private BlockedWrite blockNextWriteNow() {
            BlockedWrite result = new BlockedWrite();
            if (!blockedWrite.compareAndSet(null, result)) {
                throw new IllegalStateException("A write is already blocked");
            }
            return result;
        }

        private void maybeFailWrites() {
            if (failWrites.get()) {
                throw new UncheckedIOException(new IOException("expected test write failure"));
            }
        }

        private void maybeBlockWriteNow() {
            BlockedWrite block = blockedWrite.getAndSet(null);
            if (block != null) {
                block.block();
            }
        }

        private byte[] nextInboundFrame() {
            try {
                byte[] frame = inboundFrames.take();
                if (frame == END_INBOUND) {
                    return null;
                }
                return frame;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }

        @Override
        public void close() {
            connectionExecutor.shutdownNow();
        }

        private static final class BlockedWrite {
            private final CountDownLatch entered = new CountDownLatch(1);
            private final CountDownLatch released = new CountDownLatch(1);

            private boolean awaitEntered() throws InterruptedException {
                return entered.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            }

            private void release() {
                released.countDown();
            }

            private void block() {
                entered.countDown();
                try {
                    if (!released.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                        throw new IllegalStateException("Timed out waiting for test to release blocked write");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while blocking test write", e);
                }
            }
        }
    }

    @FunctionalInterface
    private interface ConnectionFactory<T extends Http2ClientConnection> {
        T create(Http2ClientImpl client, ClientConnection clientConnection);
    }

    private static final class HookedHttp2ClientConnection extends Http2ClientConnection {
        private final AtomicReference<Http2ClientStream> streamToClose;
        private final Runnable beforeDeliverHeaders;

        private HookedHttp2ClientConnection(Http2ClientImpl client,
                                            ClientConnection clientConnection,
                                            AtomicReference<Http2ClientStream> streamToClose,
                                            Runnable beforeDeliverHeaders) {
            super(client, clientConnection);
            this.streamToClose = streamToClose;
            this.beforeDeliverHeaders = beforeDeliverHeaders;
        }

        @Override
        void beforeDeliverInboundHeaders(Http2ClientStream stream, Http2Headers headers, boolean endOfStream) {
            if (stream == streamToClose.get()) {
                beforeDeliverHeaders.run();
            }
        }
    }
}
