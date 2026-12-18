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

package io.helidon.webserver.http;

import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

import io.helidon.common.Api;
import io.helidon.http.HttpPrologue;
import io.helidon.http.RoutedPath;

/**
 * Routing request.
 */
@Api.Stable
public interface RoutingRequest extends ServerRequest {
    /**
     * The most recent exception observed by routing error handling for this request.
     * An enclosing filter can inspect it after {@link FilterChain#proceed()} returns normally.
     * If an error handler sends a response, the original exception remains available. If the
     * handler throws another exception, that exception becomes the most recent one, even if
     * routing falls back to the original error response.
     * <p>
     * Sending an error status alone does not record an exception.
     *
     * @return the most recent exception, or empty if none was recorded
     */
    default Optional<Throwable> lastException() {
        return Optional.empty();
    }

    /**
     * Record the most recent exception observed by routing error handling.
     *
     * @param exception exception observed
     */
    @Api.Internal
    default void lastException(Throwable exception) {
    }

    /**
     * Discard unused request content within the transport's cleanup budget.
     * This operation must not wait for additional request data.
     *
     * @return whether the connection can be reused after discarding content
     */
    @Api.Internal
    default boolean discardEntity() {
        return content().consumed();
    }

    /**
     * Update path of this request. For internal use only to Helidon.
     *
     * @param routedPath routed path, that provides matched path parameters from path pattern
     * @return this instance
     */
    @Api.Internal
    RoutingRequest path(RoutedPath routedPath);

    /**
     * Update prologue of this request. For internal use only to Helidon.
     *
     * @param newPrologue new prologue to use (on rerouting)
     * @return this instance
     */
    @Api.Internal
    RoutingRequest prologue(HttpPrologue newPrologue);

    /**
     * Update the pattern used to match this request. Such as "/foo/{bar}".
     * For internal use only to Helidon.
     *
     * @param matchingPattern the matching pattern, or {@code null} to clear it
     * @return this instance
     */
    @Api.Internal
    default RoutingRequest matchingPattern(String matchingPattern) {
        return this;
    }

    /**
     * Update the pattern used to match this request using a supplier. The supplier is invoked at most once, when the
     * matching pattern is first requested. For internal use only to Helidon.
     *
     * @param matchingPattern matching pattern supplier, returning an empty optional if no pattern is available
     * @return this instance
     */
    @Api.Internal
    default RoutingRequest matchingPattern(Supplier<Optional<String>> matchingPattern) {
        Objects.requireNonNull(matchingPattern, "Parameter 'matchingPattern' is null!");
        return this;
    }
}
