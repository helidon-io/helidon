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

package io.helidon.webserver.cors;

import java.util.Objects;

import io.helidon.http.Method;
import io.helidon.http.NotFoundException;
import io.helidon.http.Status;
import io.helidon.webserver.http.Filter;
import io.helidon.webserver.http.FilterChain;
import io.helidon.webserver.http.RoutingRequest;
import io.helidon.webserver.http.RoutingResponse;
import io.helidon.webserver.http.ServerResponseBase.ErrorAwareBeforeSend;

class CorsHttpFilter implements Filter {
    private final CorsValidator validator;
    private final String socketName;

    CorsHttpFilter(CorsValidator validator, String socketName) {
        this.validator = validator;
        this.socketName = socketName;
    }

    @Override
    public void filter(FilterChain chain, RoutingRequest req, RoutingResponse res) {
        if (req.prologue().method() == Method.OPTIONS) {
            optionsMethod(chain, req, res);
        } else {
            nonOptionsMethod(chain, req, res);
        }
    }

    @Override
    public String toString() {
        return "CORS filter for " + socketName;
    }

    private void nonOptionsMethod(FilterChain chain, RoutingRequest req, RoutingResponse res) {
        if (validator.checkNonOptions(req, res)) {
            chain.proceed();
        }
    }

    private void optionsMethod(FilterChain chain, RoutingRequest req, RoutingResponse res) {
        var result = validator.checkOptions(req, res);
        if (result.shouldContinue()) {
            if (result.preflight()) {
                // A validated preflight needs no endpoint. Convert the unhandled missing-endpoint
                // fallback at send time, preserving deliberate application and error-handler responses.
                res.beforeSend(new PreflightFallback(res));
            }
            chain.proceed();
        }
    }

    private static final class PreflightFallback implements ErrorAwareBeforeSend {
        private final RoutingResponse response;
        private boolean missingEndpoint;

        private PreflightFallback(RoutingResponse response) {
            this.response = response;
        }

        @Override
        public void run() {
            if (missingEndpoint && response.status().code() == Status.NOT_FOUND_404.code()) {
                response.status(Status.OK_200);
            }
        }

        @Override
        public void unhandledError(Throwable failure) {
            missingEndpoint = Objects.requireNonNull(failure) instanceof NotFoundException;
        }

        @Override
        public void resetError() {
            missingEndpoint = false;
        }
    }
}
