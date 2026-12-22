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

import java.util.Iterator;
import java.util.List;
import java.util.concurrent.Callable;

import io.helidon.common.Api;
import io.helidon.common.parameters.Parameters;
import io.helidon.common.uri.UriPath;
import io.helidon.common.uri.UriPathSegment;
import io.helidon.http.HttpException;
import io.helidon.http.RoutedPath;
import io.helidon.http.Status;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ServerLifecycle;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.RoutingResponse.HandlerOutcome;

/**
 * Handler of HTTP filters.
 */
@Api.Internal
public final class Filters implements ServerLifecycle {
    private static final System.Logger LOGGER = System.getLogger(Filters.class.getName());
    private final ErrorHandlers errorHandlers;
    private final List<Filter> filters;
    private final boolean noFilters;

    private Filters(ErrorHandlers errorHandlers, List<Filter> filters) {
        this.errorHandlers = errorHandlers;
        this.filters = filters;
        this.noFilters = filters.isEmpty();
    }

    /**
     * Create filters.
     *
     * @param errorHandlers error handlers to handle thrown exceptions
     * @param filters       list of filters to use
     * @return filters
     */
    public static Filters create(ErrorHandlers errorHandlers, List<Filter> filters) {
        return new Filters(errorHandlers, filters);
    }

    @Override
    public void beforeStart() {
        filters.forEach(Filter::beforeStart);
    }

    @Override
    public void afterStart(WebServer webServer) {
        filters.forEach(f -> f.afterStart(webServer));
    }

    @Override
    public void afterStop() {
        filters.forEach(Filter::afterStop);
    }

    /**
     * Filter request.
     *
     * @param ctx             connection context
     * @param request         request
     * @param response        response
     * @param routingExecutor this handler is called after all filters finish processing
     *                        (unless a filter does not invoke the chain)
     */
    public void filter(ConnectionContext ctx, RoutingRequest request, RoutingResponse response, Callable<Void> routingExecutor) {
        if (noFilters) {
            errorHandlers.runWithErrorHandling(ctx, request, response, routingExecutor);
            response.handlerReturned(HandlerOutcome.RESPONSE_HANDLED);
            return;
        }

        var chain = new FilterChainImpl(ctx, errorHandlers, filters, request, response, routingExecutor);
        request.path(new FilterRoutedPath(request.prologue().uriPath()));
        try {
            chain.proceed();
            if (response.hasEntity()) {
                response.commit();
            }
        } catch (Throwable e) {
            if (e == chain.errorHandlingFailure) {
                throw e;
            }
            errorHandlers.handleFailure(ctx, request, response, e);
        }
    }

    private static final class FilterChainImpl implements FilterChain {
        private final ConnectionContext ctx;
        private final ErrorHandlers errorHandlers;
        private final Iterator<Filter> filters;
        private final Callable<Void> routingExecutor;
        private final RoutingRequest request;
        private final RoutingResponse response;
        private Throwable errorHandlingFailure;

        private FilterChainImpl(ConnectionContext ctx,
                                ErrorHandlers errorHandlers,
                                List<Filter> filters,
                                RoutingRequest request,
                                RoutingResponse response,
                                Callable<Void> routingExecutor) {
            this.ctx = ctx;
            this.errorHandlers = errorHandlers;
            this.filters = filters.iterator();
            this.request = request;
            this.response = response;
            this.routingExecutor = routingExecutor;
        }

        @Override
        public void proceed() {
            if (response.hasEntity()) {
                return;
            }
            if (filters.hasNext()) {
                var filter = filters.next();

                FilterProceeder proceeder = new FilterProceeder(this);
                try {
                    filter.filter(proceeder, request, response);
                } catch (HttpException e) {
                    // Only dispatch exceptions thrown by this filter. Its downstream chain has its own error handling.
                    if (e == proceeder.failure) {
                        throw e;
                    }
                    try {
                        errorHandlers.handleFailure(ctx, request, response, e);
                        response.handlerReturned(HandlerOutcome.FILTER_ERROR_HANDLED);
                    } catch (Throwable failure) {
                        errorHandlingFailure = failure;
                        throw failure;
                    }
                    return;
                }
                if (proceeder.proceeded) {
                    return;
                }
                if (!response.isSent()) {
                    ctx.log(LOGGER,
                            System.Logger.Level.WARNING,
                            "A filter neither called proceed() on the filter chain, nor sent a response, nor threw an "
                                    + "exception. Filter class: %s",
                            filter.getClass().getName());
                    throw new HttpException("A filter neither called proceed() on the filter chain, nor sent a response, "
                                                    + "nor threw an exception. This is invalid filter behavior.",
                                            Status.INTERNAL_SERVER_ERROR_500);
                }
            } else {
                try {
                    errorHandlers.runWithErrorHandling(ctx, request, response, routingExecutor);
                } catch (Throwable failure) {
                    errorHandlingFailure = failure;
                    throw failure;
                }
                if (!response.isSent()) {
                    // intentionally not using InternalServerException, as we do not have a cause
                    throw new HttpException("Routing finished but response was not sent. Helidon WebServer does not support "
                                                    + "asynchronous responses. Please block until a response can be sent.",
                                            Status.INTERNAL_SERVER_ERROR_500);
                }
            }
            response.handlerReturned(HandlerOutcome.RESPONSE_HANDLED);
        }
    }

    private static class FilterProceeder implements FilterChain {
        private final FilterChain realChain;
        private boolean proceeded;
        private HttpException failure;

        FilterProceeder(FilterChain realChain) {
            this.realChain = realChain;
        }

        @Override
        public void proceed() {
            proceeded = true;
            try {
                realChain.proceed();
            } catch (HttpException e) {
                failure = e;
                throw e;
            }
        }
    }

    private static final class FilterRoutedPath implements RoutedPath {
        private static final Parameters EMPTY_PARAMS = Parameters.empty("http/path");

        private final UriPath uriPath;

        FilterRoutedPath(UriPath uriPath) {
            this.uriPath = uriPath;
        }

        @Override
        public String rawPath() {
            return uriPath.rawPath();
        }

        @Override
        public String rawPathNoParams() {
            return uriPath.rawPathNoParams();
        }

        @Override
        public String path() {
            return uriPath.path();
        }

        @Override
        public Parameters matrixParameters() {
            return uriPath.matrixParameters();
        }

        @Override
        public List<UriPathSegment> segments() {
            return uriPath.segments();
        }

        @Override
        public void validate() {
            uriPath.validate();
        }

        @Override
        public Parameters pathParameters() {
            return EMPTY_PARAMS;
        }

        @Override
        public RoutedPath absolute() {
            return new FilterRoutedPath(uriPath.absolute());
        }
    }
}
