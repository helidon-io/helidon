/*
 * Copyright (c) 2023, 2026 Oracle and/or its affiliates.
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
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.StandardProtocolFamily;
import java.net.URI;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringTokenizer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

import io.helidon.common.GenericType;
import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.Bytes;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.HelidonSocket;
import io.helidon.common.socket.PeerInfo;
import io.helidon.common.socket.SocketContext;
import io.helidon.common.socket.SocketWriter;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.http.ClientRequestHeaders;
import io.helidon.http.ClientResponseHeaders;
import io.helidon.http.Header;
import io.helidon.http.HeaderName;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.Headers;
import io.helidon.http.Http1HeadersParser;
import io.helidon.http.HttpLogConfig;
import io.helidon.http.HttpTransportObserver;
import io.helidon.http.HttpTransportObserver.ConnectionObservation;
import io.helidon.http.HttpTransportObserver.ConnectionOutcome;
import io.helidon.http.HttpTransportObserver.Direction;
import io.helidon.http.HttpTransportObserver.HandshakeObservation;
import io.helidon.http.HttpTransportObserver.Initiator;
import io.helidon.http.HttpTransportObserver.StreamObservation;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentDecoder;
import io.helidon.http.encoding.ContentEncoder;
import io.helidon.http.encoding.ContentEncoding;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.http1.Http1ConnectionListener;
import io.helidon.http.http1.Http1LoggingConnectionListener;
import io.helidon.http.media.EntityReader;
import io.helidon.http.media.EntityWriter;
import io.helidon.http.media.MediaContext;
import io.helidon.http.media.MediaContextConfig;
import io.helidon.logging.common.LogConfig;
import io.helidon.webclient.api.ClientConnection;
import io.helidon.webclient.api.ClientRequestBase;
import io.helidon.webclient.api.ClientUri;
import io.helidon.webclient.api.HttpClientConfig;
import io.helidon.webclient.api.HttpClientRequest;
import io.helidon.webclient.api.HttpClientResponse;
import io.helidon.webclient.api.HttpTransportObserverSupport.ConnectionObservationContext;
import io.helidon.webclient.api.Proxy;
import io.helidon.webclient.api.WebClient;
import io.helidon.webclient.api.WebClientServiceResponse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static io.helidon.common.testing.http.junit5.HttpHeaderMatcher.hasHeader;
import static io.helidon.common.testing.http.junit5.HttpHeaderMatcher.noHeader;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.endsWith;
import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.CoreMatchers.startsWith;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class Http1ClientTest {
    public static final String VALID_HEADER_VALUE = "Valid-Header-Value";
    public static final String VALID_HEADER_NAME = "Valid-Header-Name";
    public static final String BAD_HEADER_PATH = "/badHeader";
    public static final String HEADER_NAME_VALUE_DELIMETER = "->";
    public static final String PROXY_HOST = "http://www-proxy-hqdc.us.oracle.com";
    public static final String PROXY_PORT = "80";
    private static final Header REQ_CHUNKED_HEADER = HeaderValues.create(
            HeaderNames.create("X-Req-Chunked"), "true");
    private static final Header REQ_EXPECT_100_HEADER_NAME = HeaderValues.create(
            HeaderNames.create("X-Req-Expect100"), "true");
    private static final HeaderName REQ_CONTENT_LENGTH_HEADER_NAME = HeaderNames.create("X-Req-ContentLength");
    private static final long NO_CONTENT_LENGTH = -1L;
    private static final Http1Client client = Http1Client.builder()
            .sendExpectContinue(false)
            .build();
    private static final int dummyPort = 1234;
    private static final String TARGET_HOST = "www.oracle.com";
    private static final String TARGET_URI_PATH = "/test";
    private static final String CLIENT_SEND_LOGGER_NAME = Http1LoggingConnectionListener.class.getName() + ".cl-send";

    @Test
    @SuppressWarnings("deprecation")
    void testMaxHeaderSizeFail() {
        Http1Client client = Http1Client.create(builder -> builder.protocolConfig(pc -> pc.maxHeaderSize(15)));

        validateFailedResponse(client, new FakeHttp1ClientConnection(), "Header size exceeded");
    }

    @Test
    @SuppressWarnings("deprecation")
    void testMaxHeaderSizeSuccess() {
        Http1Client client = Http1Client.builder()
                .protocolConfig(pc -> pc.maxHeaderSize(500))
                .build();

        validateSuccessfulResponse(client, new FakeHttp1ClientConnection());
    }

    @Test
    @SuppressWarnings("deprecation")
    void testMaxHeadersSizeBackwardCompatibleAlias() {
        Http1ClientProtocolConfig defaultConfig = Http1ClientProtocolConfig.create();
        Http1ClientProtocolConfig config = Http1ClientProtocolConfig.builder()
                .maxHeadersSize(512)
                .build();
        Http1ClientProtocolConfig legacyConfig = Http1ClientProtocolConfig.builder()
                .maxHeaderSize(256)
                .build();

        assertThat(defaultConfig.maxHeaderSize(), is(16384));
        assertThat(defaultConfig.maxHeadersSize(), is(16384));
        assertThat(config.maxHeaderSize(), is(512));
        assertThat(config.maxHeadersSize(), is(512));
        assertThat(legacyConfig.maxHeaderSize(), is(256));
        assertThat(legacyConfig.maxHeadersSize(), is(256));
    }

    @Test
    @SuppressWarnings("deprecation")
    void deprecatedBuilderGetterRetainsBaseDefaultBeforeBuild() {
        Http1ClientProtocolConfig.Builder builder = Http1ClientProtocolConfig.builder();

        assertThat(builder.maxHeaderSize(), is(16384));
        assertThat(builder.maxHeadersSize(), is(16384));

        builder.maxHeadersSize(512);

        assertThat(builder.maxHeaderSize(), is(16384));
        assertThat(builder.maxHeadersSize(), is(512));
    }

    @ParameterizedTest
    @MethodSource("nonPositiveHeaderSizes")
    @SuppressWarnings("deprecation")
    void deprecatedHeaderSizeRejectsNonPositiveValues(int value) {
        assertThrows(IllegalArgumentException.class,
                     () -> Http1ClientProtocolConfig.builder().maxHeaderSize(value).build());
    }

    @ParameterizedTest
    @MethodSource("nonPositiveHeaderSizes")
    void deprecatedHeaderSizeConfigRejectsNonPositiveValues(int value) {
        Config config = Config.create(ConfigSources.create(Map.of("max-header-size", Integer.toString(value))));

        assertThrows(IllegalArgumentException.class, () -> Http1ClientProtocolConfig.create(config));
    }

    @Test
    @SuppressWarnings("deprecation")
    void unbuiltBuilderCopyRetainsCommonHeaderLimit() {
        Http1ClientProtocolConfig.Builder source = Http1ClientProtocolConfig.builder()
                .maxHeadersSize(512);

        Http1ClientProtocolConfig config = Http1ClientProtocolConfig.builder()
                .from(source)
                .build();

        assertThat(config.maxHeaderSize(), is(512));
        assertThat(config.maxHeadersSize(), is(512));
    }

    @Test
    @SuppressWarnings("deprecation")
    void unbuiltBuilderCopyRetainsHeaderLimitSetterOrder() {
        Http1ClientProtocolConfig legacyThenCommon = Http1ClientProtocolConfig.builder()
                .from(Http1ClientProtocolConfig.builder()
                              .maxHeaderSize(256)
                              .maxHeadersSize(512))
                .build();
        Http1ClientProtocolConfig commonThenLegacy = Http1ClientProtocolConfig.builder()
                .from(Http1ClientProtocolConfig.builder()
                              .maxHeadersSize(512)
                              .maxHeaderSize(256))
                .build();

        assertThat(legacyThenCommon.maxHeaderSize(), is(512));
        assertThat(legacyThenCommon.maxHeadersSize(), is(512));
        assertThat(commonThenLegacy.maxHeaderSize(), is(256));
        assertThat(commonThenLegacy.maxHeadersSize(), is(256));
    }

    @Test
    @SuppressWarnings("deprecation")
    void unbuiltBuilderCopyClearsStaleLegacyHeaderLimit() {
        Http1ClientProtocolConfig.Builder source = Http1ClientProtocolConfig.builder()
                .maxHeadersSize(512);
        Http1ClientProtocolConfig.Builder target = Http1ClientProtocolConfig.builder()
                .maxHeaderSize(256);

        Http1ClientProtocolConfig config = target.from(source).build();

        assertThat(config.maxHeaderSize(), is(512));
        assertThat(config.maxHeadersSize(), is(512));
    }

    @ParameterizedTest
    @MethodSource("nonPositiveHeaderSizes")
    @SuppressWarnings("deprecation")
    void unbuiltBuilderCopyRejectsExplicitInvalidLegacyHeaderLimit(int value) {
        Http1ClientProtocolConfig.Builder source = Http1ClientProtocolConfig.builder()
                .maxHeaderSize(value);

        assertThrows(IllegalArgumentException.class,
                     () -> Http1ClientProtocolConfig.builder().from(source).build());
    }

    @Test
    void deprecatedBuilderGetterDescriptorIsPreserved() throws NoSuchMethodException {
        var method = Http1ClientProtocolConfig.BuilderBase.class.getMethod("maxHeaderSize");

        assertThat(method.getReturnType(), sameInstance(int.class));
    }

    @Test
    @SuppressWarnings("deprecation")
    void customProtocolConfigRetainsLegacyHeaderLimit() {
        Http1Client client = Http1Client.builder()
                .protocolConfig(customProtocolConfig(15))
                .build();

        validateFailedResponse(client, new FakeHttp1ClientConnection(), "Header size exceeded");
    }

    @ParameterizedTest
    @MethodSource("nonPositiveHeaderSizes")
    void customProtocolConfigRejectsNonPositiveLegacyHeaderLimit(int value) {
        assertThrows(IllegalArgumentException.class,
                     () -> Http1ClientConfigSupport.maxHeadersSize(customProtocolConfig(value)));
    }

    @Test
    void testMaxStatusLineLengthFail() {
        Http1Client client = Http1Client.builder()
                .protocolConfig(it -> it.maxStatusLineLength(1))
                .build();
        validateFailedResponse(client, new FakeHttp1ClientConnection(), "HTTP Response did not contain HTTP status line");
    }

    @Test
    void testMaxHeaderLineLengthSuccess() {
        Http1Client client = Http1Client.builder()
                .protocolConfig(it -> it.maxStatusLineLength(20))
                .build();
        validateSuccessfulResponse(client, new FakeHttp1ClientConnection());
    }

    @Test
    void testMediaContext() {
        Http1Client client = Http1Client.builder()
                .mediaContext(new CustomizedMediaContext())
                .build();
        validateSuccessfulResponse(client, new FakeHttp1ClientConnection());
    }

    @Test
    void testResponseWithoutKeepAliveHeaderReusesConnection() {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(false);

        Http1ClientResponse response = client.put("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .submit("Sending Something");

        assertThat(response.status(), is(Status.OK_200));
        assertThat(response.headers(), noHeader(HeaderNames.CONNECTION));
        assertThat(response.entity().as(String.class), is("Sending Something"));
        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @Test
    void testCloseDelimitedResponseClosesConnectionAfterEntityConsumed() {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection();
        Http1ClientResponse response = new Http1ClientResponseImpl(HttpClientConfig.builder().build(),
                                                                   Http1ClientProtocolConfig.create(),
                                                                   Status.OK_200,
                                                                   Method.GET,
                                                                   ClientRequestHeaders.create(WritableHeaders.create()),
                                                                   ClientResponseHeaders.create(WritableHeaders.create()),
                                                                   connection,
                                                                   new ByteArrayInputStream(
                                                                           "body".getBytes(StandardCharsets.US_ASCII)),
                                                                   MediaContext.create(),
                                                                   ClientUri.create(URI.create("http://localhost/test")),
                                                                   new CompletableFuture<>(),
                                                                   null,
                                                                   null);

        try (response) {
            assertThat(response.status(), is(Status.OK_200));
            assertThat(response.headers(), noHeader(HeaderNames.CONTENT_LENGTH));
            assertThat(response.entity().as(String.class), is("body"));
        }

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void testTransferEncodingOverridesContentLengthZero() {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.OK_200,
                                                                             true,
                                                                             false,
                                                                             List.of(HeaderValues.CONTENT_LENGTH_ZERO,
                                                                                     HeaderValues.TRANSFER_ENCODING_CHUNKED),
                                                                             "4\r\nbody\r\n0\r\n\r\n"
                                                                                     .getBytes(StandardCharsets.US_ASCII));

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.status(), is(Status.OK_200));
            assertThat(response.entity().as(String.class), is("body"));
        }

        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @Test
    void testTransferEncodingIgnoresInvalidContentLength() {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.OK_200,
                                                                             true,
                                                                             false,
                                                                             List.of(HeaderValues.create(
                                                                                     HeaderNames.CONTENT_LENGTH,
                                                                                     "invalid"),
                                                                                     HeaderValues.TRANSFER_ENCODING_CHUNKED),
                                                                             "4\r\nbody\r\n0\r\n\r\n"
                                                                                     .getBytes(StandardCharsets.US_ASCII));

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.status(), is(Status.OK_200));
            assertThat(response.entity().as(String.class), is("body"));
        }

        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @Test
    void testUnreadTransferEncodingWithContentLengthZeroClosesConnection() {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.OK_200,
                                                                             true,
                                                                             false,
                                                                             List.of(HeaderValues.CONTENT_LENGTH_ZERO,
                                                                                     HeaderValues.TRANSFER_ENCODING_CHUNKED),
                                                                             null);

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.status(), is(Status.OK_200));
        }

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void testUnreadNonChunkedTransferEncodingWithContentLengthZeroClosesConnection() {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.OK_200,
                                                                             true,
                                                                             false,
                                                                             List.of(HeaderValues.CONTENT_LENGTH_ZERO,
                                                                                     HeaderValues.create(
                                                                                             HeaderNames.TRANSFER_ENCODING,
                                                                                             "gzip")),
                                                                             null);

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.status(), is(Status.OK_200));
        }

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void testHeadResponseWithoutLengthReusesConnection() {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.OK_200, false);

        try (Http1ClientResponse response = client.head("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.status(), is(Status.OK_200));
            assertThat(response.headers(), noHeader(HeaderNames.CONTENT_LENGTH));
            assertThat(response.entity().hasEntity(), is(false));
        }

        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @Test
    void testHeadResponseWithTrailerHeaderReusesConnection() {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.OK_200,
                                                                             true,
                                                                             false,
                                                                             List.of(HeaderValues.create(
                                                                                     HeaderNames.TRAILER,
                                                                                     "X-Test")),
                                                                             null);

        try (Http1ClientResponse response = client.head("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.status(), is(Status.OK_200));
            assertThat(response.headers(), hasHeader(HeaderNames.TRAILER, "X-Test"));
            assertThrows(IllegalStateException.class, response::trailers);
            assertThat(response.entity().hasEntity(), is(false));
            assertThat(response.trailers().size(), is(0));
        }

        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @Test
    void testHeadResetContentWithFramingMetadataReusesConnection() {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.RESET_CONTENT_205,
                                                                             true,
                                                                             false,
                                                                             List.of(HeaderValues.TRANSFER_ENCODING_CHUNKED),
                                                                             null);

        try (Http1ClientResponse response = client.head("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.status(), is(Status.RESET_CONTENT_205));
            assertThat(response.entity().hasEntity(), is(false));
        }

        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @Test
    void testHeadResponseWithBufferedEntityClosesConnection() {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.OK_200,
                                                                             true,
                                                                             false,
                                                                             List.of(HeaderValues.create(
                                                                                     HeaderNames.CONTENT_LENGTH, "4")),
                                                                             "body".getBytes(StandardCharsets.US_ASCII));

        try (Http1ClientResponse response = client.head("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.status(), is(Status.OK_200));
            assertThat(response.headers(), hasHeader(HeaderNames.CONTENT_LENGTH, "4"));
            assertThat(response.entity().hasEntity(), is(false));
        }

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @ParameterizedTest
    @MethodSource("noBodyStatusResponses")
    void testHeaderTerminatedNoBodyStatusResponseWithoutLengthReusesConnection(Status status) {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(status, false);

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.status(), is(status));
            assertThat(response.headers(), noHeader(HeaderNames.CONTENT_LENGTH));
            assertThat(response.entity().hasEntity(), is(false));
        }

        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @Test
    void testResetContentResponseWithoutLengthClosesConnection() {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.RESET_CONTENT_205, false);

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.status(), is(Status.RESET_CONTENT_205));
            assertThat(response.headers(), noHeader(HeaderNames.CONTENT_LENGTH));
            assertThat(response.entity().hasEntity(), is(false));
        }

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void testResetContentResponseWithContentLengthZeroReusesConnection() {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.RESET_CONTENT_205, true);

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.status(), is(Status.RESET_CONTENT_205));
            assertThat(response.headers(), hasHeader(HeaderNames.CONTENT_LENGTH, "0"));
            assertThat(response.entity().hasEntity(), is(false));
        }

        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @Test
    void testResetContentResponseWithChunkedTerminatorReusesConnectionWithoutEntityAccess() throws IOException {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.RESET_CONTENT_205,
                                                                             true,
                                                                             false,
                                                                             List.of(HeaderValues.TRANSFER_ENCODING_CHUNKED),
                                                                             "0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.status(), is(Status.RESET_CONTENT_205));
            assertThat(response.headers(), hasHeader(HeaderNames.TRANSFER_ENCODING, "chunked"));
        }

        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @Test
    void testResetContentResponseWithChunkedTerminatorAndStaleBytesClosesConnection() {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.RESET_CONTENT_205,
                                                                             true,
                                                                             false,
                                                                             List.of(HeaderValues.TRANSFER_ENCODING_CHUNKED),
                                                                             "0\r\n\r\nstale"
                                                                                     .getBytes(StandardCharsets.US_ASCII));

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.status(), is(Status.RESET_CONTENT_205));
            assertThat(response.entity().hasEntity(), is(false));
        }

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void testResetContentResponseWithChunkedTerminatorExtensionReusesConnection() throws IOException {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.RESET_CONTENT_205,
                                                                             true,
                                                                             false,
                                                                             List.of(HeaderValues.TRANSFER_ENCODING_CHUNKED),
                                                                             "0;ext=value\r\n\r\n"
                                                                                     .getBytes(StandardCharsets.US_ASCII));

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.status(), is(Status.RESET_CONTENT_205));
            assertThat(response.headers(), hasHeader(HeaderNames.TRANSFER_ENCODING, "chunked"));
            assertThat(response.entity().hasEntity(), is(false));
        }

        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @Test
    void testResetContentResponseWithContentLengthBodyClosesConnectionWithoutEntity() {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.RESET_CONTENT_205,
                                                                             true,
                                                                             false,
                                                                             List.of(HeaderValues.create(
                                                                                     HeaderNames.CONTENT_LENGTH, "4")),
                                                                             "body".getBytes(StandardCharsets.US_ASCII));

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.status(), is(Status.RESET_CONTENT_205));
            assertThat(response.headers(), hasHeader(HeaderNames.CONTENT_LENGTH, "4"));
            assertThat(response.entity().hasEntity(), is(false));
        }

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void testResetContentResponseWithContentLengthDoesNotParseBodyAsTrailers() {
        byte[] responseEntity = "X-Test: body\r\n\r\nstale".getBytes(StandardCharsets.US_ASCII);
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.RESET_CONTENT_205,
                                                                             true,
                                                                             false,
                                                                             List.of(HeaderValues.create(
                                                                                             HeaderNames.CONTENT_LENGTH,
                                                                                             Integer.toString(responseEntity.length)),
                                                                                     HeaderValues.create(HeaderNames.TRAILER,
                                                                                                         "X-Test")),
                                                                             responseEntity);

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.entity().hasEntity(), is(false));
            assertThrows(IllegalStateException.class, response::trailers);
        }

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void testResetContentResponseWithChunkedBodyClosesConnectionWithoutEntity() {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.RESET_CONTENT_205,
                                                                             true,
                                                                             false,
                                                                             List.of(HeaderValues.TRANSFER_ENCODING_CHUNKED),
                                                                             "4\r\nbody\r\n0\r\n\r\n"
                                                                                     .getBytes(StandardCharsets.US_ASCII));

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.status(), is(Status.RESET_CONTENT_205));
            assertThat(response.headers(), hasHeader(HeaderNames.TRANSFER_ENCODING, "chunked"));
            assertThat(response.entity().hasEntity(), is(false));
        }

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void testResetContentResponseWithChunkedTrailersReusesConnectionAfterTrailersRead() {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.RESET_CONTENT_205,
                                                                             true,
                                                                             false,
                                                                             List.of(HeaderValues.TRANSFER_ENCODING_CHUNKED,
                                                                                     HeaderValues.create(
                                                                                             HeaderNames.TRAILER,
                                                                                             "X-Test")),
                                                                             "0;ext=value\r\nX-Test: value\r\n\r\n"
                                                                                     .getBytes(StandardCharsets.US_ASCII));

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.status(), is(Status.RESET_CONTENT_205));
            assertThat(response.headers(), hasHeader(HeaderNames.TRANSFER_ENCODING, "chunked"));
            assertThat(response.entity().hasEntity(), is(false));
            assertThat(response.trailers(), hasHeader(HeaderNames.create("X-Test"), "value"));
        }

        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @Test
    void testResetContentResponseWithChunkedTrailersAndStaleBytesClosesConnection() {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.RESET_CONTENT_205,
                                                                             true,
                                                                             false,
                                                                             List.of(HeaderValues.TRANSFER_ENCODING_CHUNKED,
                                                                                     HeaderValues.create(HeaderNames.TRAILER,
                                                                                                         "X-Test")),
                                                                             ("0\r\n"
                                                                                     + "X-Test: value\r\n\r\n"
                                                                                     + "stale")
                                                                                     .getBytes(StandardCharsets.US_ASCII));

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.entity().hasEntity(), is(false));
            assertThrows(IllegalStateException.class, response::trailers);
        }

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void testResetContentResponseWithChunkedBodyDoesNotExposeBodyAsTrailers() {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.RESET_CONTENT_205,
                                                                             true,
                                                                             false,
                                                                             List.of(HeaderValues.TRANSFER_ENCODING_CHUNKED,
                                                                                     HeaderValues.create(
                                                                                             HeaderNames.TRAILER,
                                                                                             "X-Test")),
                                                                             ("10\r\n"
                                                                                     + "X-Test: body\r\n\r\n"
                                                                                     + "\r\n0\r\n"
                                                                                     + "X-Test: trailer\r\n\r\n")
                                                                                     .getBytes(StandardCharsets.US_ASCII));

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.status(), is(Status.RESET_CONTENT_205));
            assertThat(response.entity().hasEntity(), is(false));
            assertThrows(IllegalStateException.class, response::trailers);
        }

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void testResetContentResponseWithChunkedBodyRejectsRepeatedTrailerAccess() {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.RESET_CONTENT_205,
                                                                             true,
                                                                             false,
                                                                             List.of(HeaderValues.TRANSFER_ENCODING_CHUNKED,
                                                                                     HeaderValues.create(
                                                                                             HeaderNames.TRAILER,
                                                                                             "X-Test")),
                                                                             ("13\r\n"
                                                                                     + "0\r\nX-Test: body\r\n\r\n"
                                                                                     + "\r\n0\r\n"
                                                                                     + "X-Test: trailer\r\n\r\n")
                                                                                     .getBytes(StandardCharsets.US_ASCII));

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.entity().hasEntity(), is(false));
            assertThrows(IllegalStateException.class, response::trailers);
            IllegalStateException exception = assertThrows(IllegalStateException.class, response::trailers);
            assertThat(exception.getMessage(), is("Response framing cannot be read after a previous failure"));
        }

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void testResetContentResponseWithInvalidChunkSizeRejectsRepeatedTrailerAccess() {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.RESET_CONTENT_205,
                                                                             true,
                                                                             false,
                                                                             List.of(HeaderValues.TRANSFER_ENCODING_CHUNKED,
                                                                                     HeaderValues.create(
                                                                                             HeaderNames.TRAILER,
                                                                                             "X-Test")),
                                                                             ("invalid\r\n"
                                                                                     + "0\r\n"
                                                                                     + "X-Test: value\r\n\r\n")
                                                                                     .getBytes(StandardCharsets.US_ASCII));

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.entity().hasEntity(), is(false));
            assertThrows(IllegalArgumentException.class, response::trailers);
            IllegalStateException exception = assertThrows(IllegalStateException.class, response::trailers);
            assertThat(exception.getMessage(), is("Response framing cannot be read after a previous failure"));
        }

        assertThat(connection.releaseCount(), is(0));
        assertThat(connection.closeCount(), is(1));
    }

    @ParameterizedTest
    @MethodSource("notModifiedResponseMetadata")
    void testNotModifiedResponseWithEntityMetadataReusesConnection(Header responseHeader) {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(Status.NOT_MODIFIED_304,
                                                                             true,
                                                                             false,
                                                                             List.of(responseHeader),
                                                                             null);

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.status(), is(Status.NOT_MODIFIED_304));
            assertThat(response.headers(), hasHeader(HeaderNames.create(responseHeader.name()), responseHeader.get()));
            assertThat(response.entity().hasEntity(), is(false));
        }

        assertThat(connection.releaseCount(), is(1));
        assertThat(connection.closeCount(), is(0));
    }

    @Test
    void testRequestHeaderLoggingRedactsUnsafeValues() {
        Logger logger = Logger.getLogger(CLIENT_SEND_LOGGER_NAME);
        Level previousLevel = logger.getLevel();
        boolean previousUseParentHandlers = logger.getUseParentHandlers();
        List<String> messages = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                messages.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };

        handler.setLevel(Level.ALL);
        logger.addHandler(handler);
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.FINER);

        try {
            Http1LoggingConnectionListener listener = Http1LoggingConnectionListener.create(HttpLogConfig.create(),
                                                                                            "cl-send");
            WritableHeaders<?> headers = WritableHeaders.create()
                    .add(HeaderNames.AUTHORIZATION, "Bearer secret-token")
                    .add(HeaderNames.COOKIE, "session=secret-cookie")
                    .add(HeaderNames.create("X-Safe"), "first\r\nForged: value")
                    .add(HeaderNames.CONTENT_TYPE, "text/plain");

            Http1CallChainBase.writeHeaders(new FakeHttp1ClientConnection(),
                                            headers,
                                            BufferData.growing(128),
                                            false,
                                            false,
                                            listener);

            assertThat(messages.size(), is(1));
            String message = messages.getFirst();
            assertThat(message, containsString("Authorization: <redacted>"));
            assertThat(message, containsString("Cookie: <redacted>"));
            assertThat(message, containsString("Content-Type: text/plain"));
            assertThat(message, not(containsString("Bearer secret-token")));
            assertThat(message, not(containsString("session=secret-cookie")));
            assertThat(message, not(containsString("\r")));
            assertThat(message, not(containsString("\nForged:")));
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previousLevel);
            logger.setUseParentHandlers(previousUseParentHandlers);
            handler.close();
        }
    }

    @Test
    void testRequestHeaderLoggingReportsRawValuesWhenUnsafeEnabled() {
        Logger logger = Logger.getLogger(CLIENT_SEND_LOGGER_NAME);
        Level previousLevel = logger.getLevel();
        boolean previousUseParentHandlers = logger.getUseParentHandlers();
        List<String> messages = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                messages.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };

        handler.setLevel(Level.ALL);
        logger.addHandler(handler);
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.FINER);

        try {
            Http1LoggingConnectionListener listener = Http1LoggingConnectionListener.create(HttpLogConfig.builder()
                                                                                                    .unsafeRawData(true)
                                                                                                    .build(),
                                                                                            "cl-send");
            WritableHeaders<?> headers = WritableHeaders.create()
                    .add(HeaderNames.AUTHORIZATION, "Bearer secret-token")
                    .add(HeaderNames.COOKIE, "session=secret-cookie");

            Http1CallChainBase.writeHeaders(new FakeHttp1ClientConnection(),
                                            headers,
                                            BufferData.growing(128),
                                            false,
                                            false,
                                            listener);

            assertThat(messages.size(), is(1));
            String message = messages.getFirst();
            assertThat(message, containsString("Authorization: Bearer secret-token"));
            assertThat(message, containsString("Cookie: session=secret-cookie"));
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previousLevel);
            logger.setUseParentHandlers(previousUseParentHandlers);
            handler.close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testRequestFragmentOmittedFromWireAndSendLog(boolean outputStream) {
        String fragment = "send-listener-fragment";
        Logger logger = Logger.getLogger(CLIENT_SEND_LOGGER_NAME);
        Level previousLevel = logger.getLevel();
        boolean previousUseParentHandlers = logger.getUseParentHandlers();
        List<String> messages = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                messages.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };

        handler.setLevel(Level.ALL);
        logger.addHandler(handler);
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.FINER);

        try {
            Http1Client client = Http1Client.builder()
                    .protocolConfig(it -> it.log(log -> log.sendLog(true)
                            .receiveLog(false)
                            .unsafeRawData(true)))
                    .build();
            FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection();
            Http1ClientRequest request = client.put("http://localhost:" + dummyPort + "/test")
                    .fragment(fragment);
            request.connection(connection);

            Http1ClientResponse response = outputStream
                    ? getHttp1ClientResponseFromOutputStream(request, new String[] {"Sending Something"})
                    : request.submit("Sending Something");
            assertThat(response.entity().as(String.class), is("Sending Something"));

            assertThat(connection.getPrologue(), not(containsString(fragment)));
            List<String> prologueMessages = messages.stream()
                    .filter(message -> message.contains(" prologue: "))
                    .toList();
            assertThat(prologueMessages.isEmpty(), is(false));
            assertThat(prologueMessages.toString(), not(containsString(fragment)));
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previousLevel);
            logger.setUseParentHandlers(previousUseParentHandlers);
            handler.close();
        }
    }

    @Test
    void automaticProxyConnectionHeaderIsScopedToSerialization() {
        WritableHeaders<?> headers = WritableHeaders.create();
        BufferData buffer = BufferData.growing(128);
        AtomicBoolean listenerObservedHeader = new AtomicBoolean();
        Http1ConnectionListener listener = new Http1ConnectionListener() {
            @Override
            public void headers(SocketContext ctx, Headers sentHeaders) {
                listenerObservedHeader.set(sentHeaders.contains(ClientRequestBase.PROXY_CONNECTION.headerName()));
            }
        };

        Http1CallChainBase.writeHeaders(new FakeHttp1ClientConnection(),
                                        headers,
                                        buffer,
                                        true,
                                        false,
                                        listener);

        assertThat(new String(buffer.readBytes(), StandardCharsets.US_ASCII),
                   containsString("Proxy-Connection: keep-alive\r\n"));
        assertThat(listenerObservedHeader.get(), is(true));
        assertThat(headers.contains(ClientRequestBase.PROXY_CONNECTION.headerName()), is(false));

        headers.set(ClientRequestBase.PROXY_CONNECTION);
        Http1CallChainBase.writeHeaders(new FakeHttp1ClientConnection(),
                                        headers,
                                        BufferData.growing(128),
                                        true,
                                        false,
                                        listener);
        assertThat(headers.contains(ClientRequestBase.PROXY_CONNECTION.headerName()), is(true));
    }

    @Test
    void testProtocolLogConfigUsed() {
        Http1ClientConfig config = Http1ClientConfig.builder()
                .protocolConfig(it -> it.log(log -> log.sendLog(false)
                        .receiveLog(false)))
                .buildPrototype();
        Http1ClientImpl client = new Http1ClientImpl(null, config);

        assertThat(client.sendListener().enabled(), is(false));
        assertThat(client.recvListener().enabled(), is(false));
    }

    @Test
    void testInterimResponseIsSkipped() {
        String rawResponse = "HTTP/1.1 103 Early Hints\r\n"
                + "Link: </style.css>; rel=preload\r\n"
                + "\r\n"
                + "HTTP/1.1 200 OK\r\n"
                + "Content-Length: 2\r\n"
                + "\r\n"
                + "OK";

        Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(new FakeHttp1ClientConnection(rawResponse))
                .request();

        assertThat(response.status(), is(Status.OK_200));
        assertThat(response.entity().as(String.class), is("OK"));
    }

    @Test
    void testSwitchingProtocolsWithCustomReasonIsNotSkipped() {
        String rawResponse = "HTTP/1.1 101 Custom Upgrade\r\n"
                + "Upgrade: test\r\n"
                + "\r\n"
                + "upgraded-data\r\n";

        Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(new FakeHttp1ClientConnection(rawResponse))
                .request();

        assertThat(response.status().code(), is(Status.SWITCHING_PROTOCOLS_101.code()));
        assertThat(response.status().reasonPhrase(), is("Custom Upgrade"));
    }

    @Test
    void testMalformedReasonPhraseClosesConnection() {
        String rawResponse = "HTTP/1.1 200 unsafe\u0000value\r\n\r\n";
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(rawResponse);

        IllegalStateException exception = assertThrows(IllegalStateException.class,
                                                        () -> client.get("http://localhost:" + dummyPort + "/test")
                                                                .connection(connection)
                                                                .request());

        assertThat(exception.getMessage(), is("HTTP response contained an invalid reason phrase"));
        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\rX", "\n0"})
    void testInvalidChunkDataDelimiterClosesConnection(String delimiter) {
        String rawResponse = "HTTP/1.1 200 OK\r\n"
                + "Transfer-Encoding: chunked\r\n"
                + "\r\n"
                + "2\r\n"
                + "OK"
                + delimiter
                + "0\r\n\r\n";
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(rawResponse);

        Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request();
        var inputStream = response.entity().inputStream();

        IllegalStateException firstFailure = assertThrows(IllegalStateException.class, inputStream::readAllBytes);
        IllegalStateException secondFailure = assertThrows(IllegalStateException.class, inputStream::read);

        assertThat(firstFailure.getMessage(), is("HTTP response chunk data is not followed by CRLF"));
        assertThat(secondFailure.getMessage(), is(firstFailure.getMessage()));
        assertThat(secondFailure, not(sameInstance(firstFailure)));

        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @Test
    void testEagerDecoderDelimiterFailureCompletesExceptionally() {
        AtomicReference<CompletionStage<WebClientServiceResponse>> completion = new AtomicReference<>();
        Http1Client client = Http1Client.builder()
                .contentEncoding(ContentEncodingContext.builder()
                                         .addContentEncoding(new TestContentEncoding("gzip", network -> {
                                             try {
                                                 return new GZIPInputStream(network);
                                             } catch (IOException e) {
                                                 throw new UncheckedIOException(e);
                                             }
                                         }))
                                         .build())
                .addService((chain, request) -> {
                    completion.set(request.whenComplete());
                    return chain.proceed(request);
                })
                .build();
        String rawResponse = "HTTP/1.1 200 OK\r\n"
                + "Transfer-Encoding: chunked\r\n"
                + "Content-Encoding: gzip\r\n"
                + "\r\n"
                + "2\r\n"
                + "\u001f\u008b\rX"
                + "0\r\n\r\n";
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(rawResponse);

        IllegalStateException requestFailure = assertThrows(IllegalStateException.class,
                                                             () -> client.get("http://localhost:" + dummyPort + "/test")
                                                                     .connection(connection)
                                                                     .request());
        CompletionException completionFailure = assertThrows(CompletionException.class,
                                                              () -> completion.get().toCompletableFuture().join());

        assertThat(requestFailure.getMessage(), is("HTTP response chunk data is not followed by CRLF"));
        assertThat(completionFailure.getCause(), sameInstance(requestFailure));
        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @Test
    void testEagerDecoderFailureBeforeDelimiterClosesExplicitConnection() {
        AtomicReference<CompletionStage<WebClientServiceResponse>> completion = new AtomicReference<>();
        Http1Client client = Http1Client.builder()
                .contentEncoding(ContentEncodingContext.builder()
                                         .addContentEncoding(new TestContentEncoding("gzip", network -> {
                                             try {
                                                 return new GZIPInputStream(network);
                                             } catch (IOException e) {
                                                 throw new UncheckedIOException(e);
                                             }
                                         }))
                                         .build())
                .addService((chain, request) -> {
                    completion.set(request.whenComplete());
                    return chain.proceed(request);
                })
                .build();
        String rawResponse = "HTTP/1.1 200 OK\r\n"
                + "Transfer-Encoding: chunked\r\n"
                + "Content-Encoding: gzip\r\n"
                + "\r\n"
                + "2\r\nOK";
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(rawResponse, null, true);

        UncheckedIOException requestFailure = assertThrows(UncheckedIOException.class,
                                                            () -> client.get("http://localhost:" + dummyPort + "/test")
                                                                    .connection(connection)
                                                                    .request());
        assertThat(completion.get().toCompletableFuture().isDone(), is(true));
        CompletionException completionFailure = assertThrows(CompletionException.class,
                                                              () -> completion.get().toCompletableFuture().join());
        assertThat(completionFailure.getCause(), sameInstance(requestFailure));
        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @Test
    void testDecodedEofBeforeWireChunkEndsDiscardsConnection() {
        Http1Client client = Http1Client.builder()
                .contentEncoding(ContentEncodingContext.builder()
                                         .addContentEncoding(new TestContentEncoding("deflate", InflaterInputStream::new))
                                         .build())
                .build();
        byte[] encodedEntity = deflate("OK");
        String rawResponse = "HTTP/1.1 200 OK\r\n"
                + "Transfer-Encoding: chunked\r\n"
                + "Content-Encoding: deflate\r\n"
                + "\r\n"
                + Integer.toHexString(encodedEntity.length + 1) + "\r\n"
                + new String(encodedEntity, StandardCharsets.ISO_8859_1);
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(rawResponse, null, true);

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.entity().as(String.class), is("OK"));
        }
        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testDecoderConstructionFailureCompletesExceptionally(boolean readsEntity) {
        AtomicReference<CompletionStage<WebClientServiceResponse>> completion = new AtomicReference<>();
        IllegalStateException decoderFailure = new IllegalStateException("Cannot initialize response decoder");
        Http1Client client = Http1Client.builder()
                .contentEncoding(ContentEncodingContext.builder()
                                         .addContentEncoding(new TestContentEncoding("broken", network -> {
                                             if (readsEntity) {
                                                 try {
                                                     network.readAllBytes();
                                                 } catch (IOException e) {
                                                     throw new UncheckedIOException(e);
                                                 }
                                             }
                                             throw decoderFailure;
                                         }))
                                         .build())
                .addService((chain, request) -> {
                    completion.set(request.whenComplete());
                    return chain.proceed(request);
                })
                .build();
        String rawResponse = "HTTP/1.1 200 OK\r\n"
                + "Content-Length: 2\r\n"
                + "Content-Encoding: broken\r\n\r\nOK";
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(rawResponse);

        IllegalStateException requestFailure = assertThrows(IllegalStateException.class,
                                                             () -> client.get("http://localhost:" + dummyPort + "/test")
                                                                     .connection(connection)
                                                                     .request());
        var future = completion.get().toCompletableFuture();
        assertThat("Request completion after decoder construction fails", future.isCompletedExceptionally(), is(true));
        CompletionException completionFailure = assertThrows(CompletionException.class, future::join);

        assertThat(requestFailure, sameInstance(decoderFailure));
        assertThat(completionFailure.getCause(), sameInstance(decoderFailure));
        assertThat(connection.releaseCount(), is(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "00", "0;ext=value"})
    void testFullyReadDeflateChunkedResponseReleasesConnection(String finalChunk) {
        Http1Client client = Http1Client.builder()
                .contentEncoding(ContentEncodingContext.builder()
                                         .addContentEncoding(new TestContentEncoding("deflate", InflaterInputStream::new))
                                         .build())
                .build();
        byte[] encodedEntity = deflate("OK");
        String rawResponse = chunkedDeflateResponse(encodedEntity, finalChunk + "\r\n\r\n");
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(rawResponse);

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.entity().as(String.class), is("OK"));
        }

        assertThat(connection.closeCount(), is(0));
        assertThat(connection.releaseCount(), is(1));
    }

    @Test
    void testFullyReadDeflateChunkedResponseWithFragmentedFinalChunkReleasesConnection() {
        Http1Client client = Http1Client.builder()
                .contentEncoding(ContentEncodingContext.builder()
                                         .addContentEncoding(new TestContentEncoding("deflate", InflaterInputStream::new))
                                         .build())
                .build();
        byte[] encodedEntity = deflate("OK");
        String finalChunk = "0\r\n\r\n";
        String rawResponse = chunkedDeflateResponse(encodedEntity, finalChunk);
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(rawResponse,
                                                                              rawResponse.length() - finalChunk.length());

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.entity().as(String.class), is("OK"));
        }

        assertThat(connection.closeCount(), is(0));
        assertThat(connection.releaseCount(), is(1));
    }

    @Test
    void testFullyReadDeflateChunkedResponsePreservesTrailers() {
        Http1Client client = Http1Client.builder()
                .contentEncoding(ContentEncodingContext.builder()
                                         .addContentEncoding(new TestContentEncoding("deflate", InflaterInputStream::new))
                                         .build())
                .build();
        byte[] encodedEntity = deflate("OK");
        String rawResponse = "HTTP/1.1 200 OK\r\n"
                + "Transfer-Encoding: chunked\r\n"
                + "Content-Encoding: deflate\r\n"
                + "Trailer: X-Test\r\n"
                + "\r\n"
                + Integer.toHexString(encodedEntity.length) + "\r\n"
                + new String(encodedEntity, StandardCharsets.ISO_8859_1)
                + "\r\n"
                + "0\r\n"
                + "X-Test: value\r\n"
                + "\r\n";
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(rawResponse) {
            @Override
            public DataReader reader() {
                if (closeCount() > 0) {
                    throw new IllegalStateException("Connection is closed");
                }
                return super.reader();
            }
        };

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.entity().as(String.class), is("OK"));
            assertThat(response.trailers(), hasHeader(HeaderNames.create("X-Test"), "value"));
        }

        assertThat(connection.closeCount(), is(0));
        assertThat(connection.releaseCount(), is(1));
    }

    @Test
    void testInvalidDeflateChunkedTrailersCloseConnection() {
        Http1Client client = Http1Client.builder()
                .contentEncoding(ContentEncodingContext.builder()
                                         .addContentEncoding(new TestContentEncoding("deflate", InflaterInputStream::new))
                                         .build())
                .build();
        byte[] encodedEntity = deflate("OK");
        String rawResponse = "HTTP/1.1 200 OK\r\n"
                + "Transfer-Encoding: chunked\r\n"
                + "Content-Encoding: deflate\r\n"
                + "Trailer: X-Test\r\n"
                + "\r\n"
                + Integer.toHexString(encodedEntity.length) + "\r\n"
                + new String(encodedEntity, StandardCharsets.ISO_8859_1)
                + "\r\n"
                + "0\r\n"
                + "invalid trailer\r\n"
                + "\r\n";
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(rawResponse);
        Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request();

        try {
            assertThrows(RuntimeException.class, () -> response.entity().as(String.class));
            assertThat(connection.closeCount(), is(1));
            assertThat(connection.releaseCount(), is(0));
        } finally {
            response.close();
        }
    }

    @Test
    void testDeflateChunkedTrailersWithSurplusCloseConnection() {
        Http1Client client = Http1Client.builder()
                .contentEncoding(ContentEncodingContext.builder()
                                         .addContentEncoding(new TestContentEncoding("deflate", InflaterInputStream::new))
                                         .build())
                .build();
        byte[] encodedEntity = deflate("OK");
        String rawResponse = "HTTP/1.1 200 OK\r\n"
                + "Transfer-Encoding: chunked\r\n"
                + "Content-Encoding: deflate\r\n"
                + "Trailer: X-Test\r\n"
                + "\r\n"
                + Integer.toHexString(encodedEntity.length) + "\r\n"
                + new String(encodedEntity, StandardCharsets.ISO_8859_1)
                + "\r\n"
                + "0\r\n"
                + "X-Test: value\r\n"
                + "\r\n"
                + "surplus";
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(rawResponse);

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                                                         () -> response.entity().as(String.class));
            assertThat(failure.getMessage(), is("Unexpected data after response trailers"));
        }

        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @Test
    void testIncompleteDeflateChunkedResponseFails() {
        Http1Client client = Http1Client.builder()
                .contentEncoding(ContentEncodingContext.builder()
                                         .addContentEncoding(new TestContentEncoding("deflate", InflaterInputStream::new))
                                         .build())
                .build();
        byte[] encodedEntity = deflate("OK");
        String rawResponse = chunkedDeflateResponse(encodedEntity, "");
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(rawResponse, null, true);

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                                                         () -> response.entity().as(String.class));
            assertThat(failure.getMessage(), is("HTTP response chunked transfer coding is incomplete"));
        }

        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1\r\nX\r\n0\r\n\r\n", "invalid\r\n", "0\r\n\rX"})
    void testInvalidDeflateChunkedCompletionFails(String remainingFraming) {
        Http1Client client = Http1Client.builder()
                .contentEncoding(ContentEncodingContext.builder()
                                         .addContentEncoding(new TestContentEncoding("deflate", InflaterInputStream::new))
                                         .build())
                .build();
        byte[] encodedEntity = deflate("OK");
        String rawResponse = chunkedDeflateResponse(encodedEntity, remainingFraming);
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(rawResponse);

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                                                         () -> response.entity().as(String.class));
            assertThat(failure.getMessage(), is("HTTP response chunked transfer coding is incomplete"));
        }

        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @Test
    void testFullyReadDeflateChunkedResponseWithSurplusClosesConnection() {
        Http1Client client = Http1Client.builder()
                .contentEncoding(ContentEncodingContext.builder()
                                         .addContentEncoding(new TestContentEncoding("deflate", InflaterInputStream::new))
                                         .build())
                .build();
        byte[] encodedEntity = deflate("OK");
        String rawResponse = chunkedDeflateResponse(encodedEntity, "0\r\n\r\nsurplus");
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(rawResponse);

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            assertThat(response.entity().as(String.class), is("OK"));
        }

        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @Test
    void testInvalidChunkDataDelimiterPreservesFailureOnEntityClose() {
        String rawResponse = "HTTP/1.1 200 OK\r\n"
                + "Transfer-Encoding: chunked\r\n"
                + "\r\n"
                + "2\r\n"
                + "OK\rX"
                + "0\r\n\r\n";
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(rawResponse);

        try (Http1ClientResponse response = client.get("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .request()) {
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                                                         () -> response.entity().as(String.class));
            assertThat(failure.getMessage(), is("HTTP response chunk data is not followed by CRLF"));
        }

        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @Test
    void testMalformedReasonPhraseBeforeContinueClosesConnection() {
        String rawContinueResponse = "HTTP/1.1 100 unsafe\u0000value\r\n\r\n";
        String rawResponse = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n";
        Http1Client expectContinueClient = Http1Client.builder()
                .sendExpectContinue(true)
                .build();
        Http1ClientRequest request = expectContinueClient.put("http://localhost:" + dummyPort + "/test");
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(rawResponse, rawContinueResponse);
        request.connection(connection);

        IllegalStateException exception = assertThrows(IllegalStateException.class,
                                                        () -> getHttp1ClientResponseFromOutputStream(request,
                                                                                                     new String[] {"OK"}));

        assertThat(exception.getMessage(), is("HTTP response contained an invalid reason phrase"));
        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @Test
    void testInterimResponseBeforeContinueIsSkipped() {
        String rawContinueResponse = "HTTP/1.1 103 Early Hints\r\n"
                + "Link: </style.css>; rel=preload\r\n"
                + "\r\n"
                + "HTTP/1.1 100 Continue\r\n"
                + "\r\n";
        String rawResponse = "HTTP/1.1 200 OK\r\n"
                + "Content-Length: 2\r\n"
                + "\r\n"
                + "OK";
        Http1Client expectContinueClient = Http1Client.builder()
                .sendExpectContinue(true)
                .build();
        Http1ClientRequest request = expectContinueClient.put("http://localhost:" + dummyPort + "/test");
        request.connection(new FakeHttp1ClientConnection(rawResponse, rawContinueResponse));

        Http1ClientResponse response = getHttp1ClientResponseFromOutputStream(request, new String[] {"OK"});

        assertThat(response.status(), is(Status.OK_200));
        assertThat(response.entity().as(String.class), is("OK"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void uploadFailureAfterContinueReturnsBufferedRejection(boolean fixedLength) {
        var connection = new FailedUploadConnection("HTTP/1.1 100 Continue\r\n\r\n"
                                                           + "HTTP/1.1 413 Content Too Large\r\nContent-Length: 4\r\n\r\nstop");
        Http1ClientRequest request = connection.upload();
        if (fixedLength) {
            request.header(HeaderNames.CONTENT_LENGTH, "16384");
        }
        try (var response = request.outputStream(output -> {
            try (output) {
                output.write(new byte[16384]);
            }
        })) {
            assertThat(response.status().code(), is(413));
            assertThat(response.entity().as(String.class), is("stop"));
        }
        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @Test
    void uploadFailureAfterContinueReturnsSplitRejectionOnClose() {
        var connection = new FailedUploadConnection("HTTP/1.1 100 Continue\r\n\r\n",
                                                    "HTTP/1.1 103 Early Hints\r\n\r\nHTTP/1.1 503 Service Unavailable\r\n",
                                                    "Content-Length: 4\r\n\r\nstop");
        var request = connection.upload().readTimeout(Duration.ofSeconds(3));
        try (var response = request.outputStream(OutputStream::close)) {
            assertThat(response.status(), is(Status.SERVICE_UNAVAILABLE_503));
            assertThat(response.entity().as(String.class), is("stop"));
            assertThat(connection.timeout, is(Duration.ofSeconds(3)));
        }
        assertThat(connection.events, is(List.of("stream:COMPLETED", "close")));
        assertThat(connection.closeCount(), is(1));
        assertThat(connection.releaseCount(), is(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "HTTP/1.1 403 Forbidden\r\n", "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n",
                            "HTTP/1.1 307 Temporary Redirect\r\nLocation: /retry\r\nContent-Length: 0\r\n\r\n"})
    void uploadFailureAfterContinuePreservesWriteFailureWithoutRejection(String response) {
        var connection = new FailedUploadConnection("HTTP/1.1 100 Continue\r\n\r\n" + response);
        var failure = assertThrows(UncheckedIOException.class,
                                   () -> connection.upload().outputStream(output -> output.write(1)));
        assertThat(failure, sameInstance(connection.writeFailure));
        assertThat(connection.releaseCount(), is(0));
    }

    @Test
    void uploadFailureAfterContinuePreservesHandlerFailure() {
        var connection = new FailedUploadConnection("HTTP/1.1 100 Continue\r\n\r\n"
                                                           + "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n");
        var handlerFailure = new UncheckedIOException(new IOException("Cannot read upload source"));
        var failure = assertThrows(UncheckedIOException.class, () -> connection.upload().outputStream(output -> {
            try (output) {
                throw handlerFailure;
            }
        }));
        assertThat(failure, sameInstance(handlerFailure));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "HTTP/1.1 503 Service Unavailable\r\nContent-Length: "})
    void uploadFailureAfterContinueStopsBlockedReadWithoutSocketTimeout(String partialHead) {
        var connection = new FailedUploadConnection("HTTP/1.1 100 Continue\r\n\r\n" + partialHead);
        connection.waitForClose = true;
        // The recovery cap must expire before the test's safety timeout even with a long Continue timeout.
        var request = connection.upload().readContinueTimeout(Duration.ofSeconds(30)).readTimeout(Duration.ZERO);

        var failure = assertThrows(UncheckedIOException.class, () -> request.outputStream(OutputStream::close));

        assertThat(failure, sameInstance(connection.writeFailure));
        assertThat(connection.closed.getCount(), is(0L));
        assertThat(connection.events, is(List.of("connection:TIMEOUT", "stream:ERROR", "close")));
        assertThat(connection.releaseCount(), is(0));
    }

    @Test
    void uploadFailureAfterContinueReportsReadFailureBeforeClose() {
        var connection = new FailedUploadConnection("HTTP/1.1 100 Continue\r\n\r\n");
        connection.readFailure = new UncheckedIOException(new IOException("Response read failed"));

        var failure = assertThrows(UncheckedIOException.class,
                                   () -> connection.upload().outputStream(OutputStream::close));

        assertThat(failure, sameInstance(connection.writeFailure));
        assertThat(failure.getSuppressed().length, is(1));
        assertThat(failure.getSuppressed()[0], sameInstance(connection.readFailure));
        assertThat(connection.events, is(List.of("connection:ERROR", "stream:ERROR", "close")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void uploadFailureAfterContinueDeadlineWinsConcurrentRead(boolean readFails) throws InterruptedException {
        var connection = new FailedUploadConnection("HTTP/1.1 100 Continue\r\n\r\n",
                                                    "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\n\r\n");
        connection.finishReadAtDeadline = true;
        if (readFails) {
            connection.readFailure = new UncheckedIOException(new IOException("Concurrent read failed"));
        }
        var request = connection.upload().readContinueTimeout(Duration.ofMillis(100)).readTimeout(Duration.ZERO);

        var failure = assertThrows(UncheckedIOException.class, () -> request.outputStream(OutputStream::close));

        assertThat(failure, sameInstance(connection.writeFailure));
        assertThat(failure.getSuppressed().length, is(1));
        Throwable timeout = failure.getSuppressed()[0];
        assertThat(timeout.getCause(), instanceOf(SocketTimeoutException.class));
        assertThat(timeout.getSuppressed().length, is(readFails ? 1 : 0));
        if (readFails) {
            assertThat(timeout.getSuppressed()[0], sameInstance(connection.readFailure));
        }
        assertThat(connection.events.contains("stream:ERROR"), is(true));
        assertThat(connection.closed.await(5, TimeUnit.SECONDS), is(true));
        assertThat(connection.events, is(List.of("connection:TIMEOUT", "stream:ERROR", "close")));
    }

    @Test
    void continueTimeoutDoesNotEnableUploadRecovery() {
        var connection = new FailedUploadConnection("", "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n");
        var failure = assertThrows(UncheckedIOException.class, () -> connection.upload().outputStream(OutputStream::close));
        assertThat(failure, sameInstance(connection.writeFailure));
    }

    @Test
    void testExpectContinueHeaderTimeoutFailsRequest() {
        String rawContinueResponse = "HTTP/1.1 417 Expectation Failed\r\n";
        Http1Client expectContinueClient = Http1Client.builder()
                .sendExpectContinue(true)
                .build();
        Http1ClientRequest request = expectContinueClient.put("http://localhost:" + dummyPort + "/test");
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection(null, rawContinueResponse, true);
        request.connection(connection);

        UncheckedIOException exception = assertThrows(UncheckedIOException.class,
                                                       () -> getHttp1ClientResponseFromOutputStream(request,
                                                                                                   new String[] {"body"}));

        assertThat(exception.getCause(), instanceOf(SocketTimeoutException.class));
        assertThat(connection.closeCount(), is(1));
    }

    @Test
    void testChunk() {
        String[] requestEntityParts = {"First", "Second", "Third"};

        Http1ClientRequest request = getHttp1ClientRequest(Method.PUT, "/test");
        request.connection(new FakeHttp1ClientConnection());
        Http1ClientResponse response = getHttp1ClientResponseFromOutputStream(request, requestEntityParts);

        validateChunkTransfer(response, true, NO_CONTENT_LENGTH, String.join("", requestEntityParts));
    }

    @Test
    void testNoChunk() {
        String[] requestEntityParts = {"First"};
        long contentLength = requestEntityParts[0].length();

        Http1ClientRequest request = getHttp1ClientRequest(Method.PUT, "/test")
                .header(HeaderNames.CONTENT_LENGTH, String.valueOf(contentLength));
        request.connection(new FakeHttp1ClientConnection());
        Http1ClientResponse response = getHttp1ClientResponseFromOutputStream(request, requestEntityParts);

        validateChunkTransfer(response, false, contentLength, requestEntityParts[0]);
    }

    @Test
    void testForcedChunkNoContentLength() {
        String[] requestEntityParts = {"First"};

        Http1ClientRequest request = getHttp1ClientRequest(Method.PUT, "/test");
        request.connection(new FakeHttp1ClientConnection());
        Http1ClientResponse response = getHttp1ClientResponseFromOutputStream(request, requestEntityParts);

        validateChunkTransfer(response, true, NO_CONTENT_LENGTH, requestEntityParts[0]);
    }

    @Test
    void testForcedChunkTransferEncodingChunked() {
        String[] requestEntityParts = {"First"};

        Http1ClientRequest request = getHttp1ClientRequest(Method.PUT, "/test")
                .header(HeaderValues.TRANSFER_ENCODING_CHUNKED);
        request.connection(new FakeHttp1ClientConnection());
        Http1ClientResponse response = getHttp1ClientResponseFromOutputStream(request, requestEntityParts);

        validateChunkTransfer(response, true, NO_CONTENT_LENGTH, requestEntityParts[0]);
    }

    @Test
    void testExpect100() {
        LogConfig.configureRuntime();
        String[] requestEntityParts = {"First", "Second", "Third"};

        Http1Client client = Http1Client.builder()
                .sendExpectContinue(true)
                .build();
        Http1ClientRequest request = client.put("http://localhost:" + dummyPort + "/test");
        request.connection(new FakeHttp1ClientConnection());

        Http1ClientResponse response = getHttp1ClientResponseFromOutputStream(request, requestEntityParts);

        validateChunkTransfer(response, true, NO_CONTENT_LENGTH, String.join("", requestEntityParts));
        assertThat(response.headers(), hasHeader(REQ_EXPECT_100_HEADER_NAME));
    }

    @ParameterizedTest(name = "HEAD response: {0}")
    @ValueSource(booleans = {false, true})
    void testUpgradeRequiredEntityDoesNotContaminateConnection(boolean head) throws Exception {
        try (UpgradeRequiredServer server = UpgradeRequiredServer.start(head)) {
            Http1Client testClient = Http1Client.builder()
                    .baseUri(server.uri())
                    .readTimeout(Duration.ofSeconds(5))
                    .build();
            try {
                try (Http1ClientResponse response = testClient.method(head ? Method.HEAD : Method.GET)
                        .uri("/upgrade")
                        .request()) {
                    assertThat(response.status(), is(Status.UPGRADE_REQUIRED_426));
                    if (head) {
                        assertThat(response.entity().hasEntity(), is(false));
                    } else {
                        assertThat(response.entity().inputStream().readAllBytes(),
                                   is("upgrade".getBytes(StandardCharsets.UTF_8)));
                    }
                }
                try (Http1ClientResponse response = testClient.get("/next").request()) {
                    assertThat(response.status(), is(Status.OK_200));
                    assertThat(response.entity().inputStream().readAllBytes(), is("ok".getBytes(StandardCharsets.UTF_8)));
                }
                server.awaitCompletion();
            } finally {
                testClient.closeResource();
            }
        }
    }

    // validates that HEAD is not allowed with entity payload
    @Test
    void testHeadMethod() {
        String url = "http://localhost:" + dummyPort + "/test";
        ClientConnection http1ClientConnection = new FakeHttp1ClientConnection();
        assertThrows(IllegalArgumentException.class, () ->
                client.head(url).connection(http1ClientConnection).submit("Foo Bar"));
        assertThrows(IllegalArgumentException.class, () ->
                client.head(url).connection(http1ClientConnection).outputStream(it -> {
                    it.write("Foo Bar".getBytes(StandardCharsets.UTF_8));
                    it.close();
                }));
        client.head(url).connection(http1ClientConnection).request();
        http1ClientConnection.closeResource();
    }

    @Test
    void testSkipUrlEncoding() {
        //Fill with chars which should be encoded
        Http1ClientRequest request = getHttp1ClientRequest(Method.PUT, "/ěščžř")
                .queryParam("specialChar+", "someValue,").fragment("someFragment,");
        URI uri = request.resolvedUri().toUri();
        assertThat(uri.getRawPath(), is("/%C4%9B%C5%A1%C4%8D%C5%BE%C5%99"));
        assertThat(uri.getRawQuery(), is("specialChar%2B=someValue%2C"));
        assertThat(uri.getRawFragment(), is("someFragment%2C"));

        request = request.skipUriEncoding(true);
        uri = request.resolvedUri().toUri();
        assertThat(uri.getRawPath(), is("/ěščžř"));
        assertThat(uri.getRawQuery(), is("specialChar+=someValue,"));
        assertThat(uri.getRawFragment(), is("someFragment,"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testUnderscoreHostPreservesRequestAuthority(boolean explicitHost) throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        String requestBody = "underscore-host-body";
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
             ServerSocket server = new ServerSocket(0, 1, loopback)) {
            server.setSoTimeout(5_000);
            String authority = "a_1.example.com:" + server.getLocalPort();
            CompletableFuture<String> receivedRequest = CompletableFuture.supplyAsync(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(5_000);
                    InputStream inputStream = socket.getInputStream();
                    StringBuilder request = new StringBuilder();
                    String line;
                    do {
                        line = readLine(inputStream);
                        request.append(line).append("\r\n");
                    } while (!line.isEmpty());
                    request.append(new String(inputStream.readNBytes(requestBody.length()), StandardCharsets.UTF_8));
                    socket.getOutputStream().write(("HTTP/1.1 200 OK\r\n"
                            + "Connection: close\r\n"
                            + "Content-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().flush();
                    return request.toString();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }, executor);
            Http1Client testClient = Http1Client.builder()
                    .dnsResolver((hostname, _) -> {
                        assertThat(hostname, is("a_1.example.com"));
                        return loopback;
                    })
                    .connectTimeout(Duration.ofSeconds(5))
                    .readTimeout(Duration.ofSeconds(5))
                    .sendExpectContinue(false)
                    .proxy(Proxy.noProxy())
                    .build();
            try {
                var clientRequest = testClient.post("http://" + authority + "/foo");
                if (explicitHost) {
                    clientRequest.headers().set(HeaderNames.HOST, authority);
                }
                try (Http1ClientResponse response = clientRequest.submit(requestBody)) {
                    assertThat(response.status(), is(Status.OK_200));
                }
                String request = receivedRequest.get(5, TimeUnit.SECONDS);
                assertThat(request, startsWith("POST /foo HTTP/1.1\r\n"));
                assertThat(request.toLowerCase(Locale.ROOT), containsString("\r\nhost: " + authority + "\r\n"));
                assertThat(request, endsWith("\r\n\r\n" + requestBody));
            } finally {
                testClient.closeResource();
            }
        }
    }

    @ParameterizedTest
    @MethodSource("relativeUris")
    void testRelativeUris(ProxyConfiguration proxyConfig,
                          RelativeUrisValue relativeUris,
                          boolean outputStream,
                          String requestUri,
                          String expectedUriStart) {
        Proxy proxy = null;
        switch (proxyConfig) {
        case UNSET -> {
        } // proxy is already initialized to null which is the goal of this condition, so no-op
        case NO_PROXY -> proxy = Proxy.noProxy();
        case HTTP -> proxy = createHttpProxyBuilder().build();
        case HTTP_SET_NO_PROXY_HOST -> proxy = createHttpProxyBuilder().addNoProxy(TARGET_HOST).build();
        case SYSTEM_UNSET -> proxy = Proxy.create();
        case SYSTEM_SET_PROXY -> {
            proxy = Proxy.create();
            System.setProperty("http.proxyHost", PROXY_HOST);
            System.setProperty("http.proxyPort", PROXY_PORT);
        }
        case SYSTEM_SET_PROXY_AND_NON_PROXY_HOST -> {
            proxy = Proxy.create();
            System.setProperty("http.proxyHost", PROXY_HOST);
            System.setProperty("http.proxyPort", PROXY_PORT);
            System.setProperty("http.nonProxyHosts", "localhost|127.0.0.1|10.*.*.*|*.example.com|etc|" + TARGET_HOST);
        }
        }

        Http1Client client;
        switch (relativeUris) {
        case TRUE -> client = Http1Client.builder().relativeUris(true).build();
        case FALSE -> client = Http1Client.builder().relativeUris(false).build();
        default -> client = Http1Client.create();   // Don't set relativeUris and accept whatever is the default
        }
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection();
        Http1ClientRequest request = proxy != null ? client.put(requestUri).proxy(proxy) : client.put(requestUri);
        request.connection(connection);
        HttpClientResponse response = outputStream
                ? getHttp1ClientResponseFromOutputStream(request, new String[] {"Sending Something"})
                : request.submit("Sending Something");

        assertThat(response.status(), is(Status.OK_200));
        StringTokenizer st = new StringTokenizer(connection.getPrologue(), " ");
        // skip method part
        st.nextToken();
        // Validate URI part
        assertThat(st.nextToken(), startsWith(expectedUriStart));
        boolean expectedProxyConnection = proxyConfig == ProxyConfiguration.HTTP
                || proxyConfig == ProxyConfiguration.SYSTEM_SET_PROXY;
        assertThat(connection.proxyConnectionHeader, is(expectedProxyConnection));

        // Clear proxy system properties that were set
        switch (proxyConfig) {
        case SYSTEM_SET_PROXY -> {
            System.clearProperty("http.proxyHost");
            System.clearProperty("http.proxyPort");
        }
        case SYSTEM_SET_PROXY_AND_NON_PROXY_HOST -> {
            System.clearProperty("http.proxyHost");
            System.clearProperty("http.proxyPort");
            System.clearProperty("http.nonProxyHosts");
        }
        }
    }

    @Test
    void testUnixDomainSocketUsesRelativeUriAndNoProxyConnectionHeader(@TempDir Path tempDir) throws Exception {
        UnixDomainSocketAddress address = UnixDomainSocketAddress.of(tempDir.resolve("helidon-http1-test.sock"));
        WebClient webClient = WebClient.builder()
                .shareConnectionCache(false)
                .protocolPreference(List.of(Http1Client.PROTOCOL_ID))
                .build();
        try (RawHttp1CaptureServer server = RawHttp1CaptureServer.start(address)) {
            HttpClientRequest request = webClient.put("http://" + TARGET_HOST + ":1111" + TARGET_URI_PATH)
                    .address(address)
                    .proxy(createHttpProxyBuilder().build());

            try (HttpClientResponse response = request.submit("Sending Something")) {
                CapturedHttp1Request capturedRequest = server.awaitRequest();

                assertThat(response.status(), is(Status.OK_200));
                StringTokenizer st = new StringTokenizer(capturedRequest.prologue(), " ");
                st.nextToken();
                assertThat(st.nextToken(), is(TARGET_URI_PATH));
                assertThat(capturedRequest.hasHeader("Proxy-Connection"), is(false));
            }
        } finally {
            webClient.closeResource();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testInvalidHeaderClosesAcquiredConnection(boolean outputStream) throws Exception {
        try (ConnectionCloseServer server = ConnectionCloseServer.start()) {
            Http1Client testClient = Http1Client.builder()
                    .connectionCacheSize(1)
                    .build();
            try {
                Http1ClientRequest request = testClient.put(server.uri())
                        .header(HeaderNames.create("X-Test"), "\u0100");

                assertThrows(IllegalArgumentException.class, () -> {
                    if (outputStream) {
                        request.outputStream(OutputStream::close);
                    } else {
                        request.submit("test");
                    }
                });
                assertThat(server.awaitFirstConnectionClose(), is(true));

                try (Http1ClientResponse response = testClient.get(server.uri()).request()) {
                    assertThat(response.status(), is(Status.OK_200));
                }
                server.awaitCompletion();
            } finally {
                testClient.closeResource();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testInvalidHeaderDoesNotCloseExplicitConnection(boolean outputStream) {
        FakeHttp1ClientConnection connection = new FakeHttp1ClientConnection();
        Http1ClientRequest request = client.put("http://localhost:" + dummyPort + "/test")
                .connection(connection)
                .header(HeaderNames.create("X-Test"), "\u0100");

        assertThrows(IllegalArgumentException.class, () -> {
            if (outputStream) {
                request.outputStream(OutputStream::close);
            } else {
                request.submit("test");
            }
        });
        assertThat(connection.closeCount(), is(0));
        assertThat(connection.releaseCount(), is(0));
    }

    @ParameterizedTest
    @MethodSource("headerValues")
    void testHeaderValues(List<String> headerValues, boolean expectsValid) {
        Http1Client clientValidateRequestHeaders = Http1Client.builder()
                .protocolConfig(it -> {
                    it.validateRequestHeaders(true);
                    it.validateResponseHeaders(false);
                })
                .build();
        Http1ClientRequest request = clientValidateRequestHeaders.get("http://localhost:" + dummyPort + "/test");
        request.header(HeaderValues.create("HeaderName", headerValues));
        request.connection(new FakeHttp1ClientConnection());
        if (expectsValid) {
            HttpClientResponse response = request.request();
            assertThat(response.status(), is(Status.OK_200));
        } else {
            assertThrows(IllegalArgumentException.class, () -> request.request());
        }
    }

    @ParameterizedTest
    @MethodSource("headers")
    void testHeaders(Header header, boolean expectsValid) {
        Http1Client clientValidateRequestHeaders = Http1Client.builder()
                .protocolConfig(it -> {
                    it.validateRequestHeaders(true);
                    it.validateResponseHeaders(false);
                })
                .build();
        Http1ClientRequest request = clientValidateRequestHeaders.get("http://localhost:" + dummyPort + "/test");
        request.connection(new FakeHttp1ClientConnection());
        request.header(header);
        if (expectsValid) {
            HttpClientResponse response = request.request();
            assertThat(response.status(), is(Status.OK_200));
        } else {
            assertThrows(IllegalArgumentException.class, () -> request.request());
        }
    }

    @ParameterizedTest
    @MethodSource("headers")
    void testDisableHeaderValidation(Header header, boolean expectsValid) {
        Http1Client clientWithDisabledHeaderValidation = Http1Client.builder()
                .protocolConfig(it -> {
                    it.validateRequestHeaders(false);
                    it.validateResponseHeaders(false);
                })
                .build();
        Http1ClientRequest request = clientWithDisabledHeaderValidation.put("http://localhost:" + dummyPort + "/test");
        request.header(header);
        request.connection(new FakeHttp1ClientConnection());
        HttpClientResponse response = request.submit("Sending Something");
        if (expectsValid) {
            assertThat(response.status(), is(Status.OK_200));
        } else {
            assertThat(response.status(), is(Status.BAD_REQUEST_400));
        }
    }

    @ParameterizedTest
    @MethodSource("responseHeaders")
    void testHeadersFromResponse(String headerName, String headerValue, boolean expectsValid) {
        Http1Client clientValidateResponseHeaders = Http1Client.builder()
                .protocolConfig(it -> {
                    it.validateRequestHeaders(false);
                    it.validateResponseHeaders(true);
                })
                .build();
        Http1ClientRequest request = clientValidateResponseHeaders.get("http://localhost:" + dummyPort + BAD_HEADER_PATH);
        request.connection(new FakeHttp1ClientConnection());
        String headerNameAndValue = headerName + HEADER_NAME_VALUE_DELIMETER + headerValue;
        if (expectsValid) {
            HttpClientResponse response = request.submit(headerNameAndValue);
            assertThat(response.status(), is(Status.OK_200));
            String responseHeaderValue = response.headers().get(HeaderNames.create(headerName)).values();
            assertThat(responseHeaderValue, is(headerValue.trim()));
        } else {
            assertThrows(IllegalArgumentException.class, () -> request.submit(headerNameAndValue));
        }
    }

    @ParameterizedTest
    @MethodSource("responseHeadersForDisabledValidation")
    void testDisableValidationForHeadersFromResponse(String headerName, String headerValue) {
        Http1Client clientWithNoHeaderValidation = Http1Client.builder()
                .protocolConfig(it -> {
                    it.validateRequestHeaders(false);
                    it.validateResponseHeaders(false);
                })
                .build();
        Http1ClientRequest request = clientWithNoHeaderValidation.put("http://localhost:" + dummyPort + BAD_HEADER_PATH);
        request.connection(new FakeHttp1ClientConnection());
        Http1ClientResponse response = request.submit(headerName + HEADER_NAME_VALUE_DELIMETER + headerValue);
        assertThat(response.status(), is(Status.OK_200));
        String responseHeaderValue = response.headers().get(HeaderNames.create(headerName)).values();
        assertThat(responseHeaderValue, is(headerValue.trim()));
    }

    private static String readLine(InputStream inputStream) throws IOException {
        StringBuilder line = new StringBuilder();
        while (true) {
            int next = inputStream.read();
            if (next == -1) {
                throw new IllegalStateException("HTTP/1 line was incomplete");
            }
            if (next == '\r') {
                if (inputStream.read() != '\n') {
                    throw new IllegalStateException("HTTP/1 line had an invalid delimiter");
                }
                return line.toString();
            }
            line.append((char) next);
        }
    }

    private static Stream<Integer> nonPositiveHeaderSizes() {
        return Stream.of(0, -1, Integer.MIN_VALUE);
    }

    @SuppressWarnings("deprecation")
    private static Http1ClientProtocolConfig customProtocolConfig(int maxHeaderSize) {
        return new Http1ClientProtocolConfig() {
            @Override
            public String name() {
                return "custom";
            }

            @Override
            public boolean defaultKeepAlive() {
                return true;
            }

            @Override
            public int maxHeaderSize() {
                return maxHeaderSize;
            }

            @Override
            public int maxStatusLineLength() {
                return 256;
            }
        };
    }

    private static void validateSuccessfulResponse(Http1Client client, ClientConnection connection) {
        String requestEntity = "Sending Something";
        Http1ClientRequest request = client.put("http://localhost:" + dummyPort + "/test");
        if (connection != null) {
            request.connection(connection);
        }
        Http1ClientResponse response = request.submit(requestEntity);

        assertThat(response.status(), is(Status.OK_200));
        assertThat(response.entity().as(String.class), is(requestEntity));
    }

    private static void validateFailedResponse(Http1Client client, ClientConnection connection, String errorMessage) {
        String requestEntity = "Sending Something";
        Http1ClientRequest request = client.put("http://localhost:" + dummyPort + "/test");
        if (connection != null) {
            request.connection(connection);
        }
        IllegalStateException ie = assertThrows(IllegalStateException.class, () -> request.submit(requestEntity));
        if (errorMessage != null) {
            assertThat(ie.getMessage(), containsString(errorMessage));
        }
    }

    private static void validateChunkTransfer(Http1ClientResponse response, boolean chunked, long contentLength, String entity) {
        assertThat(response.status(), is(Status.OK_200));
        if (contentLength == NO_CONTENT_LENGTH) {
            assertThat(response.headers(), noHeader(REQ_CONTENT_LENGTH_HEADER_NAME));
        } else {
            assertThat(response.headers(), hasHeader(REQ_CONTENT_LENGTH_HEADER_NAME, String.valueOf(contentLength)));
        }
        if (chunked) {
            assertThat(response.headers(), hasHeader(REQ_CHUNKED_HEADER));
        } else {
            assertThat(response.headers(), noHeader(REQ_CHUNKED_HEADER.headerName()));
        }
        String responseEntity = response.entity().as(String.class);
        assertThat(responseEntity, is(entity));
    }

    private static Http1ClientRequest getHttp1ClientRequest(Method method, String uriPath) {
        return client.method(method).uri("http://localhost:" + dummyPort + uriPath);
    }

    private static Http1ClientResponse getHttp1ClientResponseFromOutputStream(Http1ClientRequest request,
                                                                              String[] requestEntityParts) {
        Http1ClientResponse response = request.outputStream(it -> {
            for (String r : requestEntityParts) {
                it.write(r.getBytes(StandardCharsets.UTF_8));
            }
            it.close();
        });
        return response;
    }

    private static Proxy.Builder createHttpProxyBuilder() {
        return Proxy.builder()
                .type(Proxy.ProxyType.HTTP)
                .host(PROXY_HOST)
                .port(Integer.parseInt(PROXY_PORT));
    }

    private static Stream<Arguments> relativeUris() {
        // Request type
        boolean isOutputStream = true;
        boolean isEntity = !isOutputStream;

        return Stream.of(
                // OutputStream (chunk request)
                // Expects absolute URI
                arguments(ProxyConfiguration.HTTP, RelativeUrisValue.FALSE, isOutputStream,
                          "http://" + TARGET_HOST + TARGET_URI_PATH, "http://" + TARGET_HOST + ":80/"),
                arguments(ProxyConfiguration.HTTP, RelativeUrisValue.FALSE, isOutputStream,
                          "https://" + TARGET_HOST + TARGET_URI_PATH, "https://" + TARGET_HOST + ":443/"),
                arguments(ProxyConfiguration.HTTP, RelativeUrisValue.TRUE, isOutputStream,
                          "http://" + TARGET_HOST + ":1111/test", TARGET_URI_PATH),
                arguments(ProxyConfiguration.HTTP, RelativeUrisValue.FALSE, isOutputStream,
                          "http://" + TARGET_HOST + ":1111/test", "http://" + TARGET_HOST + ":1111/"),
                arguments(ProxyConfiguration.HTTP, RelativeUrisValue.DEFAULT, isOutputStream,
                          "http://" + TARGET_HOST + TARGET_URI_PATH, "http://" + TARGET_HOST + ":80/"),
                arguments(ProxyConfiguration.SYSTEM_SET_PROXY, RelativeUrisValue.FALSE, isOutputStream,
                          "http://" + TARGET_HOST + TARGET_URI_PATH, "http://" + TARGET_HOST + ":80/"),
                // Expects relative URI
                arguments(ProxyConfiguration.HTTP, RelativeUrisValue.TRUE, isOutputStream,
                          "http://" + TARGET_HOST + TARGET_URI_PATH, TARGET_URI_PATH),
                arguments(ProxyConfiguration.HTTP, RelativeUrisValue.TRUE, isOutputStream,
                          "https://" + TARGET_HOST + TARGET_URI_PATH, TARGET_URI_PATH),
                arguments(ProxyConfiguration.HTTP_SET_NO_PROXY_HOST, RelativeUrisValue.DEFAULT, isOutputStream,
                          "http://" + TARGET_HOST + TARGET_URI_PATH, TARGET_URI_PATH),
                arguments(ProxyConfiguration.NO_PROXY, RelativeUrisValue.DEFAULT, isOutputStream,
                          "http://" + TARGET_HOST + TARGET_URI_PATH, TARGET_URI_PATH),
                arguments(ProxyConfiguration.NO_PROXY, RelativeUrisValue.FALSE, isOutputStream,
                          "http://" + TARGET_HOST + TARGET_URI_PATH, TARGET_URI_PATH),
                arguments(ProxyConfiguration.NO_PROXY, RelativeUrisValue.DEFAULT, isOutputStream,
                          "http://" + TARGET_HOST + TARGET_URI_PATH, TARGET_URI_PATH),
                arguments(ProxyConfiguration.SYSTEM_UNSET, RelativeUrisValue.FALSE, isOutputStream,
                          "http://" + TARGET_HOST + TARGET_URI_PATH, TARGET_URI_PATH),
                arguments(ProxyConfiguration.SYSTEM_SET_PROXY_AND_NON_PROXY_HOST, RelativeUrisValue.FALSE, isOutputStream,
                          "http://" + TARGET_HOST + TARGET_URI_PATH, TARGET_URI_PATH),
                // non-OutputStream (single entity request)
                // Expects absolute URI
                arguments(ProxyConfiguration.HTTP, RelativeUrisValue.FALSE, isEntity,
                          "http://" + TARGET_HOST + TARGET_URI_PATH, "http://" + TARGET_HOST + ":80/"),
                arguments(ProxyConfiguration.HTTP, RelativeUrisValue.FALSE, isEntity,
                          "https://" + TARGET_HOST + TARGET_URI_PATH, "https://" + TARGET_HOST + ":443/"),
                arguments(ProxyConfiguration.HTTP, RelativeUrisValue.TRUE, isEntity,
                          "http://" + TARGET_HOST + ":1111/test", TARGET_URI_PATH),
                arguments(ProxyConfiguration.HTTP, RelativeUrisValue.FALSE, isEntity,
                          "http://" + TARGET_HOST + ":1111/test", "http://" + TARGET_HOST + ":1111/"),
                arguments(ProxyConfiguration.HTTP, RelativeUrisValue.DEFAULT, isEntity,
                          "http://" + TARGET_HOST + TARGET_URI_PATH, "http://" + TARGET_HOST + ":80/"),
                arguments(ProxyConfiguration.SYSTEM_SET_PROXY, RelativeUrisValue.FALSE, isEntity,
                          "http://" + TARGET_HOST + TARGET_URI_PATH, "http://" + TARGET_HOST + ":80/"),
                // Expects relative URI
                arguments(ProxyConfiguration.HTTP, RelativeUrisValue.TRUE, isEntity,
                          "http://" + TARGET_HOST + TARGET_URI_PATH, TARGET_URI_PATH),
                arguments(ProxyConfiguration.HTTP, RelativeUrisValue.TRUE, isEntity,
                          "https://" + TARGET_HOST + TARGET_URI_PATH, TARGET_URI_PATH),
                arguments(ProxyConfiguration.HTTP_SET_NO_PROXY_HOST, RelativeUrisValue.DEFAULT, isEntity,
                          "http://" + TARGET_HOST + TARGET_URI_PATH, TARGET_URI_PATH),
                arguments(ProxyConfiguration.NO_PROXY, RelativeUrisValue.DEFAULT, isEntity,
                          "http://" + TARGET_HOST + TARGET_URI_PATH, TARGET_URI_PATH),
                arguments(ProxyConfiguration.NO_PROXY, RelativeUrisValue.FALSE, isEntity,
                          "http://" + TARGET_HOST + TARGET_URI_PATH, TARGET_URI_PATH),
                arguments(ProxyConfiguration.NO_PROXY, RelativeUrisValue.DEFAULT, isEntity,
                          "http://" + TARGET_HOST + TARGET_URI_PATH, TARGET_URI_PATH),
                arguments(ProxyConfiguration.SYSTEM_UNSET, RelativeUrisValue.FALSE, isEntity,
                          "http://" + TARGET_HOST + TARGET_URI_PATH, TARGET_URI_PATH),
                arguments(ProxyConfiguration.SYSTEM_SET_PROXY_AND_NON_PROXY_HOST, RelativeUrisValue.FALSE, isEntity,
                          "http://" + TARGET_HOST + TARGET_URI_PATH, TARGET_URI_PATH)
        );
    }

    private static Stream<Arguments> noBodyStatusResponses() {
        return Stream.of(
                arguments(Status.NO_CONTENT_204),
                arguments(Status.NOT_MODIFIED_304)
        );
    }

    private static Stream<Arguments> notModifiedResponseMetadata() {
        return Stream.of(
                arguments(HeaderValues.create(HeaderNames.CONTENT_LENGTH, "4")),
                arguments(HeaderValues.TRANSFER_ENCODING_CHUNKED)
        );
    }

    private static Stream<Arguments> headerValues() {
        return Stream.of(
                // Valid header values
                arguments(Arrays.asList("Header Value"), true),
                arguments(Arrays.asList("HeaderValue1", "Header\u0080Value\u00ff2"), true),
                arguments(Arrays.asList("HeaderName1\u0009", "Header=Value2"), true),
                // Invalid header values
                arguments(Arrays.asList(" HeaderValue"), false),
                arguments(Arrays.asList("HeaderValue1", "Header\u007fValue"), false),
                arguments(Arrays.asList("HeaderValue1\r\n", "HeaderValue2"), false)
        );
    }

    private static Stream<Arguments> headers() {
        return Stream.of(
                // Valid headers
                arguments(HeaderValues.ACCEPT_RANGES_BYTES, true),
                arguments(HeaderValues.CONNECTION_KEEP_ALIVE, true),
                arguments(HeaderValues.CONTENT_TYPE_TEXT_PLAIN, true),
                arguments(HeaderValues.ACCEPT_TEXT, true),
                arguments(HeaderValues.CACHE_NO_CACHE, true),
                arguments(HeaderValues.TE_TRAILERS, true),
                arguments(HeaderValues.create("!#$Custom~%&\'*Header+^`|", "!Header\tValue~"), true),
                arguments(HeaderValues.create("Custom_0-9_a-z_A-Z_Header",
                                              "\u0080Header Value\u00ff"), true),
                // Invalid headers
                arguments(HeaderValues.create(VALID_HEADER_NAME, "H\u001ceaderValue1"), false),
                arguments(HeaderValues.create(VALID_HEADER_NAME,
                                              "HeaderValue1, Header\u007fValue"), false),
                arguments(HeaderValues.create(VALID_HEADER_NAME,
                                              "HeaderValue1\u001f, HeaderValue2"), false),
                arguments(HeaderValues.create("Header\u001aName", VALID_HEADER_VALUE), false),
                arguments(HeaderValues.create("Header\u000EName", VALID_HEADER_VALUE), false),
                arguments(HeaderValues.create("HeaderName\r\n", VALID_HEADER_VALUE), false),
                arguments(HeaderValues.create("HeaderName\u00FF\u0124", VALID_HEADER_VALUE), false),
                arguments(HeaderValues.create("(Header:Name)", VALID_HEADER_VALUE), false),
                arguments(HeaderValues.create("<Header?Name>", VALID_HEADER_VALUE), false),
                arguments(HeaderValues.create("{Header=Name}", VALID_HEADER_VALUE), false),
                arguments(HeaderValues.create("\"HeaderName\"", VALID_HEADER_VALUE), false),
                arguments(HeaderValues.create("[\\HeaderName]", VALID_HEADER_VALUE), false),
                arguments(HeaderValues.create("@Header,Name;", VALID_HEADER_VALUE), false)
        );
    }

    private static Stream<Arguments> responseHeaders() {
        return Stream.of(
                // Invalid header names
                arguments("Header\u001aName", VALID_HEADER_VALUE, false),
                arguments("Header\u000EName", VALID_HEADER_VALUE, false),
                arguments("HeaderName\r\n", VALID_HEADER_VALUE, false),
                arguments("(Header:Name)", VALID_HEADER_VALUE, false),
                arguments("<Header?Name>", VALID_HEADER_VALUE, false),
                arguments("{Header=Name}", VALID_HEADER_VALUE, false),
                arguments("\"HeaderName\"", VALID_HEADER_VALUE, false),
                arguments("[\\HeaderName]", VALID_HEADER_VALUE, false),
                arguments("@Header,Name;", VALID_HEADER_VALUE, false),
                // Valid header names
                arguments("!#$Custom~%&\'*Header+^`|", VALID_HEADER_VALUE, true),
                arguments("Custom_0-9_a-z_A-Z_Header", VALID_HEADER_VALUE, true),
                // Valid header values
                arguments(VALID_HEADER_NAME, "Header Value", true),
                arguments(VALID_HEADER_NAME, "HeaderValue1\u0009, Header=Value2", true),
                arguments(VALID_HEADER_NAME, "Header\tValue", true),
                arguments(VALID_HEADER_NAME, " Header Value ", true),
                // Invalid header values
                arguments(VALID_HEADER_NAME, "H\u001ceaderValue1", false),
                arguments(VALID_HEADER_NAME, "HeaderValue1, Header\u007fValue", false),
                arguments(VALID_HEADER_NAME, "HeaderValue1\u001f, HeaderValue2", false)
        );
    }

    private static Stream<Arguments> responseHeadersForDisabledValidation() {
        return Stream.of(
                // Invalid header names
                arguments("Header\u001aName", VALID_HEADER_VALUE, false),
                arguments("Header\u000EName", VALID_HEADER_VALUE, false),
                arguments("{Header=Name}", VALID_HEADER_VALUE, false),
                arguments("\"HeaderName\"", VALID_HEADER_VALUE, false),
                arguments("[\\HeaderName]", VALID_HEADER_VALUE, false),
                arguments("@Header,Name;", VALID_HEADER_VALUE, false),
                // Valid header names
                arguments("!#$Custom~%&\'*Header+^`|", VALID_HEADER_VALUE, true),
                arguments("Custom_0-9_a-z_A-Z_Header", VALID_HEADER_VALUE, true),
                // Valid header values
                arguments(VALID_HEADER_NAME, "Header Value", true),
                arguments(VALID_HEADER_NAME, "HeaderValue1\u0009, Header=Value2", true),
                arguments(VALID_HEADER_NAME, "Header\tValue", true),
                arguments(VALID_HEADER_NAME, " Header Value ", true),
                // Invalid header values
                arguments(VALID_HEADER_NAME, "H\u001ceaderValue1", false),
                arguments(VALID_HEADER_NAME, "HeaderValue1, Header\u007fValue", false),
                arguments(VALID_HEADER_NAME, "HeaderValue1\u001f, HeaderValue2", false)
        );
    }

    private static byte[] deflate(String value) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (var deflater = new DeflaterOutputStream(output)) {
            deflater.write(value.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return output.toByteArray();
    }

    private static String chunkedDeflateResponse(byte[] encodedEntity, String finalChunk) {
        return "HTTP/1.1 200 OK\r\n"
                + "Transfer-Encoding: chunked\r\n"
                + "Content-Encoding: deflate\r\n"
                + "\r\n"
                + Integer.toHexString(encodedEntity.length) + "\r\n"
                + new String(encodedEntity, StandardCharsets.ISO_8859_1)
                + "\r\n"
                + finalChunk;
    }

    private enum RelativeUrisValue {
        TRUE, FALSE, DEFAULT
    }

    private enum ProxyConfiguration {
        UNSET, NO_PROXY, HTTP, HTTP_SET_NO_PROXY_HOST, SYSTEM_UNSET, SYSTEM_SET_PROXY, SYSTEM_SET_PROXY_AND_NON_PROXY_HOST
    }

    private static final class TestContentEncoding implements ContentEncoding {
        private final String name;
        private final ContentDecoder decoder;

        private TestContentEncoding(String name, ContentDecoder decoder) {
            this.name = name;
            this.decoder = decoder;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String type() {
            return name;
        }

        @Override
        public Set<String> ids() {
            return Set.of(name);
        }

        @Override
        public boolean supportsEncoding() {
            return false;
        }

        @Override
        public boolean supportsDecoding() {
            return true;
        }

        @Override
        public ContentDecoder decoder() {
            return decoder;
        }

        @Override
        public ContentEncoder encoder() {
            return ContentEncoder.NO_OP;
        }
    }

    private static final class FailedUploadConnection extends FakeHttp1ClientConnection
            implements ConnectionObservationContext {
        private final List<String> events = new CopyOnWriteArrayList<>();
        private final CountDownLatch closed = new CountDownLatch(1);
        private final CountDownLatch reportingTimeout = new CountDownLatch(1);
        private final CountDownLatch readFinishing = new CountDownLatch(1);
        private final UncheckedIOException writeFailure = new UncheckedIOException(new IOException("Upload stopped"));
        private final DataReader reader;
        private final DataWriter writer = SocketWriter.create(new FakeSocket() {
            private int writes;

            @Override
            public void write(BufferData buffer) {
                if (++writes == 2) {
                    writeFailed = true;
                    throw writeFailure;
                }
                if (writes > 2) {
                    throw new UncheckedIOException(new IOException("Connection already closed"));
                }
                buffer.skip(buffer.available());
            }
        });

        private Duration timeout;
        private boolean waitForClose;
        private boolean writeFailed;
        private boolean finishReadAtDeadline;
        private UncheckedIOException readFailure;

        private FailedUploadConnection(String... chunks) {
            var responses = List.of(chunks).iterator();
            reader = DataReader.create(() -> {
                if (writeFailed) {
                    if (finishReadAtDeadline) {
                        // Finish independently while timeout publication is in progress, without waiting for close.
                        await("deadline must start reporting before the read finishes", reportingTimeout);
                        readFinishing.countDown();
                    }
                    if (readFailure != null) {
                        throw readFailure;
                    }
                }
                if (!responses.hasNext() && waitForClose) {
                    // Unix-domain sockets ignore readTimeout. Only closing the connection wakes this read.
                    await("blocked recovery read must be cancelled", closed);
                    throw new UncheckedIOException(new IOException("Connection closed"));
                }
                String chunk = responses.hasNext() ? responses.next() : "";
                if (chunk.isEmpty()) {
                    throw new UncheckedIOException(new SocketTimeoutException("Response timed out"));
                }
                return chunk.getBytes(StandardCharsets.US_ASCII);
            });
        }

        @Override
        public void closeResource() {
            if (closed.getCount() != 0) {
                events.add("close");
            }
            super.closeResource();
            closed.countDown();
        }

        @Override
        public void httpTransportObserver(HttpTransportObserver observer) {
            throw new AssertionError("The supplied connection already has an observer");
        }

        @Override
        public ConnectionObservation httpTransportObservation() {
            return new ConnectionObservation() {
                @Override
                public HandshakeObservation handshakeStarted() {
                    throw new AssertionError("Unexpected TLS handshake");
                }

                @Override
                public void protocolSelected(String protocol) {
                }

                @Override
                public StreamObservation streamOpened(Direction direction, Initiator initiator) {
                    return outcome -> events.add("stream:" + outcome);
                }

                @Override
                public void close(ConnectionOutcome outcome) {
                    throw new AssertionError("The transport owns connection closure");
                }
            };
        }

        @Override
        public void httpTransportOutcome(ConnectionOutcome outcome) {
            if (outcome == ConnectionOutcome.TIMEOUT && finishReadAtDeadline) {
                reportingTimeout.countDown();
                await("reader must resume while the timeout is being reported", readFinishing);
            }
            events.add("connection:" + outcome);
        }

        @Override
        public void readTimeout(Duration timeout) {
            this.timeout = timeout;
        }

        @Override
        public DataReader reader() {
            return reader;
        }

        @Override
        public DataWriter writer() {
            return writer;
        }

        private static void await(String reason, CountDownLatch latch) {
            try {
                assertThat(reason, latch.await(5, TimeUnit.SECONDS), is(true));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }

        private Http1ClientRequest upload() {
            return client.post("http://localhost:" + dummyPort + "/upload").connection(this).sendExpectContinue(true);
        }
    }

    private static class FakeHttp1ClientConnection implements ClientConnection {
        private final DataReader clientReader;
        private final DataWriter clientWriter;
        private final DataReader serverReader;
        private final DataWriter serverWriter;
        private final boolean includeKeepAliveHeader;
        private final String rawResponse;
        private final String rawContinueResponse;
        private final Status responseStatus;
        private final boolean includeContentLength;
        private final List<Header> additionalResponseHeaders;
        private final byte[] responseEntity;
        private Throwable serverException;
        private ExecutorService webServerEmulator;
        private String prologue;
        private boolean proxyConnectionHeader;
        private int rawResponseSplitAt = -1;
        private int releaseCount;
        private int closeCount;

        FakeHttp1ClientConnection() {
            this(true);
        }

        FakeHttp1ClientConnection(boolean includeKeepAliveHeader) {
            this(Status.OK_200, includeKeepAliveHeader, true);
        }

        FakeHttp1ClientConnection(String rawResponse) {
            this(rawResponse, null);
        }

        FakeHttp1ClientConnection(String rawResponse, int rawResponseSplitAt) {
            this(rawResponse);
            this.rawResponseSplitAt = rawResponseSplitAt;
        }

        FakeHttp1ClientConnection(String rawResponse, String rawContinueResponse) {
            this(true, rawResponse, rawContinueResponse);
        }

        FakeHttp1ClientConnection(String rawResponse,
                                  String rawContinueResponse,
                                  boolean timeoutAfterFirstResponseRead) {
            this(Status.OK_200,
                 true,
                 true,
                 List.of(),
                 null,
                 rawResponse,
                 rawContinueResponse,
                 timeoutAfterFirstResponseRead);
        }

        FakeHttp1ClientConnection(boolean includeKeepAliveHeader, String rawResponse, String rawContinueResponse) {
            this(Status.OK_200, includeKeepAliveHeader, true, List.of(), null, rawResponse, rawContinueResponse, false);
        }

        FakeHttp1ClientConnection(Status responseStatus, boolean includeContentLength) {
            this(responseStatus, true, includeContentLength);
        }

        FakeHttp1ClientConnection(Status responseStatus, boolean includeKeepAliveHeader, boolean includeContentLength) {
            this(responseStatus, includeKeepAliveHeader, includeContentLength, List.of(), null);
        }

        FakeHttp1ClientConnection(Status responseStatus,
                                  boolean includeKeepAliveHeader,
                                  boolean includeContentLength,
                                  List<Header> additionalResponseHeaders,
                                  byte[] responseEntity) {
            this(responseStatus, includeKeepAliveHeader, includeContentLength, additionalResponseHeaders, responseEntity, null, null);
        }

        private FakeHttp1ClientConnection(Status responseStatus,
                                          boolean includeKeepAliveHeader,
                                          boolean includeContentLength,
                                          List<Header> additionalResponseHeaders,
                                          byte[] responseEntity,
                                          String rawResponse,
                                          String rawContinueResponse) {
            this(responseStatus,
                 includeKeepAliveHeader,
                 includeContentLength,
                 additionalResponseHeaders,
                 responseEntity,
                 rawResponse,
                 rawContinueResponse,
                 false);
        }

        private FakeHttp1ClientConnection(Status responseStatus,
                                          boolean includeKeepAliveHeader,
                                          boolean includeContentLength,
                                          List<Header> additionalResponseHeaders,
                                          byte[] responseEntity,
                                          String rawResponse,
                                          String rawContinueResponse,
                                          boolean timeoutAfterFirstResponseRead) {
            ArrayBlockingQueue<byte[]> serverToClient = new ArrayBlockingQueue<>(1024);
            ArrayBlockingQueue<byte[]> clientToServer = new ArrayBlockingQueue<>(1024);

            this.clientReader = reader(serverToClient, timeoutAfterFirstResponseRead);
            this.clientWriter = writer(clientToServer);
            this.serverReader = reader(clientToServer, false);
            this.serverWriter = writer(serverToClient);
            this.includeKeepAliveHeader = includeKeepAliveHeader;
            this.rawResponse = rawResponse;
            this.rawContinueResponse = rawContinueResponse;
            this.responseStatus = responseStatus;
            this.includeContentLength = includeContentLength;
            this.additionalResponseHeaders = additionalResponseHeaders;
            this.responseEntity = responseEntity;
        }

        @Override
        public HelidonSocket helidonSocket() {
            return new FakeSocket();
        }

        @Override
        public DataReader reader() {
            return clientReader;
        }

        @Override
        public DataWriter writer() {
            return clientWriter;
        }

        @Override
        public void releaseResource() {
            releaseCount++;
        }

        @Override
        public void closeResource() {
            closeCount++;
            if (webServerEmulator != null) {
                webServerEmulator.shutdownNow();
            }
        }

        @Override
        public String channelId() {
            return helidonSocket().socketId();
        }

        @Override
        public void readTimeout(Duration readTimeout) {
            //NOOP
        }

        // This will be used for testing the element of Prologue
        String getPrologue() {
            return prologue;
        }

        int releaseCount() {
            return releaseCount;
        }

        int closeCount() {
            return closeCount;
        }

        private DataWriter writer(ArrayBlockingQueue<byte[]> queue) {
            return new DataWriter() {
                @Override
                public void write(BufferData... buffers) {
                    writeNow(buffers);
                }

                @Override
                public void write(BufferData buffer) {
                    writeNow(buffer);
                }

                @Override
                public void writeNow(BufferData... buffers) {
                    for (BufferData buffer : buffers) {
                        writeNow(buffer);
                    }
                }

                @Override
                public void writeNow(BufferData buffer) {
                    if (serverException != null) {
                        throw new IllegalStateException("Server exception", serverException);
                    }
                    if (webServerEmulator == null) {
                        webServerEmulator = Executors.newFixedThreadPool(1);
                        webServerEmulator.submit(() -> {
                            try {
                                webServerHandle();
                            } catch (Throwable t) {
                                serverException = t;
                                throw t;
                            }
                        });
                    }

                    byte[] bytes = new byte[buffer.available()];
                    buffer.read(bytes);
                    try {
                        queue.put(bytes);
                    } catch (InterruptedException e) {
                        throw new IllegalStateException("Thread interrupted", e);
                    }
                }
            };
        }

        private DataReader reader(ArrayBlockingQueue<byte[]> queue, boolean timeoutAfterFirstRead) {
            AtomicBoolean dataRead = new AtomicBoolean();
            AtomicBoolean timeoutTriggered = new AtomicBoolean();
            return DataReader.create(() -> {
                if (serverException != null) {
                    throw new IllegalStateException("Server exception", serverException);
                }
                byte[] data;
                try {
                    long timeout = timeoutAfterFirstRead && dataRead.get() && !timeoutTriggered.get()
                            ? 100
                            : 5_000;
                    data = queue.poll(timeout, TimeUnit.MILLISECONDS);
                    if (data == null) {
                        if (timeoutAfterFirstRead && dataRead.get() && timeoutTriggered.compareAndSet(false, true)) {
                            throw new UncheckedIOException(new SocketTimeoutException("Simulated response header timeout"));
                        }
                        return null;
                    }
                } catch (InterruptedException e) {
                    throw new IllegalArgumentException("Thread interrupted", e);
                }
                if (data.length == 0) {
                    return null;
                }
                dataRead.set(true);
                return data;
            });
        }

        private void webServerHandle() {
            BufferData entity = BufferData.growing(128);

            // Read prologue
            int lineLength = serverReader.findNewLine(16384);
            if (lineLength > 0) {
                prologue = serverReader.readAsciiString(lineLength);
                serverReader.skip(2); // skip CRLF
            }

            boolean requestFailed = false;
            // Read Headers
            WritableHeaders<?> reqHeaders = null;
            try {
                reqHeaders = Http1HeadersParser.readHeaders(serverReader, 16384, false);
                proxyConnectionHeader = reqHeaders.contains(ClientRequestBase.PROXY_CONNECTION.headerName());
                for (Iterator<Header> it = reqHeaders.iterator(); it.hasNext(); ) {
                    Header header = it.next();
                    header.validate();
                }
            } catch (IllegalArgumentException e) {
                requestFailed = true;
            }

            int entitySize = 0;
            if (!requestFailed) {
                if (reqHeaders.contains(HeaderValues.TRANSFER_ENCODING_CHUNKED)) {
                    // Send 100-Continue if requested
                    if (reqHeaders.contains(HeaderValues.EXPECT_100)) {
                        String continueResponse = rawContinueResponse == null
                                ? "HTTP/1.1 100 Continue\r\n\r\n"
                                : rawContinueResponse;
                        serverWriter.write(BufferData.create(continueResponse.getBytes(StandardCharsets.UTF_8)));
                    }

                    // Assemble the entity from the chunks
                    while (true) {
                        String hex = serverReader.readLine();
                        int chunkLength = Integer.parseUnsignedInt(hex, 16);
                        if (chunkLength == 0) {
                            serverReader.readLine();
                            break;
                        }
                        BufferData chunkData = serverReader.readBuffer(chunkLength);
                        entity.write(chunkData);
                        serverReader.skip(2);
                        entitySize += chunkLength;
                    }
                } else if (reqHeaders.contains(HeaderNames.CONTENT_LENGTH)) {
                    entitySize = reqHeaders.get(HeaderNames.CONTENT_LENGTH).get(int.class);
                    if (entitySize > 0) {
                        entity.write(serverReader.getBuffer(entitySize));
                    }
                }
            }

            WritableHeaders<?> resHeaders = WritableHeaders.create();
            if (includeKeepAliveHeader) {
                resHeaders.add(HeaderValues.CONNECTION_KEEP_ALIVE);
            }

            if (reqHeaders != null) {
                // Send headers that can be validated if Expect-100-Continue, Content_Length, and Chunked request headers exist
                if (reqHeaders.contains(HeaderValues.EXPECT_100)) {
                    resHeaders.set(REQ_EXPECT_100_HEADER_NAME);
                }
                if (reqHeaders.contains(HeaderNames.CONTENT_LENGTH)) {
                    resHeaders.set(REQ_CONTENT_LENGTH_HEADER_NAME, reqHeaders.get(HeaderNames.CONTENT_LENGTH).get());
                }
                if (reqHeaders.contains(HeaderValues.TRANSFER_ENCODING_CHUNKED)) {
                    resHeaders.set(REQ_CHUNKED_HEADER);
                }
            }

            // if prologue contains "/badHeader" path, send back the entity (name and value delimited by ->) as a header
            if (getPrologue().contains(BAD_HEADER_PATH)) {
                String[] header = entity.readString(entitySize, StandardCharsets.US_ASCII).split(HEADER_NAME_VALUE_DELIMETER);
                resHeaders.add(HeaderValues.create(header[0], header[1]));
            }

            if (rawResponse != null) {
                if (rawResponseSplitAt == -1) {
                    serverWriter.write(BufferData.create(rawResponse.getBytes(StandardCharsets.ISO_8859_1)));
                } else {
                    serverWriter.write(BufferData.create(rawResponse.substring(0, rawResponseSplitAt)
                                                                  .getBytes(StandardCharsets.ISO_8859_1)));
                    serverWriter.write(BufferData.create(rawResponse.substring(rawResponseSplitAt)
                                                                  .getBytes(StandardCharsets.ISO_8859_1)));
                }
                return;
            }

            String responseMessage = !requestFailed
                    ? "HTTP/1.1 " + responseStatus.code() + " " + responseStatus.reasonPhrase() + "\r\n"
                    : "HTTP/1.1 400 Bad Request\r\n";
            serverWriter.write(BufferData.create(responseMessage.getBytes(StandardCharsets.UTF_8)));

            // Send the headers
            if (includeContentLength) {
                resHeaders.add(HeaderNames.CONTENT_LENGTH, Integer.toString(entitySize));
            }
            for (Header header : additionalResponseHeaders) {
                resHeaders.add(header);
            }
            BufferData entityBuffer = BufferData.growing(128);
            for (Header header : resHeaders) {
                header.writeHttp1Header(entityBuffer);
            }
            entityBuffer.write(Bytes.CR_BYTE);
            entityBuffer.write(Bytes.LF_BYTE);

            // Send the entity if it exist
            if (responseEntity == null) {
                serverWriter.write(entityBuffer);
            } else {
                entityBuffer.write(responseEntity);
                serverWriter.write(entityBuffer);
            }
            if (responseEntity == null && entitySize > 0) {
                serverWriter.write(entity);
            }
        }

    }

    private record CapturedHttp1Request(String prologue, List<String> headerLines) {
        boolean hasHeader(String headerName) {
            String headerPrefix = headerName + ":";
            return headerLines.stream()
                    .anyMatch(line -> line.regionMatches(true, 0, headerPrefix, 0, headerPrefix.length()));
        }
    }

    private record RawHttp1CaptureServer(ServerSocketChannel channel,
                                         CompletableFuture<CapturedHttp1Request> request) implements AutoCloseable {
        static RawHttp1CaptureServer start(UnixDomainSocketAddress address) throws IOException {
            ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
            server.bind(address);
            CompletableFuture<CapturedHttp1Request> request = CompletableFuture.supplyAsync(() -> {
                try (SocketChannel socket = server.accept()) {
                    CapturedHttp1Request captured = readRequest(socket);
                    writeResponse(socket);
                    return captured;
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                } finally {
                    try {
                        server.close();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }
            });
            return new RawHttp1CaptureServer(server, request);
        }

        CapturedHttp1Request awaitRequest() throws Exception {
            return request.get(5, TimeUnit.SECONDS);
        }

        @Override
        public void close() {
            try {
                channel.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private static CapturedHttp1Request readRequest(SocketChannel socket) throws IOException {
            ByteArrayOutputStream rawRequest = new ByteArrayOutputStream();
            ByteBuffer buffer = ByteBuffer.allocate(1024);
            while (socket.read(buffer) >= 0) {
                buffer.flip();
                while (buffer.hasRemaining()) {
                    rawRequest.write(buffer.get());
                }
                String rawRequestText = new String(rawRequest.toByteArray(), StandardCharsets.US_ASCII);
                if (rawRequestText.contains("\r\n\r\n")) {
                    return parse(rawRequestText);
                }
                buffer.clear();
            }
            throw new IllegalStateException("HTTP/1 request headers were not complete");
        }

        private static CapturedHttp1Request parse(String rawRequestText) {
            int headerEnd = rawRequestText.indexOf("\r\n\r\n");
            String[] headerLines = rawRequestText.substring(0, headerEnd).split("\r\n");
            return new CapturedHttp1Request(headerLines[0], Arrays.asList(headerLines).subList(1, headerLines.length));
        }

        private static void writeResponse(SocketChannel socket) throws IOException {
            ByteBuffer response = ByteBuffer.wrap(("HTTP/1.1 200 OK\r\n"
                    + "Connection: close\r\n"
                    + "Content-Length: 0\r\n"
                    + "\r\n").getBytes(StandardCharsets.US_ASCII));
            while (response.hasRemaining()) {
                socket.write(response);
            }
        }
    }

    private record UpgradeRequiredServer(ServerSocket server,
                                         CompletableFuture<Void> completion) implements AutoCloseable {
        private static final byte[] UPGRADE_HEADERS = ("HTTP/1.1 426 Upgrade Required\r\n"
                + "Connection: Upgrade\r\n"
                + "Upgrade: h2c\r\n"
                + "Content-Length: 7\r\n"
                + "\r\n").getBytes(StandardCharsets.US_ASCII);
        private static final byte[] NEXT_RESPONSE = ("HTTP/1.1 200 OK\r\n"
                + "Content-Length: 2\r\n"
                + "\r\n"
                + "ok").getBytes(StandardCharsets.US_ASCII);

        static UpgradeRequiredServer start(boolean head) throws IOException {
            ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            server.setSoTimeout(5_000);
            CompletableFuture<Void> completion = CompletableFuture.runAsync(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(5_000);
                    InputStream inputStream = socket.getInputStream();
                    OutputStream outputStream = socket.getOutputStream();
                    readHeaders(inputStream);
                    outputStream.write(UPGRADE_HEADERS);
                    if (!head) {
                        outputStream.write("upgrade".getBytes(StandardCharsets.US_ASCII));
                    }
                    outputStream.flush();
                    readHeaders(inputStream);
                    outputStream.write(NEXT_RESPONSE);
                    outputStream.flush();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            return new UpgradeRequiredServer(server, completion);
        }

        String uri() {
            return "http://127.0.0.1:" + server.getLocalPort();
        }

        void awaitCompletion() throws Exception {
            completion.get(5, TimeUnit.SECONDS);
        }

        @Override
        public void close() {
            try {
                server.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private static void readHeaders(InputStream inputStream) throws IOException {
            int matched = 0;
            while (matched < 4) {
                int next = inputStream.read();
                if (next == -1) {
                    throw new IllegalStateException("HTTP/1 request headers were not complete");
                }
                matched = switch (matched) {
                case 0, 2 -> next == '\r' ? matched + 1 : 0;
                case 1, 3 -> next == '\n' ? matched + 1 : next == '\r' ? 1 : 0;
                default -> throw new IllegalStateException("Unexpected header parser state");
                };
            }
        }
    }

    private record ConnectionCloseServer(ServerSocket server,
                                         CompletableFuture<Boolean> firstConnectionClosed,
                                         CompletableFuture<Void> completion) implements AutoCloseable {
        private static final byte[] RESPONSE = ("HTTP/1.1 200 OK\r\n"
                + "Connection: close\r\n"
                + "Content-Length: 0\r\n"
                + "\r\n").getBytes(StandardCharsets.US_ASCII);

        static ConnectionCloseServer start() throws IOException {
            ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            server.setSoTimeout(5_000);
            CompletableFuture<Boolean> firstConnectionClosed = new CompletableFuture<>();
            CompletableFuture<Void> completion = CompletableFuture.runAsync(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(5_000);
                    firstConnectionClosed.complete(socket.getInputStream().read() == -1);
                } catch (IOException e) {
                    firstConnectionClosed.completeExceptionally(e);
                    throw new UncheckedIOException(e);
                }

                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(5_000);
                    readHeaders(socket.getInputStream());
                    socket.getOutputStream().write(RESPONSE);
                    socket.getOutputStream().flush();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            return new ConnectionCloseServer(server, firstConnectionClosed, completion);
        }

        String uri() {
            return "http://127.0.0.1:" + server.getLocalPort() + "/test";
        }

        boolean awaitFirstConnectionClose() throws Exception {
            return firstConnectionClosed.get(5, TimeUnit.SECONDS);
        }

        void awaitCompletion() throws Exception {
            completion.get(5, TimeUnit.SECONDS);
        }

        @Override
        public void close() {
            try {
                server.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private static void readHeaders(InputStream inputStream) throws IOException {
            int matched = 0;
            while (matched < 4) {
                int next = inputStream.read();
                if (next == -1) {
                    throw new IllegalStateException("HTTP/1 request headers were not complete");
                }
                matched = switch (matched) {
                case 0, 2 -> next == '\r' ? matched + 1 : 0;
                case 1, 3 -> next == '\n' ? matched + 1 : next == '\r' ? 1 : 0;
                default -> throw new IllegalStateException("Unexpected header parser state");
                };
            }
        }
    }

    private static class FakeSocket implements HelidonSocket {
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
            return "fake";
        }

        @Override
        public String childSocketId() {
            return "fake";
        }

        @Override
        public byte[] get() {
            return new byte[0];
        }
    }

    private static class CustomizedMediaContext implements MediaContext {
        private final MediaContext delegated = MediaContext.create();

        @Override
        public MediaContextConfig prototype() {
            return delegated.prototype();
        }

        @Override
        public <T> EntityReader<T> reader(GenericType<T> type, Headers headers) {
            return delegated.reader(type, headers);
        }

        @Override
        public <T> EntityWriter<T> writer(GenericType<T> type, Headers requestHeaders, WritableHeaders<?> responseHeaders) {
            EntityWriter<T> impl = delegated.writer(type, requestHeaders, responseHeaders);

            EntityWriter<T> realWriter = new EntityWriter<T>() {
                @Override
                public void write(GenericType<T> type,
                                  T object,
                                  OutputStream outputStream,
                                  Headers requestHeaders,
                                  WritableHeaders<?> responseHeaders) {
                    if (object instanceof String) {
                        @SuppressWarnings("unchecked") final T maxLen5 = (T) ((String) object).substring(0, 5);
                        impl.write(type, maxLen5, outputStream, requestHeaders, responseHeaders);
                    } else {
                        impl.write(type, object, outputStream, requestHeaders, responseHeaders);
                    }
                }

                @Override
                public void write(GenericType<T> type, T object, OutputStream outputStream, WritableHeaders<?> headers) {
                    impl.write(type, object, outputStream, headers);
                }
            };
            return realWriter;
        }

        @Override
        public <T> EntityReader<T> reader(GenericType<T> type, Headers requestHeaders, Headers responseHeaders) {
            return delegated.reader(type, requestHeaders, responseHeaders);
        }

        @Override
        public <T> EntityWriter<T> writer(GenericType<T> type, WritableHeaders<?> requestHeaders) {
            return delegated.writer(type, requestHeaders);
        }
    }
}
