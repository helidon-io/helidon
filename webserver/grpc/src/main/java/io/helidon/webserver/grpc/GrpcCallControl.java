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

package io.helidon.webserver.grpc;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

import io.grpc.Context;
import io.grpc.Status;

/**
 * Optional per-call control for Helidon gRPC routes with cancellable output.
 */
public final class GrpcCallControl {
    static final Context.Key<GrpcCallControl> KEY = Context.key("helidon-grpc-call-control");

    private final Function<Status, CompletionStage<Boolean>> abort;

    GrpcCallControl(Function<Status, CompletionStage<Boolean>> abort) {
        this.abort = abort;
    }

    /**
     * Get the capability for the current service call, if supported.
     *
     * @return the per-call capability
     */
    public static Optional<GrpcCallControl> current() {
        return Optional.ofNullable(KEY.get());
    }

    /**
     * Close admission and abort only this RPC. An HTTP/2 reset, when needed,
     * does not carry the local gRPC status to the peer.
     *
     * @param cause local non-OK status
     * @return stage completed with true after an HTTP/2 reset was sent, or false if it was suppressed
     */
    public CompletionStage<Boolean> abort(Status cause) {
        if (Objects.requireNonNull(cause).isOk()) {
            throw new IllegalArgumentException("Abort requires a non-OK status");
        }
        return abort.apply(cause);
    }
}
