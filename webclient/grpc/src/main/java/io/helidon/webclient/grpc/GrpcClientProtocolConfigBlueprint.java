/*
 * Copyright (c) 2024, 2026 Oracle and/or its affiliates.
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

package io.helidon.webclient.grpc;

import java.time.Duration;

import io.helidon.builder.api.Option;
import io.helidon.builder.api.Prototype;
import io.helidon.common.Api;
import io.helidon.webclient.spi.ProtocolConfig;

/**
 * Configuration of a gRPC client.
 */
@Prototype.Blueprint
@Prototype.Configured
@Api.Stable
interface GrpcClientProtocolConfigBlueprint extends ProtocolConfig {

    /**
     * Type identifying this protocol.
     *
     * @return protocol type
     */
    @Override
    default String type() {
        return GrpcProtocolProvider.CONFIG_KEY;
    }

    /**
     * Name identifying this client protocol. Defaults to type.
     *
     * @return name of client protocol
     */
    @Option.Configured
    @Option.Default(GrpcProtocolProvider.CONFIG_KEY)
    @Override
    String name();

    /**
     * How long to wait for the next HTTP/2 data frame to arrive in underlying stream.
     * Whether this is a fatal error or not is controlled by {@link #abortPollTimeExpired()}.
     *
     * @return poll time as a duration
     * @see io.helidon.common.socket.SocketOptions#readTimeout()
     */
    @Option.Configured
    @Option.Default("PT10S")
    Duration pollWaitTime();

    /**
     * Whether to abort the call when a poll times out, except for streaming polls that start before
     * the client requests its first response message.
     * The client retries those polls even if it calls {@link io.grpc.ClientCall#request(int) request(n)}
     * with {@code n > 0} during the poll. By default, the client retries all timed-out polls.
     *
     * @return whether a poll timeout can abort the call
     */
    @Option.Configured
    @Option.Default("false")
    boolean abortPollTimeExpired();

    /**
     * How often to send a heartbeat (HTTP/2 ping) to check if the connection is still
     * alive. This is useful for long-running, streaming gRPC calls. It is turned off by
     * default but can be enabled by setting the period to a value greater than 0.
     *
     * @return heartbeat period
     */
    @Option.Configured
    @Option.Default("PT0S")
    Duration heartbeatPeriod();

    /**
     * Initial buffer size used to serialize gRPC request payloads. Buffers shall grow
     * according to the payload size, but setting this initial buffer size to a larger value
     * may improve performance for certain applications.
     *
     * @return initial buffer size
     */
    @Option.Configured
    @Option.Default("2048")
    int initBufferSize();

    /**
     * How long a streaming call waits for demand when a response message after the first is ready for delivery.
     * This timeout does not apply while waiting for the first {@link io.grpc.ClientCall#request(int) request(n)}
     * with {@code n > 0}.
     * If the timeout expires, the client reports {@link io.grpc.Status#CANCELLED} to
     * {@link io.grpc.ClientCall.Listener#onClose(io.grpc.Status, io.grpc.Metadata)}.
     *
     * @return how long to wait for each subsequent request
     */
    @Option.Configured
    @Option.Default("PT1S")
    Duration nextRequestWaitTime();
}
