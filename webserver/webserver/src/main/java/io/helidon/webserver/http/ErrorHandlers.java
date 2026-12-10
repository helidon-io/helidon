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

import java.io.UncheckedIOException;
import java.net.SocketException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;

import io.helidon.common.Api;
import io.helidon.http.DirectHandler;
import io.helidon.http.HeaderValues;
import io.helidon.http.HttpException;
import io.helidon.http.HttpPrologue;
import io.helidon.http.InternalServerException;
import io.helidon.http.LogFormatter;
import io.helidon.http.RequestException;
import io.helidon.http.Status;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ServerConnectionException;

/**
 * Http routing Error handlers.
 */
@Api.Internal
public final class ErrorHandlers {
    private static final System.Logger LOGGER = System.getLogger(ErrorHandlers.class.getName());
    private final IdentityHashMap<Class<? extends Throwable>, ErrorHandler<?>> errorHandlers;

    private ErrorHandlers(IdentityHashMap<Class<? extends Throwable>, ErrorHandler<?>> errorHandlers) {
        this.errorHandlers = errorHandlers;
    }

    /**
     * Create error handlers.
     *
     * @param errorHandlers map of type to error handler
     * @return new error handlers
     */
    public static ErrorHandlers create(Map<Class<? extends Throwable>, ErrorHandler<?>> errorHandlers) {
        return new ErrorHandlers(new IdentityHashMap<>(errorHandlers));
    }

    @Override
    public String toString() {
        return "ErrorHandlers for " + errorHandlers.keySet();
    }

    /**
     * Run a task and handle the errors, if any. Uses error handlers configured on routing.
     * Correctly handles all expected (and unexpected) exceptions that can happen in filters and routes.
     *
     * @param ctx      connection context
     * @param request  HTTP server request
     * @param response HTTP server response
     * @param task     task to execute
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public void runWithErrorHandling(ConnectionContext ctx,
                                     RoutingRequest request,
                                     RoutingResponse response,
                                     Callable<Void> task) {
        try {
            task.call();
            if (response.hasEntity()) {
                response.commit();
            }
        } catch (CloseConnectionException e) {
            throw e;
        } catch (UncheckedIOException e) {
            throw ioFailure(response, e);
        } catch (RequestException e) {
            handleRequestException(ctx, request, response, e, e);
        } catch (InternalServerException e) {
            // this is the place error handling must be done
            // check if error handler exists for cause - if so, use it
            ErrorHandler errorHandler = null;
            Throwable exception = null;

            if (e.getCause() != null) {
                var maybeEh = errorHandler(e.getCause().getClass());
                if (maybeEh.isPresent()) {
                    errorHandler = maybeEh.get();
                    exception = e.getCause();
                }
            }

            if (errorHandler == null) {
                errorHandler = errorHandler(e.getClass()).orElse(null);
                exception = e;
            }

            if (errorHandler == null) {
                unhandledError(ctx, request, response, exception);
            } else {
                handleError(ctx, request, response, exception, errorHandler);
            }
        } catch (RuntimeException e) {
            // this handles also all HttpException instances, including BadRequestException, as this was thrown
            // from routing, where we already have a full request and response, so we can handle it in user's error handler
            // the direct handler completes any unmatched request failure before enclosing filters resume
            handleError(ctx, request, response, e);
        } catch (Throwable e) {
            if (e.getCause() instanceof SocketException se) {
                throw new ServerConnectionException("SocketException during routing", se);
            }
            handleError(ctx, request, response, e);
        }
    }

    @SuppressWarnings("unchecked")
    <T extends Throwable> Optional<ErrorHandler<T>> errorHandler(Class<T> exceptionClass) {
        // then look for error handlers that handle supertypes of this exception from lower to higher
        Class<? extends Throwable> throwableClass = exceptionClass;
        while (true) {
            // first look for exact match
            ErrorHandler<?> errorHandler = errorHandlers.get(throwableClass);
            if (errorHandler != null) {
                return Optional.of((ErrorHandler<T>) errorHandler);
            }
            if (!Throwable.class.isAssignableFrom(throwableClass)) {
                return Optional.empty();
            }
            if (throwableClass == Throwable.class) {
                return Optional.empty();
            }
            throwableClass = (Class<? extends Throwable>) throwableClass.getSuperclass();
        }
    }

    private static RuntimeException ioFailure(RoutingResponse response, UncheckedIOException failure) {
        // Application I/O before a response retains transport fallback handling. Once a response has
        // been sent, prevent the protocol fallback from attempting a second final response.
        return response.isSent() || response.bytesWritten() > 0
                ? new ServerConnectionException("I/O failure after response publication", failure)
                : failure;
    }

    private void handleRequestException(ConnectionContext ctx,
                                        ServerRequest request,
                                        RoutingResponse response,
                                        RequestException e,
                                        Throwable origin) {
        if (!response.resetEntity()) {
            if (e.status().code() == Status.INTERNAL_SERVER_ERROR_500.code()) {
                ctx.listenerContext().logError(LOGGER, System.Logger.Level.WARNING,
                                              "Request failed, cannot send error response, as response already sent", e);
                if (LOGGER.isLoggable(System.Logger.Level.TRACE)) {
                    HttpPrologue prologue = request.prologue();
                    ctx.log(LOGGER, System.Logger.Level.TRACE,
                            "Request failed: %s, cannot send error response, as response already sent",
                            e, prologue.method()
                                    + " " + LogFormatter.escape(prologue.uriPath().rawPath())
                                    + " " + prologue.protocol() + "/" + prologue.protocolVersion());
                }
            } else {
                HttpPrologue prologue = request.prologue();
                ctx.log(LOGGER, System.Logger.Level.WARNING,
                        "Request failed: %s, cannot send error response, as response already sent",
                        e, prologue.method()
                                + " " + LogFormatter.escape(prologue.uriPath().rawPath())
                                + " " + prologue.protocol() + "/" + prologue.protocolVersion());
            }
            throw new CloseConnectionException(
                    "Cannot send response of an error handler, status and headers already written");
        }
        boolean keepAlive = e.keepAlive();
        if (keepAlive && !request.content().consumed()) {
            // there is a chance, that the 100-Continue was already sent! In such a case, we MUST consume entity
            if (request.headers().containsToken(HeaderValues.EXPECT_100) && !request.continueSent()) {
                // No content is coming, reset connection
                request.reset();
            } else {
                try {
                    // attempt to consume the request entity (only when keeping the connection alive)
                    request.content().consume();
                } catch (Exception _) {
                    keepAlive = request.content().consumed();
                }
            }
        }
        prepareContentEncoding(ctx, request, response);
        try {
            if (response instanceof ServerResponseBase<?> base) {
                base.unhandledError(origin);
            }
            ctx.listenerContext()
                    .directHandlers()
                    .handle(ctx.listenerContext(),
                            e,
                            DirectTransportRequest.create(request.prologue(), request.headers()),
                            response,
                            keepAlive);
            response.commit();
            if (e.eventType() == DirectHandler.EventType.BAD_REQUEST) {
                // Once the rejection is sent, the transport may discard an unfinished upload.
                request.reset();
            }
        } catch (CloseConnectionException failure) {
            throw failure;
        } catch (UncheckedIOException failure) {
            throw ioFailure(response, failure);
        } catch (RuntimeException | Error failure) {
            // Direct-handler failures cannot be redispatched through enclosing filter boundaries.
            throw new CloseConnectionException("Direct error handler failed to complete the response", failure);
        }
    }

    @SuppressWarnings("unchecked")
    private void handleError(ConnectionContext ctx, RoutingRequest request, RoutingResponse response, Throwable e) {
        errorHandler(e.getClass())
                .ifPresentOrElse(it -> handleError(ctx, request, response, e, (ErrorHandler<Throwable>) it),
                                 () -> unhandledError(ctx, request, response, e));
    }

    private void unhandledError(ConnectionContext ctx, ServerRequest request, RoutingResponse response, Throwable e) {
        if (e instanceof HttpException httpException) {
            handleRequestException(ctx, request, response, RequestException.builder()
                    .cause(e)
                    .type(httpException.status().code() == Status.BAD_REQUEST_400.code()
                                  ? DirectHandler.EventType.BAD_REQUEST
                                  : DirectHandler.EventType.OTHER)
                    .message(e.getMessage())
                    .status(httpException.status())
                    .setKeepAlive(httpException.keepAlive())
                    .request(DirectTransportRequest.create(request.prologue(), request.headers()))
                    .update(it -> httpException.headers().forEach(it::header))
                    .build(), e);
        } else {
            // to be handled by error handler
            handleRequestException(ctx, request, response, RequestException.builder()
                    .cause(e)
                    .type(DirectHandler.EventType.INTERNAL_ERROR)
                    .message(ctx.listenerContext()
                                     .config()
                                     .errorHandling()
                                     .includeEntity() ? e.getMessage() : "Internal Server Error")
                    .request(DirectTransportRequest.create(request.prologue(), request.headers()))
                    .build(), e);
        }
    }

    @SuppressWarnings("unchecked")
    private void handleError(ConnectionContext ctx,
                             RoutingRequest request,
                             RoutingResponse response,
                             Throwable e,
                             ErrorHandler<Throwable> it) {
        var attempted = Collections.newSetFromMap(new IdentityHashMap<Class<?>, Boolean>());
        // Replacement exceptions stay within this boundary; dispatch each failure type at most once.
        while (attempted.add(e.getClass())) {
            if (!response.resetEntity()) {
                if (!(e instanceof HttpException httpException)
                        || httpException.status().code() == Status.INTERNAL_SERVER_ERROR_500.code()) {
                    ctx.listenerContext().logError(LOGGER,
                                                  System.Logger.Level.WARNING,
                                                  "Unable to reset response for error handler, at least part of entity already "
                                                          + "written. Error handler cannot be invoked.", e);
                } else {
                    ctx.log(LOGGER,
                            System.Logger.Level.WARNING,
                            "Unable to reset response for error handler, at least part of entity already written. "
                                    + "Error handler cannot be invoked.",
                            e);
                }
                throw new CloseConnectionException(
                        "Cannot send response of a simple handler, status and headers already written", e);
            }
            prepareContentEncoding(ctx, request, response);
            try {
                it.handle(request, response, e);
                response.commit();
                if (response.isSent()) {
                    return;
                }
                ctx.log(LOGGER, System.Logger.Level.TRACE, "Exception not handled.", e);
            } catch (CloseConnectionException ex) {
                throw ex;
            } catch (UncheckedIOException ex) {
                throw ioFailure(response, ex);
            } catch (HttpException ex) {
                if (!ex.getClass().equals(e.getClass())) {
                    e = ex;
                    ErrorHandler<?> replacement = errorHandler(ex.getClass()).orElse(null);
                    it = (ErrorHandler<Throwable>) replacement;
                    if (it == null) {
                        break;
                    }
                    continue;
                }
                ctx.log(LOGGER, System.Logger.Level.TRACE, "Failed to handle exception.", ex);
            } catch (Exception ex) {
                ctx.log(LOGGER, System.Logger.Level.TRACE, "Failed to handle exception.", ex);
            }
            break;
        }
        // Keep the fallback outside the handler's try/catch so its failure is not dispatched twice.
        unhandledError(ctx, request, response, e);
    }

    private void prepareContentEncoding(ConnectionContext ctx,
                                        ServerRequest request,
                                        RoutingResponse response) {
        ContentEncodingContext contentEncodingContext = ctx.listenerContext().contentEncodingContext();
        try {
            contentEncodingContext.encoder(request.headers());
        } catch (HttpException _) {
            response.automaticContentEncoding(false);
        }
    }
}
