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

import io.helidon.common.Api;

/**
 * The routing error handler.
 * Can be mapped to the error cause in {@link HttpRouting}.
 *
 * @param <T> type of throwable handled by this handler
 * @see io.helidon.webserver.http.HttpRouting.Builder#error(Class, ErrorHandler)
 */
@FunctionalInterface
@Api.Stable
public interface ErrorHandler<T extends Throwable> {
    /**
     * Error handling consumer.
     * An error handler may throw an {@link io.helidon.http.HttpException} to select the status and headers of the error
     * response. The replacement exception uses default error handling without invoking another registered error handler.
     * Rethrowing the original exception leaves it to default error handling.
     * A {@link io.helidon.webserver.CloseConnectionException} propagates to the transport. Other exceptions cause
     * default error handling of the original failure.
     * <p>
     * The response retains the status configured before the failure. The error handler is responsible for configuring or
     * deliberately retaining an appropriate status before sending a replacement response.
     *
     * @param req the server request
     * @param res the server response
     * @param throwable the cause of the error
     */
    void handle(ServerRequest req, ServerResponse res, T throwable);
}
