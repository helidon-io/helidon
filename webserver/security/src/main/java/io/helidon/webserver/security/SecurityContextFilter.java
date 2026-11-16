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

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import io.helidon.common.context.Context;
import io.helidon.common.uri.UriEncoding;
import io.helidon.common.uri.UriInfo;
import io.helidon.common.uri.UriPath;
import io.helidon.http.BadRequestException;
import io.helidon.http.Method;
import io.helidon.http.RequestedUriDiscoveryContext;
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
    private static final Pattern ENCODED_PREFIX_ESCAPE = Pattern.compile("%25(?=[0-9A-Fa-f]{2})");
    private static final RequestedUriDiscoveryContext DEFAULT_DISCOVERY = RequestedUriDiscoveryContext.builder()
            .enabled(false)
            .build();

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
            UriPath requestedPath = req.prologue().uriPath();
            // CONNECT authorities have no slash; preserve prefixes for CONNECT requests that carry a path.
            String rawTarget = requestedPath.rawPath();
            boolean hasPath = !rawTarget.equals("*")
                    && (!req.prologue().method().equals(Method.CONNECT) || rawTarget.indexOf('/') >= 0);
            String transport = req.isSecure() ? "https" : "http";
            String encodedPath;
            try {
                String requestPath = requestedPath.path();
                encodedPath = UriEncoding.encodeUri(requestPath.isEmpty() ? "/" : requestPath);
                String serverPath = req.path().absolute().path();
                UriInfo discovered;
                if (req.prologue().protocolVersion().equals("2.0")) {
                    // HTTP/2 carries the request scheme independently of the connection transport.
                    discovered = req.requestedUri();
                } else {
                    // A forwarded port alone does not establish an external scheme.
                    discovered = req.listenerContext().config().requestedUriDiscoveryContext().orElse(DEFAULT_DISCOVERY)
                            .uriInfo(req.remotePeer().address(), req.localPeer().address(), serverPath, transport,
                                     req.headers(), req.query(), req.isSecure());
                }
                // Discovery encodes the decoded server path and supplies a slash for an empty path.
                // Reuse the prologue encoding unless a filter changed the path or UriPath must escape a leading scheme.
                String encodedServerPath = serverPath.equals(requestPath)
                        && (serverPath.isEmpty() || serverPath.startsWith("/"))
                        ? encodedPath
                        : UriPath.createFromDecoded(serverPath.isEmpty() ? "/" : serverPath).rawPath();
                String path = discovered.path().rawPath();
                if (hasPath && path.endsWith(encodedServerPath)) {
                    // Only configured, trusted discovery can supply a prefix. Retain the original path encoding.
                    String prefix = path.substring(0, path.length() - encodedServerPath.length());
                    if (!prefix.isEmpty()) {
                        // Undo discovery's escaping of existing percent triplets, retaining escapes for spaces
                        // and literal percent signs.
                        prefix = ENCODED_PREFIX_ESCAPE.matcher(prefix).replaceAll("%");
                        String rawPath = requestedPath.rawPath();
                        String origin = "";
                        if (!rawPath.startsWith("/")) {
                            URI target = URI.create(rawPath);
                            if (target.isAbsolute() && target.getRawAuthority() != null) {
                                origin = target.getScheme() + "://" + target.getRawAuthority();
                            }
                            rawPath = target.getRawPath();
                        }
                        requestedPath = UriPath.create(origin + prefix + (rawPath == null || rawPath.isEmpty() ? "/" : rawPath));
                    }
                }
            } catch (IllegalArgumentException e) {
                throw new BadRequestException("Invalid requested URI", e);
            }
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
            String discoveredPath = requestedUri.path().rawPath();
            if (hasPath && discoveredPath.endsWith(encodedPath)) {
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
                    .requestedPath(requestedPath)
                    .requestedQuery(req.prologue().hasQuery() ? Optional.of(req.query()) : Optional.empty())
                    .addAttribute("remotePeer", req.remotePeer())
                    .addAttribute("userIp", req.remotePeer().host())
                    .addAttribute("userPort", req.remotePeer().port())
                    .transport(transport)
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
