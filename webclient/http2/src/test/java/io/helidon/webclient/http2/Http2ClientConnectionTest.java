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

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

import io.helidon.common.Size;
import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.SocketContext;
import io.helidon.common.tls.Tls;
import io.helidon.config.Config;
import io.helidon.http.ClientRequestHeaders;
import io.helidon.http.ClientResponseHeaders;
import io.helidon.http.ClientResponseTrailers;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.Headers;
import io.helidon.http.HttpTransportObserver.ConnectionObservation;
import io.helidon.http.HttpTransportObserver.ConnectionOutcome;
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
import io.helidon.http.media.MediaContext;
import io.helidon.http.media.multipart.MultiPart;
import io.helidon.http.media.multipart.MultiPartSupport;
import io.helidon.webclient.api.ClientConnection;
import io.helidon.webclient.api.ClientConnectionTarget;
import io.helidon.webclient.api.ConnectionKey;
import io.helidon.webclient.api.DnsAddressLookup;
import io.helidon.webclient.api.HttpTransportObserverSupport.ConnectionObservationContext;
import io.helidon.webclient.api.Proxy;
import io.helidon.webclient.api.ResolvedClientTarget;
import io.helidon.webclient.api.TcpClientConnection;
import io.helidon.webclient.api.WebClient;
import io.helidon.webclient.api.WebClientServiceRequest;
import io.helidon.webclient.api.WebClientServiceResponse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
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
import static org.mockito.Mockito.withSettings;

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
    void interruptedDataConsumerPreservesClaimedConnectionCreditAndSiblingProgress() throws Exception {
        int frameSize = 16 * 1024;
        int connectionWindow = 4 * frameSize;
        byte[] payload = new byte[frameSize];
        Arrays.fill(payload, (byte) 0x5a);
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            Http2ClientProtocolConfig protocolConfig = Http2ClientProtocolConfig.builder()
                    .from(test.client.protocolConfig())
                    .initialWindowSize(connectionWindow)
                    .build();
            Http2ClientConfig clientConfig = Http2ClientConfig.builder().protocolConfig(protocolConfig).buildPrototype();
            when(test.client.protocolConfig()).thenReturn(protocolConfig);
            when(test.client.clientConfig()).thenReturn(clientConfig);
            AtomicInteger interruptStream = new AtomicInteger(-1);
            Thread consumer = Thread.currentThread();
            when(test.client.recvListener()).thenReturn(new Http2FrameListener() {
                @Override
                public void frame(SocketContext ctx, int streamId, BufferData data) {
                    if (Thread.currentThread() == consumer && streamId == interruptStream.get()
                            && data.available() == frameSize) {
                        // The native read has dequeued DATA but has not yet returned its receive credit.
                        consumer.interrupt();
                    }
                }
            });
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            try {
                assertThat(connection.flowControl().incrementInboundConnectionWindowSize(0), is((long) connectionWindow));
                List<Http2ClientStream> streams = new ArrayList<>();
                Http2Headers.DynamicTable inboundTable =
                        Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
                Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
                for (int i = 0; i < 4; i++) {
                    Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
                    streams.add(stream);
                    stream.writeHeaders(requestHeaders(), true);
                    test.offerInbound(encodedHeaderFrame(stream.streamId(), encodedResponseHeaders(false), inboundTable, huffman));
                    assertThat(stream.readHeaders(TEST_WAIT_TIMEOUT).status(), is(Status.OK_200));
                    Http2FrameData data = dataFrame(stream.streamId(), payload, false);
                    connection.handle(data.header(), data.data());
                }
                assertThat(connection.flowControl().incrementInboundConnectionWindowSize(0), is(0L));
                test.writtenFrames.clear();
                test.trackConnectionCredit = true;
                assertThat(streams.get(0).read().readBytes(), is(payload));
                assertThat(streams.get(1).read().readBytes(), is(payload));
                Http2ClientStream interruptedStream = streams.get(2);
                interruptStream.set(interruptedStream.streamId());
                try {
                    assertThat(interruptedStream.read().readBytes(), is(payload));
                    assertThat("receive-credit publication must preserve the caller's interrupt", consumer.isInterrupted(), is(true));
                } finally {
                    Thread.interrupted();
                    interruptStream.set(-1);
                }
                assertThat(streams.get(3).read().readBytes(), is(payload));
                // The first 48 KiB batch is claimed on the third read; the fourth 16 KiB remains pending.
                awaitConnectionWindowUpdateCredit(test, 3L * frameSize);
                assertThat(connection.flowControl().incrementInboundConnectionWindowSize(0), is((long) connectionWindow));
                interruptedStream.close();
                assertThat(connection.stream(interruptedStream.streamId()), nullValue());
                assertThat(test.transportClosed.get(), is(false));

                Http2ClientStream sibling = connection.createStream(STREAM_CONFIG);
                sibling.writeHeaders(requestHeaders(), true);
                assertThat(test.awaitWrittenFrame(Http2FrameType.HEADERS).header().streamId(), is(sibling.streamId()));
                assertThat("draining unrelated frames must not hide duplicated connection credit",
                           test.connectionWindowUpdateCredit.get(), is(3L * frameSize));
                test.offerInbound(encodedHeaderFrame(sibling.streamId(), encodedResponseHeaders(false), inboundTable, huffman));
                assertThat(sibling.readHeaders(TEST_WAIT_TIMEOUT).status(), is(Status.OK_200));
                for (int i = 0; i < 2; i++) {
                    Http2FrameData data = dataFrame(sibling.streamId(), payload, i == 1);
                    connection.handle(data.header(), data.data());
                    assertThat(sibling.read().readBytes(), is(payload));
                }
                awaitConnectionWindowUpdateCredit(test, 6L * frameSize);
                // Synthetic stream credit is a mock-transport barrier after all real credit producers have returned.
                // It follows queued connection updates without changing their cumulative total.
                connection.writer().write(new Http2WindowUpdate(1).toFrameData(Http2Settings.create(),
                        streams.getFirst().streamId(), Http2Flag.NoFlags.create()));
                assertThat("the writer must publish the final observation barrier",
                           test.connectionCreditBarrierPublished.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                           is(true));
                assertThat("six consumed frames return exactly six frames of connection credit",
                           test.connectionWindowUpdateCredit.get(), is(6L * frameSize));
                assertThat(connection.flowControl().incrementInboundConnectionWindowSize(0), is((long) connectionWindow));
                assertThat(test.transportClosed.get(), is(false));
                sibling.close();
                streams.forEach(Http2ClientStream::close);
            } finally {
                Thread.interrupted();
                interruptStream.set(-1);
                connection.closeNow();
            }
        }
    }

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

    @ParameterizedTest(name = "retire={0}, peerGoAway={1}")
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void localCloseRecordsOutcomeBeforePeerCloseDuringGoAwayWrite(boolean retire, boolean peerGoAway) throws Exception {
        var physical = mock(ClientConnection.class, withSettings().extraInterfaces(ConnectionObservationContext.class));
        var observationContext = (ConnectionObservationContext) physical;
        when(observationContext.httpTransportObservation()).thenReturn(mock(ConnectionObservation.class));

        try (MockedConnectionTestContext test = new MockedConnectionTestContext(physical);
             ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            assertThat("Initial SETTINGS ACK must complete before blocking GOAWAY",
                       test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                       is(true));
            clearInvocations(test.dataWriter, physical);

            MockedConnectionTestContext.BlockedWrite blockedGoAway = test.blockNextWriteNow();
            var closing = executor.submit(retire ? connection::retire : connection::close);
            try {
                assertThat("Local GOAWAY write must be in progress before the peer closes",
                           blockedGoAway.awaitEntered(), is(true));
                if (peerGoAway) {
                    test.offerInbound(new Http2GoAway(0, Http2ErrorCode.NO_ERROR, "peer acknowledged close")
                                              .toFrameData(Http2Settings.create(), 0, Http2Flag.NoFlags.create()));
                } else {
                    test.closeInbound();
                }
                verify(observationContext, timeout(TEST_WAIT_TIMEOUT.toMillis()))
                        .httpTransportOutcome(ConnectionOutcome.REMOTE_CLOSE);
                test.assertConnectionClosed();
            } finally {
                blockedGoAway.release();
            }
            closing.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);

            ArgumentCaptor<BufferData> goAway = ArgumentCaptor.forClass(BufferData.class);
            InOrder closeOrder = inOrder(physical, test.dataWriter);
            closeOrder.verify(observationContext).httpTransportOutcome(ConnectionOutcome.LOCAL_CLOSE);
            closeOrder.verify(test.dataWriter).writeNow(goAway.capture());
            closeOrder.verify(observationContext).httpTransportOutcome(ConnectionOutcome.REMOTE_CLOSE);
            closeOrder.verify(physical).closeResource();
            assertThat("The blocked outbound frame must be GOAWAY",
                       Http2FrameHeader.create(goAway.getValue()).type(), is(Http2FrameType.GO_AWAY));
        }
    }

    @ParameterizedTest(name = "peerGoAway={0}")
    @CsvSource({"false", "true"})
    void peerCloseRecordsRemoteOutcomeBeforePhysicalClose(boolean peerGoAway) throws Exception {
        var physical = mock(ClientConnection.class, withSettings().extraInterfaces(ConnectionObservationContext.class));
        var observationContext = (ConnectionObservationContext) physical;
        when(observationContext.httpTransportObservation()).thenReturn(mock(ConnectionObservation.class));

        try (MockedConnectionTestContext test = new MockedConnectionTestContext(physical)) {
            test.offerInbound(settingsFrame(10));
            Http2ClientConnection connection = test.createConnection(false);
            assertThat(test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                       is(true));
            clearInvocations(physical);

            if (peerGoAway) {
                test.offerInbound(new Http2GoAway(0, Http2ErrorCode.NO_ERROR, "peer initiated close")
                                          .toFrameData(Http2Settings.create(), 0, Http2Flag.NoFlags.create()));
            } else {
                test.closeInbound();
            }
            test.assertConnectionClosed();
            connection.close();

            InOrder closeOrder = inOrder(physical);
            closeOrder.verify(observationContext).httpTransportOutcome(ConnectionOutcome.REMOTE_CLOSE);
            closeOrder.verify(physical).closeResource();
            verify(observationContext, never()).httpTransportOutcome(ConnectionOutcome.LOCAL_CLOSE);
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
                                                                                     ignored -> { });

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

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void fragmentedTerminalHeadersCompleteAndReleaseStream(boolean trailers) throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            try {
                stream.writeHeaders(requestHeaders(), true);
                Http2Headers.DynamicTable table =
                        Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
                Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
                if (trailers) {
                    test.offerInbound(encodedHeaderFrame(stream.streamId(), encodedResponseHeaders(false), table, huffman));
                    assertThat(stream.readHeaders().status(), is(Status.OK_200));
                }
                Http2FrameData[] fragments = encodedSplitHeaderFrames(stream.streamId(),
                        trailers ? encodedTrailers() : encodedResponseHeaders(false), table, huffman);
                Http2FrameData first = fragments[0];
                fragments[0] = new Http2FrameData(Http2FrameHeader.create(first.header().length(), Http2FrameTypes.HEADERS,
                        Http2Flag.HeaderFlags.create(Http2Flag.END_OF_STREAM), stream.streamId()), first.data());
                test.offerInbound(fragments);

                if (trailers) {
                    assertThat(stream.read().available(), is(0));
                    assertThat(stream.trailers().get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                                       .value(GRPC_STATUS_HEADER).orElseThrow(), is("0"));
                } else {
                    assertThat(stream.readHeaders().status(), is(Status.OK_200));
                }
                assertThat(stream.streamState(), is(Http2StreamState.CLOSED));
                assertThat(test.transportClosed.get(), is(false));
                Http2ClientStream sibling = connection.tryStream(STREAM_CONFIG);
                assertThat("completed header block releases the stream reservation", sibling, notNullValue());
                sibling.close();
            } finally {
                stream.close();
                connection.close();
            }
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
                                                             ClientResponseHeaders.create(headers.httpHeaders()),
                                                             true);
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

    @ParameterizedTest
    @EnumSource(value = Http2ErrorCode.class, names = {"INTERNAL", "NO_ERROR"})
    void peerResetRefundDoesNotBlockSiblingHeaders(Http2ErrorCode errorCode) throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(2));
            Http2ClientConnection connection = test.createConnection(false);
            assertThat(test.initialWriteNowCallsCompleted.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                       is(true));
            Http2ClientStream target = connection.createStream(STREAM_CONFIG);
            Http2ClientStream sibling = connection.createStream(STREAM_CONFIG);
            try {
                target.writeHeaders(requestHeaders(), true);
                sibling.writeHeaders(requestHeaders(), true);
                var table = Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
                var huffman = Http2HuffmanEncoder.create();
                Http2Headers headers = Http2Headers.create(WritableHeaders.create()
                        .set(HeaderNames.CONTENT_TYPE, "multipart/form-data; boundary=boundary")
                        .set(HeaderNames.TRAILER, "x-result"))
                        .status(Status.OK_200);
                test.offerInbound(encodedHeaderFrame(target.streamId(), headers, table, huffman));
                assertThat(target.readHeaders().status(), is(Status.OK_200));
                long initialWindow = connection.flowControl().incrementInboundConnectionWindowSize(0);
                byte[] mime = ("--boundary\r\nContent-Disposition: form-data; name=part\r\n\r\n"
                        + "body\r\n--boundary--\r\n").getBytes(StandardCharsets.US_ASCII);
                test.offerInbound(dataFrame(target.streamId(), mime, false));
                assertThat(target.read().available(), is(mime.length));
                assertThat(connection.flowControl().incrementInboundConnectionWindowSize(0), is(initialWindow));
                test.writtenFrames.clear();

                var serviceComplete = new CompletableFuture<WebClientServiceResponse>();
                var response = publicResponse(test, target, headers, serviceComplete, (input, _) -> input);
                byte[] epilogue = new byte[8192];
                var blockedRefund = test.blockNextWriteNow();
                try {
                    test.offerInbound(dataFrame(target.streamId(), epilogue, false),
                                      new Http2RstStream(errorCode)
                                              .toFrameData(null, target.streamId(), Http2Flag.NoFlags.create()));
                    assertThat("The reset started returning discarded DATA credit", blockedRefund.awaitEntered(), is(true));
                    test.offerInbound(encodedHeaderFrame(sibling.streamId(), encodedResponseHeaders(false), table, huffman));
                    assertThat("The reader delivers sibling HEADERS while the refund is blocked",
                               sibling.readHeaders(TEST_WAIT_TIMEOUT).status(), is(Status.OK_200));
                    assertThat("Trailer callbacks wait for the refund", target.trailers().isDone(), is(false));
                    response.close();
                    assertThat("Response close leaves trailers pending during the refund", target.trailers().isDone(), is(false));
                    assertThat("Service completion waits for the refund", serviceComplete.isDone(), is(false));
                } finally {
                    blockedRefund.release();
                }

                awaitPeerResetRefund(target, errorCode);
                var completed = serviceComplete.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat("Services observe the failed trailers", completed.trailers().isCompletedExceptionally(), is(true));
                var update = test.awaitWrittenFrame(Http2FrameType.WINDOW_UPDATE);
                assertThat(update.header().streamId(), is(0));
                assertThat(Http2WindowUpdate.create(update.data()).windowSizeIncrement(), is(epilogue.length));
                target.close();
                assertThat("Only the unread epilogue is refunded",
                           connection.flowControl().incrementInboundConnectionWindowSize(0), is(initialWindow));
                assertThat(test.writtenFrames.isEmpty(), is(true));
            } finally {
                target.close();
                sibling.close();
                connection.close();
            }
        }
    }

    @Test
    void abandoningStreamingResponseRefundsQueuedDataWithoutDrainingIt() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            try {
                stream.writeHeaders(requestHeaders(), true);
                var headers = encodedResponseHeaders(false);
                var table = Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
                test.offerInbound(encodedHeaderFrame(stream.streamId(), headers, table, Http2HuffmanEncoder.create()));
                assertThat(stream.readHeaders().status(), is(Status.OK_200));

                var flowControl = connection.flowControl();
                long initialWindow = flowControl.incrementInboundConnectionWindowSize(0);
                var queued = paddedDataFrame(stream.streamId(), new byte[] {'x'}, false, 7);
                assertThat(connection.handle(queued.header(), queued.data()), is(true));
                assertThat(flowControl.incrementInboundConnectionWindowSize(0), is(initialWindow - queued.header().length()));

                var completed = new CompletableFuture<WebClientServiceResponse>();
                var response = publicResponse(test, stream, headers, completed, (input, _) -> new FilterInputStream(input) {
                    @Override
                    public void close() throws IOException {
                        assertThat("Decorator cannot consume queued DATA", in.read(), is(-1));
                        super.close();
                    }
                });
                response.abandonStreaming();
                assertThat(completed.isDone(), is(true));
                assertThat("Cancellation refunds payload and padding",
                           flowControl.incrementInboundConnectionWindowSize(0), is(initialWindow));
                response.close();
                assertThat("Repeated close preserves the window",
                           flowControl.incrementInboundConnectionWindowSize(0), is(initialWindow));
            } finally {
                stream.close();
                connection.close();
            }
        }
    }

    @ParameterizedTest(name = "termination: {0}, queued end: {1}")
    @CsvSource({"peer reset, none", "peer reset, DATA", "peer reset, HEADERS", "stream.cancel, none", "response.close, none"})
    void multipartTrailerCancellationRestoresQueuedConnectionCreditExactlyOnce(String termination, String queuedEnd)
            throws Exception {
        boolean peerReset = termination.equals("peer reset");
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(2));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream multipartStream = connection.createStream(STREAM_CONFIG);
            Http2ClientStream siblingStream = connection.createStream(STREAM_CONFIG);
            try {
                multipartStream.writeHeaders(requestHeaders(), true);
                siblingStream.writeHeaders(requestHeaders(), true);
                Http2Headers.DynamicTable inboundTable =
                        Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
                Http2HuffmanEncoder huffman = Http2HuffmanEncoder.create();
                Http2Headers headers = Http2Headers.create(WritableHeaders.create()
                        .set(HeaderNames.CONTENT_TYPE, "multipart/form-data; boundary=boundary")
                        .set(HeaderNames.TRAILER, "x-result"))
                        .status(Status.OK_200);
                test.offerInbound(encodedHeaderFrame(multipartStream.streamId(), headers, inboundTable, huffman));
                assertThat(multipartStream.readHeaders().status(), is(Status.OK_200));

                long initialWindow = connection.flowControl().incrementInboundConnectionWindowSize(0);
                String mime = "--boundary\r\n"
                        + "Content-Disposition: form-data; name=part\r\n\r\n"
                        + "body\r\n--boundary--\r\n";
                byte[] mimeBytes = mime.getBytes(StandardCharsets.US_ASCII);
                Http2FrameData mimeData = dataFrame(multipartStream.streamId(), mimeBytes, false);
                assertThat(connection.handle(mimeData.header(), mimeData.data()), is(true));
                assertThat(multipartStream.read().readString(mimeBytes.length, StandardCharsets.US_ASCII), is(mime));
                assertThat("Consumed MIME DATA returns its own credit",
                           connection.flowControl().incrementInboundConnectionWindowSize(0), is(initialWindow));
                test.writtenFrames.clear();

                Http2FrameData epilogue = paddedDataFrame(multipartStream.streamId(),
                                                         "epilogue".getBytes(StandardCharsets.US_ASCII),
                                                         false,
                                                         7);
                Http2FrameData queuedPadding = paddedDataFrame(multipartStream.streamId(), BufferData.EMPTY_BYTES,
                                                               queuedEnd.equals("DATA"), 11);
                assertThat(connection.handle(epilogue.header(), epilogue.data()), is(true));
                assertThat(connection.handle(queuedPadding.header(), queuedPadding.data()), is(true));
                if (queuedEnd.equals("HEADERS")) {
                    Http2FrameData trailingHeaders = encodedHeaderFrame(multipartStream.streamId(), encodedTrailers(),
                                                                       inboundTable, huffman, true);
                    assertThat(connection.handle(trailingHeaders.header(), trailingHeaders.data()), is(true));
                }
                int discardedBytes = epilogue.header().length() + queuedPadding.header().length();

                assertThat("Payload after MIME completion stops the trailer wait",
                           multipartStream.readPendingTrailers(true), is(false));
                assertThat("Framing inspection leaves the epilogue and padding queued",
                           connection.flowControl().incrementInboundConnectionWindowSize(0), is(initialWindow - discardedBytes));
                assertThat("The advertised trailer future is still pending", multipartStream.trailers().isDone(), is(false));
                byte[] siblingEntity = "sibling".getBytes(StandardCharsets.US_ASCII);
                if (peerReset) {
                    Http2FrameData reset = new Http2RstStream(Http2ErrorCode.INTERNAL)
                            .toFrameData(null, multipartStream.streamId(), Http2Flag.NoFlags.create());
                    assertThat(connection.handle(reset.header(), reset.data()), is(true));
                    awaitPeerResetRefund(multipartStream, Http2ErrorCode.INTERNAL);
                    assertThat("The peer reset refunds all queued DATA before notifying trailer callbacks",
                               connection.flowControl().incrementInboundConnectionWindowSize(0), is(initialWindow));
                    Http2Exception failure = assertThrows(Http2Exception.class, multipartStream::read);
                    assertThat(failure.code(), is(Http2ErrorCode.INTERNAL));
                } else {
                    var trailers = multipartStream.trailers();
                    var callback = trailers.handle((ignored, failure) -> {
                        assertThat(failure, instanceOf(Http2Exception.class));
                        assertThat(((Http2Exception) failure).code(), is(Http2ErrorCode.CANCEL));
                        long resetsSent = test.writtenFrames.stream()
                                .map(frame -> {
                                    byte[] header = new byte[Http2FrameHeader.LENGTH];
                                    for (int i = 0; i < header.length; i++) {
                                        header[i] = (byte) frame.get(i);
                                    }
                                    return Http2FrameHeader.create(BufferData.create(header));
                                })
                                .filter(it -> it.type() == Http2FrameType.RST_STREAM && it.streamId() == multipartStream.streamId())
                                .count();
                        assertThat("The cancellation reset is written before the trailer callback", resetsSent, is(1L));
                        assertThat("Connection credit is restored before the trailer callback",
                                   connection.flowControl().incrementInboundConnectionWindowSize(0), is(initialWindow));
                        test.offerInbound(encodedHeaderFrame(siblingStream.streamId(),
                                                             encodedResponseHeaders(false), inboundTable, huffman));
                        return siblingStream.readHeaders().status();
                    });
                    if (termination.equals("response.close")) {
                        publicResponse(test, multipartStream, headers, new CompletableFuture<>(), (input, _) -> input).close();
                    } else {
                        multipartStream.cancel();
                    }
                    assertThat("Direct cancellation settles the advertised trailer future", trailers.isCompletedExceptionally(),
                               is(true));
                    var failure = assertThrows(CompletionException.class, trailers::join);
                    assertThat(failure.getCause(), instanceOf(Http2Exception.class));
                    assertThat(((Http2Exception) failure.getCause()).code(), is(Http2ErrorCode.CANCEL));
                    assertThat("Sibling HEADERS are readable in the trailer callback", callback.join(), is(Status.OK_200));
                    multipartStream.close();
                }
                assertThat("The stream reset restores the full discarded connection credit",
                           connection.flowControl().incrementInboundConnectionWindowSize(0), is(initialWindow));
                multipartStream.close();
                assertThat("Repeated close must not return credit again",
                           connection.flowControl().incrementInboundConnectionWindowSize(0), is(initialWindow));

                int resets = 0;
                int updates = 0;
                int returnedCredit = 0;
                for (BufferData written : test.writtenFrames) {
                    Http2FrameHeader header = Http2FrameHeader.create(written);
                    if (header.type() == Http2FrameType.RST_STREAM) {
                        assertThat(header.streamId(), is(multipartStream.streamId()));
                        assertThat(Http2RstStream.create(written).errorCode(), is(Http2ErrorCode.CANCEL));
                        resets++;
                    } else {
                        assertThat(header.type(), is(Http2FrameType.WINDOW_UPDATE));
                        assertThat("A reset stream restores connection credit only", header.streamId(), is(0));
                        returnedCredit += Http2WindowUpdate.create(written).windowSizeIncrement();
                        updates++;
                    }
                }
                assertThat("Only local cancellation writes a stream reset", resets, is(peerReset ? 0 : 1));
                assertThat("The discarded DATA is refunded in one update", updates, is(1));
                assertThat("Exactly the discarded DATA frame bytes are returned on the wire",
                           returnedCredit, is(discardedBytes));

                if (peerReset) {
                    test.offerInbound(encodedHeaderFrame(siblingStream.streamId(),
                                                         encodedResponseHeaders(false), inboundTable, huffman));
                    assertThat(siblingStream.readHeaders().status(), is(Status.OK_200));
                }
                test.offerInbound(dataFrame(siblingStream.streamId(), siblingEntity, true));
                assertThat(siblingStream.read().readString(siblingEntity.length, StandardCharsets.US_ASCII), is("sibling"));
                assertThat(siblingStream.read().available(), is(0));
                assertThat(connection.flowControl().incrementInboundConnectionWindowSize(0), is(initialWindow));
            } finally {
                multipartStream.close();
                siblingStream.close();
                connection.close();
            }
        }
    }

    private static Http2ClientResponseImpl publicResponse(MockedConnectionTestContext test,
                                                          Http2ClientStream stream,
                                                          Http2Headers headers,
                                                          CompletableFuture<WebClientServiceResponse> serviceComplete,
                                                          BiFunction<InputStream, WebClientServiceResponse, InputStream> decorate) {
        var responseComplete = new CompletableFuture<Void>();
        var chain = new Http2CallEntityChain(test.client, mock(Http2ClientRequestImpl.class), new CompletableFuture<>(),
                                             serviceComplete, BufferData.EMPTY_BYTES);
        chain.stream(stream);
        var serviceResponse = Http2CallChainBase.createServiceResponse(mock(WebClientServiceRequest.class),
                                                                      test.clientConfig,
                                                                      stream,
                                                                      serviceComplete,
                                                                      Status.OK_200,
                                                                      ClientResponseHeaders.create(headers.httpHeaders()),
                                                                      false);
        responseComplete.thenRun(() -> serviceComplete.complete(serviceResponse));
        var mediaContext = MediaContext.builder()
                .mediaSupportsDiscoverServices(false)
                .addMediaSupport(MultiPartSupport.create(Config.empty()))
                .build();
        return new Http2ClientResponseImpl(test.clientConfig, "h2", serviceResponse.status(),
                                           ClientRequestHeaders.create(WritableHeaders.create()),
                                           serviceResponse.headers(), serviceResponse.trailers(),
                                           decorate.apply(serviceResponse.inputStream().orElseThrow(), serviceResponse),
                                           mediaContext, null, stream,
                                           responseComplete, chain::closeResponse, Long.MAX_VALUE, false, null);
    }

    @ParameterizedTest(name = "reentrant response close: {0}, concurrent peer reset: {1}")
    @CsvSource({"false, false", "true, false", "false, true"})
    void overlappingResponseCloseWaitsForCancellationCleanup(boolean reentrant, boolean peerReset) throws Exception {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            var responseRef = new AtomicReference<Http2ClientResponseImpl>();
            var closeDuringReset = new AtomicBoolean();
            var cleanupDuringReset = new AtomicBoolean();
            var serviceComplete = new CompletableFuture<WebClientServiceResponse>();
            var decoratorCloses = new AtomicInteger();
            if (reentrant) {
                when(test.client.sendListener()).thenReturn(new Http2FrameListener() {
                    @Override
                    public void frame(SocketContext ctx, int streamId, Http2RstStream reset) {
                        responseRef.get().close();
                        cleanupDuringReset.set(decoratorCloses.get() != 0 || serviceComplete.isDone());
                        closeDuringReset.set(true);
                    }
                });
            }

            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            try {
                stream.writeHeaders(requestHeaders(), true);
                var headers = Http2Headers.create(WritableHeaders.create().set(HeaderNames.TRAILER, "x-result")).status(Status.OK_200);
                var inboundTable = Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
                test.offerInbound(encodedHeaderFrame(stream.streamId(), headers, inboundTable, Http2HuffmanEncoder.create()));
                assertThat(stream.readHeaders().status(), is(Status.OK_200));

                long initialWindow = connection.flowControl().incrementInboundConnectionWindowSize(0);
                Http2FrameData queued = dataFrame(stream.streamId(), new byte[] {'x'}, false);
                assertThat(connection.handle(queued.header(), queued.data()), is(true));
                assertThat(connection.flowControl().incrementInboundConnectionWindowSize(0), is(initialWindow - 1));

                var decoratorWindow = new AtomicReference<Long>();
                var decoratorTrailersSettled = new AtomicBoolean();
                Http2ClientResponseImpl response = publicResponse(test, stream, headers, serviceComplete, (input, service) ->
                        new FilterInputStream(input) {
                            @Override
                            public void close() throws IOException {
                                decoratorCloses.incrementAndGet();
                                decoratorWindow.set(connection.flowControl().incrementInboundConnectionWindowSize(0));
                                decoratorTrailersSettled.set(service.trailers().isCompletedExceptionally());
                                super.close();
                            }
                        });
                responseRef.set(response);
                var serviceCalls = new AtomicInteger();
                var serviceChecked = serviceComplete.thenAccept(service -> {
                    serviceCalls.incrementAndGet();
                    assertThat("Service completion sees refunded connection credit",
                               connection.flowControl().incrementInboundConnectionWindowSize(0), is(initialWindow));
                    assertThat("Service completion sees settled mapped trailers", service.trailers().isCompletedExceptionally(),
                               is(true));
                    var failure = assertThrows(CompletionException.class, service.trailers()::join);
                    assertThat(failure.getCause(), instanceOf(Http2Exception.class));
                    assertThat(((Http2Exception) failure.getCause()).code(), is(Http2ErrorCode.CANCEL));
                });

                if (reentrant) {
                    CompletableFuture.runAsync(stream::cancel).get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                    assertThat("The reset listener called response.close()", closeDuringReset.get(), is(true));
                    assertThat("Reentrant close leaves callbacks pending inside the reset listener", cleanupDuringReset.get(), is(false));
                } else {
                    var blockedReset = test.blockNextWriteNow();
                    var cancel = CompletableFuture.runAsync(stream::cancel);
                    try {
                        assertThat(blockedReset.awaitEntered(), is(true));
                        if (peerReset) {
                            var reset = new Http2RstStream(Http2ErrorCode.INTERNAL)
                                    .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create());
                            assertThat(connection.handle(reset.header(), reset.data()), is(true));
                            assertThat("Local cancellation retains ownership of trailer failure",
                                       stream.trailers().isDone(), is(false));
                        }
                        CompletableFuture.runAsync(response::close).get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                        assertThat("Concurrent close leaves the decorator open while reset is blocked", decoratorCloses.get(), is(0));
                        assertThat("Concurrent close leaves the service pending while reset is blocked", serviceComplete.isDone(),
                                   is(false));
                    } finally {
                        blockedReset.release();
                        cancel.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                    }
                }

                serviceChecked.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                long deadline = System.nanoTime() + TEST_WAIT_TIMEOUT.toNanos();
                while (connection.stream(stream.streamId()) != null && System.nanoTime() < deadline) {
                    Thread.sleep(1);
                }
                assertThat("Deferred response close removes the stream from the connection",
                           connection.stream(stream.streamId()), nullValue());
                assertThat("Decorator cleanup sees refunded connection credit", decoratorWindow.get(), is(initialWindow));
                assertThat("Decorator cleanup sees settled mapped trailers", decoratorTrailersSettled.get(), is(true));
                response.close();
                assertThat(decoratorCloses.get(), is(1));
                assertThat(serviceCalls.get(), is(1));
            } finally {
                stream.close();
                connection.close();
            }
        }
    }

    @ParameterizedTest(name = "known content length: {0}")
    @ValueSource(booleans = {false, true})
    void multipartTrailerProbeDoesNotCountPaddingAsKnownBodyBytes(boolean knownContentLength) {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            try {
                stream.writeHeaders(requestHeaders(), true);
                String multipart = "--boundary\r\n"
                        + "Content-Disposition: form-data; name=part\r\n\r\n"
                        + "body\r\n--boundary--\r\n";
                byte[] multipartBytes = multipart.getBytes(StandardCharsets.US_ASCII);
                var headers = WritableHeaders.create()
                        .set(HeaderNames.CONTENT_TYPE, "multipart/form-data; boundary=boundary")
                        .set(HeaderNames.TRAILER, "x-result");
                if (knownContentLength) {
                    headers.set(HeaderNames.CONTENT_LENGTH, Integer.toString(multipartBytes.length + 1));
                }
                Http2Headers.DynamicTable inboundTable =
                        Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
                test.offerInbound(encodedHeaderFrame(stream.streamId(),
                                                     Http2Headers.create(headers).status(Status.OK_200),
                                                     inboundTable,
                                                     Http2HuffmanEncoder.create()));
                assertThat(stream.readHeaders().status(), is(Status.OK_200));

                long initialWindow = connection.flowControl().incrementInboundConnectionWindowSize(0);
                Http2FrameData mimeData = paddedDataFrame(stream.streamId(), multipartBytes, false, 7);
                assertThat(connection.handle(mimeData.header(), mimeData.data()), is(true));
                BufferData received = stream.readOne(TEST_WAIT_TIMEOUT).data();
                received.skip(1); // DATA pad length field
                assertThat(received.readString(multipartBytes.length, StandardCharsets.US_ASCII), is(multipart));
                assertThat(connection.flowControl().incrementInboundConnectionWindowSize(0), is(initialWindow));

                Http2FrameData padding = paddedDataFrame(stream.streamId(), BufferData.EMPTY_BYTES, false, 5);
                Http2FrameData epilogue = dataFrame(stream.streamId(), new byte[] {'E'}, false);
                assertThat(connection.handle(padding.header(), padding.data()), is(true));
                assertThat(connection.handle(epilogue.header(), epilogue.data()), is(true));

                assertThat("An epilogue prevents trailer completion", stream.readPendingTrailers(true), is(false));
                int expectedQueuedBytes = epilogue.header().length() + (knownContentLength ? padding.header().length() : 0);
                assertThat("A known remaining body byte must prevent the probe from reading the padding-only frame",
                           connection.flowControl().incrementInboundConnectionWindowSize(0),
                           is(initialWindow - expectedQueuedBytes));
            } finally {
                stream.cancel();
                stream.close();
                connection.close();
            }
        }
    }

    @ParameterizedTest(name = "queued padding={0}, unread payload={1}, END_STREAM={2}, declared length={3}")
    @CsvSource({"0, false, true, ABSENT", "7, false, true, ABSENT", "7, true, true, ABSENT", "7, false, false, ABSENT",
                "0, false, true, EXACT", "7, false, true, EXACT",
                "0, false, true, ONE_MORE", "7, false, true, ONE_MORE",
                "0, false, true, ONE_LESS", "7, false, true, ONE_LESS",
                "0, false, true, ZERO", "7, false, true, ZERO"})
    void multipartCompletionChecksQueuedDataWithoutAdvertisedTrailers(int padding,
                                                                      boolean unreadPayload,
                                                                      boolean endStream,
                                                                      DeclaredLength length) {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            try {
                stream.writeHeaders(requestHeaders(), true);
                String mime = "--boundary\r\nContent-Disposition: form-data; name=part\r\n\r\nbody\r\n--boundary--\r\n";
                byte[] multipart = mime.getBytes(StandardCharsets.US_ASCII);
                var fields = WritableHeaders.create().set(HeaderNames.CONTENT_TYPE, "multipart/form-data; boundary=boundary");
                int declaredLength = switch (length) {
                case ABSENT -> -1;
                case EXACT -> multipart.length;
                case ONE_MORE -> multipart.length + 1;
                case ONE_LESS -> multipart.length - 1;
                case ZERO -> 0;
                };
                if (declaredLength >= 0) {
                    fields.set(HeaderNames.CONTENT_LENGTH, Integer.toString(declaredLength));
                }
                var headers = Http2Headers.create(fields).status(Status.OK_200);
                var table = Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
                test.offerInbound(encodedHeaderFrame(stream.streamId(), headers, table, Http2HuffmanEncoder.create()));
                assertThat(stream.readHeaders().status(), is(Status.OK_200));

                var flowControl = connection.flowControl();
                long initialWindow = flowControl.incrementInboundConnectionWindowSize(0);
                var body = dataFrame(stream.streamId(), multipart, false);
                assertThat(connection.handle(body.header(), body.data()), is(true));
                var completed = new CompletableFuture<WebClientServiceResponse>();
                var callbacks = new AtomicInteger();
                boolean expectCompletion = endStream && !unreadPayload
                        && (length == DeclaredLength.ABSENT || length == DeclaredLength.EXACT);
                try (var response = publicResponse(test, stream, headers, completed, (input, _) -> input)) {
                    var copy = response.entity().copy(callbacks::incrementAndGet);
                    try (MultiPart parts = copy.as(MultiPart.class)) {
                        assertThat(parts.next().as(String.class), is("body"));
                        assertThat(callbacks.get(), is(0));
                        test.writtenFrames.clear();
                        byte[] payload = unreadPayload ? new byte[] {'x'} : BufferData.EMPTY_BYTES;
                        var queued = padding == 0
                                ? dataFrame(stream.streamId(), payload, endStream)
                                : paddedDataFrame(stream.streamId(), payload, endStream, padding);
                        assertThat(connection.handle(queued.header(), queued.data()), is(true));
                        long remainingWindow = initialWindow - queued.header().length();
                        assertThat("DATA is queued before final iteration",
                                   flowControl.incrementInboundConnectionWindowSize(0), is(remainingWindow));

                        assertThat(parts.hasNext(), is(false));
                        assertThat(completed.isDone(), is(true));
                        assertThat(copy.consumed(), is(expectCompletion));
                        assertThat(callbacks.get(), is(expectCompletion ? 1 : 0));
                    }
                }
                assertThat("Repeated close preserves the completion count", callbacks.get(), is(expectCompletion ? 1 : 0));
                assertThat("DATA credit is returned once", flowControl.incrementInboundConnectionWindowSize(0),
                           is(initialWindow));
                long resets = test.writtenFrames.stream()
                        .map(frame -> Http2FrameHeader.create(frame.copy()))
                        .filter(header -> header.type() == Http2FrameType.RST_STREAM && header.streamId() == stream.streamId())
                        .count();
                assertThat("Only incomplete entities need cancellation", resets, is(expectCompletion ? 0L : 1L));
            } finally {
                stream.close();
                connection.close();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(MultipartInput.class)
    void queuedEndStreamProbesOnlyForwardedMultipartInput(MultipartInput mode) {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            try {
                stream.writeHeaders(requestHeaders(), true);
                var headers = Http2Headers.create(WritableHeaders.create()
                        .set(HeaderNames.CONTENT_TYPE, "multipart/form-data; boundary=boundary")).status(Status.OK_200);
                var table = Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
                test.offerInbound(encodedHeaderFrame(stream.streamId(), headers, table, Http2HuffmanEncoder.create()));
                assertThat(stream.readHeaders().status(), is(Status.OK_200));

                String mime = "--boundary\r\nContent-Disposition: form-data; name=part\r\n\r\nbody\r\n--boundary--\r\n";
                byte[] payload = mime.getBytes(StandardCharsets.US_ASCII);
                var body = dataFrame(stream.streamId(), payload, false);
                assertThat(connection.handle(body.header(), body.data()), is(true));
                var completed = new CompletableFuture<WebClientServiceResponse>();
                var callbacks = new AtomicInteger();
                var closes = new AtomicInteger();
                try (var response = publicResponse(test, stream, headers, completed,
                                                   (input, _) -> multipartServiceInput(input, payload, mode, closes))) {
                    var copy = response.entity().copy(callbacks::incrementAndGet);
                    try (MultiPart parts = copy.as(MultiPart.class)) {
                        assertThat(parts.next().as(String.class), is("body"));
                        var end = dataFrame(stream.streamId(), BufferData.EMPTY_BYTES, true);
                        assertThat(connection.handle(end.header(), end.data()), is(true));
                        assertThat(parts.hasNext(), is(false));
                        assertThat(completed.isDone(), is(true));
                        assertThat("Final iteration closes the selected input", closes.get(), is(1));
                        assertThat(copy.consumed(), is(mode == MultipartInput.FORWARDED));
                    }
                }
                assertThat(closes.get(), is(1));
                assertThat(callbacks.get(), is(mode == MultipartInput.FORWARDED ? 1 : 0));
            } finally {
                stream.close();
                connection.close();
            }
        }
    }

    private static InputStream multipartServiceInput(InputStream input,
                                                     byte[] payload,
                                                     MultipartInput mode,
                                                     AtomicInteger closes) {
        InputStream selected = input;
        if (mode != MultipartInput.FORWARDED) {
            try {
                byte[] prefetched = new byte[payload.length];
                assertThat(input.readNBytes(prefetched, 0, prefetched.length), is(payload.length));
                assertThat(prefetched, is(payload));
                selected = mode == MultipartInput.REPLAYED
                        ? new SequenceInputStream(new ByteArrayInputStream(prefetched), input)
                        : new ByteArrayInputStream(payload);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return new FilterInputStream(selected) {
            private int remaining = payload.length;

            @Override
            public int read(byte[] bytes, int offset, int length) throws IOException {
                if (mode != MultipartInput.FORWARDED) {
                    assertThat("Do not read past the prefetched MIME delimiter", remaining, is(greaterThan(0)));
                }
                int read = super.read(bytes, offset, length);
                if (read > 0) {
                    remaining -= read;
                }
                return read;
            }

            @Override
            public void close() throws IOException {
                closes.incrementAndGet();
                super.close();
            }
        };
    }

    @Test
    void nonblockingMultipartCompletionProcessesQueuedTrailers() {
        try (MockedConnectionTestContext test = new MockedConnectionTestContext()) {
            test.offerInbound(settingsFrame(1));
            Http2ClientConnection connection = test.createConnection(false);
            Http2ClientStream stream = connection.createStream(STREAM_CONFIG);
            try {
                stream.writeHeaders(requestHeaders(), true);
                var resultTrailer = HeaderNames.create("x-result");
                var headers = Http2Headers.create(WritableHeaders.create().set(HeaderNames.TRAILER, resultTrailer.defaultCase()))
                        .status(Status.OK_200);
                Http2Headers.DynamicTable inboundTable =
                        Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
                test.offerInbound(encodedHeaderFrame(stream.streamId(), headers, inboundTable, Http2HuffmanEncoder.create()));
                assertThat(stream.readHeaders().status(), is(Status.OK_200));
                assertThat("The probe returns immediately while trailers are pending", stream.readPendingTrailers(false), is(false));

                long initialWindow = connection.flowControl().incrementInboundConnectionWindowSize(0);
                Http2FrameData padding = paddedDataFrame(stream.streamId(), BufferData.EMPTY_BYTES, false, 5);
                assertThat(connection.handle(padding.header(), padding.data()), is(true));
                long windowWithQueuedPadding = initialWindow - padding.header().length();
                assertThat(connection.flowControl().incrementInboundConnectionWindowSize(0), is(windowWithQueuedPadding));

                assertThat("The no-wait probe returns with no queued end of stream", stream.readPendingTrailers(false), is(false));
                assertThat("The no-wait probe leaves nonterminal padding queued",
                           connection.flowControl().incrementInboundConnectionWindowSize(0), is(windowWithQueuedPadding));
                assertThat(stream.trailers().isDone(), is(false));
                stream.pushTrailers(Http2Headers.create(WritableHeaders.create().set(resultTrailer, "complete")), true);

                assertThat("The probe processes queued padding and trailing HEADERS", stream.readPendingTrailers(false), is(true));
                assertThat("Processing the completed queue returns the padding credit",
                           connection.flowControl().incrementInboundConnectionWindowSize(0), is(initialWindow));
                assertThat(stream.trailers().join().get(resultTrailer).get(), is("complete"));
            } finally {
                stream.cancel();
                stream.close();
                connection.close();
            }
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

    @ParameterizedTest(name = "termination: {0}")
    @ValueSource(strings = {"invalid trailers", "local cancellation", "peer reset"})
    void streamFailureRestoresConnectionWindowForDequeuedData(String termination) throws Exception {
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
            test.writtenFrames.clear();
            byte[] entityBytes = "hello".getBytes(StandardCharsets.UTF_8);
            CompletableFuture<BufferData> entity = CompletableFuture.supplyAsync(() -> {
                entityReaderThread.set(Thread.currentThread());
                return stream.read();
            });
            try {
                test.offerInbound(dataFrame(stream.streamId(), entityBytes, false));
                assertThat(dataDequeued.await(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS), is(true));

                assertThat("Dequeued DATA still holds connection credit until it is processed",
                           connection.flowControl().incrementInboundConnectionWindowSize(0),
                           is(initialConnectionWindow - entityBytes.length));
                Http2ErrorCode failureCode;
                if (termination.equals("local cancellation")) {
                    stream.cancel();
                    stream.close();
                    failureCode = Http2ErrorCode.CANCEL;
                } else if (termination.equals("peer reset")) {
                    failureCode = Http2ErrorCode.INTERNAL;
                    Http2FrameData reset = new Http2RstStream(failureCode)
                            .toFrameData(null, stream.streamId(), Http2Flag.NoFlags.create());
                    assertThat(connection.handle(reset.header(), reset.data()), is(true));
                    awaitPeerResetRefund(stream, failureCode);
                } else {
                    Http2Headers trailers = encodedTrailers().path("/forbidden");
                    test.offerInbound(encodedHeaderFrame(stream.streamId(), trailers, inboundTable, huffman, true));
                    ExecutionException trailersFailure = assertThrows(
                            ExecutionException.class,
                            () -> stream.trailers().get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
                    assertThat(trailersFailure.getCause(), instanceOf(Http2Exception.class));
                    assertThat(((Http2Exception) trailersFailure.getCause()).code(), is(Http2ErrorCode.PROTOCOL));
                    failureCode = Http2ErrorCode.PROTOCOL;
                }
                assertThat("The failed stream returns the outstanding credit",
                           connection.flowControl().incrementInboundConnectionWindowSize(0), is(initialConnectionWindow));

                resumeEntityReader.countDown();
                ExecutionException entityFailure = assertThrows(
                        ExecutionException.class,
                        () -> entity.get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
                assertThat(entityFailure.getCause(), instanceOf(Http2Exception.class));
                assertThat(((Http2Exception) entityFailure.getCause()).code(), is(failureCode));
                assertThat("Resuming the reader does not return the same credit again",
                           connection.flowControl().incrementInboundConnectionWindowSize(0), is(initialConnectionWindow));
                if (termination.equals("peer reset")) {
                    stream.close();
                    assertThat("The peer reset produces exactly one credit update", test.writtenFrames.size(), is(1));
                    BufferData written = test.writtenFrames.remove();
                    Http2FrameHeader header = Http2FrameHeader.create(written);
                    assertThat(header.type(), is(Http2FrameType.WINDOW_UPDATE));
                    assertThat(header.streamId(), is(0));
                    assertThat(Http2WindowUpdate.create(written).windowSizeIncrement(), is(entityBytes.length));
                }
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

            doAnswer(invocation -> {
                BufferData frame = invocation.getArgument(0);
                if (frame.get(3) == Http2FrameType.WINDOW_UPDATE.type()) {
                    throw new UncheckedIOException(new IOException("expected WINDOW_UPDATE failure"));
                }
                return null;
            }).when(test.dataWriter).writeNow(any(BufferData.class));

            byte[] entity = "hello".getBytes(StandardCharsets.UTF_8);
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

    private static void awaitPeerResetRefund(Http2ClientStream stream, Http2ErrorCode errorCode) {
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> stream.trailers().get(TEST_WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
        assertThat(failure.getCause(), instanceOf(Http2Exception.class));
        assertThat(((Http2Exception) failure.getCause()).code(), is(errorCode));
    }

    private static void awaitConnectionWindowUpdateCredit(MockedConnectionTestContext test, long expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + TEST_WAIT_TIMEOUT.toNanos();
        long credit = 0;
        while (credit < expected) {
            Long observed = test.connectionCreditPublications.poll(Math.max(0, deadline - System.nanoTime()),
                                                                  TimeUnit.NANOSECONDS);
            assertThat("claimed connection credit must reach the transport", observed, notNullValue());
            credit = observed;
        }
        assertThat("claimed connection credit must not be duplicated", test.connectionWindowUpdateCredit.get(), is(expected));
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

    private enum MultipartInput {
        FORWARDED,
        REPLACED,
        REPLAYED
    }

    private enum DeclaredLength {
        ABSENT,
        EXACT,
        ONE_MORE,
        ONE_LESS,
        ZERO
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
        private final AtomicLong connectionWindowUpdateCredit = new AtomicLong();
        private final LinkedBlockingQueue<Long> connectionCreditPublications = new LinkedBlockingQueue<>();
        private final CountDownLatch connectionCreditBarrierPublished = new CountDownLatch(1);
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
        private volatile boolean trackConnectionCredit;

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
                    recordConnectionCredit(BufferData.create(bytes));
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
                    // Mockito exposes each vararg element as an individual invocation argument.
                    BufferData[] buffers = Arrays.stream(invocation.getArguments())
                            .map(BufferData.class::cast)
                            .toArray(BufferData[]::new);
                    recordConnectionCredit(buffers);
                    initialWriteNowCallsCompleted.countDown();
                }
                return null;
            }).when(dataWriter).writeNow((BufferData[]) any());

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

        private void recordConnectionCredit(BufferData... buffers) {
            if (!trackConnectionCredit) {
                return;
            }
            BufferData encoded = BufferData.growing(128);
            for (BufferData buffer : buffers) {
                for (int i = 0; i < buffer.available(); i++) {
                    encoded.write(buffer.get(i));
                }
            }
            if (encoded.available() >= Http2Util.PREFACE_LENGTH) {
                byte[] prefix = new byte[Http2Util.PREFACE_LENGTH];
                encoded.copy().read(prefix);
                if (Http2Util.isPreface(prefix)) {
                    encoded.skip(Http2Util.PREFACE_LENGTH);
                }
            }
            long increment = 0;
            boolean barrier = false;
            while (encoded.available() > 0) {
                Http2FrameHeader header = Http2FrameHeader.create(encoded);
                assertThat("credit return must not close the connection", header.type(), not(Http2FrameType.GO_AWAY));
                byte[] payload = new byte[header.length()];
                encoded.read(payload);
                if (header.type() == Http2FrameType.WINDOW_UPDATE) {
                    int update = Http2WindowUpdate.create(BufferData.create(payload)).windowSizeIncrement();
                    if (header.streamId() == 0) {
                        increment += update;
                    } else if (header.streamId() == 1 && update == 1) {
                        barrier = true;
                    }
                }
            }
            // Publish only after parsing the entire write, including any frames following the barrier.
            if (increment != 0) {
                connectionCreditPublications.add(connectionWindowUpdateCredit.addAndGet(increment));
            }
            if (barrier) {
                connectionCreditBarrierPublished.countDown();
            }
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
