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

package io.helidon.security.integration.jersey;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;

import io.helidon.common.http.HttpRequest;
import io.helidon.common.http.UriInfo;
import io.helidon.security.AuthenticationResponse;
import io.helidon.security.AuthorizationResponse;
import io.helidon.security.QueryParamMapping;
import io.helidon.security.Security;
import io.helidon.security.SecurityClientBuilder;
import io.helidon.security.SecurityContext;
import io.helidon.security.SecurityResponse;
import io.helidon.security.integration.common.SecurityTracing;
import io.helidon.security.util.TokenHandler;
import io.helidon.webserver.ServerRequest;

import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.glassfish.jersey.server.ContainerRequest;
import org.glassfish.jersey.server.ExtendedUriInfo;
import org.glassfish.jersey.server.ResourceConfig;
import org.glassfish.jersey.server.ServerConfig;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasKey;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit test for {@link SecurityFilter}.
 */
class SecurityFilterTest {
    private static final Logger LOGGER = Logger.getLogger(SecurityFilterTest.class.getName());

    private static Security security;
    private static ServerConfig serverConfig;
    private static SecurityTracing tracing;

    @BeforeAll
    static void initClass() {
        security = Security.builder()
                .build();

        serverConfig = ResourceConfig.forApplication(getApplication());
        tracing = SecurityTracing.get();
    }

    @Test
    void configureContextWithoutQueryMappingsDoesNotCopyHeaders() {
        SecurityFeature feature = SecurityFeature.builder(security).build();
        SecurityFilter filter = new SecurityFilter(feature.featureConfig(), security, serverConfig,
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
        SecurityFilter.FilterContext context = new SecurityFilter.FilterContext();

        filter.configureContext(context, request, uriInfo);

        assertThat(context.getHeaders(), sameInstance(headers));
        List<String> configuredValues = context.getHeaders().get("Authorization");
        assertThat(configuredValues, sameInstance(values));
        assertThat(configuredValues, is(List.of("bearer header-user")));
        assertThat(context.getQueryParams().all("accessToken"), is(List.of("query-user")));
        assertThat(context.getMethod(), is("GET"));
        assertThat(context.getTargetUri(), is(requestUri));
        assertThat(context.getResourcePath(), is("/test"));
    }

    @Test
    void configureContextWithQueryMappingsKeepsPrivateHeaderValues() {
        SecurityFeature feature = SecurityFeature.builder(security)
                .addQueryParamHandler(QueryParamHandler.create(QueryParamMapping.create("user",
                                                                                         TokenHandler.forHeader("X-Identity"))))
                .build();
        SecurityFilter filter = new SecurityFilter(feature.featureConfig(), security, serverConfig,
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
        SecurityFilter.FilterContext context = new SecurityFilter.FilterContext();

        filter.configureContext(context, request, uriInfo);
        context.getHeaders().get("X-Other").add("security-only");

        assertThat(context.getHeaders().get("X-Identity"), is(Collections.singletonList("query-user")));
        assertThat(headers.get("X-Other"), is(Collections.singletonList("original")));
        assertThat(headers, not(hasKey("X-Identity")));
        assertThat(context.getQueryParams().all("user"), is(List.of("query-user")));
    }

    @Test
    void testAtnAbortWith() {
        SecurityFeature feature = SecurityFeature.builder(security)
                .build();

        SecurityContext securityContext = security.createContext("testAbortWith");

        SecurityFilter sf = new SecurityFilter(feature.featureConfig(),
                                               security,
                                               serverConfig,
                                               securityContext);

        ContainerRequest request = mock(ContainerRequest.class);

        SecurityFilter.FilterContext filterContext = new SecurityFilter.FilterContext();
        filterContext.setJerseyRequest(request);

        SecurityDefinition methodSecurity = mock(SecurityDefinition.class);

        SecurityClientBuilder<AuthenticationResponse> clientBuilder = mock(SecurityClientBuilder.class);
        when(clientBuilder.buildAndGet()).thenReturn(AuthenticationResponse.failed("Unit-test"));

        sf.processAuthentication(filterContext, clientBuilder, methodSecurity, tracing.atnTracing());
        assertThat(filterContext.isShouldFinish(), is(true));

        verify(request).abortWith(argThat(response -> response.getStatus() == 401));
    }

    @Test
    void testAtnThrowException() {
        SecurityFeature feature = SecurityFeature.builder(security)
                .useAbortWith(false)
                .build();

        SecurityContext securityContext = security.createContext("testNotAbortWith");

        SecurityFilter sf = new SecurityFilter(feature.featureConfig(),
                                               security,
                                               serverConfig,
                                               securityContext);

        ContainerRequest request = mock(ContainerRequest.class);

        SecurityFilter.FilterContext filterContext = new SecurityFilter.FilterContext();
        filterContext.setJerseyRequest(request);

        SecurityDefinition methodSecurity = mock(SecurityDefinition.class);

        SecurityClientBuilder<AuthenticationResponse> clientBuilder = mock(SecurityClientBuilder.class);
        when(clientBuilder.buildAndGet()).thenReturn(AuthenticationResponse.failed("Unit-test"));

        WebApplicationException e = Assertions.assertThrows(WebApplicationException.class, () ->
                sf.processAuthentication(filterContext, clientBuilder, methodSecurity, tracing.atnTracing()));

        Response response = e.getResponse();
        String message = e.getMessage();

        assertThat(response.getStatus(), is(401));
        assertThat(message, is("Unit-test"));
    }

    @Test
    void testAtzAbortWith() {
        SecurityFeature feature = SecurityFeature.builder(security)
                .build();

        SecurityContext securityContext = security.createContext("testAbortWith");

        SecurityFilter sf = new SecurityFilter(feature.featureConfig(),
                                               security,
                                               serverConfig,
                                               securityContext);

        ContainerRequest request = mock(ContainerRequest.class);

        SecurityFilter.FilterContext filterContext = new SecurityFilter.FilterContext();
        filterContext.setJerseyRequest(request);

        SecurityClientBuilder<AuthorizationResponse> clientBuilder = mock(SecurityClientBuilder.class);
        when(clientBuilder.buildAndGet()).thenReturn(AuthorizationResponse.builder()
                                                             .description("Unit-test")
                                                             .status(SecurityResponse.SecurityStatus.FAILURE)
                                                             .build());

        sf.processAuthorization(filterContext, clientBuilder);
        assertThat(filterContext.isShouldFinish(), is(true));

        verify(request).abortWith(argThat(response -> response.getStatus() == 403));
    }

    @Test
    void testAtzThrowException() {
        SecurityFeature feature = SecurityFeature.builder(security)
                .useAbortWith(false)
                .build();

        SecurityContext securityContext = security.createContext("testNotAbortWith");

        SecurityFilter sf = new SecurityFilter(feature.featureConfig(),
                                               security,
                                               serverConfig,
                                               securityContext);

        ContainerRequest request = mock(ContainerRequest.class);

        SecurityFilter.FilterContext filterContext = new SecurityFilter.FilterContext();
        filterContext.setJerseyRequest(request);

        SecurityClientBuilder<AuthorizationResponse> clientBuilder = mock(SecurityClientBuilder.class);
        when(clientBuilder.buildAndGet()).thenReturn(AuthorizationResponse.builder()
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

            ServerRequest serverRequest = mock(ServerRequest.class);
            when(serverRequest.uri()).thenReturn(requestUri);
            filter.doFilter(request, securityContext, serverRequest);

            assertThat(originalUri, securityContext.env().headers().get(Security.HEADER_ORIG_URI),
                       is(List.of(originalUri)));
        }
    }

    @Test
    void testOriginalUriHeaderUsesRequestedUriPrefix() {
        SecurityContext securityContext = security.createContext("testOriginalUriHeaderUsesRequestedUriPrefix");
        SecurityFilterCommon filter = new TestSecurityFilter(security);
        ContainerRequest request = mock(ContainerRequest.class);
        ExtendedUriInfo uriInfo = mock(ExtendedUriInfo.class);
        URI requestUri = URI.create("http://example.org/v1/raw%2Fresource?return=https%3A%2F%2Fexample.com%2Ftest");
        UriInfo requestedUri = new UriInfo("https",
                                           "example.org",
                                           443,
                                           "/api/audit-mgmt/auditexemptions/v1/raw/resource",
                                           Optional.of("return=https%3A%2F%2Fexample.com%2Ftest"));
        MultivaluedHashMap<String, String> headers = new MultivaluedHashMap<>();

        headers.put("Host", List.of("example.org"));
        when(request.getMethod()).thenReturn("POST");
        when(request.getUriInfo()).thenReturn(uriInfo);
        when(request.getHeaders()).thenReturn(headers);
        when(request.getProperty("io.helidon.jaxrs.requested-uri")).thenReturn(requestedUri);
        when(uriInfo.getRequestUri()).thenReturn(requestUri);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());

        filter.doFilter(request, securityContext, serverRequest("/v1/raw/resource"));

        assertThat(securityContext.env().headers().get(Security.HEADER_ORIG_URI),
                   is(List.of("/api/audit-mgmt/auditexemptions/v1/raw%2Fresource"
                                      + "?return=https%3A%2F%2Fexample.com%2Ftest")));
    }

    @Test
    void testOriginalUriHeaderUsesCanonicalRequestedUriPath() {
        assertOriginalUriHeader("http://example.org/v1/a/%2E%2E/raw%2Fresource/",
                                "/api/audit-mgmt/auditexemptions/v1/raw/resource",
                                "/v1/raw/resource",
                                Optional.empty(),
                                "/api/audit-mgmt/auditexemptions/v1/a/%2E%2E/raw%2Fresource/");
    }

    @Test
    void testOriginalUriHeaderUsesCanonicalRequestedUriPathWithLeadingParent() {
        assertOriginalUriHeader("http://example.org/%2E%2E/admin/secret",
                                "/api/admin/secret",
                                "/admin/secret",
                                Optional.empty(),
                                "/api/%2E%2E/admin/secret");
    }

    @Test
    void testOriginalUriHeaderUsesCanonicalRequestedUriPathWithLeadingSlash() {
        assertOriginalUriHeader("http://example.org/%2Fadmin/secret",
                                "/api/admin/secret",
                                "/admin/secret",
                                Optional.empty(),
                                "/api/%2Fadmin/secret");
    }

    @Test
    void testOriginalUriHeaderUsesMatrixParameterPath() {
        assertOriginalUriHeader("http://example.org/a%3Bx=1/%2E%2E/b",
                                "/a;x=1/../b",
                                "/a;x=1/../b",
                                Optional.empty(),
                                "/a%3Bx=1/%2E%2E/b");
    }

    @Test
    void testOriginalUriHeaderUsesRequestedUriPrefixWithMatrixParameterPath() {
        assertOriginalUriHeader("http://example.org/v1/a%2F/resource;v=1",
                                "/api/v1/a//resource;v=1",
                                "/v1/a//resource;v=1",
                                Optional.empty(),
                                "/api/v1/a%2F/resource;v=1");
    }

    @Test
    void testOriginalUriHeaderKeepsJerseyQueryAfterUriRewrite() {
        assertOriginalUriHeader("http://example.org/new?new=2",
                                "/legacy",
                                "/legacy",
                                Optional.of("old=1"),
                                "/new?new=2");
    }

    @Test
    void testOriginalUriHeaderKeepsJerseyQueryWithRequestedUriPrefix() {
        assertOriginalUriHeader("http://example.org/new?new=2",
                                "/api/new",
                                "/new",
                                Optional.of("old=1"),
                                "/api/new?new=2");
    }

    @Test
    void testOriginalUriHeaderUsesRequestedUriPrefixAfterPathRewrite() {
        assertOriginalUriHeader("http://example.org/resource?new=2",
                                "/api/v1/resource",
                                "/v1/resource",
                                Optional.of("old=1"),
                                "/api/resource?new=2");
    }

    @Test
    void testRequestedTargetUsesTransportUriBeforeJerseyReconstruction() {
        for (String target : List.of("/resource?", "/resource/?a=1", "http://example.org/resource")) {
            SecurityContext context = security.createContext("raw-request-target");
            SecurityFilterCommon filter = new TestSecurityFilter(security);
            ContainerRequest request = mock(ContainerRequest.class);
            ExtendedUriInfo uriInfo = mock(ExtendedUriInfo.class);
            when(request.getMethod()).thenReturn("GET");
            when(request.getUriInfo()).thenReturn(uriInfo);
            when(request.getHeaders()).thenReturn(new MultivaluedHashMap<>());
            when(uriInfo.getRequestUri()).thenReturn(URI.create("http://127.0.0.1/resource"));
            when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
            ServerRequest serverRequest = mock(ServerRequest.class);
            when(serverRequest.uri()).thenReturn(URI.create(target));

            filter.doFilter(request, context, serverRequest);

            assertThat(context.env().requestedTarget(), is(target));
        }
    }

    @Test
    void testRequestedTargetWithoutTransportPreservesEmptyQuery() {
        SecurityContext context = security.createContext("jersey-request-target");
        SecurityFilterCommon filter = new TestSecurityFilter(security);
        ContainerRequest request = mock(ContainerRequest.class);
        ExtendedUriInfo uriInfo = mock(ExtendedUriInfo.class);
        when(request.getMethod()).thenReturn("GET");
        when(request.getUriInfo()).thenReturn(uriInfo);
        when(request.getHeaders()).thenReturn(new MultivaluedHashMap<>());
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://example.org/resource?"));
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());

        filter.doFilter(request, context, null);

        assertThat(context.env().requestedTarget(), is("/resource?"));
    }

    @Test
    void testRequestedTargetUsesReconstructedExternalPrefixAndRawTransportUri() {
        SecurityContext context = security.createContext("proxied-request-target");
        SecurityFilterCommon filter = new TestSecurityFilter(security);
        ContainerRequest request = mock(ContainerRequest.class);
        ExtendedUriInfo uriInfo = mock(ExtendedUriInfo.class);
        when(request.getMethod()).thenReturn("GET");
        when(request.getUriInfo()).thenReturn(uriInfo);
        when(request.getHeaders()).thenReturn(new MultivaluedHashMap<>());
        when(request.getProperty("io.helidon.jaxrs.requested-uri"))
                .thenReturn(new UriInfo("http", "example.org", 80, "/external/digest/child",
                                        Optional.of("account=one")));
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://example.org/digest%2Fchild?account=one"));
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());

        ServerRequest serverRequest = serverRequest("/digest/child");
        when(serverRequest.uri()).thenReturn(URI.create("/digest%2Fchild?account=one"));
        filter.doFilter(request, context, serverRequest);

        assertThat(context.env().requestedTarget(), is("/external/digest%2Fchild?account=one"));
    }

    @Test
    void testRequestedTargetPreservesDoubleSlashAfterTrustedPrefix() {
        SecurityContext context = security.createContext("proxied-double-slash-target");
        SecurityFilterCommon filter = new TestSecurityFilter(security);
        ContainerRequest request = mock(ContainerRequest.class);
        ExtendedUriInfo uriInfo = mock(ExtendedUriInfo.class);
        when(request.getMethod()).thenReturn("GET");
        when(request.getUriInfo()).thenReturn(uriInfo);
        when(request.getHeaders()).thenReturn(new MultivaluedHashMap<>());
        when(request.getProperty("io.helidon.jaxrs.requested-uri"))
                .thenReturn(new UriInfo("http", "example.org", 80, "/external/user@host/digest", Optional.empty()));
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://example.org/user@host/digest"));
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());

        ServerRequest serverRequest = serverRequest("/user@host/digest");
        when(serverRequest.uri()).thenReturn(URI.create("//user@host/digest"));
        filter.doFilter(request, context, serverRequest);

        assertThat(context.env().requestedTarget(), is("/external//user@host/digest"));
    }

    private void assertOriginalUriHeader(String requestUriString,
                                         String requestedPath,
                                         String serverPath,
                                         Optional<String> requestedQuery,
                                         String expected) {
        SecurityContext securityContext = security.createContext("testOriginalUriHeaderUsesCanonicalRequestedUriPath");
        SecurityFilterCommon filter = new TestSecurityFilter(security);
        ContainerRequest request = mock(ContainerRequest.class);
        ExtendedUriInfo uriInfo = mock(ExtendedUriInfo.class);
        URI requestUri = URI.create(requestUriString);
        UriInfo requestedUri = new UriInfo("https", "example.org", 443, requestedPath, requestedQuery);
        MultivaluedHashMap<String, String> headers = new MultivaluedHashMap<>();
        headers.put("Host", List.of("example.org"));
        when(request.getMethod()).thenReturn("POST");
        when(request.getUriInfo()).thenReturn(uriInfo);
        when(request.getHeaders()).thenReturn(headers);
        when(request.getProperty("io.helidon.jaxrs.requested-uri")).thenReturn(requestedUri);
        when(uriInfo.getRequestUri()).thenReturn(requestUri);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        filter.doFilter(request, securityContext, serverRequest(serverPath));
        assertThat(securityContext.env().headers().get(Security.HEADER_ORIG_URI),
                   is(List.of(expected)));
    }

    private static ServerRequest serverRequest(String path) {
        ServerRequest serverRequest = mock(ServerRequest.class);
        when(serverRequest.uri()).thenReturn(URI.create(path));
        HttpRequest.Path requestPath = mock(HttpRequest.Path.class);
        when(serverRequest.path()).thenReturn(requestPath);
        when(requestPath.absolute()).thenReturn(requestPath);
        when(requestPath.toString()).thenReturn(path);
        return serverRequest;
    }

    private static Application getApplication() {
        return new Application() {
            @Override
            public Set<Class<?>> getClasses() {
                return Set.of(OptionalSecurityTest.TheResource.class);
            }
        };
    }

    private static final class TestSecurityFilter extends SecurityFilterCommon {
        private TestSecurityFilter(Security security) {
            super(security, SecurityFeature.builder(security).build().featureConfig());
        }

        @Override
        protected FilterContext initRequestFiltering(ContainerRequestContext requestContext) {
            FilterContext context = new FilterContext();
            SecurityDefinition methodSecurity = mock(SecurityDefinition.class);
            when(methodSecurity.getSecurityLevels()).thenReturn(List.of());
            context.setMethodSecurity(methodSecurity);
            context.setResourceName("TestResource");

            return configureContext(context, requestContext, requestContext.getUriInfo());
        }

        @Override
        protected void processSecurity(ContainerRequestContext request,
                                       FilterContext context,
                                       SecurityTracing tracing,
                                       SecurityContext securityContext) {
        }

        @Override
        protected Logger logger() {
            return LOGGER;
        }
    }
}
