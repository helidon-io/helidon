/*
 * Copyright (c) 2019, 2026 Oracle and/or its affiliates.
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

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ResourceBundle;

import io.helidon.common.uri.UriPath;
import io.helidon.common.uri.UriQuery;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.security.AuthenticationResponse;
import io.helidon.security.AuthorizationResponse;
import io.helidon.security.QueryParamMapping;
import io.helidon.security.Security;
import io.helidon.security.SecurityClientBuilder;
import io.helidon.security.SecurityContext;
import io.helidon.security.SecurityEnvironment;
import io.helidon.security.SecurityResponse;
import io.helidon.security.annotations.Authorized;
import io.helidon.security.integration.common.AtnTracing;
import io.helidon.security.integration.common.SecurityTracing;
import io.helidon.security.providers.common.spi.AnnotationAnalyzer;
import io.helidon.security.util.TokenHandler;

import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.glassfish.jersey.server.ContainerRequest;
import org.glassfish.jersey.server.ExtendedUriInfo;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.sameInstance;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit test for {@link SecurityFilter}.
 */
@SuppressWarnings("unchecked")
class SecurityFilterTest {
    private static Security security;
    private static SecurityTracing tracing;

    @BeforeAll
    static void initClass() {
        security = Security.builder().build();

        tracing = SecurityTracing.get();
    }

    @Test
    void configureContextWithoutQueryMappingsDoesNotCopyHeaders() {
        JerseySecurityFeature feature = JerseySecurityFeature.builder(security).build();
        SecurityFilter filter = new SecurityFilter(security, feature.featureConfig(),
                                                  security.createContext("no-query-mappings"));
        List<String> values = new ArrayList<>(List.of("bearer header-user"));
        MultivaluedMap<String, String> headers = new MultivaluedHashMap<>();
        headers.put("Authorization", values);
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.putSingle("accessToken", "query-user");
        ContainerRequest request = mock(ContainerRequest.class);
        ExtendedUriInfo uriInfo = mock(ExtendedUriInfo.class);
        URI requestUri = URI.create("http://localhost/test?accessToken=query-user");
        when(request.getMethod()).thenReturn("GET");
        when(request.getHeaders()).thenReturn(headers);
        when(request.getUriInfo()).thenReturn(uriInfo);
        when(uriInfo.getRequestUri()).thenReturn(requestUri);
        when(uriInfo.getQueryParameters()).thenReturn(query);
        SecurityFilterContext context = new SecurityFilterContext();

        filter.configureContext(context, request, uriInfo);

        assertThat(context.headers(), sameInstance(headers));
        List<String> configuredValues = context.headers().get("Authorization");
        assertThat(configuredValues, sameInstance(values));
        assertThat(configuredValues, is(List.of("bearer header-user")));
        assertThat(context.queryParams().all("accessToken"), is(List.of("query-user")));
        assertThat(context.method(), is("GET"));
        assertThat(context.targetUri(), is(requestUri));
        assertThat(context.resourcePath(), is("/test"));
    }

    @Test
    void configureContextWithQueryMappingsKeepsPrivateHeaderValues() {
        JerseySecurityFeature feature = JerseySecurityFeature.builder(security)
                .addQueryParamHandler(QueryParamHandler.create(QueryParamMapping.create("user",
                                                                                         TokenHandler.forHeader("X-Identity"))))
                .build();
        SecurityFilter filter = new SecurityFilter(security, feature.featureConfig(),
                                                  security.createContext("query-mappings"));
        MultivaluedMap<String, String> headers = new MultivaluedHashMap<>();
        headers.put("X-Other", new ArrayList<>(Collections.singletonList("original")));
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.putSingle("user", "query-user");
        ContainerRequest request = mock(ContainerRequest.class);
        ExtendedUriInfo uriInfo = mock(ExtendedUriInfo.class);
        when(request.getMethod()).thenReturn("GET");
        when(request.getHeaders()).thenReturn(headers);
        when(request.getUriInfo()).thenReturn(uriInfo);
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost/test?user=query-user"));
        when(uriInfo.getQueryParameters()).thenReturn(query);
        SecurityFilterContext context = new SecurityFilterContext();

        filter.configureContext(context, request, uriInfo);
        context.headers().get("X-Other").add("security-only");

        assertThat(context.headers().get("X-Identity"), is(Collections.singletonList("query-user")));
        assertThat(headers.get("X-Other"), is(Collections.singletonList("original")));
        assertThat(headers, not(hasKey("X-Identity")));
        assertThat(context.queryParams().all("user"), is(List.of("query-user")));
    }

    @Test
    void testAtnAbortWith() {
        JerseySecurityFeature feature = JerseySecurityFeature.builder(security).build();

        SecurityContext securityContext = security.createContext("testAbortWith");

        SecurityFilter sf = new SecurityFilter(security,
                                               feature.featureConfig(),
                                               securityContext);

        ContainerRequest request = mock(ContainerRequest.class);

        SecurityFilterContext filterContext = new SecurityFilterContext();
        filterContext.jerseyRequest(request);

        SecurityDefinition methodSecurity = mock(SecurityDefinition.class);

        SecurityClientBuilder<AuthenticationResponse> clientBuilder = mock(SecurityClientBuilder.class);
        when(clientBuilder.submit()).thenReturn(AuthenticationResponse.failed("Unit-test"));

        sf.processAuthentication(filterContext, clientBuilder, methodSecurity, tracing.atnTracing());
        assertThat(filterContext.shouldFinish(), is(true));

        verify(request).abortWith(argThat(response -> response.getStatus() == 401));
    }

    @Test
    void testAtnThrowException() {
        JerseySecurityFeature feature = JerseySecurityFeature.builder(security)
                .useAbortWith(false)
                .build();

        SecurityContext securityContext = security.createContext("testNotAbortWith");

        SecurityFilter sf = new SecurityFilter(security,
                                               feature.featureConfig(),
                                               securityContext);

        ContainerRequest request = mock(ContainerRequest.class);

        SecurityFilterContext filterContext = new SecurityFilterContext();
        filterContext.jerseyRequest(request);

        SecurityDefinition methodSecurity = mock(SecurityDefinition.class);

        SecurityClientBuilder<AuthenticationResponse> clientBuilder = mock(SecurityClientBuilder.class);
        when(clientBuilder.submit()).thenReturn(AuthenticationResponse.failed("Unit-test"));

        WebApplicationException e = Assertions.assertThrows(WebApplicationException.class, () ->
                sf.processAuthentication(filterContext, clientBuilder, methodSecurity, tracing.atnTracing()));

        Response response = e.getResponse();
        String message = e.getMessage();

        assertThat(response.getStatus(), is(401));
        assertThat(message, is("Unit-test"));
    }

    @Test
    void testAtzAbortWith() {
        JerseySecurityFeature feature = JerseySecurityFeature.builder(security)
                .build();

        SecurityContext securityContext = security.createContext("testAbortWith");

        SecurityFilter sf = new SecurityFilter(security,
                                               feature.featureConfig(),
                                               securityContext);

        ContainerRequest request = mock(ContainerRequest.class);

        SecurityFilterContext filterContext = new SecurityFilterContext();
        filterContext.jerseyRequest(request);

        SecurityClientBuilder<AuthorizationResponse> clientBuilder = mock(SecurityClientBuilder.class);
        when(clientBuilder.submit()).thenReturn(AuthorizationResponse.builder()
                                                             .description("Unit-test")
                                                             .status(SecurityResponse.SecurityStatus.FAILURE)
                                                             .build());

        sf.processAuthorization(filterContext, clientBuilder);
        assertThat(filterContext.shouldFinish(), is(true));

        verify(request).abortWith(argThat(response -> response.getStatus() == 403));
    }

    @Test
    void testAtzThrowException() {
        JerseySecurityFeature feature = JerseySecurityFeature.builder(security)
                .useAbortWith(false)
                .build();

        SecurityContext securityContext = security.createContext("testNotAbortWith");

        SecurityFilter sf = new SecurityFilter(security,
                                               feature.featureConfig(),
                                               securityContext);

        ContainerRequest request = mock(ContainerRequest.class);

        SecurityFilterContext filterContext = new SecurityFilterContext();
        filterContext.jerseyRequest(request);

        SecurityClientBuilder<AuthorizationResponse> clientBuilder = mock(SecurityClientBuilder.class);
        when(clientBuilder.submit()).thenReturn(AuthorizationResponse.builder()
                                                             .description("Unit-test")
                                                             .status(SecurityResponse.SecurityStatus.FAILURE)
                                                             .build());

        WebApplicationException e = Assertions.assertThrows(WebApplicationException.class, () ->
                sf.processAuthorization(filterContext, clientBuilder));

        Response response = e.getResponse();
        String message = e.getMessage();

        assertThat(response.getStatus(), is(403));
        assertThat(message, is("Unit-test"));
    }

    @Test
    void testAnalyzerAuthorizationRequiredOverridesOwnForbidden() {
        AnnotationAnalyzer analyzer = mock(AnnotationAnalyzer.class);
        SecurityDefinition definition = new SecurityDefinition(false, false);
        AnnotationAnalyzer.AnalyzerResponse classResponse = AnnotationAnalyzer.AnalyzerResponse.builder()
                .authorizeResponse(AnnotationAnalyzer.Flag.FORBIDDEN)
                .authorizer("class-authorizer")
                .build();
        definition.analyzerResponse(analyzer, classResponse);
        SecurityDefinition methodDefinition = definition.copyMe();
        AnnotationAnalyzer.AnalyzerResponse methodResponse = AnnotationAnalyzer.AnalyzerResponse.builder(classResponse)
                .authorizeResponse(AnnotationAnalyzer.Flag.REQUIRED)
                .authorizer("method-authorizer")
                .build();

        methodDefinition.analyzerResponse(analyzer, methodResponse);

        assertThat(methodDefinition.requiresAuthorization(), is(true));
        assertThat(methodDefinition.authorizer(), is("method-authorizer"));
        assertThat(methodDefinition.analyzerResponse(analyzer), sameInstance(methodResponse));
    }

    @Test
    void testAnalyzerAuthorizationForbiddenOverridesOwnRequired() {
        AnnotationAnalyzer analyzer = mock(AnnotationAnalyzer.class);
        SecurityDefinition definition = new SecurityDefinition(false, false);
        AnnotationAnalyzer.AnalyzerResponse classResponse = AnnotationAnalyzer.AnalyzerResponse.builder()
                .authorizeResponse(AnnotationAnalyzer.Flag.REQUIRED)
                .authorizer("class-authorizer")
                .build();
        definition.analyzerResponse(analyzer, classResponse);
        SecurityDefinition methodDefinition = definition.copyMe();
        AnnotationAnalyzer.AnalyzerResponse methodResponse = AnnotationAnalyzer.AnalyzerResponse.builder(classResponse)
                .authorizeResponse(AnnotationAnalyzer.Flag.FORBIDDEN)
                .authorizer("method-authorizer")
                .build();

        methodDefinition.analyzerResponse(analyzer, methodResponse);

        assertThat(methodDefinition.requiresAuthorization(), is(false));
        assertThat(methodDefinition.authorizer(), is("method-authorizer"));
        assertThat(methodDefinition.analyzerResponse(analyzer), sameInstance(methodResponse));
    }

    @Test
    void testDifferentAnalyzerCannotOverrideAuthorizationDecision() {
        AnnotationAnalyzer firstAnalyzer = mock(AnnotationAnalyzer.class);
        AnnotationAnalyzer secondAnalyzer = mock(AnnotationAnalyzer.class);
        SecurityDefinition definition = new SecurityDefinition(false, false);
        definition.analyzerResponse(firstAnalyzer,
                                    AnnotationAnalyzer.AnalyzerResponse.builder()
                                            .authorizeResponse(AnnotationAnalyzer.Flag.REQUIRED)
                                            .authorizer("first-authorizer")
                                            .build());

        definition.analyzerResponse(secondAnalyzer,
                                    AnnotationAnalyzer.AnalyzerResponse.builder()
                                            .authorizeResponse(AnnotationAnalyzer.Flag.FORBIDDEN)
                                            .authorizer("second-authorizer")
                                            .build());

        assertThat(definition.requiresAuthorization(), is(true));
        assertThat(definition.authorizer(), is("second-authorizer"));
    }

    @Test
    void testAbstainingAnalyzerCanSelectAuthorizer() {
        AnnotationAnalyzer analyzer = mock(AnnotationAnalyzer.class);
        SecurityDefinition definition = new SecurityDefinition(true, false);

        definition.analyzerResponse(analyzer,
                                    AnnotationAnalyzer.AnalyzerResponse.builder()
                                            .authorizer("analyzer-authorizer")
                                            .build());

        assertThat(definition.requiresAuthorization(), is(false));
        assertThat(definition.authorizer(), is("analyzer-authorizer"));
    }

    @Test
    void testExplicitAuthorizationCannotBeOverriddenByAnalyzer() {
        AnnotationAnalyzer analyzer = mock(AnnotationAnalyzer.class);
        SecurityDefinition definition = new SecurityDefinition(false, false);
        definition.analyzerResponse(analyzer,
                                    AnnotationAnalyzer.AnalyzerResponse.builder()
                                            .authorizeResponse(AnnotationAnalyzer.Flag.FORBIDDEN)
                                            .build());
        SecurityDefinition methodDefinition = definition.copyMe();
        methodDefinition.requiresAuthorization(false);

        methodDefinition.analyzerResponse(analyzer,
                                          AnnotationAnalyzer.AnalyzerResponse.builder()
                                                  .authorizeResponse(AnnotationAnalyzer.Flag.REQUIRED)
                                                  .build());

        assertThat(methodDefinition.requiresAuthorization(), is(false));
    }

    @Test
    void testAuthorizedAnnotationDecisionCannotBeOverriddenByAnalyzer() {
        AnnotationAnalyzer analyzer = mock(AnnotationAnalyzer.class);
        SecurityDefinition definition = new SecurityDefinition(false, false);
        definition.analyzerResponse(analyzer,
                                    AnnotationAnalyzer.AnalyzerResponse.builder()
                                            .authorizeResponse(AnnotationAnalyzer.Flag.FORBIDDEN)
                                            .build());
        SecurityDefinition methodDefinition = definition.copyMe();
        Authorized authorized = mock(Authorized.class);
        when(authorized.provider()).thenReturn("annotation-authorizer");
        methodDefinition.add(authorized);

        methodDefinition.analyzerResponse(analyzer,
                                          AnnotationAnalyzer.AnalyzerResponse.builder()
                                                  .authorizeResponse(AnnotationAnalyzer.Flag.REQUIRED)
                                                  .authorizer("analyzer-authorizer")
                                                  .build());

        assertThat(methodDefinition.requiresAuthorization(), is(false));
        assertThat(methodDefinition.authorizer(), is("analyzer-authorizer"));
    }

    @Test
    void testAbstainPreservesAuthorizationAnalyzerOwnership() {
        AnnotationAnalyzer analyzer = mock(AnnotationAnalyzer.class);
        SecurityDefinition definition = new SecurityDefinition(false, false);
        AnnotationAnalyzer.AnalyzerResponse classResponse = AnnotationAnalyzer.AnalyzerResponse.builder()
                .authorizeResponse(AnnotationAnalyzer.Flag.FORBIDDEN)
                .build();
        definition.analyzerResponse(analyzer, classResponse);
        SecurityDefinition intermediateDefinition = definition.copyMe();
        AnnotationAnalyzer.AnalyzerResponse intermediateResponse = AnnotationAnalyzer.AnalyzerResponse.builder(classResponse)
                .authorizer("method-authorizer")
                .build();
        intermediateDefinition.analyzerResponse(analyzer, intermediateResponse);
        SecurityDefinition methodDefinition = intermediateDefinition.copyMe();

        methodDefinition.analyzerResponse(analyzer,
                                          AnnotationAnalyzer.AnalyzerResponse.builder(intermediateResponse)
                                                  .authorizeResponse(AnnotationAnalyzer.Flag.REQUIRED)
                                                  .build());

        assertThat(methodDefinition.requiresAuthorization(), is(true));
        assertThat(methodDefinition.authorizer(), is("method-authorizer"));
    }

    @Test
    void testAnalyzerAuthorizerOverridesConfiguredAuthorizer() {
        AnnotationAnalyzer analyzer = mock(AnnotationAnalyzer.class);
        SecurityDefinition definition = new SecurityDefinition(false, false);
        definition.analyzerResponse(analyzer,
                                    AnnotationAnalyzer.AnalyzerResponse.builder()
                                            .authorizeResponse(AnnotationAnalyzer.Flag.REQUIRED)
                                            .authorizer("class-authorizer")
                                            .build());
        SecurityDefinition methodDefinition = definition.copyMe();
        methodDefinition.fromConfig(Config.create(ConfigSources.create(Map.of("authorizer",
                                                                               "configured-authorizer"))));

        methodDefinition.analyzerResponse(analyzer,
                                          AnnotationAnalyzer.AnalyzerResponse.builder()
                                                  .authorizeResponse(AnnotationAnalyzer.Flag.FORBIDDEN)
                                                  .authorizer("method-authorizer")
                                                  .build());

        assertThat(methodDefinition.requiresAuthorization(), is(false));
        assertThat(methodDefinition.authorizer(), is("method-authorizer"));
    }

    @Test
    void testBoundaryRequestTargetValues() {
        SecurityContext securityContext = security.createContext("testBoundaryRequestTarget");
        SecurityFilterCommon filter = new TestSecurityFilter(security);
        ContainerRequest request = mock(ContainerRequest.class);
        ExtendedUriInfo uriInfo = mock(ExtendedUriInfo.class);
        URI requestUri = URI.create("http://example.org/raw%2Fresource?");
        MultivaluedHashMap<String, String> headers = new MultivaluedHashMap<>();

        headers.put("Host", List.of("example.org"));
        when(request.getMethod()).thenReturn("POST");
        when(request.getUriInfo()).thenReturn(uriInfo);
        when(request.getHeaders()).thenReturn(headers);
        when(uriInfo.getRequestUri()).thenReturn(requestUri);

        filter.doFilter(request, securityContext);

        SecurityEnvironment env = securityContext.env();
        assertThat(env.targetUri(), is(requestUri));
        assertThat(env.requestedMethod(), is("POST"));
        assertThat(env.requestedPath().rawPath(), is("/raw%2Fresource"));
        assertThat(env.requestedQuery().isPresent(), is(true));
        assertThat(env.requestedQuery().orElseThrow().rawValue(), is(""));
    }

    @Test
    void testOriginalUriHeaderUsesRawPathAndQuery() {
        for (String originalUri : List.of("/raw%2Fresource?return=https%3A%2F%2Fexample.com%2Ftest",
                                          "/raw%2Fresource?", "/raw%2Fresource")) {
            SecurityContext securityContext = security.createContext("testOriginalUriHeaderUsesRawPathAndQuery");
            SecurityFilterCommon filter = new TestSecurityFilter(security);
            ContainerRequest request = mock(ContainerRequest.class);
            ExtendedUriInfo uriInfo = mock(ExtendedUriInfo.class);
            URI requestUri = URI.create("http://example.org" + originalUri);
            MultivaluedHashMap<String, String> headers = new MultivaluedHashMap<>();

            headers.put("Host", List.of("example.org"));
            headers.put("x_orig_uri_header", List.of("//attacker.example/callback"));
            when(request.getMethod()).thenReturn("POST");
            when(request.getUriInfo()).thenReturn(uriInfo);
            when(request.getHeaders()).thenReturn(headers);
            when(uriInfo.getRequestUri()).thenReturn(requestUri);
            when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());

            filter.doFilter(request, securityContext);

            assertThat(originalUri, securityContext.env().headers().get(Security.HEADER_ORIG_URI),
                       is(List.of(originalUri)));
        }
    }

    @Test
    void testExistingBoundaryRequestTargetValuesArePreserved() {
        SecurityContext securityContext = security.createContext("testExistingBoundaryRequestTarget");
        URI discoveredUri = URI.create("https://frontend.example:8443/raw%2Fresource?");
        securityContext.env(SecurityEnvironment.builder()
                                    .targetUri(discoveredUri)
                                    .addAttribute("io.helidon.security.requested-origin", "https://frontend.example:8443")
                                    .method("POST")
                                    .path("/raw/resource")
                                    .requestedMethod("POST")
                                    .requestedPath(UriPath.create("/raw%2Fresource"))
                                    .requestedQuery(Optional.of(UriQuery.empty()))
                                    .build());
        SecurityFilterCommon filter = new TestSecurityFilter(security);
        ContainerRequest request = mock(ContainerRequest.class);
        ExtendedUriInfo uriInfo = mock(ExtendedUriInfo.class);
        URI requestUri = URI.create("http://attacker.example/rerouted?changed=true");
        MultivaluedHashMap<String, String> headers = new MultivaluedHashMap<>();

        headers.put("Host", List.of("attacker.example"));
        when(request.getMethod()).thenReturn("PUT");
        when(request.getUriInfo()).thenReturn(uriInfo);
        when(request.getHeaders()).thenReturn(headers);
        when(uriInfo.getRequestUri()).thenReturn(requestUri);

        filter.doFilter(request, securityContext);

        SecurityEnvironment env = securityContext.env();
        assertThat(env.targetUri(), is(discoveredUri));
        assertThat(env.abacAttributeRaw("io.helidon.security.requested-origin"), is("https://frontend.example:8443"));
        assertThat(env.method(), is("PUT"));
        assertThat(env.path().orElseThrow(), is("/rerouted"));
        assertThat(env.queryParams().rawValue(), is("changed=true"));
        assertThat(env.requestedMethod(), is("POST"));
        assertThat(env.requestedPath().rawPath(), is("/raw%2Fresource"));
        assertThat(env.requestedQuery().isPresent(), is(true));
        assertThat(env.requestedQuery().orElseThrow().rawValue(), is(""));
    }

    @Test
    void traceLogsDoNotExposeRequestData() {
        String authorizationSecret = "AUTHORIZATION-SECRET";
        String cookieSecret = "COOKIE-SECRET";
        String querySecret = "QUERY-SECRET";
        URI requestUri = URI.create("https://example.org/secured/resource?token=" + querySecret);
        RecordingLogger logger = new RecordingLogger();
        SecurityContext securityContext = security.createContext("testTraceLogsDoNotExposeRequestData");
        TestSecurityFilter filter = new TestSecurityFilter(security, logger);
        ContainerRequest request = mock(ContainerRequest.class);
        ExtendedUriInfo uriInfo = mock(ExtendedUriInfo.class);
        MultivaluedHashMap<String, String> headers = new MultivaluedHashMap<>();

        headers.put("Authorization", List.of("Bearer " + authorizationSecret));
        headers.put("Cookie", List.of("SESSION=" + cookieSecret));
        when(request.getMethod()).thenReturn("GET");
        when(request.getUriInfo()).thenReturn(uriInfo);
        when(request.getHeaders()).thenReturn(headers);
        when(uriInfo.getRequestUri()).thenReturn(requestUri);

        filter.doFilter(request, securityContext);
        new TestSecurityFilter(security, logger, true)
                .doFilter(request, security.createContext("testTraceLogsDoNotExposeMissingResourceData"));

        SecurityDefinition definition = new SecurityDefinition(false, false);
        SecurityFilterContext filterContext = new SecurityFilterContext();
        filterContext.methodSecurity(definition);
        filterContext.resourcePath(requestUri.getRawPath());
        filterContext.targetUri(requestUri);

        definition.requiresAuthentication(true);
        filter.authenticate(filterContext, securityContext, tracing.atnTracing());
        definition.requiresAuthentication(false);
        filter.authenticate(filterContext, securityContext, tracing.atnTracing());

        definition.atzExplicit(true);
        filter.authorize(filterContext, securityContext, tracing.atzTracing());
        definition.atzExplicit(false);
        definition.requiresAuthorization(true);
        filter.authorize(filterContext, securityContext, tracing.atzTracing());
        definition.requiresAuthorization(false);
        filter.authorize(filterContext, securityContext, tracing.atzTracing());

        String messages = logger.messages();
        assertThat(messages, containsString("/secured/resource"));
        assertThat(messages, not(containsString(authorizationSecret)));
        assertThat(messages, not(containsString(cookieSecret)));
        assertThat(messages, not(containsString(querySecret)));
    }

    private static final class TestSecurityFilter extends SecurityFilterCommon {
        private static final System.Logger LOGGER = System.getLogger(TestSecurityFilter.class.getName());
        private final System.Logger logger;
        private final boolean finishRequest;

        private TestSecurityFilter(Security security) {
            this(security, LOGGER, false);
        }

        private TestSecurityFilter(Security security, System.Logger logger) {
            this(security, logger, false);
        }

        private TestSecurityFilter(Security security, System.Logger logger, boolean finishRequest) {
            super(security, new FeatureConfig());
            this.logger = logger;
            this.finishRequest = finishRequest;
        }

        @Override
        protected System.Logger logger() {
            return logger;
        }

        @Override
        protected void processSecurity(ContainerRequestContext request,
                                       SecurityFilterContext context,
                                       SecurityTracing tracing,
                                       SecurityContext securityContext) {
        }

        @Override
        protected SecurityFilterContext initRequestFiltering(ContainerRequestContext requestContext) {
            SecurityFilterContext context = new SecurityFilterContext();
            SecurityDefinition methodDef = new SecurityDefinition(false, false);

            context.methodSecurity(methodDef);
            context.resourceName("jax-rs");
            context.shouldFinish(finishRequest);
            return configureContext(context, requestContext, requestContext.getUriInfo());
        }

        @Override
        protected void processAuthentication(SecurityFilterContext context,
                                             SecurityClientBuilder<AuthenticationResponse> clientBuilder,
                                             SecurityDefinition methodSecurity,
                                             AtnTracing atnTracing) {
        }

        @Override
        protected void processAuthorization(SecurityFilterContext context,
                                            SecurityClientBuilder<AuthorizationResponse> clientBuilder) {
        }
    }

    private static final class RecordingLogger implements System.Logger {
        private final List<String> messages = new ArrayList<>();

        @Override
        public String getName() {
            return RecordingLogger.class.getName();
        }

        @Override
        public boolean isLoggable(Level level) {
            return true;
        }

        @Override
        public void log(Level level, ResourceBundle bundle, String message, Throwable thrown) {
            messages.add(message);
            if (thrown != null) {
                messages.add(thrown.toString());
            }
        }

        @Override
        public void log(Level level, ResourceBundle bundle, String format, Object... params) {
            messages.add(format);
            for (Object param : params) {
                messages.add(String.valueOf(param));
            }
        }

        private String messages() {
            return String.join("\n", messages);
        }
    }
}
