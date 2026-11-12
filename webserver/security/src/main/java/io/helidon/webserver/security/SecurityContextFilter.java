/*
 * Copyright (c) 2023, 2026 Oracle and/or its affiliates.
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

package io.helidon.webserver.security;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.common.context.Context;
import io.helidon.common.uri.UriEncoding;
import io.helidon.common.uri.UriInfo;
import io.helidon.security.EndpointConfig;
import io.helidon.security.Security;
import io.helidon.security.SecurityContext;
import io.helidon.security.SecurityEnvironment;
import io.helidon.tracing.Span;
import io.helidon.webserver.http.Filter;
import io.helidon.webserver.http.FilterChain;
import io.helidon.webserver.http.HttpRequest;
import io.helidon.webserver.http.RoutingRequest;
import io.helidon.webserver.http.RoutingResponse;

/**
 * HTTP filter that registers security context.
 */
class SecurityContextFilter implements Filter {
    private static final AtomicInteger SECURITY_COUNTER = new AtomicInteger();

    private final Security security;
    private final SecurityHandler defaultHandler;

    SecurityContextFilter(Security security, SecurityHandler defaultHandler) {
        this.security = security;
        this.defaultHandler = defaultHandler;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Override
    public void filter(FilterChain chain, RoutingRequest req, RoutingResponse res) {
        Map<String, List<String>> allHeaders = new TreeMap<>(String::compareToIgnoreCase);
        allHeaders.putAll(headers(req));
        allHeaders.keySet().removeIf(Security.HEADER_ORIG_URI::equalsIgnoreCase);

        Context context = req.context();
        Optional<Map> newHeaders = context.get(SecurityHttpFeature.CONTEXT_ADD_HEADERS, Map.class);
        newHeaders.ifPresent(allHeaders::putAll);

        //make sure there is no context
        if (context.get(SecurityContext.class).isEmpty()) {
            String originalUri = req.prologue().uriPath().rawPath();
            if (originalUri.regionMatches(true, 0, "http://", 0, 7)
                    || originalUri.regionMatches(true, 0, "https://", 0, 8)) {
                // Absolute-form request targets include the scheme and authority in rawPath().
                int pathStart = originalUri.indexOf('/', originalUri.indexOf(':') + 3);
                originalUri = pathStart < 0 ? "/" : originalUri.substring(pathStart);
            }
            if (originalUri.isEmpty()) {
                originalUri = "/";
            }
            UriInfo requestedUri = req.requestedUri();
            String requestPath = req.prologue().uriPath().path();
            String encodedPath = UriEncoding.encodeUri(requestPath.isEmpty() ? "/" : requestPath);
            String discoveredPath = requestedUri.path().rawPath();
            if (discoveredPath.endsWith(encodedPath)) {
                // Keep the trusted discovery prefix without decoding and re-encoding the original request path.
                originalUri = discoveredPath.substring(0, discoveredPath.length() - encodedPath.length()) + originalUri;
            }
            if (req.prologue().hasQuery()) {
                originalUri += "?" + req.query().rawValue();
            }
            SecurityEnvironment env = security.environmentBuilder()
                    .targetUri(requestedUri.toUri())
                    .path(req.path().path())
                    .method(req.prologue().method().text())
                    .requestedMethod(req.prologue().method().text())
                    .requestedPath(req.prologue().uriPath())
                    .requestedQuery(req.prologue().hasQuery() ? Optional.of(req.query()) : Optional.empty())
                    .addAttribute("remotePeer", req.remotePeer())
                    .addAttribute("userIp", req.remotePeer().host())
                    .addAttribute("userPort", req.remotePeer().port())
                    .transport(req.isSecure() ? "https" : "http")
                    .header(Security.HEADER_ORIG_URI, originalUri)
                    .headers(allHeaders)
                    .queryParams(req.query())
                    .build();
            EndpointConfig ec = EndpointConfig.builder()
                    .build();

            SecurityContext.Builder contextBuilder = security.contextBuilder(String.valueOf(SECURITY_COUNTER.incrementAndGet()))
                    .env(env)
                    .endpointConfig(ec);

            // only register if exists
            Span.current().ifPresent(it -> contextBuilder.tracingSpan(it.context()));

            SecurityContext securityContext = contextBuilder.build();

            context.register(securityContext);
            context.register(defaultHandler);
        }

        chain.proceed();
    }

    static Map<String, List<String>> headers(HttpRequest request) {
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        request.headers().forEach(header -> headers.put(header.name(), header.allValues()));
        return headers;
    }
}
