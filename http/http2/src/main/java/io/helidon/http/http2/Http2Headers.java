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

package io.helidon.http.http2;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

import io.helidon.common.Api;
import io.helidon.common.buffers.BufferData;
import io.helidon.common.uri.UriInfo;
import io.helidon.common.uri.UriValidator;
import io.helidon.http.Header;
import io.helidon.http.HeaderName;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.Headers;
import io.helidon.http.HttpToken;
import io.helidon.http.LogFormatter;
import io.helidon.http.Method;
import io.helidon.http.ServerRequestHeaders;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;

import static java.lang.System.Logger.Level.DEBUG;

/**
 * HTTP/2 headers combining pseudo headers and {@link io.helidon.http.Headers}.
 * HTTP/2 headers are all lower case.
 */
public class Http2Headers {
    /*
     * Pseudo headers
     */
    /**
     * Authority pseudo header name.
     */
    static final String AUTHORITY = ":authority";
    /**
     * Header name of the authority pseudo header.
     */
    public static final HeaderName AUTHORITY_NAME = HeaderNames.create(AUTHORITY);
    static final String METHOD = ":method";
    /**
     * Header name of the method pseudo header.
     */
    public static final HeaderName METHOD_NAME = HeaderNames.create(METHOD);
    static final String PATH = ":path";
    /**
     * Header name of the path pseudo header.
     */
    public static final HeaderName PATH_NAME = HeaderNames.create(PATH);
    static final String SCHEME = ":scheme";
    /**
     * Header name of the scheme pseudo header.
     */
    public static final HeaderName SCHEME_NAME = HeaderNames.create(SCHEME);
    static final String STATUS = ":status";
    /**
     * Header name of the status pseudo header.
     */
    public static final HeaderName STATUS_NAME = HeaderNames.create(STATUS);
    static final DynamicHeader EMPTY_HEADER_RECORD = new DynamicHeader(null, null, 0);
    private static final System.Logger LOGGER = System.getLogger(Http2Headers.class.getName());
    private static final Set<HeaderName> NO_IGNORED_HEADERS = Set.of();
    private static final LongConsumer NO_HEADER_SIZE_CONSUMER = it -> {
    };
    private static final String TRAILERS = "trailers";
    private static final String HTTP = "http";
    private static final String HTTPS = "https";
    private static final String PATH_SLASH = "/";
    private static final String PATH_INDEX = "/index.html";
    private static final int MAX_PORT = 65535;
    private static final int METHOD_MASK = 1;
    private static final int SCHEME_MASK = 1 << 1;
    private static final int AUTHORITY_MASK = 1 << 2;
    private static final int PATH_MASK = 1 << 3;
    private static final int STATUS_MASK = 1 << 4;

    private final Headers headers;
    private final PseudoHeaders pseudoHeaders;

    private Http2Headers(Headers httpHeaders, PseudoHeaders pseudoHeaders) {
        this.headers = httpHeaders;
        this.pseudoHeaders = pseudoHeaders;
    }

    /*
    https://www.rfc-editor.org/rfc/rfc7541.html#3.2
     */

    /**
     * Create headers from HTTP request.
     *
     * @param stream  stream that owns these headers
     * @param table   dynamic table for this connection
     * @param huffman huffman decoder
     * @param headers http2 headers
     * @param frames  frames of the headers
     * @return new headers parsed from the frames
     * @throws Http2Exception in case of protocol errors
     */
    public static Http2Headers create(Http2Stream stream,
                                      DynamicTable table,
                                      Http2HuffmanDecoder huffman,
                                      Http2Headers headers,
                                      Http2FrameData... frames) {
        return createRequest(stream, table, huffman, headers, NO_IGNORED_HEADERS, frames);
    }

    /**
     * Create headers from HTTP request.
     *
     * @param stream         stream that owns these headers
     * @param table          dynamic table for this connection
     * @param huffman        huffman decoder
     * @param headers        http2 headers
     * @param ignoredHeaders decoded header names that must not be added to the result
     * @param frames         frames of the headers
     * @return new headers parsed from the frames
     * @throws Http2Exception in case of protocol errors
     */
    @Api.Internal
    public static Http2Headers createRequest(Http2Stream stream,
                                             DynamicTable table,
                                             Http2HuffmanDecoder huffman,
                                             Http2Headers headers,
                                             Set<HeaderName> ignoredHeaders,
                                             Http2FrameData... frames) {
        return createRequest(stream, table, huffman, headers, ignoredHeaders, NO_HEADER_SIZE_CONSUMER, frames);
    }

    /**
     * Create headers from HTTP request.
     *
     * @param stream                    stream that owns these headers
     * @param table                     dynamic table for this connection
     * @param huffman                   huffman decoder
     * @param headers                   http2 headers
     * @param ignoredHeaders            decoded header names that must not be added to the result
     * @param decodedHeaderSizeConsumer consumer of each decoded header field size before ignored-header filtering
     * @param frames                    frames of the headers
     * @return new headers parsed from the frames
     * @throws Http2Exception in case of protocol errors
     */
    @Api.Internal
    public static Http2Headers createRequest(Http2Stream stream,
                                             DynamicTable table,
                                             Http2HuffmanDecoder huffman,
                                             Http2Headers headers,
                                             Set<HeaderName> ignoredHeaders,
                                             LongConsumer decodedHeaderSizeConsumer,
                                             Http2FrameData... frames) {
        return createRequest(stream,
                             table,
                             huffman,
                             headers,
                             ignoredHeaders,
                             decodedHeaderSizeConsumer,
                             false,
                             frames);
    }

    /**
     * Create headers from an HTTP request.
     *
     * @param stream                    stream that owns these headers
     * @param table                     dynamic table for this connection
     * @param huffman                   huffman decoder
     * @param headers                   HTTP/2 headers
     * @param ignoredHeaders            decoded header names that must not be added to the result
     * @param decodedHeaderSizeConsumer consumer of each decoded header field size before ignored-header filtering
     * @param caseSensitiveMethods      whether to preserve the exact request method text
     * @param frames                    frames of the headers
     * @return new headers parsed from the frames
     * @throws Http2Exception in case of protocol errors
     */
    @Api.Internal
    @SuppressWarnings("checkstyle:ParameterNumber") // keep request decoding allocation-free
    public static Http2Headers createRequest(Http2Stream stream,
                                             DynamicTable table,
                                             Http2HuffmanDecoder huffman,
                                             Http2Headers headers,
                                             Set<HeaderName> ignoredHeaders,
                                             LongConsumer decodedHeaderSizeConsumer,
                                             boolean caseSensitiveMethods,
                                             Http2FrameData... frames) {

        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(huffman, "huffman");
        Objects.requireNonNull(headers, "headers");
        Objects.requireNonNull(ignoredHeaders, "ignoredHeaders");
        Objects.requireNonNull(decodedHeaderSizeConsumer, "decodedHeaderSizeConsumer");
        Objects.requireNonNull(frames, "frames");

        if (frames.length == 0) {
            return create(ServerRequestHeaders.create(WritableHeaders.create()),
                          new PseudoHeaders(caseSensitiveMethods));
        }

        // the first frame is the important one
        Http2FrameData firstFrame = frames[0];
        BufferData firstFrameData = firstFrame.data();
        Http2Flag.HeaderFlags flags = firstFrame.header().flags(Http2FrameTypes.HEADERS);

        int padLength = 0;
        if (flags.padded()) {
            padLength = firstFrameData.read();
        }

        if (flags.priority()) {
            Http2Priority priority = Http2Priority.create(firstFrameData);
            stream.priority(priority);
        }

        WritableHeaders<?> writableHeaders = WritableHeaders.create(headers.httpHeaders());

        BufferData[] buffers = new BufferData[frames.length];
        for (int i = 0; i < frames.length; i++) {
            Http2FrameData frame = frames[i];
            buffers[i] = frame.data();
        }
        BufferData data = BufferData.create(buffers);
        PseudoHeaders pseudoHeaders = new PseudoHeaders(caseSensitiveMethods);
        pseudoHeaders.decodedOnly = writableHeaders.size() == 0;
        boolean lastIsPseudoHeader = true;

        while (true) {
            if (data.available() == padLength) {
                if (padLength > 0) {
                    data.skip(padLength);
                }
                return create(ServerRequestHeaders.create(writableHeaders), pseudoHeaders);
            }

            if (data.available() == 0) {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Expecting more header bytes");
            }

            lastIsPseudoHeader = readHeader(writableHeaders,
                                            pseudoHeaders,
                                            table,
                                            huffman,
                                            data,
                                            lastIsPseudoHeader,
                                            ignoredHeaders,
                                            decodedHeaderSizeConsumer);
        }
    }

    /**
     * Create headers from HTTP request.
     *
     * @param stream  stream that owns these headers
     * @param table   dynamic table for this connection
     * @param huffman huffman decoder
     * @param frames  frames of the headers
     * @return new headers parsed from the frames
     * @throws Http2Exception in case of protocol errors
     */
    public static Http2Headers create(Http2Stream stream,
                                      DynamicTable table,
                                      Http2HuffmanDecoder huffman,
                                      Http2FrameData... frames) {
        return create(stream, table, huffman, Http2Headers.create(WritableHeaders.create()), frames);
    }

    /**
     * Create HTTP/2 headers from HTTP headers.
     *
     * @param headers headers to base these headers on
     * @return new HTTP/2 headers
     */
    public static Http2Headers create(Headers headers) {
        if (headers instanceof WritableHeaders) {
            return createFromWritable((WritableHeaders<?>) headers);
        }
        return createFromWritable(WritableHeaders.create(headers));
    }

    /**
     * Create from writable HTTP headers.
     *
     * @param writableHeaders header to use
     * @return new HTTP/2 headers
     */
    public static Http2Headers create(WritableHeaders<?> writableHeaders) {
        return createFromWritable(writableHeaders);
    }

    /**
     * Status pseudo header.
     *
     * @return status or {@code null} if absent
     * @throws Http2Exception with code {@link Http2ErrorCode#PROTOCOL} if the decoded {@code :status}
     *         does not consist of three ASCII digits
     */
    public Status status() {
        return pseudoHeaders.status();
    }

    /**
     * Path pseudo header.
     *
     * @return path or null if none defined
     */
    public String path() {
        return pseudoHeaders.path();
    }

    /**
     * Method pseudo header.
     *
     * @return method or null if none defined
     * @throws Http2Exception if the decoded method is invalid
     */
    public Method method() {
        return pseudoHeaders.method();
    }

    /**
     * Scheme pseudo header.
     *
     * @return method or null if none defined
     */
    public String scheme() {
        return pseudoHeaders.scheme();
    }

    /**
     * Authority pseudo header.
     *
     * @return authority or null if none defined
     */
    public String authority() {
        return pseudoHeaders.authority();
    }

    /**
     * Path of the request.
     *
     * @param path HTTP path of the request
     * @return updated headers
     */
    public Http2Headers path(String path) {
        this.pseudoHeaders.path(path);
        return this;
    }

    /**
     * HTTP method to be used. If {@code :authority} is absent, setting the method moves
     * {@code Host} from the writable headers to {@code :authority}. Otherwise, both
     * fields are preserved for request validation.
     *
     * @param method HTTP method of the request
     * @return updated headers
     */
    public Http2Headers method(Method method) {
        this.pseudoHeaders.method(method);
        if (headers instanceof WritableHeaders<?> writable) {
            promoteHost(writable, pseudoHeaders);
        }
        return this;
    }

    /**
     * Authority of the request.
     * This is an HTTP/2 pseudo-header.
     * This is an equivalent of {@code HOST} header in HTTP/1.
     *
     * @param authority authority of the request, such as {@code localhost:8080}
     * @return updated headers
     */
    public Http2Headers authority(String authority) {
        this.pseudoHeaders.authority(authority);
        return this;
    }

    /**
     * HTTP scheme, such as {@code http} or {@code https}.
     *
     * @param scheme scheme of the request
     * @return updated headeres
     */
    public Http2Headers scheme(String scheme) {
        this.pseudoHeaders.scheme(scheme);
        return this;
    }

    /**
     * HTTP headers.
     *
     * @return headers
     */
    public Headers httpHeaders() {
        return headers;
    }

    /**
     * Validate server response or client response.
     *
     * @throws Http2Exception in case the response is invalid
     */
    public void validateResponse() throws Http2Exception {
        if (!pseudoHeaders.hasStatus()) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Missing :status pseudo header");
        }
        pseudoHeaders.validateStatus();
        if (headers.contains(HeaderNames.CONNECTION)) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Connection in response headers");
        }
        if (pseudoHeaders.hasScheme()) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, ":scheme in response headers");
        }
        if (pseudoHeaders.hasPath()) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, ":path in response headers");
        }
        if (pseudoHeaders.hasMethod()) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, ":method in response headers");
        }
        if (pseudoHeaders.hasAuthority()) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, ":authority in response headers");
        }
    }

    /**
     * Validate that request or response trailers do not contain pseudo-headers.
     *
     * @throws Http2Exception if the trailers contain a pseudo-header
     */
    public void validateTrailers() throws Http2Exception {
        if (pseudoHeaders.size() != 0) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Pseudo header in trailers");
        }
        // The decoder separates every pseudo-header. Only caller-supplied headers need another check.
        if (pseudoHeaders.decodedOnly) {
            return;
        }
        for (Header header : headers) {
            if (header.headerName().isPseudoHeader()) {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Pseudo header in trailers");
            }
        }
    }

    /**
     * Validate client or server request.
     *
     * @throws Http2Exception in case the request is invalid
     */
    public void validateRequest() throws Http2Exception {
        if (pseudoHeaders.hasStatus()) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, ":status in request headers");
        }
        if (headers.contains(HeaderNames.CONNECTION)) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Connection in request headers");
        }
        if (headers.contains(HeaderNames.TRANSFER_ENCODING)) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Transfer-Encoding in request headers");
        }
        try {
            headers.contentLength();
        } catch (NumberFormatException e) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Content-Length header must be a number.", e);
        } catch (IllegalArgumentException e) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, e.getMessage(), e);
        }
            if (headers.contains(HeaderNames.TE)) {
            List<String> values = headers.all(HeaderNames.TE, List::of);
            if (!values.equals(List.of(TRAILERS))) {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL, "te in headers with other value than trailers");
            }
        }
        if (!pseudoHeaders.hasScheme()) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Missing :scheme pseudo header");
        }
        String scheme = pseudoHeaders.scheme();
        try {
            HttpToken.validate(scheme);
            if (!Character.isLetter(scheme.charAt(0))) {
                throw new IllegalArgumentException("Scheme must start with a letter");
            }
            UriValidator.validateScheme(scheme);
        } catch (IllegalArgumentException e) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Invalid :scheme pseudo header", e);
        }
        if (!pseudoHeaders.hasPath()) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Missing :path pseudo header");
        }
        if (!pseudoHeaders.hasMethod()) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Missing :method pseudo header");
        }
        pseudoHeaders.method();
        Header hostHeader = headers.find(HeaderNames.HOST).orElse(null);
        int hostCount = hostHeader == null ? 0 : hostHeader.valueCount();
        if (hostCount > 1) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Repeated Host header");
        }
        String host = hostCount == 1 ? hostHeader.get() : null;
        boolean hasHost = host != null && !host.isEmpty();
        boolean hasAuthority = pseudoHeaders.hasAuthority() && !pseudoHeaders.authority().isEmpty();
        if (!hasAuthority && !hasHost) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Missing :authority pseudo header or Host header");
        }
        if (host != null && host.indexOf('@') >= 0) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Host header must not contain userinfo");
        }
        boolean compareAuthorities = pseudoHeaders.hasAuthority() && host != null;
        // Keep the existing syntax check for a single field. Comparing two fields requires valid port numbers.
        validateAuthority(scheme, hasAuthority ? pseudoHeaders.authority() : host,
                          compareAuthorities ? MAX_PORT : Integer.MAX_VALUE);
        if (compareAuthorities && !authoritiesMatch(scheme, pseudoHeaders.authority(), host)) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Host header does not match :authority pseudo header");
        }
    }

    @Override
    public String toString() {
        return pseudoHeaders.toString() + "\n" + headers.toString();
    }

    /**
     * Status pseudo header.
     *
     * @param status status to use
     * @return updated headers
     */
    public Http2Headers status(Status status) {
        pseudoHeaders.status(status);
        return this;
    }

    /**
     * Write headers to a buffer.
     *
     * @param table         dynamic table to use
     * @param huffman       huffman encoder to use
     * @param growingBuffer buffer to write to
     * @throws Http2Exception with code {@link Http2ErrorCode#PROTOCOL} if a decoded {@code :status} does not consist
     *         of three ASCII digits or the status code is outside the range 100 to 599. The buffer and dynamic table
     *         remain unchanged in either case.
     */
    public void write(DynamicTable table, Http2HuffmanEncoder huffman, BufferData growingBuffer) {
        pseudoHeaders.validateStatus();
        // A rejected header block is not sent to the peer, so validate the complete block before changing the
        // connection-scoped HPACK table.
        validateEncoding();

        // first write pseudoheaders
        if (pseudoHeaders.hasStatus()) {
            StaticHeader indexed = null;
            Status status = pseudoHeaders.status();
            if (status == Status.OK_200) {
                indexed = StaticHeader.STATUS_200;
            } else if (status == Status.NO_CONTENT_204) {
                indexed = StaticHeader.STATUS_204;
            } else if (status == Status.PARTIAL_CONTENT_206) {
                indexed = StaticHeader.STATUS_206;
            } else if (status == Status.NOT_MODIFIED_304) {
                indexed = StaticHeader.STATUS_304;
            } else if (status == Status.BAD_REQUEST_400) {
                indexed = StaticHeader.STATUS_400;
            } else if (status == Status.NOT_FOUND_404) {
                indexed = StaticHeader.STATUS_404;
            } else if (status == Status.INTERNAL_SERVER_ERROR_500) {
                indexed = StaticHeader.STATUS_500;
            }
            if (pseudoHeaders.neverIndex(STATUS_MASK)) {
                writeNeverIndexed(huffman, growingBuffer, STATUS_NAME, status.codeText());
            } else if (indexed == null) {
                writeHeader(huffman,
                            table,
                            growingBuffer,
                            STATUS_NAME,
                            status().codeText(),
                            true,
                            false);
            } else {
                writeHeader(growingBuffer, indexed);
            }
        }
        if (pseudoHeaders.hasMethod()) {
            Method method = pseudoHeaders.method();
            StaticHeader indexed = null;
            if (method == Method.GET) {
                indexed = StaticHeader.METHOD_GET;
            } else if (method == Method.POST) {
                indexed = StaticHeader.METHOD_POST;
            }
            if (pseudoHeaders.neverIndex(METHOD_MASK)) {
                writeNeverIndexed(huffman, growingBuffer, METHOD_NAME, method.text());
            } else if (indexed == null) {
                writeHeader(huffman, table, growingBuffer, METHOD_NAME, method.text(), true, false);
            } else {
                writeHeader(growingBuffer, indexed);
            }
        }
        if (pseudoHeaders.hasScheme()) {
            String scheme = pseudoHeaders.scheme();
            if (pseudoHeaders.neverIndex(SCHEME_MASK)) {
                writeNeverIndexed(huffman, growingBuffer, SCHEME_NAME, scheme);
            } else if (scheme.equals(HTTP)) {
                writeHeader(growingBuffer, StaticHeader.SCHEME_HTTP);
            } else if (scheme.equals(HTTPS)) {
                writeHeader(growingBuffer, StaticHeader.SCHEME_HTTPS);
            } else {
                writeHeader(huffman, table, growingBuffer, SCHEME_NAME, scheme, true, false);
            }
        }
        if (pseudoHeaders.hasPath()) {
            String path = pseudoHeaders.path();
            if (pseudoHeaders.neverIndex(PATH_MASK)) {
                writeNeverIndexed(huffman, growingBuffer, PATH_NAME, path);
            } else if (path.equals(PATH_SLASH)) {
                writeHeader(growingBuffer, StaticHeader.PATH_ROOT);
            } else if (path.equals(PATH_INDEX)) {
                writeHeader(growingBuffer, StaticHeader.PATH_INDEX);
            } else {
                writeHeader(huffman, table, growingBuffer, PATH_NAME, path, true, false);
            }
        }
        if (pseudoHeaders.hasAuthority()) {
            if (pseudoHeaders.neverIndex(AUTHORITY_MASK)) {
                writeNeverIndexed(huffman, growingBuffer, AUTHORITY_NAME, pseudoHeaders.authority());
            } else {
                writeHeader(huffman, table, growingBuffer, AUTHORITY_NAME, pseudoHeaders.authority, true, false);
            }
        }

        for (Header header : headers) {
            HeaderName headerName = header.headerName();
            boolean shouldIndex = !header.changing();
            boolean neverIndex = header.sensitive();

            // check count to call header.get() instead of header.allValues()
            if (header.valueCount() == 1) {
                writeHeader(huffman, table, growingBuffer, headerName, header.get(), shouldIndex, neverIndex);
            } else if (headerName == HeaderNames.SET_COOKIE) {      // cannot combine, commas allowed
                for (String value : header.allValues()) {
                    writeHeader(huffman, table, growingBuffer, headerName, value, shouldIndex, neverIndex);
                }
            } else {
                String value = header.values();         // send all combined values in single header
                writeHeader(huffman, table, growingBuffer, headerName, value, shouldIndex, neverIndex);
            }
        }
    }

    static BufferData[] split(BufferData bufferData, int size) {
        int length = bufferData.available();
        if (length <= size) {
            return new BufferData[]{bufferData};
        }

        int lastFragmentSize = length % size;
        // Avoid creating 0 length last fragment
        int allFrames = (length / size) + (lastFragmentSize != 0 ? 1 : 0);
        BufferData[] result = new BufferData[allFrames];

        for (int i = 0; i < allFrames; i++) {
            boolean lastFrame = (allFrames == i + 1);
            byte[] frag = new byte[lastFrame ? (lastFragmentSize != 0 ? lastFragmentSize : size) : size];
            bufferData.read(frag);
            result[i] = BufferData.create(frag);
        }

        return result;
    }

    private static Http2Headers create(ServerRequestHeaders httpHeaders, PseudoHeaders pseudoHeaders) {
        return new Http2Headers(httpHeaders, pseudoHeaders);
    }

    private static boolean authoritiesMatch(String scheme, String authority, String host) {
        if (authority.equals(host)) {
            return true;
        }
        validateAuthority(scheme, host, MAX_PORT);
        if (authority.indexOf('@') >= 0) {
            return false;
        }
        // A registered name need not be a DNS name. An explicit port overrides the scheme default.
        int defaultPort = defaultPort(scheme);
        var authorityValue = UriInfo.builder().port(defaultPort).authority(authority);
        var hostValue = UriInfo.builder().port(defaultPort).authority(host);
        return authorityValue.host().equalsIgnoreCase(hostValue.host()) && authorityValue.port() == hostValue.port();
    }

    private static void validateAuthority(String scheme, String authority, int maxPort) {
        try {
            String hostAndPort = authority;
            int userInfoDelimiter = authority.lastIndexOf('@');
            if (userInfoDelimiter >= 0) {
                if (HTTP.equalsIgnoreCase(scheme) || HTTPS.equalsIgnoreCase(scheme)) {
                    throw new IllegalArgumentException("Userinfo is not allowed for HTTP or HTTPS");
                }
                String userInfo = authority.substring(0, userInfoDelimiter);
                // Userinfo has the fragment grammar without '/', '?' or '@'.
                if (userInfo.indexOf('/') >= 0 || userInfo.indexOf('?') >= 0 || userInfo.indexOf('@') >= 0) {
                    throw new IllegalArgumentException("Invalid userinfo");
                }
                UriValidator.validateFragment(userInfo);
                hostAndPort = authority.substring(userInfoDelimiter + 1);
            }
            int portDelimiter = authorityPortDelimiter(hostAndPort);
            int hostEnd = portDelimiter < 0 ? hostAndPort.length() : portDelimiter;
            if (hostAndPort.startsWith("[")) {
                UriValidator.validateHost(hostAndPort.substring(0, hostEnd));
            } else {
                UriValidator.validateNonIpLiteral(hostAndPort, 0, hostEnd);
            }
            if (portDelimiter >= 0) {
                int port = 0;
                for (int i = portDelimiter + 1; i < hostAndPort.length(); i++) {
                    char c = hostAndPort.charAt(i);
                    if (c < '0' || c > '9') {
                        throw new IllegalArgumentException("Port is not numeric");
                    }
                    int digit = c - '0';
                    if (port > (maxPort - digit) / 10) {
                        throw new IllegalArgumentException("Port is out of range");
                    }
                    port = port * 10 + digit;
                }
            }
        } catch (IllegalArgumentException e) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Invalid :authority pseudo header", e);
        }
    }

    private static int authorityPortDelimiter(String authority) {
        if (!authority.startsWith("[")) {
            return authority.lastIndexOf(':');
        }

        int closingBracket = authority.lastIndexOf(']');
        if (closingBracket < 0) {
            throw new IllegalArgumentException("Invalid :authority pseudo header");
        }
        if (closingBracket + 1 == authority.length()) {
            return -1;
        }
        if (authority.charAt(closingBracket + 1) == ':') {
            return closingBracket + 1;
        }
        throw new IllegalArgumentException("Invalid :authority pseudo header");
    }

    private static int defaultPort(String scheme) {
        return switch (scheme.toLowerCase(Locale.ROOT)) {
        case HTTP -> 80;
        case HTTPS -> 443;
        default -> -1;
        };
    }

    @SuppressWarnings("checkstyle:ParameterNumber") // keep the decoder hot path allocation-free
    private static boolean readHeader(WritableHeaders<?> headers,
                                      PseudoHeaders pseudoHeaders,
                                      DynamicTable table,
                                      Http2HuffmanDecoder huffman,
                                      BufferData data,
                                      boolean lastIsPseudoHeader,
                                      Set<HeaderName> ignoredHeaders,
                                      LongConsumer decodedHeaderSizeConsumer) {
        // find out what kind of header we have
        HeaderApproach approach = HeaderApproach.resolve(data);

        if (approach.tableSizeUpdate) {
            table.maxTableSize(approach.number);
            if (!lastIsPseudoHeader || pseudoHeaders.size() > 0) {
                throw new Http2Exception(Http2ErrorCode.COMPRESSION, "Table size update is after headers");
            }
            return lastIsPseudoHeader;
        } else {
            HeaderRecord record = EMPTY_HEADER_RECORD;
            HeaderName headerName;
            String value;

            if (approach.number != 0) {
                record = table.get(approach.number);
            }

            if (approach.hasName) {
                // read from bytes
                String name;
                try {
                    name = readString(huffman, data, StandardCharsets.US_ASCII);
                } catch (IllegalArgumentException e) {
                    throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                             "Received a header with non ASCII character(s)");
                }
                if (name.isEmpty()) {
                    throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Received an empty header name");
                }
                if (!(name.toLowerCase(Locale.ROOT).equals(name))) {
                    throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                             "Received a header with uppercase letters: "
                                                     + LogFormatter.escape(name));
                }
                if (name.charAt(0) == ':') {
                    StaticHeader known = StaticHeader.BY_NAME_NO_VALUE.get(name);
                    if (known == null) {
                        throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                                 "Received invalid pseudo-header field: " + LogFormatter.escape(name));
                    }
                    headerName = known.headerName();
                } else {
                    try {
                        HttpToken.validate(name);
                    } catch (IllegalArgumentException e) {
                        throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Received an invalid header name", e);
                    }
                    headerName = HeaderNames.create(name);
                }
            } else {
                headerName = record.headerName();
            }

            boolean isPseudoHeader = false;
            if (headerName != null && headerName.isPseudoHeader()) {
                isPseudoHeader = true;
                // pseudo header field
                if (!lastIsPseudoHeader) {
                    throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Pseudo header field appears after regular "
                            + "header");
                }
            }

            if (approach.hasValue) {
                // read from bytes
                value = readString(huffman, data, StandardCharsets.ISO_8859_1);
            } else {
                value = record.value();
                if (value == null) {
                    value = ""; // fallback to empty string - this is probably an error on client side
                }
            }

            if (isPseudoHeader) {
                if (value == null) {
                    throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Value of a pseudo header must not be null");
                }
                if (headerName.equals(PATH_NAME) && value.length() == 0) {
                    throw new Http2Exception(Http2ErrorCode.PROTOCOL, ":path pseudo header has empty value");
                }
                if (headerName.equals(PATH_NAME)) {
                    validateAndSetPseudoHeader(headerName, pseudoHeaders::hasPath, pseudoHeaders::path, value);
                    pseudoHeaders.recordIndexing(PATH_MASK, approach.neverIndex);
                } else if (headerName.equals(AUTHORITY_NAME)) {
                    validateAndSetPseudoHeader(headerName, pseudoHeaders::hasAuthority, pseudoHeaders::authority, value);
                    pseudoHeaders.recordIndexing(AUTHORITY_MASK, approach.neverIndex);
                } else if (headerName.equals(METHOD_NAME)) {
                    validateAndSetPseudoHeader(headerName, pseudoHeaders::hasMethod, pseudoHeaders::decodedMethod, value);
                    pseudoHeaders.recordIndexing(METHOD_MASK, approach.neverIndex);
                } else if (headerName.equals(SCHEME_NAME)) {
                    validateAndSetPseudoHeader(headerName, pseudoHeaders::hasScheme, pseudoHeaders::scheme, value);
                    pseudoHeaders.recordIndexing(SCHEME_MASK, approach.neverIndex);
                } else if (headerName.equals(STATUS_NAME)) {
                    validateAndSetPseudoHeader(headerName, pseudoHeaders::hasStatus, pseudoHeaders::decodedStatus, value);
                    pseudoHeaders.recordIndexing(STATUS_MASK, approach.neverIndex);
                }
            } else {
                if (headerName == null || value == null) {
                    throw new Http2Exception(Http2ErrorCode.COMPRESSION,
                                             "Failed to get header name or value");
                }
            }

            if (decodedHeaderSizeConsumer != NO_HEADER_SIZE_CONSUMER) {
                decodedHeaderSizeConsumer.accept(Http2Util.headerSize(headerName, value));
            }
            if (approach.addToIndex) {
                table.add(headerName, value);
            }
            if (!isPseudoHeader && !ignoredHeaders.contains(headerName)) {
                headers.add(HeaderValues.create(headerName,
                                                !approach.addToIndex,
                                                approach.neverIndex,
                                                value));
            }
            return isPseudoHeader;
        }
    }

    private static String readString(Http2HuffmanDecoder huffman, BufferData data, Charset charset) {
        if (data.available() < 1) {
            throw new Http2Exception(Http2ErrorCode.COMPRESSION, "No data available to read header");
        }
        int first = data.read();

        boolean isHuffman = (first & 0b10000000) != 0;
        //   0   1   2   3   4   5   6   7
        // +---+---+-----------------------+
        // | H |     Name Length (7+)      |
        // +---+---------------------------+
        // |  Name String (Length octets)  |
        // +---+---+-----------------------+
        // | H |     Value Length (7+)     |
        // +---+---------------------------+
        // | Value String (Length octets)  |
        // +-------------------------------+
        int length = first & 0b01111111;
        if (length == 0b01111111) {
            long longLength = length;
            int shiftBy = 0;
            while (true) {
                if (data.available() == 0) {
                    throw new Http2Exception(Http2ErrorCode.COMPRESSION,
                                             "HPACK string length exceeds available header block bytes");
                }
                int next = data.read();
                int nextValue = next & 0b01111111;
                if (nextValue != 0 && shiftBy > 30) {
                    throw new Http2Exception(Http2ErrorCode.COMPRESSION,
                                             "HPACK string length exceeds available header block bytes");
                }
                longLength += (long) nextValue << shiftBy;
                if (longLength > data.available()) {
                    throw new Http2Exception(Http2ErrorCode.COMPRESSION,
                                             "HPACK string length exceeds available header block bytes");
                }
                if ((next & 0b10000000) == 0) {
                    length = (int) longLength;
                    break;
                }
                shiftBy += 7;
            }
        }
        if (length > data.available()) {
            throw new Http2Exception(Http2ErrorCode.COMPRESSION,
                                     "HPACK string length exceeds available header block bytes");
        }

        if (isHuffman) {
            return huffman.decodeString(data, length, charset);
        } else {
            return data.readString(length, charset);
        }
    }

    private static void writeNeverIndexed(Http2HuffmanEncoder huffman, BufferData buffer, HeaderName name, String value) {
        // RFC 7541 section 6.2.3 permits an indexed name but requires a literal value.
        int index = StaticHeader.BY_NAME_NO_VALUE.get(name.lowerCase()).index();
        new HeaderApproach(false, true, false, true, index).write(huffman, buffer, name, value);
    }

    private static void validateAndSetPseudoHeader(HeaderName name,
                                                   Supplier<Boolean> isSet,
                                                   Consumer<String> setter,
                                                   String value) {
        if (isSet.get()) {
            // It is safe to print the pseudo header name here, as it is a recognized StaticHeader name.
            throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Duplicated pseudo header: " + name);
        }
        setter.accept(value);
    }

    private static Http2Headers createFromWritable(WritableHeaders<?> headers) {
        PseudoHeaders pseudoHeaders = new PseudoHeaders();
        removeFromHeadersAddToPseudo(headers, pseudoHeaders::status, STATUS_NAME);
        removeFromHeadersAddToPseudo(headers, pseudoHeaders::path, PATH_NAME);
        removeFromHeadersAddToPseudo(headers, pseudoHeaders::authority, AUTHORITY_NAME);
        removeFromHeadersAddToPseudo(headers, pseudoHeaders::scheme, SCHEME_NAME);
        removeFromHeadersAddToPseudo(headers, pseudoHeaders::method, METHOD_NAME);

        if (pseudoHeaders.hasMethod()) {
            promoteHost(headers, pseudoHeaders);
        }
        return new Http2Headers(headers, pseudoHeaders);
    }

    private static void promoteHost(WritableHeaders<?> headers, PseudoHeaders pseudoHeaders) {
        if (!pseudoHeaders.hasAuthority()) {
            headers.remove(HeaderNames.HOST, host -> pseudoHeaders.authority(host.get()));
        }
    }

    /*
    +---------------+
    |Pad Length? (8)|
    +-+-------------+-----------------------------------------------+
    |E|                 Stream Dependency? (31)                     |
    +-+-------------+-----------------------------------------------+
    |  Weight? (8)  |
    +-+-------------+-----------------------------------------------+
    |                   Header Block Fragment (*)                 ...
    +---------------------------------------------------------------+
    |                           Padding (*)                       ...
    +---------------------------------------------------------------+
       Pad Length:  An 8-bit field containing the length of the frame
      padding in units of octets.  This field is only present if the
      PADDED flag is set.

   E: A single-bit flag indicating that the stream dependency is
      exclusive (see Section 5.3).  This field is only present if the
      PRIORITY flag is set.

   Stream Dependency:  A 31-bit stream identifier for the stream that
      this stream depends on (see Section 5.3).  This field is only
      present if the PRIORITY flag is set.

   Weight:  An unsigned 8-bit integer representing a priority weight for
      the stream (see Section 5.3).  Add one to the value to obtain a
      weight between 1 and 256.  This field is only present if the
      PRIORITY flag is set.
     */

    private static void removeFromHeadersAddToPseudo(WritableHeaders<?> headers,
                                                     Consumer<String> valueConsumer,
                                                     HeaderName pseudoHeader) {
        headers.remove(pseudoHeader, it -> valueConsumer.accept(it.get()));
    }

    private void writeHeader(Http2HuffmanEncoder huffman, DynamicTable table,
                             BufferData buffer,
                             HeaderName name,
                             String value,
                             boolean shouldIndex,
                             boolean neverIndex) {
        int index = table.findIndex(name, value);
        HeaderApproach approach;

        if (index == 0) {
            // neither name nor value exists in an index
            if (shouldIndex) {
                table.add(name, value);
            }
            approach = new HeaderApproach(shouldIndex, neverIndex, true, true, 0);
        } else if (index > 0) {
            // this is the exact same name and value
            approach = new HeaderApproach(false, neverIndex, false, false, index);
        } else {
            // same name
            if (shouldIndex) {
                table.add(name, value);
            }
            // in both cases, we use index to record name
            approach = new HeaderApproach(shouldIndex, neverIndex, false, true, -index);
        }

        approach.write(huffman, buffer, name, value);
    }

    private void validateEncoding() {
        if (pseudoHeaders.hasStatus()) {
            Http2HuffmanEncoder.validateLatin1(pseudoHeaders.status().codeText());
        }
        if (pseudoHeaders.hasMethod()) {
            Http2HuffmanEncoder.validateLatin1(pseudoHeaders.method().text());
        }
        if (pseudoHeaders.hasScheme()) {
            Http2HuffmanEncoder.validateLatin1(pseudoHeaders.scheme());
        }
        if (pseudoHeaders.hasPath()) {
            Http2HuffmanEncoder.validateLatin1(pseudoHeaders.path());
        }
        if (pseudoHeaders.hasAuthority()) {
            Http2HuffmanEncoder.validateLatin1(pseudoHeaders.authority());
        }

        for (Header header : headers) {
            HeaderName headerName = header.headerName();
            String lowerCaseName = headerName.lowerCase();
            if (headerName.index() < 0 || lowerCaseName.isEmpty() || lowerCaseName.charAt(0) == ':') {
                HttpToken.validate(lowerCaseName);
            }
            if (header.valueCount() == 1) {
                Http2HuffmanEncoder.validateLatin1(header.get());
            } else {
                header.allValues().forEach(Http2HuffmanEncoder::validateLatin1);
            }
        }
    }

    private void writeHeader(BufferData buffer,
                             StaticHeader header) {
        buffer.writeHpackInt(header.index, 0b10000000, 7);
    }

    enum StaticHeader implements IndexedHeaderRecord {
        AUTHORITY(1, AUTHORITY_NAME, true),
        METHOD_GET(2, METHOD_NAME, "GET"),
        METHOD_POST(3, METHOD_NAME, "POST"),
        PATH_ROOT(4, PATH_NAME, "/"),
        PATH_INDEX(5, PATH_NAME, "/index.html"),
        SCHEME_HTTP(6, SCHEME_NAME, "http"),
        SCHEME_HTTPS(7, SCHEME_NAME, "https"),
        STATUS_200(8, STATUS_NAME, "200"),
        STATUS_204(9, STATUS_NAME, "204"),
        STATUS_206(10, STATUS_NAME, "206"),
        STATUS_304(11, STATUS_NAME, "304"),
        STATUS_400(12, STATUS_NAME, "400"),
        STATUS_404(13, STATUS_NAME, "404"),
        STATUS_500(14, STATUS_NAME, "500"),
        ACCEPT_CHARSET(15, HeaderNames.ACCEPT_CHARSET),
        ACCEPT_ENCODING(16, HeaderNames.ACCEPT_ENCODING, "gzip, deflate", false),
        ACCEPT_LANGUAGE(17, HeaderNames.ACCEPT_LANGUAGE),
        ACCEPT_RANGES(18, HeaderNames.ACCEPT_RANGES),
        ACCEPT(19, HeaderNames.ACCEPT),
        ACCESS_CONTROL_ALLOW_ORIGIN(20, HeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN),
        AGE(21, HeaderNames.AGE),
        ALLOW(22, HeaderNames.ALLOW),
        AUTHORIZATION(23, HeaderNames.AUTHORIZATION),
        CACHE_CONTROL(24, HeaderNames.CACHE_CONTROL),
        CONTENT_DISPOSITION(25, HeaderNames.CONTENT_DISPOSITION),
        CONTENT_ENCODING(26, HeaderNames.CONTENT_ENCODING),
        CONTENT_LANGUAGE(27, HeaderNames.CONTENT_LANGUAGE),
        CONTENT_LENGTH(28, HeaderNames.CONTENT_LENGTH),
        CONTENT_LOCATION(29, HeaderNames.CONTENT_LOCATION),
        CONTENT_RANGE(30, HeaderNames.CONTENT_RANGE),
        CONTENT_TYPE(31, HeaderNames.CONTENT_TYPE),
        COOKIE(32, HeaderNames.COOKIE),
        DATE(33, HeaderNames.DATE),
        ETAG(34, HeaderNames.ETAG),
        EXPECT(35, HeaderNames.EXPECT),
        EXPIRES(36, HeaderNames.EXPIRES),
        FROM(37, HeaderNames.FROM),
        HOST(38, HeaderNames.HOST),
        IF_MATCH(39, HeaderNames.IF_MATCH),
        IF_MODIFIED_SINCE(40, HeaderNames.IF_MODIFIED_SINCE),
        IF_NONE_MATCH(41, HeaderNames.IF_NONE_MATCH),
        IF_RANGE(42, HeaderNames.IF_RANGE),
        IF_UNMODIFIED_SINCE(43, HeaderNames.IF_UNMODIFIED_SINCE),
        LAST_MODIFIED(44, HeaderNames.LAST_MODIFIED),
        LINK(45, HeaderNames.LINK),
        LOCATION(46, HeaderNames.LOCATION),
        MAX_FORWARDS(47, HeaderNames.MAX_FORWARDS),
        PROXY_AUTHENTICATE(48, HeaderNames.PROXY_AUTHENTICATE),
        PROXY_AUTHORIZATION(49, HeaderNames.PROXY_AUTHORIZATION),
        RANGE(50, HeaderNames.RANGE),
        REFERER(51, HeaderNames.REFERER),
        REFRESH(52, HeaderNames.REFRESH),
        RETRY_AFTER(53, HeaderNames.RETRY_AFTER),
        SERVER(54, HeaderNames.SERVER),
        SET_COOKIE(55, HeaderNames.SET_COOKIE),
        STRICT_TRANSPORT_SECURITY(56, HeaderNames.STRICT_TRANSPORT_SECURITY),
        TRANSFER_ENCODING(57, HeaderNames.TRANSFER_ENCODING),
        USER_AGENT(58, HeaderNames.USER_AGENT),
        VARY(59, HeaderNames.VARY),
        VIA(60, HeaderNames.VIA),
        WWW_AUTHENTICATE(61, HeaderNames.WWW_AUTHENTICATE);

        /**
         * Maximal index of the static table of headers.
         */
        public static final int MAX_INDEX;

        private static final Map<Integer, StaticHeader> BY_INDEX = new HashMap<>();
        private static final Map<String, StaticHeader> BY_NAME_NO_VALUE = new HashMap<>();
        private static final Map<String, Map<String, StaticHeader>> BY_NAME_VALUE = new HashMap<>();

        static {
            int maxIndex = 0;

            for (StaticHeader predefinedHeader : StaticHeader.values()) {
                BY_INDEX.put(predefinedHeader.index(), predefinedHeader);
                maxIndex = Math.max(maxIndex, predefinedHeader.index);
                // Indexed headers may be referenced either with or without value, so we need to store them in both tables
                if (predefinedHeader.hasValue()) {
                    BY_NAME_VALUE.computeIfAbsent(predefinedHeader.headerName().lowerCase(), it -> new HashMap<>())
                            .put(predefinedHeader.value(), predefinedHeader);
                }
                BY_NAME_NO_VALUE.putIfAbsent(predefinedHeader.headerName().lowerCase(), predefinedHeader);
            }

            MAX_INDEX = maxIndex;
        }

        private final boolean isPseudoHeader;
        private final int index;
        private final HeaderName name;
        private final String value;
        private final boolean hasValue;

        StaticHeader(int index, HeaderName name) {
            this(index, name, false);
        }

        StaticHeader(int index, HeaderName name, boolean isPseudoHeader) {
            this.index = index;
            this.name = name;
            this.value = null;
            this.hasValue = false;
            this.isPseudoHeader = isPseudoHeader;
        }

        StaticHeader(int index, HeaderName name, String value) {
            this(index, name, value, true);
        }

        StaticHeader(int index, HeaderName name, String value, boolean isPseudoHeader) {
            this.index = index;
            this.name = name;
            this.value = value;
            this.hasValue = true;
            this.isPseudoHeader = isPseudoHeader;
        }

        static StaticHeader get(int index) {
            if (index > MAX_INDEX) {
                throw new IllegalArgumentException("Max index for predefined headers is " + MAX_INDEX
                                                           + ", but requested " + index);
            }
            return BY_INDEX.get(index);
        }

        static StaticHeader find(HeaderName headerName, String headerValue) {
            Map<String, StaticHeader> map = BY_NAME_VALUE.get(headerName.lowerCase());
            if (map == null) {
                return BY_NAME_NO_VALUE.get(headerName.lowerCase());
            }
            StaticHeader staticHeader = map.get(headerValue);
            if (staticHeader == null) {
                return BY_NAME_NO_VALUE.get(headerName.lowerCase());
            }
            return staticHeader;
        }

        @Override
        public int index() {
            return index;
        }

        @Override
        public HeaderName headerName() {
            return name;
        }

        @Override
        public String value() {
            return value;
        }

        boolean hasValue() {
            return hasValue;
        }
    }

    interface HeaderRecord {
        HeaderName headerName();

        String value();
    }

    interface IndexedHeaderRecord extends HeaderRecord {
        int index();
    }

    private static class HeaderApproach {
        private final boolean addToIndex;
        private final boolean neverIndex;
        private final boolean hasName;
        private final boolean hasValue;
        private final boolean tableSizeUpdate;
        private final int number;

        private HeaderApproach(boolean addToIndex,
                               boolean neverIndex,
                               boolean hasName,
                               boolean hasValue,
                               int number) {
            this.addToIndex = addToIndex;
            this.neverIndex = neverIndex;
            this.hasName = hasName;
            this.hasValue = hasValue;
            this.tableSizeUpdate = false;
            this.number = number;
        }

        HeaderApproach(int size) {
            this.tableSizeUpdate = true;
            this.number = size;
            this.addToIndex = false;
            this.neverIndex = false;
            this.hasValue = false;
            this.hasName = false;
        }

        static HeaderApproach resolve(BufferData data) {
            int value = data.read();
            HeaderApproach approach = resolve(data, value);
            //            System.out.println("Decoded value " + Integer.toBinaryString(value) + " as " + approach + " (maybe
            //            used more bytes)");
            return approach;
        }

        static HeaderApproach resolve(BufferData data, int value) {
            /*
            The mask has 8 bits
             0 0 0 0 0 0 0 0 - do not add to index, custom name and custom value
             0 1 0 0 0 0 0 0 - add to index (custom name and value)
             0 0 0 1 0 0 0 0 - never index, custom name and custom value
             0 0 0 0 - do not add to index, indexed name and custom value
             0 0 0 1 - never index, indexed name and custom value
             0 0 1 - dynamic table size update
             1 - indexed
             0 1 - indexed name with custom value, add to index
            */

            // literal header field with no indexing - 0b00000000
            if (value == 0) {
                return new HeaderApproach(false, false, true, true, 0);
            }
            // literal header field with indexing - 0b01000000
            if (value == 0b01000000) {
                return new HeaderApproach(true, false, true, true, 0);
            }
            // literal header value without indexing - 0b00010000
            if (value == 0b00010000) {
                return new HeaderApproach(false, true, true, true, 0);
            }

            try {
                // name and value from index - 0b1xxxxxxx
                if ((value & 0b10000000) != 0) {
                    int indexPart = data.readHpackInt(value, 7);
                    return new HeaderApproach(false, false, false, false, indexPart);
                }

                // name from index, literal value, index - 0b01xxxxxx
                if ((value & 0b11000000) == 0b01000000) {
                    int indexPart = data.readHpackInt(value, 6);
                    return new HeaderApproach(true, false, false, true, indexPart);
                }

                // dynamic table size update
                if ((value & 0b11100000) == 0b00100000) {
                    int size = data.readHpackInt(value, 5);
                    return new HeaderApproach(size);
                }

                if ((value & 0b11110000) == 0) {
                    int indexPart = data.readHpackInt(value, 4);
                    return new HeaderApproach(false, false, false, true, indexPart);
                }
                if ((value & 0b11110000) == 0b00010000) {
                    int indexPart = data.readHpackInt(value, 4);
                    return new HeaderApproach(false, true, false, true, indexPart);
                }
            } catch (IllegalArgumentException e) {
                throw new Http2Exception(Http2ErrorCode.COMPRESSION, "Invalid HPACK integer", e);
            }

            throw new Http2Exception(Http2ErrorCode.COMPRESSION,
                                     "Header approach cannot be determined from value " + value);
        }

        @Override
        public String toString() {
            if (tableSizeUpdate) {
                return "table_size_update: " + number;
            } else {
                return (addToIndex ? "do_index" : "do_not_index")
                        + ", " + (neverIndex ? "never_index" : "may_index")
                        + ", " + (hasName ? "name_from_stream" : "name_from_indexed")
                        + ", " + (hasValue ? "value_from_stream" : "value_from_indexed")
                        + ", " + number;
            }
        }

        public void write(Http2HuffmanEncoder huffman, BufferData buffer, HeaderName headerName, String value) {
            /*
             0   1   2   3   4   5   6   7
           +---+---+---+---+---+---+---+---+
           | 0 | 0 | 0 | 0 |  Index (4+)   |
           +---+---+-----------------------+
           | H |     Value Length (7+)     |
           +---+---------------------------+
           | Value String (Length octets)  |
           +-------------------------------+
             */
            // write flags + index beginning
            boolean writeValue = hasValue;
            if (neverIndex) {
                if (hasName) {
                    // never indexed, custom name and value
                    buffer.writeInt8(0b00010000);
                } else {
                    // indexed name
                    if (!writeValue) {
                        // this is garbage, cannot "never index" a header that is already indexed
                        if (LOGGER.isLoggable(DEBUG)) {
                            LOGGER.log(DEBUG, "Never index on field with indexed value: "
                                    + LogFormatter.escape(headerName.defaultCase()));
                        }

                        writeValue = true;
                    }
                    buffer.writeHpackInt(number, 0b00010000, 4);
                }
            } else if (addToIndex) {
                if (hasName) {
                    // index, custom name and value
                    buffer.writeInt8(0b01000000);
                } else {
                    // index and name from index
                    if (!writeValue) {
                        if (LOGGER.isLoggable(DEBUG)) {
                            LOGGER.log(DEBUG, "Index on field with indexed value: "
                                    + LogFormatter.escape(headerName.defaultCase()));
                        }
                        writeValue = true;
                    }
                    buffer.writeHpackInt(number, 0b01000000, 6);
                }
            } else {
                // do not add to index
                if (hasName) {
                    // custom name and value
                    buffer.write(0);
                } else {
                    // indexed name
                    if (writeValue) {
                        // indexed name, custom value
                        buffer.writeHpackInt(number, 0, 4);
                    } else {
                        // indexed name, indexed value
                        buffer.writeHpackInt(number, 0b10000000, 7);
                    }
                }
            }

            if (hasName) {
                String name = headerName.lowerCase();
                if (name.length() > 3) {
                    huffman.encodeValidated(buffer, name);
                } else {
                    byte[] nameBytes = name.getBytes(StandardCharsets.US_ASCII);
                    buffer.writeHpackInt(nameBytes.length, 0, 7);
                    buffer.write(nameBytes);
                }

            }
            if (writeValue) {
                if (value.length() > 3) {
                    huffman.encodeValidated(buffer, value);
                } else {
                    byte[] valueBytes = Http2HuffmanEncoder.encodeLatin1(value);
                    buffer.writeHpackInt(valueBytes.length, 0, 7);
                    buffer.write(valueBytes);
                }

            }
        }

    }

    /**
     * There is one dynamic table for inbound headers and one for outbound headers for each connection.
     * This is to minimize the size of headers on the transport.
     * The table caches header names and values and then uses indexes only when transferring headers over network.
     */
    public static class DynamicTable {
        private final List<DynamicHeader> headers = new ArrayList<>();
        private volatile long protocolMaxTableSize;
        private long maxTableSize;
        private int currentTableSize;

        private DynamicTable(long protocolMaxTableSize) {
            this.protocolMaxTableSize = protocolMaxTableSize;
            this.maxTableSize = protocolMaxTableSize;
        }

        /**
         * Create dynamic header table with the defined size.
         *
         * @param maxTableSize size in bytes
         * @return new dynamic table
         */
        public static DynamicTable create(long maxTableSize) {
            return new DynamicTable(maxTableSize);
        }

        static DynamicTable create(Http2Settings settings) {
            return create(settings.value(Http2Setting.HEADER_TABLE_SIZE));
        }

        /**
         * Update protocol max table size.
         *
         * @param number maximal table size in bytes
         */
        public void protocolMaxTableSize(long number) {
            this.protocolMaxTableSize = number;
        }

        HeaderRecord get(int index) {
            if (index > StaticHeader.MAX_INDEX) {
                return doGet(index - StaticHeader.MAX_INDEX);
            } else {
                return StaticHeader.get(index);
            }
        }

        void maxTableSize(long number) {
            if (number > protocolMaxTableSize) {
                throw new Http2Exception(Http2ErrorCode.COMPRESSION, "Attempt to set larger size than protocol max");
            }
            this.maxTableSize = number;
            if (maxTableSize == 0) {
                headers.clear();
                currentTableSize = 0;
            }
            while (maxTableSize < currentTableSize) {
                evict();
            }
        }

        int add(HeaderName headerName, String headerValue) {
            String name = headerName.lowerCase();
            int size = name.length() + headerValue.length() + 32;

            if (currentTableSize + size <= maxTableSize) {
                // fast path
                return add(headerName, headerValue, size);
            }

            // RFC 7541, Section 4.4: an entry larger than the maximum empties the table
            // and is not inserted.
            if (size > maxTableSize) {
                headers.clear();
                currentTableSize = 0;
                return -1;
            }

            while ((currentTableSize + size) > maxTableSize) {
                evict();
            }

            if (maxTableSize - currentTableSize < size) {
                throw new Http2Exception(Http2ErrorCode.COMPRESSION,
                                         "Cannot add header record, max table size too low. "
                                                 + "current size: " + currentTableSize + ", max size: " + maxTableSize + ","
                                                 + " header size: " + size);
            }

            return add(headerName, headerValue, size);
        }

        long protocolMaxTableSize() {
            return protocolMaxTableSize;
        }

        long maxTableSize() {
            return maxTableSize;
        }

        int currentTableSize() {
            return currentTableSize;
        }

        DynamicTable copy() {
            DynamicTable copy = new DynamicTable(protocolMaxTableSize);
            copy.headers.addAll(headers);
            copy.maxTableSize = maxTableSize;
            copy.currentTableSize = currentTableSize;
            return copy;
        }

        void restore(DynamicTable snapshot) {
            headers.clear();
            headers.addAll(snapshot.headers);
            protocolMaxTableSize = snapshot.protocolMaxTableSize;
            maxTableSize = snapshot.maxTableSize;
            currentTableSize = snapshot.currentTableSize;
        }

        private int findIndex(HeaderName headerName, String headerValue) {
            StaticHeader staticHeader = StaticHeader.find(headerName, headerValue);
            int candidate = 0;

            if (staticHeader != null) {
                if (staticHeader.name.equals(headerName)
                        && staticHeader.hasValue
                        && staticHeader.value().equals(headerValue)) {
                    return staticHeader.index();
                }
                candidate = staticHeader.index();
            }
            for (int i = 0; i < headers.size(); i++) {
                DynamicHeader header = headers.get(i);
                if (header.headerName.equals(headerName)) {
                    int index = StaticHeader.MAX_INDEX + i + 1;
                    if (header.value().equals(headerValue)) {
                        return index;
                    }
                    if (candidate == 0) {
                        candidate = index;
                    }
                }
            }

            return -candidate;
        }

        private void evict() {
            if (headers.isEmpty()) {
                currentTableSize = 0;
                return;
            }
            DynamicHeader removed = headers.remove(headers.size() - 1);

            if (removed != null) {
                currentTableSize -= removed.size();
            }
        }

        private int add(HeaderName name, String value, int size) {
            headers.add(0, new DynamicHeader(name, value, size));
            currentTableSize += size;
            return 0;
        }

        private HeaderRecord doGet(int index) {
            try {
                // table is 1 based, list is 0 based
                return headers.get(index - 1);
            } catch (IndexOutOfBoundsException e) {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL,
                                         "Dynamic table does not contain required header at index " + index);
            }
        }
    }

    private record DynamicHeader(HeaderName headerName, String value, int size) implements HeaderRecord {
    }

    private static class PseudoHeaders {
        private final boolean caseSensitiveMethods;
        private String authority;
        private Method method;
        private IllegalArgumentException methodFailure;
        private String path;
        private String scheme;
        private Status status;
        private boolean invalidStatus;
        private byte neverIndexMask;
        private boolean decodedOnly;
        private int size;

        private PseudoHeaders() {
            this(false);
        }

        private PseudoHeaders(boolean caseSensitiveMethods) {
            this.caseSensitiveMethods = caseSensitiveMethods;
        }

        public int size() {
            return size;
        }

        void recordIndexing(int field, boolean neverIndex) {
            if (neverIndex) {
                neverIndexMask |= field;
            }
        }

        boolean neverIndex(int field) {
            return (neverIndexMask & field) != 0;
        }

        @Override
        public String toString() {
            return "PseudoHeaders{"
                    + "authority='" + authority + '\''
                    + ", method=" + method
                    + ", path='" + path + '\''
                    + ", scheme='" + scheme + '\''
                    + ", status=" + status
                    + '}';
        }

        PseudoHeaders authority(String authority) {
            this.authority = authority;
            size++;
            return this;
        }

        void decodedMethod(String method) {
            try {
                method(method);
            } catch (IllegalArgumentException e) {
                // Finish decoding the header block so the connection's HPACK table remains synchronized.
                methodFailure = e;
                size++;
            }
        }

        void method(String method) {
            method(caseSensitiveMethods ? Method.createCaseSensitive(method) : Method.create(method));
        }

        PseudoHeaders method(Method method) {
            this.method = method;
            this.methodFailure = null;
            size++;
            return this;
        }

        PseudoHeaders path(String path) {
            this.path = path;
            size++;
            return this;
        }

        PseudoHeaders scheme(String scheme) {
            this.scheme = scheme;
            size++;
            return this;
        }

        void decodedStatus(String value) {
            if (value.length() == 3) {
                int hundreds = value.charAt(0) - '0';
                int tens = value.charAt(1) - '0';
                int units = value.charAt(2) - '0';
                if (hundreds >= 0 && hundreds <= 9 && tens >= 0 && tens <= 9 && units >= 0 && units <= 9) {
                    status(Status.create(hundreds * 100 + tens * 10 + units));
                    return;
                }
            }
            // Finish decoding so subsequent streams can use the connection's updated HPACK table.
            invalidStatus = true;
            size++;
        }

        void status(String status) {
            status(Status.create(Integer.parseInt(status)));
        }

        PseudoHeaders status(Status status) {
            if (!hasStatus()) {
                size++;
            }
            this.status = status;
            this.invalidStatus = false;
            return this;
        }

        void validateStatus() {
            if (invalidStatus || (status != null && status.family() == Status.Family.OTHER)) {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Invalid :status pseudo header");
            }
        }

        boolean hasAuthority() {
            return authority != null;
        }

        String authority() {
            return authority;
        }

        boolean hasMethod() {
            return method != null || methodFailure != null;
        }

        Method method() {
            if (methodFailure != null) {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Invalid :method pseudo header", methodFailure);
            }
            return method;
        }

        boolean hasPath() {
            return path != null;
        }

        String path() {
            return path;
        }

        boolean hasScheme() {
            return scheme != null;
        }

        String scheme() {
            return scheme;
        }

        boolean hasStatus() {
            return status != null || invalidStatus;
        }

        Status status() {
            if (invalidStatus) {
                throw new Http2Exception(Http2ErrorCode.PROTOCOL, "Invalid :status pseudo header");
            }
            return status;
        }
    }

}
