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

import java.net.SocketException;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;

import io.helidon.common.Api;
import io.helidon.http.BadRequestException;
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
    public void runWithErrorHandling(ConnectionContext ctx,
                                     RoutingRequest request,
                                     RoutingResponse response,
                                     Callable<Void> task) {
        try {
            task.call();
            if (response.hasEntity()) {
                response.commit();
            }
        } catch (Throwable e) {
            handleFailure(ctx, request, response, e, false);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    void handleFailure(ConnectionContext ctx,
                       RoutingRequest request,
                       RoutingResponse response,
                       Throwable e,
                       boolean deferEntityCleanup) {
        if (e instanceof CloseConnectionException terminal) {
            throw terminal;
        } else if (e instanceof RequestException requestException) {
            handleRequestException(ctx, request, response, requestException, deferEntityCleanup);
        } else if (e instanceof InternalServerException) {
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
                unhandledError(ctx, request, response, exception, deferEntityCleanup);
            } else {
                handleError(ctx, request, response, exception, errorHandler, deferEntityCleanup);
            }
        } else if (!(e instanceof RuntimeException) && e.getCause() instanceof SocketException se) {
            throw new ServerConnectionException("SocketException during routing", se);
        } else {
            handleError(ctx, request, response, e, deferEntityCleanup);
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

    private void handleRequestException(ConnectionContext ctx,
                                        ServerRequest request,
                                        RoutingResponse response,
                                        RequestException e,
                                        boolean deferEntityCleanup) {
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
        if (keepAlive && request.prologue().protocolVersion().equals("1.1") && !request.content().consumed()) {
            boolean expectContinue = request.headers().containsToken(HeaderValues.EXPECT_100);
            if (expectContinue && !request.continueSent()) {
                // No content is coming, reset connection
                request.reset();
            } else if (expectContinue || !deferEntityCleanup) {
                try {
                    // attempt to consume the request entity (only when keeping the connection alive)
                    request.content().consume();
                } catch (Exception _) {
                    keepAlive = request.content().consumed();
                }
            }
        }
        sendRequestException(ctx, request, response, e, keepAlive);
    }

    private void sendRequestException(ConnectionContext ctx,
                                      ServerRequest request,
                                      RoutingResponse response,
                                      RequestException e,
                                      boolean keepAlive) {
        prepareContentEncoding(ctx, request, response);
        ctx.listenerContext()
                .directHandlers()
                .handle(ctx.listenerContext(),
                        e,
                        DirectTransportRequest.create(request.prologue(), request.headers()),
                        response,
                        keepAlive);

        response.commit();
    }

    @SuppressWarnings("unchecked")
    private void handleError(ConnectionContext ctx,
                             RoutingRequest request,
                             RoutingResponse response,
                             Throwable e,
                             boolean deferEntityCleanup) {
        errorHandler(e.getClass())
                .ifPresentOrElse(it -> handleError(ctx, request, response, e, (ErrorHandler<Throwable>) it, deferEntityCleanup),
                                 () -> unhandledError(ctx, request, response, e, deferEntityCleanup));
    }

    private void unhandledError(ConnectionContext ctx,
                                ServerRequest request,
                                RoutingResponse response,
                                Throwable e,
                                boolean deferEntityCleanup) {
        if (e instanceof HttpException httpException) {
            handleHttpException(ctx, request, response, httpException, deferEntityCleanup, false);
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
                    .build(), deferEntityCleanup);
        }
    }

    private void handleHttpException(ConnectionContext ctx,
                                     ServerRequest request,
                                     RoutingResponse response,
                                     HttpException exception,
                                     boolean deferEntityCleanup,
                                     boolean mappedException) {
        if (exception instanceof BadRequestException badRequest) {
            // The transport dispatches bad requests to its direct handler.
            throw badRequest;
        }
        boolean includeMessage = !mappedException || ctx.listenerContext().config().errorHandling().includeEntity();
        handleRequestException(ctx, request, response, RequestException.builder()
                .cause(exception)
                .type(exception.status().code() == Status.BAD_REQUEST_400.code()
                              ? DirectHandler.EventType.BAD_REQUEST
                              : DirectHandler.EventType.OTHER)
                .message(includeMessage ? exception.getMessage() : "")
                .status(exception.status())
                .setKeepAlive(exception.keepAlive())
                .request(DirectTransportRequest.create(request.prologue(), request.headers()))
                .update(it -> exception.headers().forEach(it::header))
                .build(), deferEntityCleanup);
    }

    private void handleError(ConnectionContext ctx,
                             RoutingRequest request,
                             RoutingResponse response,
                             Throwable e,
                             ErrorHandler<Throwable> it,
                             boolean deferEntityCleanup) {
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
            if (!response.isSent()) {
                ctx.log(LOGGER, System.Logger.Level.TRACE, "Exception not handled.", e);
                unhandledError(ctx, request, response, e, deferEntityCleanup);
            }
        } catch (CloseConnectionException terminal) {
            throw terminal;
        } catch (HttpException ex) {
            handleHttpException(ctx, request, response, ex, deferEntityCleanup, ex != e);
        } catch (Exception ex) {
            ctx.log(LOGGER, System.Logger.Level.TRACE, "Failed to handle exception.", ex);
            unhandledError(ctx, request, response, e, deferEntityCleanup);
        }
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
