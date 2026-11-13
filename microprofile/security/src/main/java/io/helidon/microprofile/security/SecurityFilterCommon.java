/*
 * Copyright (c) 2018, 2026 Oracle and/or its affiliates.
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
package io.helidon.microprofile.security;

import java.lang.System.Logger.Level;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import io.helidon.common.HelidonServiceLoader;
import io.helidon.common.LazyValue;
import io.helidon.common.context.Contexts;
import io.helidon.common.uri.UriPath;
import io.helidon.common.uri.UriQuery;
import io.helidon.config.Config;
import io.helidon.config.mp.MpConfig;
import io.helidon.http.PathMatcher;
import io.helidon.http.PathMatchers;
import io.helidon.microprofile.security.spi.SecurityResponseMapper;
import io.helidon.security.AuthenticationResponse;
import io.helidon.security.AuthorizationResponse;
import io.helidon.security.EndpointConfig;
import io.helidon.security.Security;
import io.helidon.security.SecurityClientBuilder;
import io.helidon.security.SecurityContext;
import io.helidon.security.SecurityEnvironment;
import io.helidon.security.SecurityResponse;
import io.helidon.security.integration.common.AtnTracing;
import io.helidon.security.integration.common.AtzTracing;
import io.helidon.security.integration.common.SecurityTracing;
import io.helidon.webserver.security.SecurityHttpFeature;

import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.eclipse.microprofile.config.ConfigProvider;
import org.glassfish.jersey.server.ContainerRequest;

/**
 * Helper class for security filters.
 */
abstract class SecurityFilterCommon {
    static final String PROP_FILTER_CONTEXT = "io.helidon.security.jersey.FilterContext";

    private static final List<SecurityResponseMapper> RESPONSE_MAPPERS = HelidonServiceLoader
            .builder(ServiceLoader.load(SecurityResponseMapper.class)).build().asList();
    private static final LazyValue<List<PathConfig>> PATH_CONFIGS = LazyValue.create(SecurityFilterCommon::createPathConfigs);
    private static final PathConfig NO_PATH_CONFIG = new PathConfig(null, Set.of(), Config.empty());

    private final Security security;

    private final FeatureConfig featureConfig;

    // due to a bug in Jersey @Context in constructor injection is failing
    // this method is needed for unit tests
    SecurityFilterCommon(@Context Security security, @Context FeatureConfig featureConfig) {
        this.security = security;
        this.featureConfig = featureConfig;
    }

    private static List<PathConfig> createPathConfigs() {
        return MpConfig.toHelidonConfig(ConfigProvider.getConfig())
                .get("server.features.security.endpoints")
                .asNodeList()
                .orElse(List.of())
                .stream()
                .map(PathConfig::create)
                .toList();
    }

    /**
     * Returns the real class of this object, skipping proxies.
     *
     * @param object The object.
     * @return Its class.
     */
    static Class<?> getRealClass(Class<?> object) {
        Class<?> result = object;
        while (result.isSynthetic()) {
            result = result.getSuperclass();
        }
        return result;
    }

    protected void doFilter(ContainerRequestContext request, SecurityContext securityContext) {
        SecurityTracing tracing = SecurityTracing.get();
        tracing.securityContext(securityContext);

        SecurityFilterContext filterContext = initRequestFiltering(request);
        URI requestUri = request.getUriInfo().getRequestUri();

        if (logger().isLoggable(Level.TRACE)) {
            logger().log(Level.TRACE, "Endpoint {0} security context: {1}",
                         requestUri.getRawPath(),
                         filterContext);
        }

        if (filterContext.shouldFinish()) {
            if (logger().isLoggable(Level.TRACE)) {
                logger().log(Level.TRACE, "Endpoint %s not found, no security", requestUri.getRawPath());
            }
            // 404
            tracing.finish();
            return;
        }

        String query = requestUri.getRawQuery();
        String path = requestUri.getRawPath();
        path = path == null || path.isEmpty() ? "/" : path;
        String origRequest;
        if (query == null) {
            origRequest = path;
        } else {
            origRequest = path + "?" + query;
        }
        Map<String, List<String>> allHeaders = new HashMap<>(filterContext.headers());
        allHeaders.keySet().removeIf(Security.HEADER_ORIG_URI::equalsIgnoreCase);
        allHeaders.put(Security.HEADER_ORIG_URI, List.of(origRequest));

        SecurityEnvironment currentEnvironment = securityContext.env();
        boolean hasBoundaryEnvironment = currentEnvironment.targetUri() != null;
        // Preserve the URI discovered at the transport boundary even when Jersey rewrites the request.
        URI targetUri = hasBoundaryEnvironment ? currentEnvironment.targetUri() : filterContext.targetUri();
        String requestedMethod = filterContext.method();
        UriPath requestedPath = requestUri.getRawPath() == null || requestUri.getRawPath().isEmpty()
                ? UriPath.root()
                : UriPath.create(requestUri.getRawPath());
        Optional<UriQuery> requestedQuery = requestUri.getRawQuery() == null
                ? Optional.empty()
                : Optional.of(UriQuery.create(requestUri.getRawQuery()));

        if (hasBoundaryEnvironment) {
            requestedMethod = currentEnvironment.requestedMethod();
            requestedPath = currentEnvironment.requestedPath();
            requestedQuery = currentEnvironment.requestedQuery();
        }

        SecurityEnvironment.Builder envBuilder = SecurityEnvironment.builder(security.serverTime())
                .transport(requestUri.getScheme())
                .path(filterContext.resourcePath())
                .targetUri(targetUri)
                .method(filterContext.method())
                .queryParams(filterContext.queryParams())
                .requestedMethod(requestedMethod)
                .requestedPath(requestedPath)
                .requestedQuery(requestedQuery)
                .headers(allHeaders)
                .addAttribute("resourceType", filterContext.resourceName());

        Object requestedOrigin = currentEnvironment.abacAttributeRaw("io.helidon.security.requested-origin");
        if (requestedOrigin != null) {
            envBuilder.addAttribute("io.helidon.security.requested-origin", requestedOrigin);
        }

        // The following two lines are not possible in JAX-RS or Jersey - we would have to touch
        // underlying web server's request...
        String remoteHost = (String) request.getProperty("io.helidon.jaxrs.remote-host");
        Integer remotePort = (Integer) request.getProperty("io.helidon.jaxrs.remote-port");
        if (remoteHost != null) {
            envBuilder.addAttribute("userIp", remoteHost);
        }
        if (remotePort != null) {
            envBuilder.addAttribute("userPort", remotePort);
        }

        SecurityEnvironment env = envBuilder.build();
        Map<String, io.helidon.common.config.Config> configMap = new HashMap<>();
        findMethodConfig(UriPath.create(requestUri.getPath()), request.getMethod()).config()
                .asNode()
                .ifPresent(conf -> conf.asNodeList().get().forEach(node -> configMap.put(node.name(), node)));

        EndpointConfig ec = EndpointConfig.builder()
                .securityLevels(filterContext.methodSecurity().securityLevels())
                .configMap(configMap)
                .build();

        try {
            securityContext.env(env);
            securityContext.endpointConfig(ec);

            request.setProperty(PROP_FILTER_CONTEXT, filterContext);
            //context is needed even if authn/authz fails - for auditing
            request.setSecurityContext(new JerseySecurityContext(securityContext,
                                                                 filterContext.methodSecurity(),
                                                                 "https".equals(filterContext.targetUri().getScheme())));

            processSecurity(request, filterContext, tracing, securityContext);
        } finally {
            if (filterContext.traceSuccess()) {
                tracing.logProceed();
                tracing.finish();
            } else {
                tracing.logDeny();
                tracing.error("aborted");
            }
        }
    }

    PathConfig findMethodConfig(UriPath path, String method) {
        return PATH_CONFIGS.get()
                .stream()
                .filter(pathConfig -> pathConfig.method.isEmpty() || pathConfig.method.contains(method.toUpperCase()))
                .filter(pathConfig -> pathConfig.pathMatcher.prefixMatch(path).accepted())
                .findFirst()
                .orElse(NO_PATH_CONFIG);
    }

    protected void authenticate(SecurityFilterContext context, SecurityContext securityContext, AtnTracing atnTracing) {
        try {
            SecurityDefinition methodSecurity = context.methodSecurity();

            if (methodSecurity.requiresAuthentication()) {
                if (logger().isLoggable(Level.TRACE)) {
                    logger().log(Level.TRACE, "Endpoint {0} requires authentication", context.targetUri().getRawPath());
                }
                //authenticate request
                SecurityClientBuilder<AuthenticationResponse> clientBuilder = securityContext
                        .atnClientBuilder()
                        .optional(methodSecurity.authenticationOptional())
                        .tracingSpan(atnTracing.findParent().orElse(null));

                clientBuilder.explicitProvider(methodSecurity.authenticator());
                processAuthentication(context, clientBuilder, methodSecurity, atnTracing);
            } else {
                if (logger().isLoggable(Level.TRACE)) {
                    logger().log(Level.TRACE,
                                 "Endpoint {0} does not require authentication",
                                 context.targetUri().getRawPath());
                }
            }
        } finally {
            if (context.traceSuccess()) {
                securityContext.user()
                        .ifPresent(atnTracing::logUser);

                securityContext.service()
                        .ifPresent(atnTracing::logService);

                atnTracing.finish();
            } else {
                Throwable ctxThrowable = context.traceThrowable();
                if (null == ctxThrowable) {
                    atnTracing.error(context.traceDescription());
                } else {
                    atnTracing.error(ctxThrowable);
                }
            }
        }
    }

    protected void processAuthentication(SecurityFilterContext context,
                                         SecurityClientBuilder<AuthenticationResponse> clientBuilder,
                                         SecurityDefinition methodSecurity, AtnTracing atnTracing) {

        AuthenticationResponse response = clientBuilder.submit();

        SecurityResponse.SecurityStatus responseStatus = response.status();

        atnTracing.logStatus(responseStatus);

        switch (responseStatus) {
            case SUCCESS -> {
                //everything is fine, we can continue with processing
                io.helidon.common.context.Context helidonContext = Contexts.context()
                        .orElseThrow(() -> new IllegalStateException("Context must be available in Jersey"));
                helidonContext.register(SecurityHttpFeature.CONTEXT_RESPONSE_HEADERS, response.responseHeaders());
            }
            case FAILURE_FINISH -> {
                if (methodSecurity.authenticationOptional()) {
                    logger().log(Level.TRACE, "Authentication failed, but was optional, so assuming anonymous");
                } else {
                    context.traceSuccess(false);
                    context.traceDescription(response.description().orElse(responseStatus.toString()));
                    context.traceThrowable(response.throwable().orElse(null));
                    context.shouldFinish(true);

                    int status = response.statusCode().orElse(Response.Status.UNAUTHORIZED.getStatusCode());
                    abortRequest(context, response, status, Map.of());
                }
            }
            case SUCCESS_FINISH -> {
                context.shouldFinish(true);
                int status = response.statusCode().orElse(Response.Status.OK.getStatusCode());
                abortRequest(context, response, status, Map.of());
            }
            case ABSTAIN -> {
                if (methodSecurity.authenticationOptional()) {
                    logger().log(Level.TRACE, "Authentication failed, but was optional, so assuming anonymous");
                } else {
                    context.traceSuccess(false);
                    context.traceDescription(response.description().orElse(responseStatus.toString()));
                    context.shouldFinish(true);
                    abortRequest(context,
                            response,
                            Response.Status.UNAUTHORIZED.getStatusCode(),
                            Map.of());
                }
            }
            case FAILURE -> {
                if (methodSecurity.authenticationOptional() && !methodSecurity.failOnFailureIfOptional()) {
                    logger().log(Level.TRACE, "Authentication failed, but was optional, so assuming anonymous");
                } else {
                    context.traceDescription(response.description().orElse(responseStatus.toString()));
                    context.traceThrowable(response.throwable().orElse(null));
                    context.traceSuccess(false);
                    abortRequest(context,
                            response,
                            Response.Status.UNAUTHORIZED.getStatusCode(),
                            Map.of());
                    context.shouldFinish(true);
                }
            }
            //noinspection DuplicatedCode
            default -> {
                context.traceSuccess(false);
                context.traceDescription(response.description().orElse("UNKNOWN_RESPONSE: " + responseStatus));
                context.shouldFinish(true);
                SecurityException throwable = new SecurityException("Invalid SecurityStatus returned: " + responseStatus);
                context.traceThrowable(throwable);
                throw throwable;
            }
        }
    }

    protected abstract System.Logger logger();

    protected void authorize(SecurityFilterContext context,
                             SecurityContext securityContext,
                             AtzTracing atzTracing) {
        if (context.methodSecurity().atzExplicit()) {
            // authorization is explicitly done by user, we MUST skip it here
            if (logger().isLoggable(Level.TRACE)) {
                logger().log(Level.TRACE,
                             "Endpoint {0} uses explicit authorization, skipping",
                             context.targetUri().getRawPath());
            }
            context.explicitAtz(true);
            return;
        }

        try {
            //now authorize (also authorize anonymous requests, as we may have a path-based authorization that allows public
            // access
            if (context.methodSecurity().requiresAuthorization()) {
                if (logger().isLoggable(Level.TRACE)) {
                    logger().log(Level.TRACE, "Endpoint {0} requires authorization", context.targetUri().getRawPath());
                }
                SecurityClientBuilder<AuthorizationResponse> clientBuilder = securityContext.atzClientBuilder()
                        .tracingSpan(atzTracing.findParent().orElse(null))
                        .explicitProvider(context.methodSecurity().authorizer());

                processAuthorization(context, clientBuilder);
            } else {
                if (logger().isLoggable(Level.TRACE)) {
                    logger().log(Level.TRACE, "Endpoint {0} does not require authorization. Method security: {1}",
                                 context.targetUri().getRawPath(),
                                 context.methodSecurity());
                }
            }
        } finally {
            if (context.traceSuccess()) {
                atzTracing.finish();
            } else {
                Throwable throwable = context.traceThrowable();
                if (null == throwable) {
                    atzTracing.error(context.traceDescription());
                } else {
                    atzTracing.error(throwable);
                }
            }

        }
    }

    protected void processAuthorization(SecurityFilterContext context,
                                        SecurityClientBuilder<AuthorizationResponse> clientBuilder) {
        // now fully synchronous
        AuthorizationResponse response = clientBuilder.submit();
        SecurityResponse.SecurityStatus responseStatus = response.status();

        switch (responseStatus) {
            case SUCCESS -> {
                //everything is fine, we can continue with processing
            }
            case FAILURE_FINISH -> {
                context.traceSuccess(false);
                context.traceDescription(response.description().orElse(responseStatus.toString()));
                context.traceThrowable(response.throwable().orElse(null));
                context.shouldFinish(true);
                int status = response.statusCode().orElse(Response.Status.FORBIDDEN.getStatusCode());
                abortRequest(context, response, status, Map.of());
            }
            case SUCCESS_FINISH -> {
                context.shouldFinish(true);
                int status = response.statusCode().orElse(Response.Status.OK.getStatusCode());
                abortRequest(context, response, status, Map.of());
            }
            case FAILURE -> {
                context.traceSuccess(false);
                context.traceDescription(response.description().orElse(responseStatus.toString()));
                context.traceThrowable(response.throwable().orElse(null));
                context.shouldFinish(true);
                abortRequest(context,
                        response,
                        response.statusCode().orElse(Response.Status.FORBIDDEN.getStatusCode()),
                        Map.of());
            }
            case ABSTAIN -> {
                context.traceSuccess(false);
                context.traceDescription(response.description().orElse(responseStatus.toString()));
                context.shouldFinish(true);
                abortRequest(context,
                        response,
                        response.statusCode().orElse(Response.Status.FORBIDDEN.getStatusCode()),
                        Map.of());
            }
            //noinspection DuplicatedCode
            default -> {
                context.traceSuccess(false);
                context.traceDescription(response.description().orElse("UNKNOWN_RESPONSE: " + responseStatus));
                context.shouldFinish(true);
                SecurityException throwable = new SecurityException("Invalid SecurityStatus returned: " + responseStatus);
                context.traceThrowable(throwable);
                throw throwable;
            }
        }
    }

    protected void abortRequest(SecurityFilterContext context,
                                SecurityResponse response,
                                int defaultStatusCode,
                                Map<String, List<String>> defaultHeaders) {

        int statusCode = response.statusCode().orElse(defaultStatusCode);
        Map<String, List<String>> responseHeaders = response.responseHeaders();

        Response.ResponseBuilder responseBuilder = Response.status(statusCode);
        if (responseHeaders.isEmpty()) {
            for (Map.Entry<String, List<String>> entry : defaultHeaders.entrySet()) {
                responseBuilder.header(entry.getKey(), entry.getValue());
            }
        } else {
            updateHeaders(responseHeaders, responseBuilder);
        }

        // Run security response mappers if available, or revert to old logic for compatibility
        if (!RESPONSE_MAPPERS.isEmpty()) {
            RESPONSE_MAPPERS.forEach(m -> m.aborted(response, responseBuilder));
        } else if (featureConfig.isDebug()) {
            response.description().ifPresent(responseBuilder::entity);
        }

        if (featureConfig.useAbortWith()) {
            context.jerseyRequest().abortWith(responseBuilder.build());
        } else {
            String description = response.description()
                    .orElse("Security did not allow this request to proceed.");
            throw new WebApplicationException(description, responseBuilder.build());
        }
    }

    protected void updateHeaders(Map<String, List<String>> responseHeaders, Response.ResponseBuilder responseBuilder) {
        for (Map.Entry<String, List<String>> entry : responseHeaders.entrySet()) {
            for (String value : entry.getValue()) {
                responseBuilder.header(entry.getKey(), value);
            }
        }
    }

    protected SecurityFilterContext configureContext(SecurityFilterContext context,
                                                     ContainerRequestContext requestContext,
                                                     UriInfo uriInfo) {
        context.method(requestContext.getMethod());
        Map<String, List<String>> requestHeaders = requestContext.getHeaders();
        List<QueryParamHandler> queryParamHandlers = featureConfig().getQueryParamHandlers();
        Map<String, List<String>> securityHeaders;
        if (queryParamHandlers.isEmpty()) {
            securityHeaders = requestHeaders;
        } else {
            securityHeaders = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            requestHeaders.forEach((name, values) -> securityHeaders.put(name, new ArrayList<>(values)));
        }
        context.headers(securityHeaders);
        context.targetUri(requestContext.getUriInfo().getRequestUri());
        context.resourcePath(context.targetUri().getPath());
        context.queryParams(UriQuery.create(uriInfo.getRequestUri()));

        context.jerseyRequest((ContainerRequest) requestContext);

        // Query-derived headers are private to security and cannot override incoming headers.
        queryParamHandlers.forEach(handler -> handler.extract(uriInfo, requestHeaders, securityHeaders));

        return context;
    }

    protected Security security() {
        return security;
    }

    protected FeatureConfig featureConfig() {
        return featureConfig;
    }

    protected abstract void processSecurity(ContainerRequestContext request,
                                            SecurityFilterContext context,
                                            SecurityTracing tracing,
                                            SecurityContext securityContext);

    protected abstract SecurityFilterContext initRequestFiltering(ContainerRequestContext requestContext);

    @SuppressWarnings("removal")
    Config config(String child) {
        return Config.config(security.configFor(child));
    }

    // Identity distinguishes endpoint entries whose Config nodes have the same relative key.
    static final class PathConfig {
        private final PathMatcher pathMatcher;
        private final Set<String> method;
        private final Config config;

        private PathConfig(PathMatcher pathMatcher, Set<String> method, Config config) {
            this.pathMatcher = pathMatcher;
            this.method = method;
            this.config = config;
        }

        static PathConfig create(Config config) {
            String path = config.get("path").asString().orElseThrow();
            Set<String> method = config.get("method").asList(String.class)
                    .map(list -> list.stream().map(String::toUpperCase).collect(Collectors.toSet()))
                    .orElse(Set.of());
            PathMatcher matcher = PathMatchers.create(path);
            return new PathConfig(matcher, method, config.get("config"));
        }

        Config config() {
            return config;
        }
    }
}
