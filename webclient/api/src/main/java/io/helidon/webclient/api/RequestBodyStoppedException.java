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

package io.helidon.webclient.api;

import java.util.Objects;

import io.helidon.common.Api;

/**
 * Signals that the client has stopped sending the request body.
 * The producer must stop writing, release its resources and let this exception propagate to the client.
 * Response processing continues independently. The response may still be pending or may fail.
 *
 * @see ClientRequest.OutputStreamHandler
 */
@Api.Stable
public final class RequestBodyStoppedException extends RuntimeException {
    private static final String MESSAGE = "The client stopped sending the request body";

    private RequestBodyStoppedException() {
        super(MESSAGE);
    }

    private RequestBodyStoppedException(Throwable cause) {
        super(MESSAGE, cause);
    }

    /**
     * Create a signal for a transport that has stopped sending the request body.
     *
     * @return a new exception
     */
    public static RequestBodyStoppedException create() {
        return new RequestBodyStoppedException();
    }

    /**
     * Create a signal with the transport's reason for stopping the request body.
     *
     * @param cause transport exception
     * @return a new exception
     */
    public static RequestBodyStoppedException create(Throwable cause) {
        return new RequestBodyStoppedException(Objects.requireNonNull(cause));
    }
}
