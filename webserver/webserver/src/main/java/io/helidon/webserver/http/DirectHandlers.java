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

import java.util.EnumMap;
import java.util.Map;

import io.helidon.common.Api;
import io.helidon.http.DirectHandler;
import io.helidon.http.DirectHandler.EventType;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.Method;
import io.helidon.http.RequestException;
import io.helidon.http.Status;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ListenerContext;

import static java.lang.System.Logger.Level.WARNING;

/**
 * Configured handlers for expected (and internal) exceptions.
 */
@Api.Stable
public class DirectHandlers {
    private static final System.Logger LOGGER = System.getLogger(DirectHandlers.class.getName());

    private final Map<EventType, DirectHandler> handlers;

    private DirectHandlers(Map<EventType, DirectHandler> handlers) {
        this.handlers = new EnumMap<>(handlers);
    }

    /**
     * New builder.
     *
     * @return builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Create a new instance with default handlers.
     *
     * @return a new instance
     */
    public static DirectHandlers create() {
        return builder().build();
    }

    /**
     * Get handler for the event type.
     * If no custom handler is defined, the default handler will be returned.
     *
     * @param eventType event type
     * @return handler to use
     */
    public DirectHandler handler(EventType eventType) {
        return handlers.get(eventType);
    }

    /**
     * Handle an HTTP Exception that occurred when request and response is available.
     *
     * @param httpException exception to handle
     * @param res           response
     * @param keepAlive     whether to keep the connection alive
     */
    public void handle(RequestException httpException, ServerResponse res, boolean keepAlive) {
        handle(httpException, httpException.request(), res, keepAlive);
    }

    void handle(RequestException httpException,
                DirectHandler.TransportRequest request,
                ServerResponse res,
                boolean keepAlive) {
        handle(null, httpException, request, res, keepAlive);
    }

    void handle(ListenerContext listenerContext,
                RequestException httpException,
                DirectHandler.TransportRequest request,
                ServerResponse res,
                boolean keepAlive) {
        DirectHandler handler = handler(httpException.eventType());
        DirectHandler.TransportResponse response;
        if (httpException.eventType() == EventType.BAD_REQUEST && listenerContext != null) {
            if (LOGGER.isLoggable(System.Logger.Level.DEBUG)
                    && (httpException.safeMessage() || listenerContext.config().errorHandling().logAllMessages())) {
                // Expected request diagnostics must not consume the server error-log allowance.
                LOGGER.log(System.Logger.Level.DEBUG, httpException);
            }
            // Routing bad requests follow the same disclosure policy as protocol rejections.
            String message = null;
            if (listenerContext.config().errorHandling().includeEntity()) {
                message = httpException.safeMessage()
                        ? httpException.getMessage()
                        : "Bad request, see server log for more information";
            }
            response = handler.handle(request, httpException.eventType(), httpException.status(),
                                      httpException.responseHeaders(), message);
        } else {
            response = handler.handle(request, httpException.eventType(), httpException.status(),
                                      httpException.responseHeaders(), httpException);
        }
        var entity = response.entity();
        Status status = response.status();
        boolean headRequest = Method.HEAD_NAME.equals(request.method());
        boolean preserveHeadContentLength = entity.isEmpty() && headRequest;
        boolean copyContentLength = preserveHeadContentLength
                || status.code() == Status.NOT_MODIFIED_304.code();

        if (!preserveHeadContentLength) {
            res.headers().remove(HeaderNames.CONTENT_LENGTH);
        }
        res.status(status);
        response.headers().forEach(header -> {
            if (HeaderNames.CONTENT_LENGTH.equals(header.headerName()) && !copyContentLength) {
                // Derive the length from the bytes actually sent, as content encoding may change it.
                return;
            }
            if (HeaderNames.VARY.equals(header.headerName())) {
                res.headers().add(header);
            } else {
                res.header(header);
            }
        });
        if (!keepAlive && request.protocolVersion().startsWith("HTTP/1.")) {
            res.header(HeaderValues.CONNECTION_CLOSE);
        }

        if (res.isSent()) {
            throw new CloseConnectionException(
                    "Cannot send response of a simple handler, status and headers already written");
        }

        try {
            if (status.code() == Status.NO_CONTENT_204.code()) {
                res.headers().remove(HeaderNames.CONTENT_LENGTH);
                res.send();
            } else if (status.code() == Status.RESET_CONTENT_205.code()) {
                // 205 does not carry an entity and has a known zero length
                res.header(HeaderValues.CONTENT_LENGTH_ZERO)
                        .send();
            } else if (status.code() == Status.NOT_MODIFIED_304.code()) {
                // 304 does not carry an entity, but may describe the selected representation length
                res.send();
            } else if (headRequest) {
                if (res instanceof ServerResponseBase<?> responseBase) {
                    entity.ifPresent(bytes -> {
                        boolean hasStreamFilter = responseBase.hasStreamFilter();
                        responseBase.entityBeforeSend(() -> {
                            Status responseStatus = res.status();
                            int responseCode = responseStatus.code();
                            if (responseStatus.family() != Status.Family.INFORMATIONAL
                                    && responseCode != Status.NO_CONTENT_204.code()
                                    && responseCode != Status.RESET_CONTENT_205.code()
                                    && responseCode != Status.NOT_MODIFIED_304.code()) {
                                byte[] representation = responseBase.entityBytes(bytes);
                                if (!hasStreamFilter) {
                                    res.headers().contentLength(representation.length);
                                }
                            }
                        });
                        if (hasStreamFilter) {
                            responseBase.prepareFilteredHeadResponse();
                        }
                    });
                }
                res.send();
            } else {
                // otherwise send the entity if present
                entity.ifPresentOrElse(res::send, res::send);
            }
        } catch (IllegalStateException ex) {
            // failed to send - probably output stream was already obtained and used, so status is written
            // we can only close the connection now
            res.streamResult(response.entity().map(String::new).orElseGet(() -> httpException.getCause().getMessage()));
            throw new CloseConnectionException(
                    "Cannot send response of a simple handler, status and headers already written",
                    ex);
        }

        if (response.status().code() == Status.INTERNAL_SERVER_ERROR_500.code()) {
            if (listenerContext != null) {
                listenerContext.logError(LOGGER, WARNING, "Internal server error", httpException);
            } else {
                LOGGER.log(WARNING, "Internal server error", httpException);
            }
        }
    }

    /**
     * Fluent API builder for {@link DirectHandlers}.
     */
    public static class Builder implements io.helidon.common.Builder<Builder, DirectHandlers> {
        private final Map<EventType, DirectHandler> handlers = new EnumMap<>(EventType.class);
        private final DirectHandler defaultHandler = DirectHandler.defaultHandler();

        private Builder() {
        }

        @Override
        public DirectHandlers build() {
            for (EventType value : EventType.values()) {
                handlers.putIfAbsent(value, defaultHandler);
            }
            return new DirectHandlers(handlers);
        }

        /**
         * Add a handler.
         *
         * @param eventType event type to handle
         * @param handler   handler to handle that type
         * @return updated builder
         */
        public Builder addHandler(EventType eventType, DirectHandler handler) {
            handlers.put(eventType, handler);
            return this;
        }

        /**
         * Add defaults for even types not supported by the created handlers.
         *
         * @param handlers handlers to use as defaults
         * @return updated builder
         */
        public Builder defaults(DirectHandlers handlers) {
            handlers.handlers.forEach(this.handlers::putIfAbsent);
            return this;
        }
    }
}
