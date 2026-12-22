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

package io.helidon.webserver.http1;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.function.Supplier;

import io.helidon.common.Api;
import io.helidon.common.ParserHelper;
import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataListener;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.concurrency.limits.Limit;
import io.helidon.common.concurrency.limits.LimitAlgorithm;
import io.helidon.common.socket.SocketWriterException;
import io.helidon.common.task.InterruptableTask;
import io.helidon.common.tls.TlsUtils;
import io.helidon.common.uri.UriValidator;
import io.helidon.http.BadRequestException;
import io.helidon.http.DateTime;
import io.helidon.http.DirectHandler;
import io.helidon.http.DirectHandler.EventType;
import io.helidon.http.Header;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.HtmlEncoder;
import io.helidon.http.HttpPrologue;
import io.helidon.http.HttpTransportObserver.ConnectionObservation;
import io.helidon.http.HttpTransportObserver.ConnectionOutcome;
import io.helidon.http.HttpTransportObserver.StreamObservation;
import io.helidon.http.HttpTransportObserver.StreamOutcome;
import io.helidon.http.InternalServerException;
import io.helidon.http.Method;
import io.helidon.http.RequestException;
import io.helidon.http.RequestedUriDiscoveryContext;
import io.helidon.http.ServerRequestHeaders;
import io.helidon.http.ServerResponseHeaders;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.encoding.ContentDecoder;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ErrorHandling;
import io.helidon.webserver.HttpTransportObserverSupport;
import io.helidon.webserver.ProxyProtocolData;
import io.helidon.webserver.ServerConnectionException;
import io.helidon.webserver.SniRequestSupport;
import io.helidon.webserver.http.DirectTransportRequest;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http1.spi.Http1RoutedUpgrade;
import io.helidon.webserver.http1.spi.Http1RoutedUpgrader;
import io.helidon.webserver.http1.spi.Http1UpgradeResult;
import io.helidon.webserver.http1.spi.Http1UpgradeRouting;
import io.helidon.webserver.http1.spi.Http1Upgrader;
import io.helidon.webserver.spi.ServerConnection;

import static io.helidon.http.HeaderNames.X_FORWARDED_FOR;
import static io.helidon.http.HeaderNames.X_FORWARDED_PORT;
import static io.helidon.http.HeaderNames.X_HELIDON_CN;
import static io.helidon.http.HttpTransportObserver.Direction.BIDIRECTIONAL;
import static io.helidon.http.HttpTransportObserver.Initiator.REMOTE;
import static io.helidon.http.HttpTransportObserver.PROTOCOL_HTTP_1_1;
import static io.helidon.webserver.HttpTransportObserverSupport.isTimeout;
import static io.helidon.webserver.ProxyProtocolData.Family.IPv4;
import static io.helidon.webserver.ProxyProtocolData.Family.IPv6;
import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.TRACE;
import static java.lang.System.Logger.Level.WARNING;

/**
 * HTTP/1.1 server connection.
 */
@Api.Internal
public class Http1Connection implements ServerConnection, InterruptableTask<Void> {
    static final byte[] CONTINUE_100 = "HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.UTF_8);
    private static final int ENTITY_CLEANUP_LIMIT = 8192;
    private static final System.Logger LOGGER = System.getLogger(Http1Connection.class.getName());
    private static final Supplier<RequestException> INVALID_SIZE_EXCEPTION_SUPPLIER =
            () -> RequestException.builder()
                    .type(EventType.BAD_REQUEST)
                    .message("Chunk size is invalid")
                    .build();
    private final ConnectionContext ctx;
    private final Http1Config http1Config;
    private final DataWriter writer;
    private final DataReader reader;
    private final Map<String, Http1Upgrader> upgradeProviderMap;
    private final boolean canUpgrade;
    private final Http1Headers http1headers;
    private final Http1Prologue http1prologue;
    private final ContentEncodingContext contentEncodingContext;
    private final HttpRouting routing;
    private final long maxPayloadSize;
    private final Http1ConnectionListener recvListener;
    private final Http1ConnectionListener sendListener;
    private final DataListener<ConnectionContext> readerListener;
    private final Header altSvcHeader;
    private final ConnectionObservation transportObservation;
    private final boolean transportObserved;

    // overall connection
    private int requestId;
    private long currentEntitySize;
    private long currentEntitySizeRead;
    private int currentChunkRemaining;
    private boolean chunkTerminatorPending;
    private boolean entityCleanupDecided;
    private boolean entityCleanupComplete;
    private boolean protocolSelected;
    private boolean applicationProcessing;
    private StreamObservation currentStream = StreamObservation.noop();
    private boolean currentStreamOpen;
    private HttpPrologue currentPrologue;
    private WritableHeaders<?> currentHeaders;

    private volatile Thread myThread;
    private volatile boolean canRun = true;
    private volatile boolean currentlyReadingPrologue;
    private volatile ZonedDateTime lastRequestTimestamp;
    private volatile ServerConnection upgradeConnection;

    /**
     * Create a new connection.
     *
     * @param ctx                connection context
     * @param http1Config        connection provider configuration
     * @param upgradeProviderMap map of upgrade providers (protocol id to provider)
     */
    Http1Connection(ConnectionContext ctx,
                    Http1Config http1Config,
                    Map<String, Http1Upgrader> upgradeProviderMap) {
        this(ctx, http1Config, upgradeProviderMap, null);
    }

    /**
     * Create a new connection with an alternative service advertisement.
     *
     * @param ctx                connection context
     * @param http1Config        connection provider configuration
     * @param upgradeProviderMap map of upgrade providers (protocol id to provider)
     * @param altSvcHeader       alternative service header
     */
    Http1Connection(ConnectionContext ctx,
                    Http1Config http1Config,
                    Map<String, Http1Upgrader> upgradeProviderMap,
                    Header altSvcHeader) {
        this.ctx = ctx;
        this.transportObservation = HttpTransportObserverSupport.connection(ctx);
        this.transportObserved = transportObservation != ConnectionObservation.noop();
        this.writer = ctx.dataWriter();
        this.reader = ctx.dataReader();
        this.http1Config = http1Config;
        this.upgradeProviderMap = upgradeProviderMap;
        this.canUpgrade = !upgradeProviderMap.isEmpty();
        this.recvListener = http1Config.compositeReceiveListener();
        this.sendListener = http1Config.compositeSendListener();
        // Stop forwarding on handoff without overwriting a listener installed by the upgrader.
        this.readerListener = new DataListener<>() {
            @Override
            public void data(ConnectionContext context, byte[] data, int position, int length) {
                if (upgradeConnection == null) {
                    recvListener.data(context, data, position, length);
                }
            }
        };
        this.reader.listener(readerListener, ctx);
        this.http1headers = new Http1Headers(reader, http1Config.maxHeadersSize(), http1Config.validateRequestHeaders());
        this.http1prologue = new Http1Prologue(reader, http1Config.maxPrologueLength(), http1Config.validatePath());
        this.contentEncodingContext = ctx.listenerContext().contentEncodingContext();
        this.routing = ctx.router().routing(HttpRouting.class, HttpRouting.empty());
        this.maxPayloadSize = ctx.listenerContext().config().maxPayloadSize();
        this.altSvcHeader = altSvcHeader;
        this.lastRequestTimestamp = DateTime.timestamp();
    }

    static void validateHostHeader(HttpPrologue prologue, WritableHeaders<?> headers, boolean fullValidation) {
        if (fullValidation) {
            try {
                doValidateHostHeader(prologue, headers);
            } catch (IllegalArgumentException e) {
                throw RequestException.builder()
                        .type(EventType.BAD_REQUEST)
                        .status(Status.BAD_REQUEST_400)
                        .request(DirectTransportRequest.create(prologue, headers))
                        .setKeepAlive(false)
                        .message("Invalid Host header: " + e.getMessage())
                        .cause(e)
                        .build();
            }
        } else {
            simpleHostHeaderValidation(prologue, headers);
        }
    }

    @Override
    public boolean canInterrupt() {
        if (upgradeConnection == null) {
            return currentlyReadingPrologue;
        }
        return true;
    }

    @Override
    public void handle(Limit limit) throws InterruptedException {
        this.myThread = Thread.currentThread();
        try {
            ProxyProtocolData proxyProtocolData = ctx.proxyProtocolData().orElse(null);
            while (canRun) {
                clearCurrentRequest();
                currentlyReadingPrologue = true;
                HttpPrologue prologue = http1prologue.readPrologue();
                currentPrologue = prologue;
                currentlyReadingPrologue = false;
                lastRequestTimestamp = DateTime.timestamp();
                recvListener.prologue(ctx, prologue);
                currentEntitySize = 0;
                currentEntitySizeRead = 0;
                currentChunkRemaining = 0;
                chunkTerminatorPending = false;
                if (http1Config.validatePrologue()) {
                    validatePrologue(prologue);
                }
                openStream();
                WritableHeaders<?> headers = http1headers.readHeaders(prologue);
                currentHeaders = headers;
                if (http1Config.validateRequestHeaders()) {
                    validateHostHeader(prologue, headers, true);
                }
                ctx.sniContext().ifPresent(sniContext -> {
                    String authority = Http1RequestTarget.requestAuthority(prologue, headers);
                    SniRequestSupport.validateAuthority(sniContext, prologue, headers, authority);
                });
                headers.remove(X_HELIDON_CN);
                ctx.remotePeer().tlsCertificates().flatMap(TlsUtils::parseCn)
                        .ifPresent(name -> headers.set(X_HELIDON_CN, name));
                // X-Forwarded-For is an IP list, so do not expose UNIX paths that may contain invalid header characters.
                if (proxyProtocolData != null) {
                    headers.remove(X_FORWARDED_FOR);
                    headers.remove(X_FORWARDED_PORT);
                    ProxyProtocolData.Family family = proxyProtocolData.family();
                    String sourceAddress = proxyProtocolData.sourceAddress();
                    if ((family == IPv4 || family == IPv6) && !sourceAddress.isEmpty()) {
                        headers.set(X_FORWARDED_FOR, sourceAddress);
                    }
                    int destPort = proxyProtocolData.destPort();
                    if (destPort != -1) {
                        headers.set(X_FORWARDED_PORT, destPort);
                    }
                }
                validateRequestTarget(prologue, headers);
                recvListener.headers(ctx, headers);
                if (canUpgrade && headers.contains(HeaderNames.UPGRADE)) {
                    if (upgradeHasEntity(headers)) {
                        ctx.log(LOGGER, DEBUG, "Protocol upgrade for a request with a payload ignored");
                    } else {
                        Http1Upgrader upgrader = upgradeProviderMap.get(headers.get(HeaderNames.UPGRADE).get());
                        if (upgrader != null) {
                            if (upgrader instanceof Http1RoutedUpgrader routedUpgrader) {
                                Optional<Http1RoutedUpgrade> routedUpgrade =
                                        Objects.requireNonNull(routedUpgrader.routedUpgrade(ctx, prologue, headers));
                                if (routedUpgrade.isPresent()) {
                                    if (!(routing instanceof Http1UpgradeRouting upgradeRouting)) {
                                        throw new IllegalStateException("HTTP routing does not support routed protocol upgrade");
                                    }
                                    LimitAlgorithm.Outcome outcome = limit.tryAcquireOutcome(true);
                                    if (outcome.disposition() != LimitAlgorithm.Outcome.Disposition.ACCEPTED) {
                                        throw tooManyConcurrentRequests(prologue, headers);
                                    }
                                    LimitAlgorithm.Outcome.Accepted accepted = (LimitAlgorithm.Outcome.Accepted) outcome;
                                    LimitAlgorithm.Token permit = accepted.token();
                                    ServerConnection routedUpgradeConnection = null;
                                    boolean keepConnectionOpen = true;
                                    boolean permitCompleted = false;
                                    try {
                                        this.lastRequestTimestamp = DateTime.timestamp();
                                        Http1ServerRequest request = createNoEntityRequest(prologue, headers, accepted);
                                        Http1ServerResponse response = createResponse(request, !headers.containsToken(
                                                HeaderValues.CONNECTION_CLOSE));
                                        applicationProcessing(true);
                                        Http1UpgradeResult upgradeResult = Objects.requireNonNull(upgradeRouting.routeUpgrade(
                                                ctx, request, response, response, routedUpgrade.get()));
                                        switch (upgradeResult.kind()) {
                                        case UPGRADED:
                                            routedUpgradeConnection = upgradeResult.connection()
                                                    .orElseThrow(() -> new IllegalStateException(
                                                            "Routed upgrade result must include an upgraded connection"));
                                            permit.success();
                                            permitCompleted = true;
                                            this.lastRequestTimestamp = DateTime.timestamp();
                                            break;
                                        case RESPONDED:
                                            keepConnectionOpen = response.keepConnectionOpen();
                                            permit.success();
                                            permitCompleted = true;
                                            this.lastRequestTimestamp = DateTime.timestamp();
                                            if (!keepConnectionOpen) {
                                                flushBeforeClose();
                                            }
                                            break;
                                        default:
                                            throw new IllegalStateException("Unknown routed upgrade result kind");
                                        }
                                    } catch (Throwable e) {
                                        if (!permitCompleted) {
                                            permit.dropped();
                                        }
                                        throw e;
                                    }
                                    if (!keepConnectionOpen) {
                                        recordCloseInitiator(headers);
                                        closeStream(StreamOutcome.COMPLETED);
                                        return;
                                    }
                                    if (routedUpgradeConnection != null) {
                                        closeStream(StreamOutcome.COMPLETED);
                                        handleUpgradeConnection(limit, routedUpgradeConnection);
                                        return;
                                    }
                                    closeStream(StreamOutcome.COMPLETED);
                                    reader.listener(readerListener, ctx);
                                    continue;
                                }
                            } else {
                                applicationProcessing(true);
                                ServerConnection upgradeConnection = upgrader.upgrade(ctx, prologue, headers);
                                // upgrader may decide not to upgrade this connection
                                if (upgradeConnection != null) {
                                    closeStream(StreamOutcome.COMPLETED);
                                    handleUpgradeConnection(limit, upgradeConnection);
                                    return;
                                }
                                applicationProcessing(false);
                            }
                            reader.listener(readerListener, ctx);
                        }
                    }
                }
                LimitAlgorithm.Outcome outcome = limit.tryAcquireOutcome(true);
                if (outcome.disposition() == LimitAlgorithm.Outcome.Disposition.ACCEPTED) {
                    LimitAlgorithm.Outcome.Accepted accepted = (LimitAlgorithm.Outcome.Accepted) outcome;
                    if (!routeWithPermit(prologue, headers, accepted)) {
                        return;
                    }
                } else {
                    throw tooManyConcurrentRequests(prologue, headers);
                }
            }
        } catch (DataReader.InsufficientDataAvailableException e) {
            handleConnectionFailure(new CloseConnectionException("Connection closed by client", e));
        } catch (Throwable failure) {
            handleConnectionFailure(failure);
        }
    }

    @Override
    public Duration idleTime() {
        if (upgradeConnection == null) {
            return Duration.between(lastRequestTimestamp, DateTime.timestamp());
        }
        return upgradeConnection.idleTime();
    }

    @Override
    public void close(boolean interrupt) {
        ctx.log(LOGGER, TRACE, "Requested connection close, interrupt: %s", interrupt);
        // either way, finish
        this.canRun = false;

        if (upgradeConnection == null) {
            if (interrupt) {
                // interrupt regardless of current state
                if (myThread != null) {
                    myThread.interrupt();
                }
            } else if (canInterrupt()) {
                // only interrupt when not processing a request (there is a chance of a race condition, this edge case
                // is ignored
                myThread.interrupt();
            }
        } else {
            upgradeConnection.close(interrupt);
        }
    }

    void reset() {
        currentEntitySize = 0;
        currentEntitySizeRead = 0;
        currentChunkRemaining = 0;
        chunkTerminatorPending = false;
    }

    boolean discardEntity(boolean reuseConnection) {
        if (entityCleanupDecided) {
            return entityCleanupComplete;
        }
        entityCleanupDecided = true;
        if (!reuseConnection) {
            return false;
        }
        if (currentEntitySize != -1) {
            long remaining = currentEntitySize - currentEntitySizeRead;
            if (remaining <= ENTITY_CLEANUP_LIMIT && remaining <= reader.available()) {
                reader.skip((int) remaining);
                currentEntitySizeRead = currentEntitySize;
                entityCleanupComplete = true;
            }
            return entityCleanupComplete;
        }
        int available = Math.min(ENTITY_CLEANUP_LIMIT, reader.available());
        if (available == 0) {
            return false;
        }
        BufferData buffered = reader.getBuffer(available);
        // The finite snapshot keeps the framing parser from requesting transport data.
        byte[] bytes = new byte[available];
        buffered.read(bytes);
        DataReader snapshot = DataReader.create(new Supplier<>() {
            private boolean supplied;

            @Override
            public byte[] get() {
                if (supplied) {
                    return null;
                }
                supplied = true;
                return bytes;
            }
        });
        try {
            while (readChunkData(snapshot, currentPrologue, currentHeaders) != null) {
                // Discard only the bounded wire representation, without invoking entity decoders.
            }
            // Only an empty trailer section can be discarded without invoking the live header parser.
            if (!snapshot.startsWithNewLine()) {
                return false;
            }
            snapshot.skip(2);
            reader.skip(available - snapshot.available());
            entityCleanupComplete = true;
        } catch (RuntimeException _) {
            // Incomplete or invalid framing prevents connection reuse.
        }
        return entityCleanupComplete;
    }

    // Package-private for deterministic tests of immediate 100-Continue writer failures.
    void writeContinue() {
        try {
            writer.writeNow(BufferData.create(CONTINUE_100));
        } catch (SocketWriterException | UncheckedIOException e) {
            throw new ServerConnectionException("Failed to write continue", e);
        }
    }

    private static boolean causedByInsufficientData(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof DataReader.InsufficientDataAvailableException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static RequestException toRequestException(BadRequestException exception,
                                                       HttpPrologue prologue,
                                                       WritableHeaders<?> headers) {
        var builder = RequestException.builder()
                .message(exception.getMessage())
                .cause(exception)
                .type(EventType.BAD_REQUEST)
                .status(exception.status());
        exception.headers().forEach(builder::header);
        if (prologue != null && headers != null) {
            builder.request(DirectTransportRequest.create(prologue, headers));
        }
        return builder.build();
    }

    /**
     * Only accept protocol upgrades if no entity is present. Otherwise, a successful
     * upgrade may result in the request entity interpreted as part of the new protocol
     * data, resulting in a failure.
     *
     * @param headers the HTTP headers in the prologue
     * @return whether to accept or reject the upgrade
     */
    private static boolean upgradeHasEntity(WritableHeaders<?> headers) {
        if (headers.contains(HeaderNames.TRANSFER_ENCODING)) {
            return true;
        }
        try {
            return headers.contentLength().orElse(0) > 0;
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    private static void validateHostPort(String port) {
        if (port.isEmpty()) {
            return;
        }
        for (int i = 0; i < port.length(); i++) {
            char c = port.charAt(i);
            if (c < '0' || c > '9') {
                throw new NumberFormatException("Port is not numeric");
            }
        }
        Integer.parseInt(port);
    }

    private void handleUpgradeConnection(Limit limit, ServerConnection upgradeConnection) throws InterruptedException {
        clearCurrentRequest();
        if (LOGGER.isLoggable(TRACE)) {
            LOGGER.log(TRACE, "Connection upgrade using " + upgradeConnection);
        }
        this.upgradeConnection = upgradeConnection;
        // this will block until the connection terminates
        upgradeConnection.handle(limit);
    }

    private RequestException tooManyConcurrentRequests(HttpPrologue prologue, WritableHeaders<?> headers) {
        ctx.log(LOGGER, TRACE, "Too many concurrent requests, rejecting request and closing connection.");
        return RequestException.builder()
                .setKeepAlive(false)
                .status(Status.SERVICE_UNAVAILABLE_503)
                .type(EventType.OTHER)
                .request(DirectTransportRequest.create(prologue, headers))
                .message("Too Many Concurrent Requests")
                .build();
    }

    private void validatePrologue(HttpPrologue prologue) {
        try {
            // scheme is not validated, as it is fixed and validated by the prologue reader
            UriValidator.validateQuery(prologue.query().rawValue());
            if (prologue.fragment().hasValue()) {
                UriValidator.validateFragment(prologue.fragment().rawValue());
            }
        } catch (IllegalArgumentException e) {
            throw RequestException.builder()
                    .type(EventType.BAD_REQUEST)
                    .status(Status.BAD_REQUEST_400)
                    .request(DirectTransportRequest.create(prologue, ServerRequestHeaders.create()))
                    .setKeepAlive(false)
                    .message(e.getMessage())
                    .safeMessage(true)
                    .cause(e)
                    .build();
        }
    }

    private void validateRequestTarget(HttpPrologue prologue, WritableHeaders<?> headers) {
        if (!(prologue.uriPath() instanceof Http1RequestTarget requestTarget)) {
            return;
        }
        if (requestTarget.httpScheme() && requestTarget.hasUserInfo()) {
            throw Http1RequestTarget.invalid(prologue,
                                             headers,
                                             "HTTP(S) request target userinfo is not allowed",
                                             null);
        }
        String targetAuthority;
        try {
            targetAuthority = requestTarget.authority();
        } catch (IllegalArgumentException e) {
            throw Http1RequestTarget.invalid(prologue,
                                             headers,
                                             "Invalid absolute request-target authority: " + e.getMessage(),
                                             e);
        }
        if (targetAuthority == null) {
            if (requestTarget.httpScheme()) {
                throw Http1RequestTarget.invalid(prologue,
                                                 headers,
                                                 "HTTP(S) request target authority is required",
                                                 null);
            }
            return;
        }
        headers.set(HeaderNames.HOST, targetAuthority);
        if (ctx.isSecure()
                || !requestTarget.httpsScheme()
                || isTrustedSecureGateway(requestTarget.path(), prologue, headers)) {
            return;
        }
        throw RequestException.builder()
                .type(EventType.BAD_REQUEST)
                .status(Status.BAD_REQUEST_400)
                .request(DirectTransportRequest.create(prologue, headers))
                .setKeepAlive(false)
                .message("HTTPS request target requires a secure connection")
                .safeMessage(true)
                .build();
    }

    private boolean isTrustedSecureGateway(String targetPath, HttpPrologue prologue, WritableHeaders<?> headers) {
        Optional<RequestedUriDiscoveryContext> discoveryContext =
                ctx.listenerContext().config().requestedUriDiscoveryContext();
        if (discoveryContext.isEmpty()) {
            return false;
        }
        try {
            return "https".equalsIgnoreCase(discoveryContext.get()
                                                    .uriInfo(ctx.remotePeer().address(),
                                                             ctx.localPeer().address(),
                                                             targetPath,
                                                             ServerRequestHeaders.create(headers),
                                                             prologue.query(),
                                                             false)
                                                    .scheme());
        } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
            throw Http1RequestTarget.invalid(prologue,
                                             headers,
                                             "Invalid requested URI discovery metadata",
                                             e);
        }
    }

    private static void simpleHostHeaderValidation(HttpPrologue prologue, WritableHeaders<?> headers) {
        if (headers.contains(HeaderNames.HOST)) {
            String host = headers.get(HeaderNames.HOST).get();
            // this is what is used to set up URI information, and this MUST work
            int index = host.lastIndexOf(':');
            if (index < 1) {
                return;
            }
            // this may still be an IPv6 address
            if (host.charAt(host.length() - 1) == ']') {
                // IP literal without port
                return;
            }

            try {
                validateHostPort(host.substring(index + 1));
            } catch (NumberFormatException e) {
                throw RequestException.builder()
                        .type(EventType.BAD_REQUEST)
                        .status(Status.BAD_REQUEST_400)
                        .request(DirectTransportRequest.create(prologue, headers))
                        .setKeepAlive(false)
                        .message("Invalid port of the host header: " + HtmlEncoder.encode(host.substring(index + 1)))
                        .build();
            }

        }

    }

    private static void doValidateHostHeader(HttpPrologue prologue, WritableHeaders<?> headers) {
        List<String> hostHeaders = headers.all(HeaderNames.HOST, List::of);
        if (hostHeaders.isEmpty()) {
            throw RequestException.builder()
                    .type(EventType.BAD_REQUEST)
                    .status(Status.BAD_REQUEST_400)
                    .request(DirectTransportRequest.create(prologue, headers))
                    .setKeepAlive(false)
                    .message("Host header must be present in the request")
                    .build();
        }
        if (hostHeaders.size() > 1) {
            throw RequestException.builder()
                    .type(EventType.BAD_REQUEST)
                    .status(Status.BAD_REQUEST_400)
                    .request(DirectTransportRequest.create(prologue, headers))
                    .setKeepAlive(false)
                    .message("Only a single Host header is allowed in request")
                    .build();
        }
        String host = hostHeaders.getFirst();
        if (host.isEmpty()) {
            throw RequestException.builder()
                    .type(EventType.BAD_REQUEST)
                    .status(Status.BAD_REQUEST_400)
                    .request(DirectTransportRequest.create(prologue, headers))
                    .setKeepAlive(false)
                    .message("Host header must not be empty")
                    .build();
        }
        // now host and port must be valid
        int startLiteral = host.indexOf('[');
        int endLiteral = host.lastIndexOf(']');
        if (startLiteral == 0 && endLiteral == host.length() - 1) {
            // this is most likely an IPv6 address without a port
            UriValidator.validateIpLiteral(host);
            return;
        }
        if (startLiteral == 0 && endLiteral == -1) {
            UriValidator.validateIpLiteral(host);
            return;
        }
        int colon = host.lastIndexOf(':');
        if (colon == -1) {
            // only host
            UriValidator.validateNonIpLiteral(host);
            return;
        }

        String portString = host.substring(colon + 1);
        try {
            validateHostPort(portString);
        } catch (NumberFormatException e) {
            throw RequestException.builder()
                    .type(EventType.BAD_REQUEST)
                    .status(Status.BAD_REQUEST_400)
                    .request(DirectTransportRequest.create(prologue, headers))
                    .setKeepAlive(false)
                    .message("Invalid port of the host header: " + HtmlEncoder.encode(portString))
                    .build();
        }
        String hostString = host.substring(0, colon);
        // can be
        // IP-literal [..::]
        if (startLiteral == 0 && endLiteral == hostString.length() - 1) {
            UriValidator.validateIpLiteral(hostString);
            return;
        }

        UriValidator.validateNonIpLiteral(hostString);
    }

    private void clearCurrentRequest() {
        currentPrologue = null;
        currentHeaders = null;
    }

    private boolean routeWithPermit(HttpPrologue prologue,
                                    WritableHeaders<?> headers,
                                    LimitAlgorithm.Outcome.Accepted accepted) {
        LimitAlgorithm.Token permit = accepted.token();
        boolean permitCompleted = false;
        try {
            this.lastRequestTimestamp = DateTime.timestamp();
            boolean keepConnectionOpen = route(prologue, headers, accepted);
            permit.success();
            permitCompleted = true;
            this.lastRequestTimestamp = DateTime.timestamp();
            if (!keepConnectionOpen) {
                flushBeforeClose();
                recordCloseInitiator(headers);
            }
            closeStream(StreamOutcome.COMPLETED);
            return keepConnectionOpen;
        } catch (Throwable e) {
            if (!permitCompleted) {
                permit.dropped();
            }
            throw e;
        }
    }

    private void flushBeforeClose() {
        try {
            writer.flush();
        } catch (RuntimeException e) {
            closeStream(StreamOutcome.ERROR);
            throw new CloseConnectionException("Failed to flush closing response", e);
        }
    }

    private BufferData readEntityFromPipeline(HttpPrologue prologue, WritableHeaders<?> headers) {
        if (entityCleanupDecided) {
            // Cleanup owns the remaining content, including partial framing on a connection that will close.
            return null;
        }
        if (currentEntitySize == -1) {
            // chunked
            return readNextChunk(prologue, headers);
        } else {
            // length
            return readLengthEntity();
        }
    }

    private BufferData readNextChunk(HttpPrologue prologue, WritableHeaders<?> headers) {
        BufferData data = readChunkData(reader, prologue, headers);
        if (data == null) {
            if (reader.startsWithNewLine()) {
                reader.skip(2);
            } else {
                // Consume trailer fields separately from the request headers.
                http1headers.readHeaders(prologue);
            }
            // The body length is now known. Cleanup must leave the next request untouched.
            currentEntitySize = currentEntitySizeRead;
        }
        return data;
    }

    // The zero chunk leaves the reader at the start of the trailer section.
    private BufferData readChunkData(DataReader reader, HttpPrologue prologue, WritableHeaders<?> headers) {
        if (currentChunkRemaining == 0) {
            if (chunkTerminatorPending) {
                if (!reader.startsWithNewLine()) {
                    throw invalidRequestFraming(prologue, headers, "Invalid chunk terminator");
                }
                reader.skip(2);
                chunkTerminatorPending = false;
            }
            String hex = reader.readLine();
            int chunkLength = ParserHelper.parseNonNegative(hex, 16, INVALID_SIZE_EXCEPTION_SUPPLIER);

            currentEntitySizeRead += chunkLength;
            if (maxPayloadSize != -1 && currentEntitySizeRead > maxPayloadSize) {
                throw RequestException.builder()
                        .type(EventType.BAD_REQUEST)
                        .status(Status.REQUEST_ENTITY_TOO_LARGE_413)
                        .request(DirectTransportRequest.create(prologue, headers))
                        .setKeepAlive(false)
                        .build();
            }
            if (chunkLength == 0) {
                return null;
            }
            currentChunkRemaining = chunkLength;
        }
        // A wire chunk can be much larger than the transport buffer. Deliver available bytes before pulling more.
        reader.ensureAvailable();
        int toRead = Math.min(currentChunkRemaining, Math.min(reader.available(), 8192));
        BufferData data = reader.readBuffer(toRead);
        currentChunkRemaining -= toRead;
        chunkTerminatorPending = currentChunkRemaining == 0;
        return data;
    }

    private BufferData readLengthEntity() {
        long stillNeed = currentEntitySize - currentEntitySizeRead;
        if (stillNeed == 0) {
            return null;
        }

        reader.ensureAvailable();
        int toRead = (int) Math.min(reader.available(), stillNeed);
        BufferData buffer = reader.readBuffer(toRead);
        this.currentEntitySizeRead += toRead;
        return buffer;
    }

    private boolean route(HttpPrologue prologue,
                          WritableHeaders<?> headers,
                          LimitAlgorithm.Outcome limitOutcome) {
        entityCleanupDecided = false;
        entityCleanupComplete = false;
        EntityStyle entity = EntityStyle.NONE;

        if (headers.contains(HeaderNames.TRANSFER_ENCODING)) {
            validateRequestTransferEncoding(prologue, headers);
            entity = EntityStyle.CHUNKED;
            this.currentEntitySize = -1;
        } else if (headers.contains(HeaderNames.CONTENT_LENGTH)) {
            long contentLength;
            try {
                contentLength = headers.contentLength().orElse(0);
            } catch (NumberFormatException e) {
                throw invalidRequestFraming(prologue, headers, "Content length is not a number");
            } catch (IllegalArgumentException e) {
                throw invalidRequestFraming(prologue, headers, e.getMessage());
            }
            this.currentEntitySize = contentLength;
            if (maxPayloadSize != -1 && currentEntitySize > maxPayloadSize) {
                throw RequestException.builder()
                        .type(EventType.BAD_REQUEST)
                        .status(Status.REQUEST_ENTITY_TOO_LARGE_413)
                        .request(DirectTransportRequest.create(prologue, headers))
                        .setKeepAlive(false)
                        .build();
            }
            entity = currentEntitySize == 0 ? EntityStyle.NONE : EntityStyle.LENGTH;
        }
        if (entity == EntityStyle.NONE) {
            Http1ServerRequest request = createNoEntityRequest(prologue, headers, limitOutcome);
            Http1ServerResponse response = createResponse(request, !headers.containsToken(HeaderValues.CONNECTION_CLOSE));

            applicationProcessing(true);
            routing.route(ctx, request, response);
            // we have handled a request without request entity
            return response.keepConnectionOpen();
        }

        boolean expectContinue = false;

        // Expect: 100-continue
        if (headers.containsToken(HeaderValues.EXPECT_100)) {
            if (this.http1Config.continueImmediately()) {
                writeContinue();
            }
            expectContinue = true;
        }

        ContentDecoder decoder;
        if (contentEncodingContext.contentDecodingEnabled()) {
            // there may be some decoder used
            if (headers.contains(HeaderNames.CONTENT_ENCODING)) {
                String contentEncoding = headers.get(HeaderNames.CONTENT_ENCODING).get();
                if (contentEncodingContext.contentDecodingSupported(contentEncoding)) {
                    decoder = contentEncodingContext.decoder(contentEncoding);
                } else {
                    throw RequestException.builder()
                            .type(EventType.BAD_REQUEST)
                            .request(DirectTransportRequest.create(prologue, headers))
                            .message("Unsupported content encoding")
                            .build();
                }
            } else {
                decoder = ContentDecoder.NO_OP;
            }
        } else {
            // Check whether Content-Encoding header is present when headers validation is enabled
            if (http1Config.validateRequestHeaders() && headers.contains(HeaderNames.CONTENT_ENCODING)) {
                throw RequestException.builder()
                        .type(EventType.BAD_REQUEST)
                        .request(DirectTransportRequest.create(prologue, headers))
                        .message("Content-Encoding header present when content encoding is disabled")
                        .build();
            }
            decoder = ContentDecoder.NO_OP;
        }

        CountDownLatch entityReadLatch = new CountDownLatch(1);
        requestId++;
        Http1ServerRequest request = Http1ServerRequest.create(ctx,
                                                               this,
                                                               http1Config,
                                                               routing.security(),
                                                               prologue,
                                                               ServerRequestHeaders.create(headers),
                                                               decoder,
                                                               requestId,
                                                               expectContinue,
                                                               entityReadLatch,
                                                               () -> this.readEntityFromPipeline(prologue, headers),
                                                               limitOutcome);
        Http1ServerResponse response = createResponse(request,
                                                      !request.headers().containsToken(HeaderValues.CONNECTION_CLOSE));

        applicationProcessing(true);
        routing.route(ctx, request, response);

        if (response.status().code() >= Status.BAD_REQUEST_400.code() && response.keepConnectionOpen()) {
            request.discardEntity();
        }
        consumeEntity(request, response, entityReadLatch);
        try {
            entityReadLatch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CloseConnectionException("Interrupted while waiting for request entity", e);
        }
        return response.keepConnectionOpen() && (!entityCleanupDecided || entityCleanupComplete);
    }

    private Http1ServerRequest createNoEntityRequest(HttpPrologue prologue,
                                                     WritableHeaders<?> headers,
                                                     LimitAlgorithm.Outcome limitOutcome) {
        requestId++;
        return Http1ServerRequest.create(ctx,
                                         routing.security(),
                                         prologue,
                                         headers,
                                         requestId,
                                         limitOutcome);
    }

    private Http1ServerResponse createResponse(Http1ServerRequest request, boolean keepAlive) {
        if (altSvcHeader != null) {
            return new Http1AltSvcServerResponse(ctx,
                                                 sendListener,
                                                 writer,
                                                 request,
                                                 keepAlive,
                                                 http1Config.validateResponseHeaders(),
                                                 altSvcHeader);
        }
        return new Http1ServerResponse(ctx,
                                       sendListener,
                                       writer,
                                       request,
                                       keepAlive,
                                       http1Config.validateResponseHeaders());
    }

    private void consumeEntity(Http1ServerRequest request, Http1ServerResponse response, CountDownLatch entityReadLatch) {
        if (entityCleanupDecided || !response.keepConnectionOpen() || request.content().consumed()) {
            // we do not care about request entity if connection is getting closed
            entityReadLatch.countDown();
            return;
        }
        // consume the entity if not consumed by routing
        try {
            request.content().consume();
        } catch (Exception e) {
            boolean keepAlive = request.content().consumed() && response.keepConnectionOpen();
            // we must close connection, as we could not consume request
            if (!response.isSent()) {
                throw new InternalServerException(e.getMessage(), e, keepAlive);
            }
            closeStream(StreamOutcome.ERROR);
            throw new CloseConnectionException("Failed to consume request entity, must close", e);
        }
    }

    private void validateRequestTransferEncoding(HttpPrologue prologue, WritableHeaders<?> headers) {
        if (headers.contains(HeaderNames.CONTENT_LENGTH)) {
            throw invalidRequestFraming(prologue,
                                        headers,
                                        "Transfer-Encoding and Content-Length headers must not be combined");
        }

        List<String> transferEncodings = requestTransferEncodings(headers);
        if (transferEncodings.isEmpty()) {
            throw invalidRequestFraming(prologue, headers, "Transfer-Encoding header must contain a value");
        }

        String finalTransferEncoding = transferEncodings.get(transferEncodings.size() - 1);
        if (!"chunked".equals(finalTransferEncoding)) {
            throw invalidRequestFraming(prologue, headers, "Final Transfer-Encoding for requests must be chunked");
        }

        long chunkedCount = transferEncodings.stream()
                .filter("chunked"::equals)
                .count();
        if (chunkedCount > 1) {
            throw invalidRequestFraming(prologue, headers, "Chunked Transfer-Encoding must not be applied more than once");
        }

        if (transferEncodings.size() > 1) {
            throw unsupportedRequestTransferEncoding(prologue, headers);
        }
    }

    private List<String> requestTransferEncodings(WritableHeaders<?> headers) {
        List<String> transferEncodings = new ArrayList<>();
        for (String headerValue : headers.values(HeaderNames.TRANSFER_ENCODING)) {
            String trimmed = headerValue.trim();
            if (!trimmed.isEmpty()) {
                transferEncodings.add(trimmed.toLowerCase(Locale.ROOT));
            }
        }
        return transferEncodings;
    }

    private RequestException invalidRequestFraming(HttpPrologue prologue,
                                                   WritableHeaders<?> headers,
                                                   String message) {
        return RequestException.builder()
                .type(EventType.BAD_REQUEST)
                .status(Status.BAD_REQUEST_400)
                .request(DirectTransportRequest.create(prologue, headers))
                .setKeepAlive(false)
                .message(message)
                .build();
    }

    private RequestException unsupportedRequestTransferEncoding(HttpPrologue prologue,
                                                               WritableHeaders<?> headers) {
        return RequestException.builder()
                .type(EventType.BAD_REQUEST)
                .status(Status.NOT_IMPLEMENTED_501)
                .request(DirectTransportRequest.create(prologue, headers))
                .setKeepAlive(false)
                .message("Unsupported request transfer encoding")
                .build();
    }

    private void applicationProcessing(boolean started) {
        if (transportObserved) {
            applicationProcessing = started;
        }
    }

    private void openStream() {
        if (!transportObserved) {
            return;
        }
        if (!protocolSelected) {
            transportObservation.protocolSelected(PROTOCOL_HTTP_1_1);
            protocolSelected = true;
        }
        if (currentStreamOpen) {
            throw new IllegalStateException("Previous HTTP/1 exchange observation is still open");
        }
        currentStream = transportObservation.streamOpened(BIDIRECTIONAL, REMOTE);
        currentStreamOpen = true;
        applicationProcessing = false;
    }

    private void closeStream(StreamOutcome outcome) {
        if (!currentStreamOpen) {
            return;
        }
        currentStreamOpen = false;
        currentStream.close(outcome);
        currentStream = StreamObservation.noop();
    }

    private void recordCloseInitiator(WritableHeaders<?> requestHeaders) {
        if (!transportObserved) {
            return;
        }
        HttpTransportObserverSupport.connectionOutcome(
                ctx,
                requestHeaders.containsToken(HeaderValues.CONNECTION_CLOSE)
                        ? ConnectionOutcome.REMOTE_CLOSE
                        : ConnectionOutcome.LOCAL_CLOSE);
    }

    private void handleObservedRequestException(RequestException exception) {
        boolean error = applicationProcessing || exception.eventType() == EventType.INTERNAL_ERROR;
        StreamOutcome streamOutcome = error ? StreamOutcome.ERROR : StreamOutcome.REJECTED;
        ConnectionOutcome connectionOutcome = error ? ConnectionOutcome.ERROR : ConnectionOutcome.LOCAL_CLOSE;
        try {
            handleRequestException(exception);
            HttpTransportObserverSupport.connectionOutcome(ctx, connectionOutcome);
            closeStream(streamOutcome);
        } catch (Throwable failure) {
            ConnectionOutcome outcome = failure instanceof CloseConnectionException && isTimeout(failure)
                    ? ConnectionOutcome.TIMEOUT
                    : ConnectionOutcome.ERROR;
            HttpTransportObserverSupport.connectionOutcome(ctx, outcome);
            closeStream(StreamOutcome.ERROR);
            throw failure;
        }
    }

    private void handleConnectionFailure(Throwable failure) {
        // Explicit HTTP request errors retain their response status regardless of their cause.
        if (!(failure instanceof BadRequestException)
                && !(failure instanceof RequestException)
                && isTimeout(failure)) {
            HttpTransportObserverSupport.connectionOutcome(ctx, ConnectionOutcome.TIMEOUT);
            closeStream(applicationProcessing ? StreamOutcome.ERROR : StreamOutcome.CANCELLED);
            if (failure instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (failure instanceof Error error) {
                throw error;
            }
            throw new ServerConnectionException("HTTP/1 transport timed out", failure);
        }

        if (failure instanceof CloseConnectionException closeConnectionException) {
            if (upgradeConnection != null) {
                throw closeConnectionException;
            } else if (causedByInsufficientData(closeConnectionException)) {
                HttpTransportObserverSupport.connectionOutcome(ctx, ConnectionOutcome.REMOTE_CLOSE);
                closeStream(StreamOutcome.CANCELLED);
            } else {
                HttpTransportObserverSupport.connectionOutcome(ctx, ConnectionOutcome.ERROR);
                closeStream(StreamOutcome.ERROR);
            }
            throw closeConnectionException;
        }

        RequestException requestException;
        if (failure instanceof BadRequestException badRequestException) {
            requestException = toRequestException(badRequestException, currentPrologue, currentHeaders);
        } else if (failure instanceof RequestException failureRequestException) {
            requestException = failureRequestException;
        } else {
            requestException = RequestException.builder()
                    .message("Internal error")
                    .type(EventType.INTERNAL_ERROR)
                    .cause(failure)
                    .build();
        }

        if (upgradeConnection == null) {
            handleObservedRequestException(requestException);
        } else {
            handleRequestException(requestException);
        }
    }

    private void handleRequestException(RequestException e) {
        // gather error handling properties
        ErrorHandling errorHandling = ctx.listenerContext()
                .config()
                .errorHandling();

        // log message in DEBUG mode
        if (e.status().code() != Status.INTERNAL_SERVER_ERROR_500.code()
                && LOGGER.isLoggable(DEBUG) && (e.safeMessage() || errorHandling.logAllMessages())) {
            LOGGER.log(DEBUG, e);
        }

        // create message to return based on settings
        String message = null;
        if (errorHandling.includeEntity()) {
            message = e.safeMessage() ? e.getMessage() : "Bad request, see server log for more information";
        }

        // handle exception condition using direct handlers
        DirectHandler handler = ctx.listenerContext()
                .directHandlers()
                .handler(e.eventType());
        DirectHandler.TransportResponse response = handler.handle(e.request(),
                                                                  e.eventType(),
                                                                  e.status(),
                                                                  e.responseHeaders(),
                                                                  message);

        // write response
        BufferData buffer = BufferData.growing(128);
        ServerResponseHeaders headers = response.headers();

        // we are escaping the connection loop, the connection will be closed
        headers.set(HeaderValues.CONNECTION_CLOSE);

        var responseEntity = response.entity();
        byte[] responseEntityBytes = responseEntity.orElse(BufferData.EMPTY_BYTES);
        Status status = response.status();
        boolean noEntityResponse = Http1ServerResponse.isNoEntityStatus(status);
        boolean headRequest = Method.HEAD_NAME.equals(e.request().method());
        boolean preserveHeadContentLength = headRequest && responseEntity.isEmpty();
        byte[] entity = noEntityResponse || headRequest
                ? BufferData.EMPTY_BYTES
                : responseEntityBytes;
        if (noEntityResponse) {
            Http1ServerResponse.normalizeNoEntityHeaders(headers, status);
        } else if (!preserveHeadContentLength) {
            headers.set(HeaderValues.create(HeaderNames.CONTENT_LENGTH, String.valueOf(responseEntityBytes.length)));
        }

        Http1ServerResponse.nonEntityBytes(headers, status, buffer, response.keepAlive(),
                                           http1Config.validateResponseHeaders());
        if (entity.length != 0) {
            buffer.write(entity);
        }

        sendListener.status(ctx, status);
        sendListener.headers(ctx, headers);
        sendListener.data(ctx, buffer);
        try {
            writer.write(buffer);
        } catch (SocketWriterException | UncheckedIOException writeException) {
            throw new ServerConnectionException("Failed to write request exception", writeException);
        }
        try {
            if (status.code() == Status.INTERNAL_SERVER_ERROR_500.code()) {
                ctx.listenerContext().logError(LOGGER, WARNING, "Internal server error", e);
            }
        } finally {
            flushBeforeClose();
        }
    }
}
