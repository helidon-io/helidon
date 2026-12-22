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

package io.helidon.webserver.http2;

import java.time.Duration;
import java.util.Optional;

import io.helidon.builder.api.Option;
import io.helidon.builder.api.Prototype;
import io.helidon.common.Api;
import io.helidon.http.HttpConfig;
import io.helidon.http.RequestedUriDiscoveryContext;
import io.helidon.webserver.http.AltSvc;
import io.helidon.webserver.spi.ProtocolConfig;
import io.helidon.webserver.spi.ProtocolConfigProvider;

/**
 * HTTP/2 server configuration.
 */
@Prototype.Blueprint(decorator = Http2ConfigBuilderDecorator.class)
@Prototype.Configured(root = false, value = Http2ConnectionProvider.CONFIG_NAME)
@Prototype.Provides(ProtocolConfigProvider.class)
@Prototype.IncludeDefaultMethods({"maxBufferedEntitySize", "log", "altSvc", "maxHeaderFieldCount"})
@Api.Stable
interface Http2ConfigBlueprint extends ProtocolConfig, HttpConfig {
    /**
     * The size of the largest frame payload that the sender is willing to receive in bytes.
     * Default value is {@code 16384} and maximum value is 2<sup>24</sup>-1 = 16777215 bytes.
     * See RFC 9113 section 6.5.2 for details.
     *
     * @return maximal frame size
     */
    @Option.Configured
    @Option.DefaultInt(16384)
    int maxFrameSize();

    /**
     * The maximum field section size the server advertises to clients using the HTTP/2
     * {@code SETTINGS_MAX_HEADER_LIST_SIZE} setting.
     * <p>
     * This setting is sent to the peer as an HTTP/2 protocol hint. Helidon's local request header size
     * enforcement is configured by {@link #maxHeadersSize()}, and the local request header field count
     * enforcement is configured by {@link #maxHeaderFieldCount()}.
     * <p>
     * See RFC 9113 section 6.5.2 for details.
     * Default is 8192.
     *
     * @return maximal header list size in bytes advertised in the HTTP/2 settings
     */
    @Option.Configured
    @Option.DefaultInt(8192)
    long maxHeaderListSize();

    /**
     * Maximum number of decoded request header fields, including pseudo-header fields and repeated fields;
     * must be greater than zero. Zero and negative values are rejected when building the configuration.
     * This limit is enforced independently of {@link #maxHeadersSize()} for each header or trailer field section.
     * Default is {@code 1024}.
     *
     * @return maximum number of decoded request header fields
     */
    @Option.Configured
    @Option.DefaultInt(1024)
    default int maxHeaderFieldCount() {
        return 1024;
    }

    /**
     * Maximum number of concurrent streams that the server will allow.
     * Defaults to {@code 8192}. This limit is directional: it applies to the number of streams that the sender
     * permits the receiver to create.
     * It is recommended that this value be no smaller than 100 to not unnecessarily limit parallelism
     * See RFC 9113 section 6.5.2 for details.
     *
     * @return maximal number of concurrent streams
     */
    @Option.Configured
    @Option.DefaultLong(8192)
    long maxConcurrentStreams();

    /**
     * Initial window size in bytes advertised for stream-level flow control.
     * The default is 1048576 bytes; the maximum is 2<sup>31</sup>-1 = 2147483647 bytes.
     * When larger than the protocol default of 65535 bytes, this value also increases the initial
     * connection-level receive window.
     * See RFC 9113 section 6.9.1 for details.
     *
     * @return initial window size in bytes
     */
    @Option.Configured
    @Option.DefaultInt(1048576)
    int initialWindowSize();

    /**
     * Maximum time to complete an outbound DATA fragment after it first lacks flow-control credit.
     * Configured as {@link java.time.Duration} or text in ISO-8601 format.
     * When an outbound DATA fragment has insufficient flow-control credit, this timeout bounds completion of that
     * fragment, including waits for stream and connection window updates and subsequent socket writes. Partial progress
     * does not renew the timeout. Expiry aborts the connection and fails its unfinished streams. A later fragment receives
     * its own timeout when it first stalls; writes with sufficient credit do not start this timeout.
     * Default value is {@code PT15S}.
     *
     * <table>
     *     <caption><b>ISO_8601 format examples:</b></caption>
     *     <tr><th>PT0.1S</th><th>100 milliseconds</th></tr>
     *     <tr><th>PT0.5S</th><th>500 milliseconds</th></tr>
     *     <tr><th>PT2S</th><th>2 seconds</th></tr>
     * </table>
     *
     * @return duration
     * @see <a href="https://en.wikipedia.org/wiki/ISO_8601#Durations">ISO_8601 Durations</a>
     */
    @Option.Configured
    @Option.Default("PT15S")
    Duration flowControlTimeout();

    /**
     * Whether to send error message over HTTP to client.
     * Defaults to {@code false}, as exception message may contain internal information that could be used as an
     * attack vector. Use with care and in cases where both server and clients are under your full control (such as for
     * testing).
     *
     * @return whether to send error messages over the network
     */
    @Option.Configured
    @Option.DefaultBoolean(false)
    boolean sendErrorDetails();

    /**
     * Period for counting rapid resets(stream RST sent by client before any data have been sent by server).
     * Default value is {@code PT10S}.
     *
     * @return duration
     * @see <a href="https://en.wikipedia.org/wiki/ISO_8601#Durations">ISO_8601 Durations</a>
     */
    @Option.Configured
    @Option.Default("PT10S")
    Duration rapidResetCheckPeriod();

    /**
     * Maximum number of rapid client resets within the check period or defensive server resets over the connection
     * lifetime before GOAWAY is sent, excluding upload stops after a handled filter error or listener concurrency rejection
     * (use {@code -1} to disable both counts while retaining the fixed bounds on frames received after a local reset).
     * Rapid client resets are stream RST frames sent by the client before any data have been sent by the server.
     * Default value is {@code 50}.
     *
     * @return maximum number of resets
     */
    @Option.Configured
    @Option.DefaultInt(50)
    int maxRapidResets();

    /**
     * Maximum number of consecutive empty frames allowed on connection.
     *
     * @return max number of consecutive empty frames
     */
    @Option.Configured
    @Option.DefaultInt(10)
    int maxEmptyFrames();

    /**
     * Whether to validate path characters and the HTTP/2 {@code :path} pseudo-header.
     *
     * @return whether to validate path
     */
    @Option.Configured
    @Option.DefaultBoolean(true)
    boolean validatePath();

    /**
     * Explicit {@code Alt-Svc} advertisement for responses handled by HTTP routing,
     * excluding HTTP/2 subprotocol responses such as gRPC.
     *
     * @return alternative service advertisement
     */
    @Api.Preview
    @Option.Configured
    @Option.PrototypedBy("io.helidon.webserver.http.AltSvcConfig")
    default Optional<AltSvc> altSvc() {
        return Optional.empty();
    }

    /**
     * Requested URI discovery settings.
     *
     * @return settings for computing the requested URI
     */
    @Option.Configured
    RequestedUriDiscoveryContext requestedUriDiscovery();

    /**
     * Protocol configuration type.
     *
     * @return type of this configuration
     */
    default String type() {
        return Http2ConnectionProvider.CONFIG_NAME;
    }

    /**
     * HTTP/2 configuration builder decorator.
     *
     * @deprecated this implementation detail will be removed
     */
    @Deprecated(since = "28.0.0", forRemoval = true)
    @Api.Internal
    class Http2ConfigDecorator implements Prototype.BuilderDecorator<Http2Config.BuilderBase<?, ?>> {
        @Override
        public void decorate(Http2Config.BuilderBase<?, ?> target) {
            if (target.maxHeaderFieldCount() <= 0) {
                throw new IllegalArgumentException("Max header field count must be greater than 0");
            }
            if (target.name().isEmpty()) {
                target.name("@default");
            }

            if (target.requestedUriDiscovery().isEmpty()) {
                target.requestedUriDiscovery(RequestedUriDiscoveryContext.builder()
                                                     .socketId(target.name().orElse("@default"))
                                                     .build());
            }
        }
    }
}
