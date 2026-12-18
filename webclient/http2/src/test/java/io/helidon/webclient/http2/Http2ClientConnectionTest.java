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
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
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
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.common.Size;
import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.SocketContext;
import io.helidon.common.tls.Tls;
import io.helidon.http.ClientRequestHeaders;
import io.helidon.http.ClientResponseHeaders;
import io.helidon.http.ClientResponseTrailers;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.Headers;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameListener;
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
import io.helidon.http.http2.WindowSize;
import io.helidon.webclient.api.ClientConnection;
import io.helidon.webclient.api.ClientConnectionTarget;
import io.helidon.webclient.api.ClientRequest;
import io.helidon.webclient.api.ClientUri;
import io.helidon.webclient.api.ConnectionKey;
import io.helidon.webclient.api.DnsAddressLookup;
import io.helidon.webclient.api.Proxy;
import io.helidon.webclient.api.ResolvedClientTarget;
import io.helidon.webclient.api.TcpClientConnection;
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
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertAll;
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
    private static final Duration TEST_BLOCK_TIMEOUT = TEST_WAIT_TIMEOUT.multipliedBy(3);
    // Contended error GOAWAY writes receive this grace period before forced transport closure.
    private static final Duration ERROR_GO_AWAY_GRACE_PERIOD = Duration.ofMillis(500);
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fragmentedTerminalHeadersAndTrailersPreserveEndStream(boolean trailers) throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            try {
                stream.writeHeaders(requestHeaders(), true);
                Http2Headers.DynamicTable inboundTable =
                        Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
                Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
                if (trailers) {
                    test.offerInbound(encodedHeaderFrame(stream.streamId(), encodedResponseHeaders(false),
                                                         inboundTable, huffman),
                                      dataFrame(stream.streamId(), "hello".getBytes(StandardCharsets.UTF_8), false));
                }
                Http2FrameData[] frames = encodedSplitHeaderFrames(stream.streamId(),
                                                                   trailers ? encodedTrailers() : encodedResponseHeaders(false),
                                                                   inboundTable, huffman);
                Http2FrameData first = frames[0];
                frames[0] = new Http2FrameData(Http2FrameHeader.create(first.header().length(), Http2FrameTypes.HEADERS,
                                                                      Http2Flag.HeaderFlags.create(Http2Flag.END_OF_STREAM),
                                                                      stream.streamId()), first.data());
                test.offerInbound(frames);

                assertThat(stream.readHeaders(TEST_WAIT_TIMEOUT).status(), is(Status.OK_200));
                if (trailers) {
                    assertThat(new String(stream.read().readBytes(), StandardCharsets.UTF_8), is("hello"));
                    assertThat(stream.read().available(), is(0));
                    Headers received = stream.trailers().get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                    assertThat(received.get(GRPC_STATUS_HEADER).get(), is("0"));
                }
                assertThat(stream.streamState(), is(Http2StreamState.CLOSED));

                Http2ClientStream sibling = connection.tryStream(STREAM_CONFIG);
                assertThat("the completed block releases the stream slot", sibling, notNullValue());
                try {
                    sibling.writeHeaders(requestHeaders(), true);
                    test.offerInbound(encodedHeaderFrame(sibling.streamId(), encodedResponseHeaders(true),
                                                         inboundTable, huffman, true));
                    assertThat(sibling.readHeaders(TEST_WAIT_TIMEOUT).status(), is(Status.OK_200));
                    assertThat(sibling.streamState(), is(Http2StreamState.CLOSED));
                    verify(test.clientConnection, never()).closeResource();
                } finally {
                    sibling.close();
                }
            } finally {
                stream.close();
                connection.close();
            }
        }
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
            siblingStream.writeHeaders(requestHeaders(), false);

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
            assertThat("Initial SETTINGS acknowledgement must finish before blocking writes",
                       test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                       is(true));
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
            ExecutionException writeFailure = assertThrows(ExecutionException.class,
                                                            () -> activeWrite.get(TEST_WAIT_TIMEOUT.toMillis(),
                                                                                  TimeUnit.MILLISECONDS));
            assertThat(writeFailure.getCause(), instanceOf(UncheckedIOException.class));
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
    void upgradedConnectionClearsSocketReadTimeoutAfterInitialSettings() throws InterruptedException {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            AtomicReference<Duration> socketReadTimeout = new AtomicReference<>(Duration.ofSeconds(30));
            LinkedBlockingQueue<Duration> http2ReadTimeouts = new LinkedBlockingQueue<>();
            doAnswer(invocation -> {
                socketReadTimeout.set(invocation.getArgument(0));
                return null;
            }).when(test.clientConnection).readTimeout(any(Duration.class));
            when(test.clientConnection.reader()).thenReturn(DataReader.create(() -> {
                http2ReadTimeouts.add(socketReadTimeout.get());
                return test.nextInboundFrame();
            }));
            test.offerInbound(settingsFrame(10));

            Http2ClientConnection connection = Http2ClientConnection.createUpgraded(test.client,
                                                                                     test.clientConnection,
                                                                                     _ -> { },
                                                                                     _ -> { });

            assertThat(http2ReadTimeouts.poll(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                       is(Duration.ofSeconds(30)));
            assertThat(http2ReadTimeouts.poll(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                       is(Duration.ZERO));
            assertThat(socketReadTimeout.get(), is(Duration.ZERO));
            connection.close();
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
    void connectionLossFailsStreamWaitingForResponseHeaders() throws InterruptedException {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream firstStream = connection.createStream(STREAM_CONFIG);
            firstStream.writeHeaders(requestHeaders(), true);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(firstStream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman,
                                                 true));
            assertThat(firstStream.readHeaders().status(), is(Status.OK_200));
            firstStream.close();

            Http2ClientStream redirectedStream = connection.createStream(STREAM_CONFIG);
            redirectedStream.writeHeaders(requestHeaders(), true);
            CountDownLatch responseReadStarted = new CountDownLatch(1);
            CompletableFuture<Http2Headers> response = CompletableFuture.supplyAsync(() -> {
                responseReadStarted.countDown();
                return redirectedStream.readHeaders();
            });

            try {
                assertThat(responseReadStarted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                test.closeInbound();
                test.assertConnectionClosed();
                ExecutionException exception = assertThrows(ExecutionException.class,
                                                              () -> response.get(TEST_WAIT_TIMEOUT.toMillis(),
                                                                                 TimeUnit.MILLISECONDS));
                assertThat(exception.getCause(), instanceOf(DataReader.InsufficientDataAvailableException.class));
            } finally {
                redirectedStream.close();
                connection.close();
            }
        }
    }

    @Test
    void connectionLossFailsStreamWaitingFor100Continue() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            WritableHeaders<?> headers = WritableHeaders.create();
            headers.set(HeaderValues.EXPECT_100);
            Http2Headers requestHeaders = Http2Headers.create(headers)
                    .method(Method.POST)
                    .scheme("http")
                    .path("/")
                    .authority("www.example.com");
            stream.writeHeaders(requestHeaders, false);

            CountDownLatch continueWaitStarted = new CountDownLatch(1);
            CompletableFuture<Status> continueStatus = CompletableFuture.supplyAsync(() -> {
                continueWaitStarted.countDown();
                return stream.waitFor100Continue(Duration.ofSeconds(30));
            });

            try {
                assertThat(continueWaitStarted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertThrows(TimeoutException.class, () -> continueStatus.get(200, TimeUnit.MILLISECONDS));
                test.closeInbound();
                test.assertConnectionClosed();
                ExecutionException exception = assertThrows(ExecutionException.class,
                                                              () -> continueStatus.get(TEST_WAIT_TIMEOUT.toMillis(),
                                                                                       TimeUnit.MILLISECONDS));
                assertThat(exception.getCause(), instanceOf(DataReader.InsufficientDataAvailableException.class));
            } finally {
                stream.close();
                connection.close();
            }
        }
    }

    @Test
    void connectionLossFailsStreamWaitingForResponseEntity() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), true);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(stream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman));
            assertThat(stream.readHeaders().status(), is(Status.OK_200));

            CountDownLatch entityReadStarted = new CountDownLatch(1);
            CompletableFuture<BufferData> entity = CompletableFuture.supplyAsync(() -> {
                entityReadStarted.countDown();
                return stream.read();
            });

            try {
                assertThat(entityReadStarted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertThrows(TimeoutException.class, () -> entity.get(200, TimeUnit.MILLISECONDS));
                test.closeInbound();
                test.assertConnectionClosed();
                ExecutionException exception = assertThrows(ExecutionException.class,
                                                              () -> entity.get(TEST_WAIT_TIMEOUT.toMillis(),
                                                                               TimeUnit.MILLISECONDS));
                assertThat(exception.getCause(), instanceOf(DataReader.InsufficientDataAvailableException.class));
            } finally {
                stream.close();
                connection.close();
            }
        }
    }

    @Test
    void connectionLossFailsStreamWaitingForOutboundWindowUpdate() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            Http2Settings settings = Http2Settings.builder()
                    .add(Http2Setting.MAX_CONCURRENT_STREAMS, 10L)
                    .add(Http2Setting.INITIAL_WINDOW_SIZE, 0L)
                    .build();
            test.offerInbound(settings.toFrameData(null, 0, Http2Flag.SettingsFlags.create(0)));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), false);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(stream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman,
                                                 true));
            assertThat(stream.readHeaders().status(), is(Status.OK_200));

            CompletableFuture<Void> write = CompletableFuture.runAsync(
                    () -> stream.writeData(BufferData.create(new byte[] {1}), true));

            try {
                assertThrows(TimeoutException.class, () -> write.get(200, TimeUnit.MILLISECONDS));
                test.closeInbound();
                test.assertConnectionClosed();
                ExecutionException exception = assertThrows(ExecutionException.class,
                                                              () -> write.get(TEST_WAIT_TIMEOUT.toMillis(),
                                                                              TimeUnit.MILLISECONDS));
                assertThat(exception.getCause(), instanceOf(DataReader.InsufficientDataAvailableException.class));
            } finally {
                stream.close();
                connection.close();
            }
        }
    }

    @Test
    void connectionLossPreservesFailureForAllConnectionWindowWaiters() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream firstStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream secondStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream thirdStream = connection.createStream(STREAM_CONFIG);
            firstStream.writeHeaders(requestHeaders(), false);
            secondStream.writeHeaders(requestHeaders(), false);
            thirdStream.writeHeaders(requestHeaders(), false);
            firstStream.writeData(BufferData.create(new byte[WindowSize.DEFAULT_WIN_SIZE]), false);

            CountDownLatch writersStarted = new CountDownLatch(2);
            CompletableFuture<Void> secondWrite = CompletableFuture.runAsync(() -> {
                writersStarted.countDown();
                secondStream.writeData(BufferData.create(new byte[] {1}), true);
            }, test.writeExecutor);
            CompletableFuture<Void> thirdWrite = CompletableFuture.runAsync(() -> {
                writersStarted.countDown();
                thirdStream.writeData(BufferData.create(new byte[] {1}), true);
            }, test.writeExecutor);

            try {
                assertThat(writersStarted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertThrows(TimeoutException.class, () -> secondWrite.get(200, TimeUnit.MILLISECONDS));
                assertThrows(TimeoutException.class, () -> thirdWrite.get(200, TimeUnit.MILLISECONDS));
                test.closeInbound();
                test.assertConnectionClosed();
                ExecutionException secondFailure = assertThrows(ExecutionException.class,
                                                                  () -> secondWrite.get(TEST_WAIT_TIMEOUT.toMillis(),
                                                                                        TimeUnit.MILLISECONDS));
                ExecutionException thirdFailure = assertThrows(ExecutionException.class,
                                                                 () -> thirdWrite.get(TEST_WAIT_TIMEOUT.toMillis(),
                                                                                      TimeUnit.MILLISECONDS));
                assertThat(secondFailure.getCause(), instanceOf(DataReader.InsufficientDataAvailableException.class));
                assertThat(thirdFailure.getCause(), instanceOf(DataReader.InsufficientDataAvailableException.class));
            } finally {
                firstStream.close();
                secondStream.close();
                thirdStream.close();
                connection.close();
            }
        }
    }

    @Test
    void unregisteredStreamFailureDoesNotWakeConnectionWindowWaiter() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream firstStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream waitingStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream unregisteredStream = connection.createStream(STREAM_CONFIG);
            firstStream.writeHeaders(requestHeaders(), false);
            waitingStream.writeHeaders(requestHeaders(), false);
            unregisteredStream.writeHeaders(requestHeaders(), false);
            connection.removeStream(unregisteredStream.streamId());
            firstStream.writeData(BufferData.create(new byte[WindowSize.DEFAULT_WIN_SIZE]), false);

            CountDownLatch writerStarted = new CountDownLatch(1);
            CompletableFuture<Void> waitingWrite = CompletableFuture.runAsync(() -> {
                writerStarted.countDown();
                waitingStream.writeData(BufferData.create(new byte[] {1}), true);
            });

            try {
                assertThat(writerStarted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertThrows(TimeoutException.class, () -> waitingWrite.get(200, TimeUnit.MILLISECONDS));
                unregisteredStream.connectionClosedBeforeRegistration(
                        new Http2Exception(Http2ErrorCode.PROTOCOL, "expected test connection failure"));
                assertThrows(TimeoutException.class, () -> waitingWrite.get(200, TimeUnit.MILLISECONDS));

                test.closeInbound();
                test.assertConnectionClosed();
                ExecutionException failure = assertThrows(ExecutionException.class,
                                                            () -> waitingWrite.get(TEST_WAIT_TIMEOUT.toMillis(),
                                                                                   TimeUnit.MILLISECONDS));
                assertThat(failure.getCause(), instanceOf(DataReader.InsufficientDataAvailableException.class));
            } finally {
                firstStream.close();
                waitingStream.close();
                unregisteredStream.close();
                connection.close();
            }
        }
    }

    @Test
    void connectionLossFailsPendingTrailers() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), true);

            WritableHeaders<?> responseHeaders = WritableHeaders.create();
            responseHeaders.set(HeaderNames.TRAILER, "grpc-status");
            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(stream.streamId(),
                                                 Http2Headers.create(responseHeaders).status(Status.OK_200),
                                                 inboundTable,
                                                 huffman));
            assertThat(stream.readHeaders().status(), is(Status.OK_200));

            CompletableFuture<Boolean> trailersCompletedAfterTransportClose = stream.trailers()
                    .handle((_, _) -> test.transportClosed.get());
            test.closeInbound();
            test.assertConnectionClosed();

            ExecutionException exception = assertThrows(ExecutionException.class,
                                                          () -> stream.trailers().get(TEST_WAIT_TIMEOUT.toMillis(),
                                                                                      TimeUnit.MILLISECONDS));
            assertThat(exception.getCause(), instanceOf(DataReader.InsufficientDataAvailableException.class));
            assertThat(trailersCompletedAfterTransportClose.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                       is(true));
            stream.close();
            connection.close();
        }
    }

    @Test
    void connectionLossFailsSiblingTrailersDespiteBlockingCallback() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream firstStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream secondStream = connection.createStream(STREAM_CONFIG);
            firstStream.writeHeaders(requestHeaders(), true);
            secondStream.writeHeaders(requestHeaders(), true);

            WritableHeaders<?> responseHeaders = WritableHeaders.create();
            responseHeaders.set(HeaderNames.TRAILER, "grpc-status");
            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            Http2Headers response = Http2Headers.create(responseHeaders).status(Status.OK_200);
            test.offerInbound(encodedHeaderFrame(firstStream.streamId(), response, inboundTable, huffman),
                              encodedHeaderFrame(secondStream.streamId(), response, inboundTable, huffman));
            assertThat(firstStream.readHeaders().status(), is(Status.OK_200));
            assertThat(secondStream.readHeaders().status(), is(Status.OK_200));

            CompletableFuture<Headers> firstTrailers = firstStream.trailers();
            CompletableFuture<Headers> secondTrailers = secondStream.trailers();
            AtomicBoolean callbackClaimed = new AtomicBoolean();
            CountDownLatch callbacksEntered = new CountDownLatch(2);
            CountDownLatch releaseCallback = new CountDownLatch(1);
            Runnable blockFirstCallback = () -> {
                boolean block = callbackClaimed.compareAndSet(false, true);
                callbacksEntered.countDown();
                if (block) {
                    try {
                        if (!releaseCallback.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                            throw new IllegalStateException("Timed out waiting to release trailers callback");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Interrupted while blocking trailers callback", e);
                    }
                }
            };
            firstTrailers.whenComplete((_, _) -> blockFirstCallback.run());
            secondTrailers.whenComplete((_, _) -> blockFirstCallback.run());

            try {
                test.closeInbound();
                test.assertConnectionClosed();
                assertThat(callbacksEntered.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertThat(firstTrailers.isCompletedExceptionally(), is(true));
                assertThat(secondTrailers.isCompletedExceptionally(), is(true));
            } finally {
                releaseCallback.countDown();
                firstStream.close();
                secondStream.close();
                connection.close();
            }
        }
    }

    @Test
    void connectionLossPreservesCompletedResponse() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), true);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(stream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman,
                                                 true));
            test.closeInbound();
            test.assertConnectionClosed();

            assertThat(stream.readHeaders().status(), is(Status.OK_200));
            stream.close();
            connection.close();
        }
    }

    @Test
    void connectionLossPreservesQueuedResponseEntity() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), true);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            byte[] expectedEntity = "done".getBytes(StandardCharsets.UTF_8);
            test.offerInbound(encodedHeaderFrame(stream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman),
                              dataFrame(stream.streamId(), expectedEntity, true));
            test.closeInbound();
            test.assertConnectionClosed();

            assertThat(stream.readHeaders().status(), is(Status.OK_200));
            BufferData entity = stream.read();
            byte[] actualEntity = new byte[entity.available()];
            entity.read(actualEntity);
            assertThat(actualEntity, is(expectedEntity));
            stream.close();
            connection.close();
        }
    }

    @Test
    void connectionLossFailsStreamRegisteredAfterClosure() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

            test.closeInbound();
            test.assertConnectionClosed();

            assertThrows(DataReader.InsufficientDataAvailableException.class,
                         () -> stream.writeHeaders(requestHeaders(), true));
            stream.close();
            connection.close();
        }
    }

    @Test
    void protocolFailureWritesGoAwayBeforeFailingLateStream() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            assertThat("Initial SETTINGS acknowledgement must finish before blocking writes",
                       test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                       is(true));
            Http2ClientStream activeStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream lateStream = connection.createStream(STREAM_CONFIG);
            activeStream.writeHeaders(requestHeaders(), false);

            MockedConnectionTestContext.BlockedWrite blockedGoAway = test.blockNextWriteNow();
            test.offerInbound(dataFrame(activeStream.streamId(), "invalid".getBytes(StandardCharsets.UTF_8), false));
            assertThat(blockedGoAway.awaitEntered(), is(true));

            CompletableFuture<Void> lateWrite;
            try {
                CountDownLatch lateWriteStarted = new CountDownLatch(1);
                lateWrite = CompletableFuture.runAsync(() -> {
                    lateWriteStarted.countDown();
                    lateStream.writeHeaders(requestHeaders(), true);
                });
                assertThat(lateWriteStarted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertThrows(TimeoutException.class, () -> lateWrite.get(200, TimeUnit.MILLISECONDS));
            } finally {
                blockedGoAway.release();
            }

            ExecutionException exception = assertThrows(ExecutionException.class,
                                                          () -> lateWrite.get(TEST_WAIT_TIMEOUT.toMillis(),
                                                                              TimeUnit.MILLISECONDS));
            assertThat(exception.getCause(), instanceOf(Http2Exception.class));
            assertThat(((Http2Exception) exception.getCause()).code(), is(Http2ErrorCode.PROTOCOL));
            test.assertConnectionClosed();
            activeStream.close();
            lateStream.close();
            connection.close();
        }
    }

    @Test
    void interruptedLateStreamDoesNotWaitForBlockedGoAwayWrite() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            assertThat("Initial SETTINGS acknowledgement must finish before blocking writes",
                       test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                       is(true));
            Http2ClientStream activeStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream lateStream = connection.createStream(STREAM_CONFIG);
            activeStream.writeHeaders(requestHeaders(), false);

            MockedConnectionTestContext.BlockedWrite blockedGoAway = test.blockNextWriteNow();
            test.offerInbound(dataFrame(activeStream.streamId(), "invalid".getBytes(StandardCharsets.UTF_8), false));
            assertThat(blockedGoAway.awaitEntered(), is(true));

            CountDownLatch lateWriteStarted = new CountDownLatch(1);
            AtomicBoolean interruptPreserved = new AtomicBoolean();
            CompletableFuture<Throwable> lateWriteResult = new CompletableFuture<>();
            Thread lateWriteThread = Thread.ofPlatform().start(() -> {
                Throwable result;
                try {
                    lateWriteStarted.countDown();
                    lateStream.writeHeaders(requestHeaders(), true);
                    result = new AssertionError("Late stream write unexpectedly completed");
                } catch (Throwable t) {
                    result = t;
                }
                interruptPreserved.set(Thread.currentThread().isInterrupted());
                lateWriteResult.complete(result);
            });

            try {
                assertThat(lateWriteStarted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertThrows(TimeoutException.class, () -> lateWriteResult.get(200, TimeUnit.MILLISECONDS));
                lateWriteThread.interrupt();
                Throwable failure = lateWriteResult.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(failure, instanceOf(Http2Exception.class));
                assertThat(((Http2Exception) failure).code(), is(Http2ErrorCode.PROTOCOL));
                assertThat(interruptPreserved.get(), is(true));
                test.assertConnectionClosed();
            } finally {
                lateWriteThread.interrupt();
                blockedGoAway.release();
            }
            lateWriteThread.join(TEST_WAIT_TIMEOUT.toMillis());
            assertThat(lateWriteThread.isAlive(), is(false));
            activeStream.close();
            lateStream.close();
            connection.close();
        }
    }

    @Test
    void goAwayWriteDoesNotDeadlockWriterFailureClose() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), false);

            MockedConnectionTestContext.BlockedWrite blockedReset = test.blockAndFailNextWriteNow();
            CompletableFuture<Void> cancel = CompletableFuture.runAsync(stream::cancel);
            assertThat(blockedReset.awaitEntered(), is(true));

            try {
                test.offerInbound(dataFrame(0, "invalid".getBytes(StandardCharsets.UTF_8), false));
                Http2ClientProtocolConfig noPing = Http2ClientProtocolConfig.builder()
                        .ping(false)
                        .buildPrototype();
                long deadline = System.nanoTime() + TEST_WAIT_TIMEOUT.toNanos();
                while (!connection.closed(noPing) && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
                assertThat(connection.closed(noPing), is(true));
            } finally {
                blockedReset.release();
            }
            cancel.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            test.assertConnectionClosed();
            stream.close();
            connection.close();
        }
    }

    @Test
    void failedDataWriteDoesNotDeadlockTrailersCallback() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2StreamConfig responseConfig = spy(STREAM_CONFIG);
            when(responseConfig.readTimeout()).thenReturn(TEST_BLOCK_TIMEOUT);
            Http2ClientStream responseStream = connection.createStream(responseConfig);
            responseStream.writeHeaders(requestHeaders(), true);
            Http2ClientStream failingUpload = connection.createStream(STREAM_CONFIG);
            failingUpload.writeHeaders(requestHeaders(), false);
            Http2ClientStream callbackUpload = connection.createStream(STREAM_CONFIG);
            callbackUpload.writeHeaders(requestHeaders(), false);

            WritableHeaders<?> responseHeaders = WritableHeaders.create();
            responseHeaders.set(HeaderNames.TRAILER, "grpc-status");
            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(responseStream.streamId(),
                                                 Http2Headers.create(responseHeaders).status(Status.OK_200),
                                                 inboundTable,
                                                 huffman));
            assertThat(responseStream.readHeaders(TEST_WAIT_TIMEOUT).status(), is(Status.OK_200));

            CountDownLatch callbackEntered = new CountDownLatch(1);
            AtomicReference<Thread> callbackThread = new AtomicReference<>();
            // Use the same derived future exposed through WebClientServiceResponse.
            CompletableFuture<ClientResponseTrailers> trailers = responseStream.trailers()
                    .thenApply(ClientResponseTrailers::create);
            CompletableFuture<ClientResponseTrailers> callback = trailers.whenComplete((_, _) -> {
                callbackThread.set(Thread.currentThread());
                callbackEntered.countDown();
                callbackUpload.writeData(BufferData.create(new byte[] {2}), false);
            });
            MockedConnectionTestContext.BlockedWrite blockedWrite = test.blockAndFailNextWriteNow();
            CompletableFuture<Void> failedWrite = CompletableFuture.runAsync(
                    () -> failingUpload.writeData(BufferData.create(new byte[] {1}), false),
                    test.writeExecutor);
            CompletableFuture<BufferData> body = null;
            try {
                assertThat(blockedWrite.awaitEntered(), is(true));
                test.offerInbound(encodedHeaderFrame(responseStream.streamId(),
                                                     encodedTrailers(),
                                                     inboundTable,
                                                     huffman,
                                                     true));
                body = CompletableFuture.supplyAsync(responseStream::read, test.writeExecutor);
                assertThat(callbackEntered.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));

                // The callback must already be waiting for serialization when the first DATA write fails.
                long deadline = System.nanoTime() + TEST_WAIT_TIMEOUT.toNanos();
                Thread.State callbackState;
                do {
                    callbackState = callbackThread.get().getState();
                    if (callbackState != Thread.State.WAITING) {
                        TimeUnit.MILLISECONDS.sleep(1);
                    }
                } while (callbackState != Thread.State.WAITING && System.nanoTime() < deadline);
                assertThat(callbackState, is(Thread.State.WAITING));
                blockedWrite.release();

                ExecutionException writeFailure = assertThrows(ExecutionException.class,
                        () -> failedWrite.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
                assertThat(writeFailure.getCause(), sameInstance(blockedWrite.writeFailure));
                ExecutionException callbackFailure = assertThrows(ExecutionException.class,
                        () -> callback.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
                assertThat(callbackFailure.getCause(), instanceOf(IllegalStateException.class));
                assertThat(callbackFailure.getCause().getCause(), sameInstance(blockedWrite.writeFailure));
                assertThat(body.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).available(), is(0));
                assertThat(trailers.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).get(GRPC_STATUS_HEADER).get(),
                           is("0"));
                test.assertConnectionClosed();
            } finally {
                blockedWrite.releaseAndFail();
                Thread thread = callbackThread.get();
                if (thread != null) {
                    // Break the original lock cycle before waiting for either application task during cleanup.
                    thread.interrupt();
                }
                if (body != null) {
                    body.handle((_, _) -> null).get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                }
                failedWrite.handle((_, _) -> null).get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                responseStream.close();
                failingUpload.close();
                callbackUpload.close();
                connection.closeNow();
            }
        }
    }

    @Test
    void peerGoAwayWritesReciprocalGoAwayBeforeClosing() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            assertThat(test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                       is(true));
            clearInvocations(test.dataWriter, test.clientConnection);

            Http2GoAway peerGoAway = new Http2GoAway(1, Http2ErrorCode.PROTOCOL, "peer protocol failure");
            test.offerInbound(peerGoAway.toFrameData(Http2Settings.create(), 0, Http2Flag.NoFlags.create()));

            ArgumentCaptor<BufferData> reciprocalGoAway = ArgumentCaptor.forClass(BufferData.class);
            InOrder closeOrder = inOrder(test.dataWriter, test.clientConnection);
            closeOrder.verify(test.dataWriter, timeout(TEST_WAIT_TIMEOUT.toMillis())).writeNow(reciprocalGoAway.capture());
            closeOrder.verify(test.clientConnection, timeout(TEST_WAIT_TIMEOUT.toMillis())).closeResource();

            BufferData frameData = reciprocalGoAway.getValue();
            byte[] headerBytes = new byte[Http2FrameHeader.LENGTH];
            frameData.read(headerBytes);
            Http2FrameHeader frameHeader = Http2FrameHeader.create(BufferData.create(headerBytes));
            assertThat(frameHeader.type(), is(Http2FrameType.GO_AWAY));
            byte[] payloadBytes = new byte[frameHeader.length()];
            frameData.read(payloadBytes);
            assertThat(Http2GoAway.create(BufferData.create(payloadBytes)).errorCode(), is(Http2ErrorCode.PROTOCOL));
            connection.close();
        }
    }

    @Test
    void protocolFailureOnRetiringConnectionWritesGoAwayBeforeClosing() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), false);
            verify(test.dataWriter, timeout(TEST_WAIT_TIMEOUT.toMillis()).times(3)).writeNow(any(BufferData.class));
            clearInvocations(test.dataWriter, test.clientConnection);

            connection.retire();
            test.offerInbound(dataFrame(stream.streamId(), "invalid".getBytes(StandardCharsets.UTF_8), false));

            ArgumentCaptor<BufferData> errorGoAway = ArgumentCaptor.forClass(BufferData.class);
            InOrder closeOrder = inOrder(test.dataWriter, test.clientConnection);
            closeOrder.verify(test.dataWriter, timeout(TEST_WAIT_TIMEOUT.toMillis())).writeNow(errorGoAway.capture());
            closeOrder.verify(test.clientConnection, timeout(TEST_WAIT_TIMEOUT.toMillis())).closeResource();

            BufferData frameData = errorGoAway.getValue();
            byte[] headerBytes = new byte[Http2FrameHeader.LENGTH];
            frameData.read(headerBytes);
            Http2FrameHeader frameHeader = Http2FrameHeader.create(BufferData.create(headerBytes));
            assertThat(frameHeader.type(), is(Http2FrameType.GO_AWAY));
            byte[] payloadBytes = new byte[frameHeader.length()];
            frameData.read(payloadBytes);
            assertThat(Http2GoAway.create(BufferData.create(payloadBytes)).errorCode(), is(Http2ErrorCode.PROTOCOL));
            stream.close();
            connection.close();
        }
    }

    @Test
    void protocolFailureBreaksBlockedRetirementGoAway() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            assertThat("Initial SETTINGS acknowledgement must finish before blocking writes",
                       test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                       is(true));
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), false);
            verify(test.dataWriter, timeout(TEST_WAIT_TIMEOUT.toMillis()).times(3)).writeNow(any(BufferData.class));
            clearInvocations(test.dataWriter, test.clientConnection);

            connection.retire();
            MockedConnectionTestContext.BlockedWrite blockedRetirement = test.blockNextWriteNow();
            CompletableFuture<Void> drained = CompletableFuture.runAsync(stream::close, test.writeExecutor);
            assertThat(blockedRetirement.awaitEntered(), is(true));

            test.offerInbound(dataFrame(stream.streamId() + 2,
                                        "invalid".getBytes(StandardCharsets.UTF_8),
                                        false));

            test.assertConnectionClosed();
            drained.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertThat("Protocol failure must close the transport before the blocked write times out",
                       blockedRetirement.timedOut.get(),
                       is(false));
        }
    }

    @Test
    void concurrentCloseDoesNotWaitForUnsentErrorGoAwayAfterRetirementFailure() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), false);
            verify(test.dataWriter, timeout(TEST_WAIT_TIMEOUT.toMillis()).times(3)).writeNow(any(BufferData.class));
            clearInvocations(test.dataWriter, test.clientConnection);

            connection.retire();
            MockedConnectionTestContext.BlockedWrite blockedRetirement = test.blockNextWriteNow();
            CountDownLatch firstCloseEntered = new CountDownLatch(1);
            CountDownLatch releaseFirstClose = new CountDownLatch(1);
            CompletableFuture<Void> drained;
            try {
                drained = CompletableFuture.runAsync(stream::close);
                assertThat(blockedRetirement.awaitEntered(), is(true));

                doAnswer(_ -> {
                    test.transportClosed.set(true);
                    test.failBlockedWrite();
                    firstCloseEntered.countDown();
                    boolean interrupted = false;
                    while (true) {
                        try {
                            releaseFirstClose.await();
                            break;
                        } catch (InterruptedException _) {
                            interrupted = true;
                        }
                    }
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    return null;
                }).when(test.clientConnection).closeResource();

                test.offerInbound(dataFrame(stream.streamId() + 2,
                                            "invalid".getBytes(StandardCharsets.UTF_8),
                                            false));
                assertThat(firstCloseEntered.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));

                CompletableFuture<Void> concurrentClose = CompletableFuture.runAsync(connection::close);
                concurrentClose.get(1, TimeUnit.SECONDS);
            } finally {
                releaseFirstClose.countDown();
                blockedRetirement.release();
            }
            drained.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    @Test
    void lateHeadersWriteStreamClosedGoAwayBeforeClosing() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), true);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(stream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman,
                                                 true));
            assertThat(stream.readHeaders().status(), is(Status.OK_200));
            verify(test.dataWriter, timeout(TEST_WAIT_TIMEOUT.toMillis()).times(3)).writeNow(any(BufferData.class));
            clearInvocations(test.dataWriter, test.clientConnection);

            test.offerInbound(encodedHeaderFrame(stream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman,
                                                 true));

            ArgumentCaptor<BufferData> errorGoAway = ArgumentCaptor.forClass(BufferData.class);
            InOrder closeOrder = inOrder(test.dataWriter, test.clientConnection);
            closeOrder.verify(test.dataWriter, timeout(TEST_WAIT_TIMEOUT.toMillis())).writeNow(errorGoAway.capture());
            closeOrder.verify(test.clientConnection, timeout(TEST_WAIT_TIMEOUT.toMillis())).closeResource();

            BufferData frameData = errorGoAway.getValue();
            byte[] headerBytes = new byte[Http2FrameHeader.LENGTH];
            frameData.read(headerBytes);
            Http2FrameHeader frameHeader = Http2FrameHeader.create(BufferData.create(headerBytes));
            assertThat(frameHeader.type(), is(Http2FrameType.GO_AWAY));
            byte[] payloadBytes = new byte[frameHeader.length()];
            frameData.read(payloadBytes);
            assertThat(Http2GoAway.create(BufferData.create(payloadBytes)).errorCode(),
                       is(Http2ErrorCode.STREAM_CLOSED));
            stream.close();
            connection.close();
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
    void inputClosurePreventsConnectionReuse() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(2));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream active = connection.createStream(STREAM_CONFIG);

            when(test.socket.isInboundDone()).thenReturn(true);
            assertThat(connection.tryStream(STREAM_CONFIG), is(nullValue()));
            assertThrows(IllegalStateException.class, () -> connection.createStream(STREAM_CONFIG));
            assertThat(test.transportClosed.get(), is(false));
            active.close();
            connection.close();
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
    void closeNowDoesNotWaitForConnectionWriter() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

            stream.writeHeaders(requestHeaders(), false);
            MockedConnectionTestContext.BlockedWrite blockedWrite = test.blockNextWriteNow();
            CompletableFuture<Void> cancel = CompletableFuture.runAsync(stream::cancel, test.writeExecutor);

            assertTrue(blockedWrite.awaitEntered());
            CompletableFuture<Void> closed = CompletableFuture.runAsync(connection::closeNow, test.writeExecutor);
            closed.get(1, TimeUnit.SECONDS);
            test.assertConnectionClosed();
            cancel.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            stream.close();
        }
    }

    @Test
    void secondCloseBreaksBlockedConnectionWriter() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), false);

            MockedConnectionTestContext.BlockedWrite blockedWrite = test.blockNextWriteNow();
            CompletableFuture<Void> write = CompletableFuture.runAsync(
                    () -> connection.writer().write(dataFrame(stream.streamId(), new byte[] {1}, false)), test.writeExecutor);
            assertThat(blockedWrite.awaitEntered(), is(true));

            Http2ClientProtocolConfig noPing = Http2ClientProtocolConfig.builder()
                    .ping(false)
                    .buildPrototype();
            CompletableFuture<Void> firstClose = CompletableFuture.runAsync(connection::close, test.writeExecutor);
            long deadline = System.nanoTime() + TEST_WAIT_TIMEOUT.toNanos();
            while (!connection.closed(noPing) && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertThat(connection.closed(noPing), is(true));

            CompletableFuture<Void> secondClose = CompletableFuture.runAsync(connection::close, test.writeExecutor);
            secondClose.get(1, TimeUnit.SECONDS);
            test.assertConnectionClosed();
            firstClose.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            ExecutionException writeFailure = assertThrows(ExecutionException.class,
                                                            () -> write.get(TEST_WAIT_TIMEOUT.toMillis(),
                                                                            TimeUnit.MILLISECONDS));
            assertThat(writeFailure.getCause(), instanceOf(UncheckedIOException.class));
            stream.close();
        }
    }

    @Test
    void closeBreaksBlockedRetirementGoAway() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), false);

            connection.retire();
            MockedConnectionTestContext.BlockedWrite blockedRetirement = test.blockNextWriteNow();
            CompletableFuture<Void> drained = CompletableFuture.runAsync(stream::close, test.writeExecutor);
            assertThat(blockedRetirement.awaitEntered(), is(true));

            CompletableFuture<Void> closed = CompletableFuture.runAsync(connection::close, test.writeExecutor);
            closed.get(1, TimeUnit.SECONDS);
            test.assertConnectionClosed();
            drained.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    @Test
    void closeWaitsForBlockedErrorGoAway() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            assertThat(test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                       is(true));

            Http2Settings invalidSettings = Http2Settings.builder()
                    .add(Http2Setting.INITIAL_WINDOW_SIZE, WindowSize.MAX_WIN_SIZE + 1L)
                    .build();
            MockedConnectionTestContext.BlockedWrite blockedErrorGoAway = test.blockNextWriteNow();
            test.offerInbound(invalidSettings.toFrameData(null, 0, Http2Flag.SettingsFlags.create(0)));
            assertThat(blockedErrorGoAway.awaitEntered(), is(true));

            CompletableFuture<Void> closed = CompletableFuture.runAsync(connection::close);
            try {
                assertThrows(TimeoutException.class, () -> closed.get(200, TimeUnit.MILLISECONDS));
                verify(test.clientConnection, never()).closeResource();
            } finally {
                blockedErrorGoAway.release();
            }
            closed.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            test.assertConnectionClosed();
        }
    }

    @Test
    void closeBeforePrefaceDoesNotSendGoAway() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            AtomicReference<Http2ClientConnection> connectionRef = new AtomicReference<>();
            MockedConnectionTestContext.BlockedWrite blockedWrite = test.blockNextWriteNow();
            CompletableFuture<Http2ClientConnection> connectionFuture = CompletableFuture.supplyAsync(
                    () -> Http2ClientConnection.createUpgraded(test.client,
                                                               test.clientConnection,
                                                               _ -> { },
                                                               connectionRef::set));

            assertTrue(blockedWrite.awaitEntered());
            Http2ClientConnection connection = connectionRef.get();
            assertNotNull(connection);
            try {
                connection.close();
                test.assertConnectionClosed();
                verify(test.dataWriter).writeNow(any(BufferData.class));
            } finally {
                blockedWrite.release();
            }
            ExecutionException connectionFailure = assertThrows(ExecutionException.class,
                                                                () -> connectionFuture.get(
                                                                        TEST_WAIT_TIMEOUT.toMillis(),
                                                                        TimeUnit.MILLISECONDS));
            assertNotNull(connectionFailure.getCause());
        }
    }

    @ParameterizedTest
    @CsvSource({"0, 0, PROTOCOL", "0, 2147483647, FLOW_CONTROL", "3, 1, PROTOCOL"})
    void fatalWindowUpdateStopsFrameProcessing(int streamId, int increment, Http2ErrorCode expectedError) throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), false);

            Http2FrameData update = new Http2WindowUpdate(increment)
                    .toFrameData(null, streamId, Http2Flag.NoFlags.create());
            BufferData pingData = BufferData.create(Long.BYTES).writeInt64(1);
            Http2FrameData ping = new Http2FrameData(Http2FrameHeader.create(pingData.available(),
                                                                            Http2FrameTypes.PING,
                                                                            Http2Flag.PingFlags.create(0),
                                                                            0),
                                                    pingData);
            test.offerInbound(update, ping);

            Http2FrameData goAway = test.awaitWrittenFrame(Http2FrameType.GO_AWAY);
            assertThat(Http2GoAway.create(goAway.data()).errorCode(), is(expectedError));
            test.assertConnectionClosed();
            test.connectionExecutor.submit(() -> { }).get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(test.inboundFrames.size(), is(1));
            assertThat(test.writtenFrames.isEmpty(), is(true));
            Http2Exception failure = assertThrows(Http2Exception.class, () -> stream.readHeaders(TEST_WAIT_TIMEOUT));
            assertThat(failure.code(), is(expectedError));
            assertFailedTrailers(stream, expectedError);
            assertThat(connection.stream(stream.streamId()), is(nullValue()));
            connection.closeNow();
        }
    }

    @Test
    void fatalWindowUpdateWaitsForActiveWriterBeforeGoAway() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            AtomicLong windowUpdateReceivedAt = new AtomicLong();
            when(test.client.recvListener()).thenReturn(new Http2FrameListener() {
                @Override
                public void frame(SocketContext ctx, int streamId, Http2WindowUpdate frame) {
                    windowUpdateReceivedAt.set(System.nanoTime());
                }
            });
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), false);
            assertThat(test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
            test.writtenFrames.clear();

            MockedConnectionTestContext.BlockedWrite blockedWrite = test.blockNextWriteNow();
            CompletableFuture<Void> activeWrite = CompletableFuture.runAsync(stream::cancel, test.writeExecutor);
            assertThat(blockedWrite.awaitEntered(), is(true));
            try {
                test.offerInbound(new Http2WindowUpdate(Integer.MAX_VALUE)
                                          .toFrameData(null, 0, Http2Flag.NoFlags.create()));
                awaitTerminalConnectionState(connection);
            } finally {
                blockedWrite.release();
            }

            activeWrite.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertErrorGoAwayOrExpiredGrace(test, windowUpdateReceivedAt.get(), false);
            assertFailedTrailers(stream, Http2ErrorCode.FLOW_CONTROL);
            assertThat(connection.stream(stream.streamId()), is(nullValue()));
            connection.closeNow();
        }
    }

    @Test
    void fatalWindowUpdateClosesPermanentlyBlockedWriter() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream waitingStream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), false);
            waitingStream.writeHeaders(requestHeaders(), false);

            MockedConnectionTestContext.BlockedWrite blockedWrite = test.blockNextWriteNow();
            CompletableFuture<Void> activeWrite = CompletableFuture.runAsync(stream::cancel, test.writeExecutor);
            assertThat(blockedWrite.awaitEntered(), is(true));
            try {
                test.offerInbound(new Http2WindowUpdate(Integer.MAX_VALUE)
                                          .toFrameData(null, 0, Http2Flag.NoFlags.create()));
                test.assertConnectionClosed();
                activeWrite.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                Http2Exception failure = assertThrows(Http2Exception.class,
                                                        () -> waitingStream.readHeaders(TEST_WAIT_TIMEOUT));
                assertThat(failure.code(), is(Http2ErrorCode.FLOW_CONTROL));
                assertFailedTrailers(waitingStream, Http2ErrorCode.FLOW_CONTROL);
                assertThat(connection.stream(waitingStream.streamId()), is(nullValue()));
            } finally {
                blockedWrite.release();
                connection.closeNow();
            }
        }
    }

    @Test
    void fatalWindowUpdateFollowsTransientRetirementGoAway() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            CountDownLatch windowUpdateReceived = new CountDownLatch(1);
            AtomicLong windowUpdateReceivedAt = new AtomicLong();
            AtomicReference<Thread> listenerThread = new AtomicReference<>();
            Http2FrameListener receiveListener = new Http2FrameListener() {
                @Override
                public void frame(SocketContext ctx, int streamId, Http2WindowUpdate frame) {
                    listenerThread.set(Thread.currentThread());
                    windowUpdateReceivedAt.set(System.nanoTime());
                    windowUpdateReceived.countDown();
                }
            };
            when(test.client.recvListener()).thenReturn(receiveListener);
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), false);
            test.writtenFrames.clear();

            connection.retire();
            MockedConnectionTestContext.BlockedWrite blockedRetirement = test.blockNextWriteNow();
            CompletableFuture<Void> retirement = CompletableFuture.runAsync(stream::close, test.writeExecutor);
            assertThat(blockedRetirement.awaitEntered(), is(true));
            try {
                test.offerInbound(new Http2WindowUpdate(Integer.MAX_VALUE)
                                          .toFrameData(null, 0, Http2Flag.NoFlags.create()));
                assertThat(windowUpdateReceived.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                // The error handler must reach the retirement wait, or the watchdog may already have closed the transport.
                long deadline = System.nanoTime() + TEST_WAIT_TIMEOUT.toNanos();
                boolean waitingOrClosed;
                do {
                    waitingOrClosed = test.transportClosed.get() || listenerThread.get().getState() == Thread.State.WAITING;
                    if (!waitingOrClosed) {
                        TimeUnit.MILLISECONDS.sleep(1);
                    }
                } while (!waitingOrClosed && System.nanoTime() < deadline);
                assertThat(waitingOrClosed, is(true));
            } finally {
                blockedRetirement.release();
            }

            retirement.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertErrorGoAwayOrExpiredGrace(test, windowUpdateReceivedAt.get(), true);
            connection.closeNow();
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
            connection.closeNow();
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
                while (!connection.closed(test.client.protocolConfig()) && System.nanoTime() < deadline) {
                    Thread.yield();
                }
                boolean closing = connection.closed(test.client.protocolConfig());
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

            Http2Exception exception = assertThrows(Http2Exception.class,
                                                     () -> stream.writeHeaders(requestHeaders(), false));
            assertThat(exception.code(), is(Http2ErrorCode.PROTOCOL));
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
            } finally {
                blockedWrite.release();
            }
            ExecutionException windowUpdateFailure = assertThrows(ExecutionException.class,
                                                                   () -> secondRead.get(TEST_WAIT_TIMEOUT.toMillis(),
                                                                                        TimeUnit.MILLISECONDS));
            assertThat(windowUpdateFailure.getCause(), instanceOf(UncheckedIOException.class));
            stream.close();
        }
    }

    @ParameterizedTest(name = "completed response payload={0}")
    @ValueSource(ints = {5, 16_384})
    @Timeout(30)
    void deferredWindowUpdateFailurePreservesCompletedResponsesAndWakesReaders(int payloadSize) throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext(-1, null, null, 65_536)) {
            AtomicReference<Http2ClientStream> observedStream = new AtomicReference<>();
            AtomicReference<Thread> failureWorker = new AtomicReference<>();
            CountDownLatch removalObserved = new CountDownLatch(1);
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection((client, clientConnection) ->
                    new RemovalObservingHttp2ClientConnection(client,
                                                              clientConnection,
                                                              observedStream,
                                                              failureWorker,
                                                              removalObserved), false);
            assertThat(test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
            Http2ClientStream completedHeadersStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream completedBodyStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream headersStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream bodyStream = connection.createStream(STREAM_CONFIG);
            completedHeadersStream.writeHeaders(requestHeaders(), true);
            completedBodyStream.writeHeaders(requestHeaders(), true);
            headersStream.writeHeaders(requestHeaders(), false);
            bodyStream.writeHeaders(requestHeaders(), true);
            observedStream.set(headersStream);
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
                assertThat("failure notification must close the observed incomplete stream",
                           removalObserved.await(5, TimeUnit.SECONDS), is(true));
                Thread notification = failureWorker.get();
                assertThat(notification, notNullValue());
                notification.join(5000);
                assertThat("the entire failure sweep must finish before completed responses are inspected",
                           notification.isAlive(), is(false));
                assertAll(
                        () -> assertThat("fully received response headers must survive an unrelated outbound failure",
                                         completedHeadersStream.readHeaders().status(), is(Status.OK_200)),
                        () -> {
                            assertThat(completedBodyStream.readHeaders().status(), is(Status.OK_200));
                            assertThat("fully queued END_STREAM DATA must remain readable",
                                       completedBodyStream.read().readBytes(), is(completedPayload));
                        }
                );
                for (Http2ClientStream stream : List.of(completedHeadersStream, completedBodyStream, headersStream, bodyStream)) {
                    Http2Exception canceled = assertThrows(Http2Exception.class,
                                                            () -> stream.flowControl().outbound().getRemainingWindowSize());
                    assertThat("outbound flow control must be canceled even when a completed response is preserved",
                               canceled.code(), is(Http2ErrorCode.CANCEL));
                    Http2Exception uploadFailure = assertThrows(Http2Exception.class,
                                                               () -> stream.writeData(BufferData.empty(), false));
                    assertThat("the stream must preserve the original connection failure",
                               uploadFailure, sameInstance(headersFailure.getCause()));
                }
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
                Thread notification = failureWorker.get();
                if (notification != null && notification != Thread.currentThread()) {
                    notification.join(5000);
                    assertThat("the failure notification worker must terminate", notification.isAlive(), is(false));
                }
            }
        }
    }

    @Test
    void connectionErrorClosesWhileStreamWindowUpdateIsBlocked() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2StreamConfig streamConfig = spy(STREAM_CONFIG);
            when(streamConfig.readTimeout()).thenReturn(TEST_WAIT_TIMEOUT);
            Http2ClientStream stream = connection.createStream(streamConfig);
            stream.writeHeaders(requestHeaders(), true);
            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(stream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman),
                              dataFrame(stream.streamId(), new byte[16_384], false),
                              dataFrame(stream.streamId(), new byte[16_384], false));
            assertThat(stream.readHeaders(TEST_WAIT_TIMEOUT).status(), is(Status.OK_200));
            assertThat(stream.read().available(), is(16_384));

            MockedConnectionTestContext.BlockedWrite blockedWrite = test.blockNextWriteNow();
            CompletableFuture<BufferData> secondRead = CompletableFuture.supplyAsync(stream::read, test.writeExecutor);
            assertThat(blockedWrite.awaitEntered(), is(true));
            try {
                BufferData pingData = BufferData.create(Long.BYTES)
                        .writeInt64(0);
                test.offerInbound(new Http2FrameData(Http2FrameHeader.create(pingData.available(),
                                                                             Http2FrameTypes.PING,
                                                                             Http2Flag.PingFlags.create(0),
                                                                             1),
                                                     pingData));
                verify(test.clientConnection, timeout(TEST_WAIT_TIMEOUT.toMillis())).closeResource();
            } finally {
                blockedWrite.release();
            }
            ExecutionException windowUpdateFailure = assertThrows(ExecutionException.class,
                                                                   () -> secondRead.get(TEST_WAIT_TIMEOUT.toMillis(),
                                                                                        TimeUnit.MILLISECONDS));
            assertThat(windowUpdateFailure.getCause(), instanceOf(UncheckedIOException.class));
            stream.close();
        }
    }

    @Test
    void windowUpdateWriterDoesNotDependOnConnectionExecutor() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            try {
                Http2ClientStream stream = connection.createStream(STREAM_CONFIG);

                stream.writeHeaders(requestHeaders(), true);
                Http2Headers.DynamicTable inboundTable =
                        Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
                Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
                byte[] responseData = "response".getBytes(StandardCharsets.UTF_8);
                test.offerInbound(encodedHeaderFrame(stream.streamId(), encodedResponseHeaders(false), inboundTable, huffman),
                                  dataFrame(stream.streamId(), responseData, false));
                assertThat(stream.readHeaders().status(), is(Status.OK_200));

                clearInvocations(test.dataWriter);
                MockedConnectionTestContext.BlockedWrite blockedWrite = test.blockNextWriteNow();
                CompletableFuture<Void> activeWrite = CompletableFuture.runAsync(
                        () -> connection.writer().write(windowUpdateFrame(0)), test.writeExecutor);

                assertTrue(blockedWrite.awaitEntered());
                try {
                    CompletableFuture<BufferData> read = CompletableFuture.supplyAsync(stream::read, test.writeExecutor);
                    BufferData data = read.get(2, TimeUnit.SECONDS);
                    assertThat(data.readBytes(), is(responseData));
                } finally {
                    blockedWrite.release();
                }
                activeWrite.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);

                verify(test.dataWriter, timeout(TEST_WAIT_TIMEOUT.toMillis()).atLeast(2))
                        .writeNow(any(BufferData.class));
            } finally {
                connection.closeNow();
            }
        }
    }

    @Test
    void deferredWindowUpdateFailureClosesConnection() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            assertTrue(test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
            MockedConnectionTestContext.BlockedWrite blockedWrite = test.blockNextWriteNow();
            CompletableFuture<Void> activeWrite = CompletableFuture.runAsync(
                    () -> connection.writer().write(dataFrame(1, new byte[1024], false)));

            assertTrue(blockedWrite.awaitEntered());
            try {
                test.failWrites();
                connection.writer().write(windowUpdateFrame(0));
            } finally {
                blockedWrite.release();
            }

            activeWrite.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            test.assertConnectionClosed();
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
    @ValueSource(booleans = {false, true})
    void connectionClosurePreservesCompletedUploadReset(boolean http2Failure) {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            try {
                stream.writeHeaders(requestHeaders().method(Method.PUT), false);
                Http2FrameData response = encodedHeaderFrame(stream.streamId(),
                                                              encodedResponseHeaders(false),
                                                              Http2Headers.DynamicTable.create(
                                                                      Http2Setting.HEADER_TABLE_SIZE.defaultValue()),
                                                              Http2HuffmanEncoder.create(),
                                                              true);
                assertThat(connection.handle(response.header(), response.data()), is(true));
                stream.rstStream(new Http2RstStream(Http2ErrorCode.NO_ERROR));
                Http2UploadResetException resetFailure = assertThrows(Http2UploadResetException.class,
                                                                       () -> stream.writeData(BufferData.empty(), false));
                Http2Exception nativeFailure = assertThrows(Http2Exception.class,
                                                               () -> stream.flowControl().outbound().blockTillUpdate());
                assertThat(nativeFailure.code(), is(Http2ErrorCode.CANCEL));

                // A shutdown snapshot can retain this stream after the peer's successful reset removes it.
                RuntimeException connectionFailure = http2Failure
                        ? new Http2Exception(Http2ErrorCode.INTERNAL, "Connection failed")
                        : new IllegalStateException("Connection failed");
                stream.connectionClosed(connectionFailure);

                Http2Exception outboundFailure = assertThrows(Http2Exception.class,
                                                               () -> stream.flowControl().outbound().blockTillUpdate());
                assertThat(outboundFailure, sameInstance(nativeFailure));
                assertThat(assertThrows(Http2UploadResetException.class, () -> stream.writeData(BufferData.empty(), false)),
                           sameInstance(resetFailure));
                assertThat(stream.readHeaders().status(), is(Status.OK_200));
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
    void lateDataDuringCancelDoesNotCloseConnection() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream canceledStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream siblingStream = connection.createStream(STREAM_CONFIG);

            canceledStream.writeHeaders(requestHeaders(), true);
            siblingStream.writeHeaders(requestHeaders(), true);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(canceledStream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman));
            assertThat(canceledStream.readHeaders().status(), is(Status.OK_200));

            clearInvocations(test.dataWriter);
            MockedConnectionTestContext.BlockedWrite resetWrite = test.blockNextWriteNow();
            CompletableFuture<Void> cancel = CompletableFuture.runAsync(canceledStream::cancel);
            try {
                assertThat(resetWrite.awaitEntered(), is(true));
                byte[] maxDataFrame = new byte[WindowSize.DEFAULT_MAX_FRAME_SIZE];
                test.offerInbound(dataFrame(canceledStream.streamId(), maxDataFrame, false),
                                  dataFrame(canceledStream.streamId(), maxDataFrame, false),
                                  dataFrame(canceledStream.streamId(), BufferData.EMPTY_BYTES, true),
                                  encodedHeaderFrame(siblingStream.streamId(),
                                                     encodedResponseHeaders(false),
                                                     inboundTable,
                                                     huffman,
                                                     true));

                assertThat(siblingStream.readHeaders().status(), is(Status.OK_200));
                verify(test.clientConnection, never()).closeResource();

                resetWrite.release();
                cancel.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                ArgumentCaptor<BufferData> writes = ArgumentCaptor.forClass(BufferData.class);
                verify(test.dataWriter, timeout(TEST_WAIT_TIMEOUT.toMillis()).times(2)).writeNow(writes.capture());
                Http2FrameHeader resetHeader = Http2FrameHeader.create(writes.getAllValues().get(0).copy());
                BufferData windowUpdateData = writes.getAllValues().get(1).copy();
                Http2FrameHeader windowUpdateHeader = Http2FrameHeader.create(windowUpdateData);
                Http2WindowUpdate windowUpdate = Http2WindowUpdate.create(windowUpdateData);
                assertThat(resetHeader.type(), is(Http2FrameType.RST_STREAM));
                assertThat(windowUpdateHeader.type(), is(Http2FrameType.WINDOW_UPDATE));
                assertThat(windowUpdateHeader.streamId(), is(0));
                assertThat(windowUpdate.windowSizeIncrement(), is(2 * WindowSize.DEFAULT_MAX_FRAME_SIZE));
            } finally {
                resetWrite.release();
                try {
                    cancel.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                } finally {
                    canceledStream.close();
                    siblingStream.close();
                    connection.close();
                }
            }
        }
    }

    @Test
    void lateHeadersDuringCancelDoNotCloseConnection() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream canceledStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream siblingStream = connection.createStream(STREAM_CONFIG);

            canceledStream.writeHeaders(requestHeaders(), true);
            siblingStream.writeHeaders(requestHeaders(), true);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(canceledStream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman));
            assertThat(canceledStream.readHeaders().status(), is(Status.OK_200));

            MockedConnectionTestContext.BlockedWrite resetWrite = test.blockNextWriteNow();
            CompletableFuture<Void> cancel = CompletableFuture.runAsync(canceledStream::cancel);
            try {
                assertThat(resetWrite.awaitEntered(), is(true));
                test.offerInbound(encodedHeaderFrame(canceledStream.streamId(),
                                                     encodedTrailers(),
                                                     inboundTable,
                                                     huffman,
                                                     true),
                                  encodedHeaderFrame(siblingStream.streamId(),
                                                     encodedResponseHeaders(true),
                                                     inboundTable,
                                                     huffman,
                                                     true));

                Http2Headers siblingHeaders = siblingStream.readHeaders();
                assertThat(siblingHeaders.status(), is(Status.OK_200));
                assertThat(siblingHeaders.httpHeaders().get(SHARED_HEADER).get(), is("shared-value"));
                assertThat(siblingHeaders.httpHeaders().get(HeaderNames.CACHE_CONTROL).get(), is("no-cache"));
                verify(test.clientConnection, never()).closeResource();
            } finally {
                resetWrite.release();
                cancel.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                canceledStream.close();
                siblingStream.close();
                connection.close();
            }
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
    void invalidTrailersFailEntityAndTrailersWaiters() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), true);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(stream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman));
            assertThat(stream.readHeaders().status(), is(Status.OK_200));

            CountDownLatch entityReadStarted = new CountDownLatch(1);
            CompletableFuture<BufferData> entity = CompletableFuture.supplyAsync(() -> {
                entityReadStarted.countDown();
                return stream.read();
            });
            try {
                assertThat(entityReadStarted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertThrows(TimeoutException.class, () -> entity.get(200, TimeUnit.MILLISECONDS));
                test.offerInbound(encodedHeaderFrame(stream.streamId(),
                                                     encodedTrailers(),
                                                     inboundTable,
                                                     huffman,
                                                     false));
                test.assertConnectionClosed();

                ExecutionException entityFailure = assertThrows(
                        ExecutionException.class,
                        () -> entity.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
                assertThat(entityFailure.getCause(), instanceOf(Http2Exception.class));
                assertThat(((Http2Exception) entityFailure.getCause()).code(), is(Http2ErrorCode.PROTOCOL));

                ExecutionException trailersFailure = assertThrows(
                        ExecutionException.class,
                        () -> stream.trailers().get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
                assertThat(trailersFailure.getCause(), instanceOf(Http2Exception.class));
                assertThat(((Http2Exception) trailersFailure.getCause()).code(), is(Http2ErrorCode.PROTOCOL));
            } finally {
                stream.close();
                connection.close();
            }
        }
    }

    @Test
    void pseudoHeaderInTrailersFailsStream() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), true);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(stream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman));
            assertThat(stream.readHeaders().status(), is(Status.OK_200));

            CountDownLatch entityReadStarted = new CountDownLatch(1);
            CompletableFuture<BufferData> entity = CompletableFuture.supplyAsync(() -> {
                entityReadStarted.countDown();
                return stream.read();
            });
            assertThat(entityReadStarted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
            assertThrows(TimeoutException.class, () -> entity.get(200, TimeUnit.MILLISECONDS));

            Http2Headers trailers = encodedTrailers().path("/forbidden");
            test.offerInbound(encodedHeaderFrame(stream.streamId(), trailers, inboundTable, huffman, true));

            ExecutionException entityFailure = assertThrows(
                    ExecutionException.class,
                    () -> entity.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
            assertThat(entityFailure.getCause(), instanceOf(Http2Exception.class));
            assertThat(((Http2Exception) entityFailure.getCause()).code(), is(Http2ErrorCode.PROTOCOL));

            ExecutionException trailersFailure = assertThrows(
                    ExecutionException.class,
                    () -> stream.trailers().get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
            assertThat(trailersFailure.getCause(), instanceOf(Http2Exception.class));
            assertThat(((Http2Exception) trailersFailure.getCause()).code(), is(Http2ErrorCode.PROTOCOL));

            stream.close();
            connection.close();
        }
    }

    @Test
    void invalidTrailersCallbackDoesNotBlockSiblingStream() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream firstStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream secondStream = connection.createStream(STREAM_CONFIG);
            firstStream.writeHeaders(requestHeaders(), true);
            secondStream.writeHeaders(requestHeaders(), true);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(firstStream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman));
            assertThat(firstStream.readHeaders().status(), is(Status.OK_200));

            CountDownLatch callbackStarted = new CountDownLatch(1);
            CountDownLatch releaseCallback = new CountDownLatch(1);
            CompletableFuture<Headers> publishedTrailers = firstStream.trailers().thenApply(it -> it);
            publishedTrailers.whenComplete((_, _) -> {
                callbackStarted.countDown();
                try {
                    releaseCallback.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            try {
                Http2Headers invalidTrailers = encodedTrailers().path("/forbidden");
                test.offerInbound(encodedHeaderFrame(firstStream.streamId(),
                                                     invalidTrailers,
                                                     inboundTable,
                                                     huffman,
                                                     true),
                                  encodedHeaderFrame(secondStream.streamId(),
                                                     encodedResponseHeaders(false),
                                                     inboundTable,
                                                     huffman,
                                                     true));

                assertThat(callbackStarted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertThat(secondStream.readHeaders().status(), is(Status.OK_200));
            } finally {
                releaseCallback.countDown();
                firstStream.close();
                secondStream.close();
                connection.close();
            }
        }
    }

    @Test
    void peerResetTrailersCallbackDoesNotBlockSiblingResponse() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream resetStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream siblingStream = connection.createStream(STREAM_CONFIG);
            resetStream.writeHeaders(requestHeaders(), true);
            siblingStream.writeHeaders(requestHeaders(), true);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(resetStream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman),
                              encodedHeaderFrame(siblingStream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman));
            assertThat(resetStream.readHeaders().status(), is(Status.OK_200));
            assertThat(siblingStream.readHeaders().status(), is(Status.OK_200));

            CountDownLatch callbackStarted = new CountDownLatch(1);
            CountDownLatch releaseCallback = new CountDownLatch(1);
            resetStream.trailers().whenComplete((_, _) -> {
                callbackStarted.countDown();
                try {
                    releaseCallback.await();
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            });

            try {
                byte[] payload = new byte[] {42};
                test.offerInbound(rstStreamFrame(resetStream.streamId()),
                                  dataFrame(siblingStream.streamId(), payload, true));
                assertThat(callbackStarted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                CompletableFuture<BufferData> siblingBody = CompletableFuture.supplyAsync(siblingStream::read);
                assertThat(siblingBody.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).readBytes(), is(payload));
            } finally {
                releaseCallback.countDown();
                resetStream.close();
                siblingStream.close();
                connection.close();
            }
        }
    }

    @Test
    void writerFailureCompletesTrailersDespiteBlockedSiblingCallbacks() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream firstStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream secondStream = connection.createStream(STREAM_CONFIG);
            firstStream.writeHeaders(requestHeaders(), false);
            secondStream.writeHeaders(requestHeaders(), false);
            assertThat(test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));

            CountDownLatch callbacksStarted = new CountDownLatch(2);
            CountDownLatch releaseCallbacks = new CountDownLatch(1);
            for (Http2ClientStream stream : List.of(firstStream, secondStream)) {
                stream.trailers().whenComplete((_, _) -> {
                    callbacksStarted.countDown();
                    try {
                        releaseCallbacks.await();
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                });
            }

            try {
                test.failWrites();
                assertThrows(UncheckedIOException.class,
                             () -> connection.writer().write(dataFrame(firstStream.streamId(), new byte[] {42}, false)));
                assertThat(callbacksStarted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
                assertFailedTrailers(firstStream, Http2ErrorCode.INTERNAL);
                assertFailedTrailers(secondStream, Http2ErrorCode.INTERNAL);
            } finally {
                releaseCallbacks.countDown();
                firstStream.close();
                secondStream.close();
                connection.close();
            }
        }
    }

    @Test
    void pseudoHeaderInTrailersRestoresConnectionWindowForDiscardedData() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), true);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(stream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman));
            assertThat(stream.readHeaders().status(), is(Status.OK_200));

            long initialConnectionWindow = connection.flowControl().incrementInboundConnectionWindowSize(0);
            byte[] entity = "hello".getBytes(StandardCharsets.UTF_8);
            Http2Headers trailers = encodedTrailers().path("/forbidden");
            test.offerInbound(dataFrame(stream.streamId(), entity, false),
                              encodedHeaderFrame(stream.streamId(), trailers, inboundTable, huffman, true));

            ExecutionException trailersFailure = assertThrows(
                    ExecutionException.class,
                    () -> stream.trailers().get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
            assertThat(trailersFailure.getCause(), instanceOf(Http2Exception.class));
            assertThat(((Http2Exception) trailersFailure.getCause()).code(), is(Http2ErrorCode.PROTOCOL));
            assertThat(connection.flowControl().incrementInboundConnectionWindowSize(0), is(initialConnectionWindow));

            stream.close();
            connection.close();
        }
    }

    @Test
    void pseudoHeaderInTrailersRestoresConnectionWindowForDequeuedData() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            CountDownLatch dataDequeued = new CountDownLatch(1);
            CountDownLatch resumeEntityReader = new CountDownLatch(1);
            AtomicReference<Thread> entityReaderThread = new AtomicReference<>();
            Http2FrameListener recvListener = new Http2FrameListener() {
                @Override
                public void frame(SocketContext ctx, int streamId, BufferData data) {
                    if (Thread.currentThread() == entityReaderThread.get()) {
                        dataDequeued.countDown();
                        try {
                            assertThat(resumeEntityReader.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                                       is(true));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("Interrupted while holding dequeued DATA", e);
                        }
                    }
                }
            };
            when(test.client.recvListener()).thenReturn(recvListener);

            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), true);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(stream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman));
            assertThat(stream.readHeaders().status(), is(Status.OK_200));

            long initialConnectionWindow = connection.flowControl().incrementInboundConnectionWindowSize(0);
            byte[] entityBytes = "hello".getBytes(StandardCharsets.UTF_8);
            CompletableFuture<BufferData> entity = CompletableFuture.supplyAsync(() -> {
                entityReaderThread.set(Thread.currentThread());
                return stream.read();
            });
            try {
                test.offerInbound(dataFrame(stream.streamId(), entityBytes, false));
                assertThat(dataDequeued.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));

                Http2Headers trailers = encodedTrailers().path("/forbidden");
                test.offerInbound(encodedHeaderFrame(stream.streamId(), trailers, inboundTable, huffman, true));

                ExecutionException trailersFailure = assertThrows(
                        ExecutionException.class,
                        () -> stream.trailers().get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
                assertThat(trailersFailure.getCause(), instanceOf(Http2Exception.class));
                assertThat(((Http2Exception) trailersFailure.getCause()).code(), is(Http2ErrorCode.PROTOCOL));
                assertThat(connection.flowControl().incrementInboundConnectionWindowSize(0), is(initialConnectionWindow));

                resumeEntityReader.countDown();
                ExecutionException entityFailure = assertThrows(
                        ExecutionException.class,
                        () -> entity.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
                assertThat(entityFailure.getCause(), instanceOf(Http2Exception.class));
                assertThat(((Http2Exception) entityFailure.getCause()).code(), is(Http2ErrorCode.PROTOCOL));
            } finally {
                resumeEntityReader.countDown();
                stream.close();
                connection.close();
            }
        }
    }

    @Test
    void discardedStreamBufferPublishesFailure() {
        StreamBuffer buffer = new StreamBuffer(mock(Http2ClientStream.class), 1);
        byte[] entity = "hello".getBytes(StandardCharsets.UTF_8);
        buffer.push(dataFrame(1, entity, false));
        Http2Exception failure = new Http2Exception(Http2ErrorCode.PROTOCOL, "Invalid trailers");

        assertThat(buffer.failAndDiscard(failure), is(entity.length));
        assertThat(assertThrows(Http2Exception.class, () -> buffer.poll(Duration.ZERO)), is(failure));
    }

    @Test
    void invalidTrailersCompleteFutureWhenWindowUpdateFails() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext(-1, null, null, WindowSize.DEFAULT_WIN_SIZE)) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), true);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(stream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman));
            assertThat(stream.readHeaders().status(), is(Status.OK_200));

            doAnswer(invocation -> {
                BufferData frame = invocation.getArgument(0);
                if (frame.get(3) == Http2FrameType.WINDOW_UPDATE.type()) {
                    throw new UncheckedIOException(new IOException("expected WINDOW_UPDATE failure"));
                }
                return null;
            }).when(test.dataWriter).writeNow(any(BufferData.class));

            byte[] entity = new byte[WindowSize.DEFAULT_MAX_FRAME_SIZE];
            Http2Headers trailers = encodedTrailers().path("/forbidden");
            test.offerInbound(dataFrame(stream.streamId(), entity, false),
                              encodedHeaderFrame(stream.streamId(), trailers, inboundTable, huffman, true));

            ExecutionException trailersFailure = assertThrows(
                    ExecutionException.class,
                    () -> stream.trailers().get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
            assertThat(trailersFailure.getCause(), instanceOf(Http2Exception.class));
            assertThat(((Http2Exception) trailersFailure.getCause()).code(), is(Http2ErrorCode.PROTOCOL));
            test.assertConnectionClosed();

            stream.close();
            connection.close();
        }
    }

    @Test
    void pseudoHeaderTrailersWithoutEndStreamCloseConnection() throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            stream.writeHeaders(requestHeaders(), true);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(stream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman));
            assertThat(stream.readHeaders().status(), is(Status.OK_200));

            Http2Headers trailers = encodedTrailers().path("/forbidden");
            test.offerInbound(encodedHeaderFrame(stream.streamId(), trailers, inboundTable, huffman, false));

            test.assertConnectionClosed();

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
    void writeHeadersFailureClosesConnection() throws Exception {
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
            assertTrue(test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));

            test.failWrites();
            assertThrows(UncheckedIOException.class, () -> failingStream.writeHeaders(requestHeaders(), false));
            test.allowWrites();

            test.assertConnectionClosed();
            assertThat(connection.tryStream(STREAM_CONFIG), is(nullValue()));
        }
    }

    @Test
    void retiredConnectionAllowsReservedStreamToComplete() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream reservedStream = connection.createStream(STREAM_CONFIG);

            connection.retire();
            reservedStream.writeHeaders(requestHeaders(), true);

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            test.offerInbound(encodedHeaderFrame(reservedStream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman,
                                                 true));
            assertThat(reservedStream.readHeaders().status(), is(Status.OK_200));
            reservedStream.close();

            test.assertConnectionClosed();
        }
    }

    @Test
    void retiredConnectionDrainsExistingStreamBeforeClosing() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream existingStream = connection.createStream(STREAM_CONFIG);
            existingStream.writeHeaders(requestHeaders(), false);
            assertThat(existingStream.streamId(), is(1));
            verify(test.dataWriter, timeout(TEST_WAIT_TIMEOUT.toMillis()).times(3)).writeNow(any(BufferData.class));
            clearInvocations(test.dataWriter);

            connection.retire();

            assertNull(connection.tryStream(STREAM_CONFIG));
            verify(test.clientConnection, never()).closeResource();
            verify(test.dataWriter, never()).writeNow(any(BufferData.class));

            existingStream.close();

            test.assertConnectionClosed();
            ArgumentCaptor<BufferData> goAwayFrame = ArgumentCaptor.forClass(BufferData.class);
            verify(test.dataWriter, times(1)).writeNow(goAwayFrame.capture());

            BufferData frameData = goAwayFrame.getValue();
            byte[] headerBytes = new byte[Http2FrameHeader.LENGTH];
            frameData.read(headerBytes);
            Http2FrameHeader frameHeader = Http2FrameHeader.create(BufferData.create(headerBytes));
            assertThat(frameHeader.type(), is(Http2FrameType.GO_AWAY));
            assertThat(frameHeader.streamId(), is(0));

            byte[] payloadBytes = new byte[frameHeader.length()];
            frameData.read(payloadBytes);
            Http2GoAway goAway = Http2GoAway.create(BufferData.create(payloadBytes));
            assertThat(goAway.lastStreamId(), is(0));
        }
    }

    @Test
    void retiredConnectionWaitsForBufferedResponseEntityConsumption() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream existingStream = connection.createStream(STREAM_CONFIG);
            existingStream.writeHeaders(requestHeaders(), true);
            verify(test.dataWriter, timeout(TEST_WAIT_TIMEOUT.toMillis()).times(3)).writeNow(any(BufferData.class));
            clearInvocations(test.dataWriter, test.clientConnection);

            connection.retire();

            Http2Headers.DynamicTable inboundTable =
                    Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
            Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
            byte[] expectedEntity = "entity".getBytes(StandardCharsets.UTF_8);
            test.offerInbound(encodedHeaderFrame(existingStream.streamId(),
                                                 encodedResponseHeaders(false),
                                                 inboundTable,
                                                 huffman),
                              dataFrame(existingStream.streamId(), expectedEntity, true));

            assertThat(existingStream.readHeaders().status(), is(Status.OK_200));
            BufferData entity = existingStream.read();
            byte[] actualEntity = new byte[entity.available()];
            entity.read(actualEntity);
            assertThat(actualEntity, is(expectedEntity));

            verify(test.clientConnection, never()).closeResource();

            existingStream.close();

            test.assertConnectionClosed();
        }
    }

    @Test
    void retiredPreUpgradeConnectionClosesWithoutWritingGoAway() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            Http2ClientConnection connection = new Http2ClientConnection(test.client,
                                                                          test.clientConnection,
                                                                          _ -> { });
            clearInvocations(test.dataWriter);

            connection.retire();

            test.assertConnectionClosed();
            verify(test.dataWriter, never()).writeNow(any(BufferData.class));
        }
    }

    @Test
    void retainsResolvedPhysicalTarget() {
        Tls tls = Tls.builder().enabled(false).build();
        ConnectionKey connectionKey = ConnectionKey.create("https",
                                                           "origin.example",
                                                           443,
                                                           tls,
                                                           (_, _) -> InetAddress.getLoopbackAddress(),
                                                           DnsAddressLookup.IPV4,
                                                           Proxy.noProxy());
        ClientConnectionTarget logicalTarget = ClientConnectionTarget.create(connectionKey, "https");
        ResolvedClientTarget resolvedTarget = logicalTarget.resolve("origin.example", 8443, 17);
        TcpClientConnection tcpConnection = mock(TcpClientConnection.class);
        when(tcpConnection.resolvedTarget()).thenReturn(Optional.of(resolvedTarget));

        try (MockedConnectionTestContext test = new MockedConnectionTestContext(tcpConnection)) {
            Http2ClientConnection connection = new Http2ClientConnection(test.client, tcpConnection);

            assertThat(connection.resolvedTarget(), is(Optional.of(resolvedTarget)));
        }
    }

    private static void awaitClientReader(Thread reader) {
        long deadline = System.nanoTime() + TEST_WAIT_TIMEOUT.toNanos();
        while (reader.isAlive()
                && reader.getState() != Thread.State.WAITING
                && reader.getState() != Thread.State.TIMED_WAITING
                && System.nanoTime() < deadline) {
            Thread.yield();
        }
        assertThat("the client reader must be blocked before connection failure",
                   reader.getState(), anyOf(is(Thread.State.WAITING), is(Thread.State.TIMED_WAITING)));
    }

    private static void awaitTerminalConnectionState(Http2ClientConnection connection) throws InterruptedException {
        Http2ClientProtocolConfig noPing = Http2ClientProtocolConfig.builder()
                .ping(false)
                .buildPrototype();
        long deadline = System.nanoTime() + TEST_WAIT_TIMEOUT.toNanos();
        boolean closed;
        do {
            closed = connection.closed(noPing);
            if (!closed) {
                TimeUnit.MILLISECONDS.sleep(1);
            }
        } while (!closed && System.nanoTime() < deadline);
        assertThat(closed, is(true));
    }

    private static void assertFailedTrailers(Http2ClientStream stream, Http2ErrorCode expectedError) {
        ExecutionException failure = assertThrows(ExecutionException.class,
                                                    () -> stream.trailers().get(TEST_WAIT_TIMEOUT.toMillis(),
                                                                               TimeUnit.MILLISECONDS));
        assertThat(failure.getCause(), instanceOf(Http2Exception.class));
        assertThat(((Http2Exception) failure.getCause()).code(), is(expectedError));
    }

    private static void assertErrorGoAwayOrExpiredGrace(MockedConnectionTestContext test,
                                                        long windowUpdateReceivedAt,
                                                        boolean retiring) throws Exception {
        assertThat(test.transportCloseRecorded.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));
        test.connectionExecutor.submit(() -> { }).get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        assertThat(windowUpdateReceivedAt, is(not(0L)));
        assertThat(test.transportClosed.get(), is(true));

        // Capture and close are serialized by the fixture, so every recorded frame was published before closure.
        List<Http2ErrorCode> goAwayCodes = new ArrayList<>();
        for (BufferData written : test.writtenFrames) {
            BufferData data = written.copy();
            Http2FrameHeader header = Http2FrameHeader.create(data);
            if (header.type() == Http2FrameType.GO_AWAY) {
                goAwayCodes.add(Http2GoAway.create(data).errorCode());
            }
        }
        if (goAwayCodes.contains(Http2ErrorCode.FLOW_CONTROL)) {
            assertThat(goAwayCodes, is(retiring
                                              ? List.of(Http2ErrorCode.NO_ERROR, Http2ErrorCode.FLOW_CONTROL)
                                              : List.of(Http2ErrorCode.FLOW_CONTROL)));
        } else {
            assertThat(goAwayCodes,
                       is(retiring && !goAwayCodes.isEmpty() ? List.of(Http2ErrorCode.NO_ERROR) : List.of()));
            // A slow test thread can miss the grace period. Validate the actual close time, not when the test observes it.
            assertThat(test.transportClosedAt.get() - windowUpdateReceivedAt,
                       greaterThanOrEqualTo(ERROR_GO_AWAY_GRACE_PERIOD.toNanos()));
        }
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

    private static Http2FrameData rawHeaderFrame(int streamId, BufferData data, int flags) {
        Http2FrameHeader header = Http2FrameHeader.create(data.available(),
                                                          Http2FrameTypes.HEADERS,
                                                          Http2Flag.HeaderFlags.create(flags),
                                                          streamId);
        return new Http2FrameData(header, data);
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

    @FunctionalInterface
    private interface ConnectionFactory<T extends Http2ClientConnection> {
        T create(Http2ClientImpl client, ClientConnection clientConnection);
    }

    private static final class MockedConnectionTestContext implements AutoCloseable {
        private static final byte[] END_INBOUND = new byte[0];

        private final ExecutorService connectionExecutor = Executors.newSingleThreadExecutor();
        private final ExecutorService writeExecutor = Executors.newVirtualThreadPerTaskExecutor();
        private final Object writeObservationLock = new Object();
        private final CountDownLatch transportCloseRecorded = new CountDownLatch(1);
        private final AtomicLong transportClosedAt = new AtomicLong();
        private final LinkedBlockingQueue<byte[]> inboundFrames = new LinkedBlockingQueue<>();
        private final LinkedBlockingQueue<BufferData> writtenFrames = new LinkedBlockingQueue<>();
        // The client preface is the first writeNow call; the initial SETTINGS ACK is the second.
        private final CountDownLatch initialWriteNowCallsCompleted = new CountDownLatch(2);
        private final AtomicBoolean failWrites = new AtomicBoolean();
        private final AtomicBoolean transportClosed = new AtomicBoolean();
        private final AtomicReference<BlockedWrite> blockedWrite = new AtomicReference<>();
        private final AtomicReference<BlockedWrite> activeBlockedWrite = new AtomicReference<>();
        private final DataWriter dataWriter = mock(DataWriter.class);
        private final DataReader dataReader;
        private final io.helidon.common.socket.HelidonSocket socket = mock(io.helidon.common.socket.HelidonSocket.class);
        private final Http2ClientConfig clientConfig;
        private final Http2ClientImpl client;
        private final ClientConnection clientConnection;

        private MockedConnectionTestContext() {
            this(mock(ClientConnection.class), -1, null, null);
        }

        private MockedConnectionTestContext(ClientConnection clientConnection) {
            this(clientConnection, -1, null, null);
        }

        private MockedConnectionTestContext(int maxHeadersSize) {
            this(mock(ClientConnection.class), -1, maxHeadersSize, null);
        }

        private MockedConnectionTestContext(Size maxBufferedEntitySize) {
            this(mock(ClientConnection.class), -1, null, maxBufferedEntitySize);
        }

        private MockedConnectionTestContext(long maxHeaderListSize, Integer maxHeadersSize) {
            this(mock(ClientConnection.class), maxHeaderListSize, maxHeadersSize, null);
        }

        private MockedConnectionTestContext(ClientConnection clientConnection,
                                            long maxHeaderListSize,
                                            Integer maxHeadersSize,
                                            Size maxBufferedEntitySize) {
            this(clientConnection, maxHeaderListSize, maxHeadersSize, maxBufferedEntitySize, null);
        }

        private MockedConnectionTestContext(long maxHeaderListSize,
                                            Integer maxHeadersSize,
                                            Size maxBufferedEntitySize,
                                            Integer initialWindowSize) {
            this(mock(ClientConnection.class), maxHeaderListSize, maxHeadersSize, maxBufferedEntitySize, initialWindowSize);
        }

        private MockedConnectionTestContext(ClientConnection clientConnection,
                                            long maxHeaderListSize,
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
            this.clientConnection = clientConnection;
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
                synchronized (writeObservationLock) {
                    requireOpenTransport();
                    BufferData frame = invocation.getArgument(0);
                    byte[] bytes = new byte[frame.available()];
                    for (int i = 0; i < bytes.length; i++) {
                        bytes[i] = (byte) frame.get(i);
                    }
                    writtenFrames.add(BufferData.create(bytes));
                    initialWriteNowCallsCompleted.countDown();
                }
                return null;
            }).when(dataWriter).writeNow(any(BufferData.class));
            doAnswer(invocation -> {
                maybeFailWrites();
                maybeBlockWriteNow();
                synchronized (writeObservationLock) {
                    requireOpenTransport();
                    initialWriteNowCallsCompleted.countDown();
                }
                return null;
            }).when(dataWriter).writeNow(any(BufferData[].class));

            when(client.protocolConfig()).thenReturn(protocolConfig);
            when(client.clientConfig()).thenReturn(clientConfig);
            when(client.sendListener()).thenReturn(Http2FrameListener.create(List.of()));
            when(client.recvListener()).thenReturn(Http2FrameListener.create(List.of()));
            when(client.webClient()).thenReturn(webClient);
            when(webClient.executor()).thenReturn(connectionExecutor);
            when(clientConnection.reader()).thenReturn(dataReader);
            when(clientConnection.writer()).thenReturn(dataWriter);
            when(clientConnection.helidonSocket()).thenReturn(socket);
            doAnswer(_ -> {
                synchronized (writeObservationLock) {
                    if (transportClosed.compareAndSet(false, true)) {
                        transportClosedAt.set(System.nanoTime());
                    }
                }
                failBlockedWrite();
                transportCloseRecorded.countDown();
                return null;
            }).when(clientConnection).closeResource();
            when(socket.socketId()).thenReturn("test-socket");
            when(socket.childSocketId()).thenReturn("0");
        }

        @Override
        public void close() {
            failBlockedWrite();
            writeExecutor.shutdownNow();
            connectionExecutor.shutdownNow();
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
            return blockNextWriteNow(false);
        }

        private BlockedWrite blockAndFailNextWriteNow() {
            return blockNextWriteNow(true);
        }

        private BlockedWrite blockNextWriteNow(boolean failAfterRelease) {
            BlockedWrite result = new BlockedWrite(failAfterRelease);
            if (!blockedWrite.compareAndSet(null, result)) {
                throw new IllegalStateException("A write is already blocked");
            }
            return result;
        }

        private void maybeFailWrites() {
            if (failWrites.get() || transportClosed.get()) {
                throw new UncheckedIOException(new IOException("expected test write failure"));
            }
        }

        private void requireOpenTransport() {
            if (transportClosed.get()) {
                throw new UncheckedIOException(new IOException("expected test write failure"));
            }
        }

        private void maybeBlockWriteNow() {
            BlockedWrite block = blockedWrite.getAndSet(null);
            if (block != null) {
                activeBlockedWrite.set(block);
                try {
                    block.block();
                } finally {
                    activeBlockedWrite.compareAndSet(block, null);
                }
            }
        }

        private void failBlockedWrite() {
            BlockedWrite block = blockedWrite.get();
            if (block != null) {
                block.releaseAndFail();
            }
            block = activeBlockedWrite.get();
            if (block != null) {
                block.releaseAndFail();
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

        private static final class BlockedWrite {
            private final CountDownLatch entered = new CountDownLatch(1);
            private final CountDownLatch released = new CountDownLatch(1);
            private final AtomicBoolean timedOut = new AtomicBoolean();
            private final AtomicBoolean failAfterRelease;
            private final UncheckedIOException writeFailure =
                    new UncheckedIOException(new IOException("expected blocked test write failure"));

            private BlockedWrite(boolean failAfterRelease) {
                this.failAfterRelease = new AtomicBoolean(failAfterRelease);
            }

            private boolean awaitEntered() throws InterruptedException {
                return entered.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            }

            private void release() {
                released.countDown();
            }

            private void releaseAndFail() {
                failAfterRelease.set(true);
                release();
            }

            private void block() {
                entered.countDown();
                try {
                    if (!released.await(TEST_BLOCK_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                        timedOut.set(true);
                        throw new IllegalStateException("Timed out waiting for test to release blocked write");
                    }
                    if (failAfterRelease.get()) {
                        throw writeFailure;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while blocking test write", e);
                }
            }
        }
    }

    private static final class RemovalObservingHttp2ClientConnection extends Http2ClientConnection {
        private final AtomicReference<Http2ClientStream> observedStream;
        private final AtomicReference<Thread> removalThread;
        private final CountDownLatch removalObserved;

        private RemovalObservingHttp2ClientConnection(Http2ClientImpl client,
                                                       ClientConnection clientConnection,
                                                       AtomicReference<Http2ClientStream> observedStream,
                                                       AtomicReference<Thread> removalThread,
                                                       CountDownLatch removalObserved) {
            super(client, clientConnection);
            this.observedStream = observedStream;
            this.removalThread = removalThread;
            this.removalObserved = removalObserved;
        }

        @Override
        public void removeStream(int streamId) {
            super.removeStream(streamId);
            Http2ClientStream stream = observedStream.get();
            if (stream != null && stream.streamId() == streamId) {
                removalThread.compareAndSet(null, Thread.currentThread());
                removalObserved.countDown();
            }
        }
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
