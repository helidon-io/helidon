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

package io.helidon.webserver.security;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.common.configurable.AllowList;
import io.helidon.common.context.Context;
import io.helidon.common.context.Contexts;
import io.helidon.common.socket.PeerInfo;
import io.helidon.common.types.Annotation;
import io.helidon.common.types.ElementKind;
import io.helidon.common.types.TypeName;
import io.helidon.common.types.TypeNames;
import io.helidon.common.types.TypedElementInfo;
import io.helidon.common.uri.UriInfo;
import io.helidon.common.uri.UriPath;
import io.helidon.common.uri.UriQuery;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.http.BadRequestException;
import io.helidon.http.HeaderNames;
import io.helidon.http.HttpException;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Method;
import io.helidon.http.RequestedUriDiscoveryContext;
import io.helidon.http.RoutedPath;
import io.helidon.http.ServerRequestHeaders;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.security.AuditEvent;
import io.helidon.security.AuthorizationResponse;
import io.helidon.security.Security;
import io.helidon.security.SecurityContext;
import io.helidon.security.SecurityEnvironment;
import io.helidon.security.SecurityResponse;
import io.helidon.security.spi.AuditProvider;
import io.helidon.service.registry.Interception;
import io.helidon.service.registry.InterceptionContext;
import io.helidon.service.registry.ServiceInfo;
import io.helidon.webserver.ListenerConfig;
import io.helidon.webserver.ListenerContext;
import io.helidon.webserver.http.FilterChain;
import io.helidon.webserver.http.RoutingRequest;
import io.helidon.webserver.http.RoutingResponse;
import io.helidon.webserver.http.ServerResponse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SecurityEnvironmentPropagationTest {
    private static final TypeName AUDITED = TypeName.create("io.helidon.security.annotations.Audited");
    private static final TypeName AUTHORIZED = TypeName.create("io.helidon.security.annotations.Authorized");
    private static final String RAW_BOUNDARY_PATH = "/raw%2Fresource";
    private static final String DECODED_BOUNDARY_PATH = "/raw/resource";

    @Test
    void testSecurityContextFilterStoresBoundaryRequestValues() {
        Context context = Context.create();
        HttpPrologue prologue = prologue(Method.POST, RAW_BOUNDARY_PATH + "?");
        RoutingRequest request = request(context, prologue, prologue.query(), DECODED_BOUNDARY_PATH);
        FilterChain chain = mock(FilterChain.class);

        Security security = Security.builder().build();
        SecurityContextFilter filter = new SecurityContextFilter(security, SecurityHandler.create());

        filter.filter(chain, request, mock(RoutingResponse.class));

        SecurityEnvironment env = context.get(SecurityContext.class)
                .orElseThrow()
                .env();
        assertThat(env.requestedMethod(), is("POST"));
        assertThat(env.requestedPath().rawPath(), is(RAW_BOUNDARY_PATH));
        assertThat(env.requestedQuery().isPresent(), is(true));
        assertThat(env.requestedQuery().orElseThrow().rawValue(), is(""));
        verify(chain).proceed();
    }

    @ParameterizedTest
    @CsvSource({
            "/original?x=%2f+%20, /rerouted, /edge/original",
            "name%3Aresource?x=%2f, name:resource, name%3Aresource",
            "/caf%C3%A9;lang=fr?x=%2f, /café, /edge/caf%C3%A9;lang=fr",
            "http://example.org?, '', http://example.org/edge/",
            "/resource%2Fpart, /resource/part, /edge/resource%2Fpart"
    })
    void testTrustedPrefixPreservesBoundaryPathWithRoutedPath(String target,
                                                            String routedPath,
                                                            String expectedRequestedPath) {
        Context context = Context.create();
        HttpPrologue prologue = prologue(Method.GET, target);
        RoutingRequest request = request(context, prologue, prologue.query(), routedPath);
        RequestedUriDiscoveryContext discovery = RequestedUriDiscoveryContext.builder()
                .enabled(true)
                .addDiscoveryType(RequestedUriDiscoveryContext.RequestedUriDiscoveryType.X_FORWARDED)
                .trustedProxies(AllowList.builder().allowAll(true).build())
                .build();
        ListenerContext listener = mock(ListenerContext.class);
        when(listener.config()).thenReturn(ListenerConfig.builder().requestedUriDiscoveryContext(discovery).build());
        when(request.listenerContext()).thenReturn(listener);
        WritableHeaders<?> headers = WritableHeaders.create();
        headers.set(HeaderNames.HOST, "example.org");
        headers.set(HeaderNames.X_FORWARDED_FOR, "192.0.2.1, 127.0.0.1");
        headers.set(HeaderNames.X_FORWARDED_PREFIX, "/edge");
        ServerRequestHeaders requestHeaders = ServerRequestHeaders.create(headers);
        when(request.headers()).thenReturn(requestHeaders);
        UriInfo requestedUri = discovery.uriInfo(request.remotePeer().address(),
                                                request.localPeer().address(),
                                                routedPath,
                                                "http",
                                                requestHeaders,
                                                prologue.query(),
                                                false);
        when(request.requestedUri()).thenReturn(requestedUri);
        FilterChain chain = mock(FilterChain.class);
        SecurityContextFilter filter = new SecurityContextFilter(Security.builder().build(), SecurityHandler.create());

        filter.filter(chain, request, mock(RoutingResponse.class));

        SecurityEnvironment env = context.get(SecurityContext.class).orElseThrow().env();
        assertThat(env.requestedPath().rawPath(), is(expectedRequestedPath));
        assertThat(env.path().orElseThrow(), is(routedPath));
        assertThat(env.requestedQuery().isPresent(), is(prologue.hasQuery()));
        if (prologue.hasQuery()) {
            assertThat(env.requestedQuery().orElseThrow().rawValue(), is(prologue.query().rawValue()));
        }
        verify(chain).proceed();
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.1", "2.0"})
    void testMalformedPathRemainsBadRequestWhenValidationDisabled(String protocolVersion) {
        Context context = Context.create();
        HttpPrologue prologue = HttpPrologue.create("HTTP/" + protocolVersion, "HTTP", protocolVersion,
                                                   Method.GET, "/bad%ZZ", false);
        RoutingRequest request = request(context, prologue, prologue.query(), "/bad%ZZ");
        FilterChain chain = mock(FilterChain.class);
        SecurityContextFilter filter = new SecurityContextFilter(Security.builder().build(), SecurityHandler.create());

        BadRequestException exception = assertThrows(BadRequestException.class,
                                                    () -> filter.filter(chain, request, mock(RoutingResponse.class)));

        assertThat(exception.status(), is(Status.BAD_REQUEST_400));
        assertThat(context.get(SecurityContext.class).isEmpty(), is(true));
        verify(chain, never()).proceed();
    }

    @Test
    void testFilterCapturedBoundaryRequestValuesReachHttpSecurityInterceptor() throws Exception {
        assertEnvironmentPropagation(false, "http", false);
    }

    @Test
    void testCleartextTransportCannotAuthorizeHttpsTarget() throws Exception {
        assertEnvironmentPropagation(false, "https", true);
    }

    @Test
    void testTlsTransportAuthorizesHttpTarget() throws Exception {
        assertEnvironmentPropagation(true, "http", true);
    }

    @Test
    void testActiveContextReachesGenericSecurityInterceptor() throws Exception {
        AtomicReference<SecurityEnvironment> authorizedEnv = new AtomicReference<>();
        Security security = Security.builder()
                .addAuthorizationProvider(providerRequest -> {
                    authorizedEnv.set(providerRequest.env());
                    return AuthorizationResponse.permit();
                })
                .build();
        SecurityContext securityContext = security.contextBuilder("graphql")
                .env(SecurityEnvironment.builder(security.serverTime())
                             .method("POST")
                             .path("/graphql")
                             .targetUri(URI.create("http://localhost/graphql"))
                             .build())
                .build();
        Context context = Context.create();
        context.register(securityContext);
        HttpSecurityInterceptor interceptor = new HttpSecurityInterceptor(security,
                                                                         Config.empty(),
                                                                         List.of(),
                                                                         List.of());
        InterceptionContext interceptionContext = interceptionContext(SecurityEnvironmentPropagationTest.class,
                                                                      "securedResolver",
                                                                      Annotation.create(AUTHORIZED));

        String result = Contexts.runInContextWithThrow(context,
                                                       () -> interceptor.proceed(interceptionContext,
                                                                                 _ -> "actual",
                                                                                 "environment"));

        assertThat(result, is("actual"));
        SecurityEnvironment env = authorizedEnv.get();
        assertThat(env.method(), is("POST"));
        assertThat(env.path().orElseThrow(), is("/graphql"));
        assertThat(env.abacAttribute("resourceType").orElseThrow(), is(SecurityEnvironmentPropagationTest.class.getName()));
        assertThat(securityContext.env().path().orElseThrow(), is("/graphql"));
    }

    @Test
    void testGenericNoSecuritySkipsMetadataLookupAfterFirstInvocation() throws Exception {
        Security security = Security.builder().build();
        HttpSecurityInterceptor interceptor = new HttpSecurityInterceptor(security,
                                                                         Config.just(ConfigSources.create(Map.of(
                                                                                 "server.features.security.declarative"
                                                                                         + ".authorize-annotated-only",
                                                                                 "true"))),
                                                                         List.of(),
                                                                         List.of());
        InterceptionContext interceptionContext = interceptionContext(SecurityEnvironmentPropagationTest.class,
                                                                      "publicResolver");

        String first = interceptor.proceed(interceptionContext, _ -> "actual", "environment");

        clearInvocations(interceptionContext);

        String second = interceptor.proceed(interceptionContext, _ -> "actual", "environment");

        assertThat(first, is("actual"));
        assertThat(second, is("actual"));
        verify(interceptionContext, never()).serviceInfo();
        verify(interceptionContext, never()).elementInfo();
        verify(interceptionContext, never()).typeAnnotations();
    }

    @Test
    void testGenericExplicitAuthorizationIsScopedToEntryPoint() throws Exception {
        Security security = Security.builder()
                .addAuthorizationProvider(_ -> AuthorizationResponse.permit())
                .build();
        SecurityContext securityContext = security.contextBuilder("graphql")
                .env(SecurityEnvironment.builder(security.serverTime())
                             .method("POST")
                             .path("/graphql")
                             .targetUri(URI.create("http://localhost/graphql"))
                             .build())
                .build();
        Context context = Context.create();
        context.register(securityContext);
        HttpSecurityInterceptor interceptor = new HttpSecurityInterceptor(security,
                                                                         Config.empty(),
                                                                         List.of(),
                                                                         List.of());
        InterceptionContext implicitAuthorization = interceptionContext(SecurityEnvironmentPropagationTest.class,
                                                                        "implicitAuthorization",
                                                                        Annotation.create(AUTHORIZED));
        InterceptionContext explicitAuthorization = interceptionContext(SecurityEnvironmentPropagationTest.class,
                                                                        "explicitAuthorization",
                                                                        Annotation.create(AUTHORIZED,
                                                                                          Map.of("explicit", true)));

        Contexts.runInContextWithThrow(context,
                                       () -> interceptor.proceed(implicitAuthorization,
                                                                 _ -> "implicit",
                                                                 "environment"));

        assertThat(securityContext.isAuthorized(), is(true));
        SecurityException thrown = org.junit.jupiter.api.Assertions.assertThrows(
                SecurityException.class,
                () -> Contexts.runInContextWithThrow(context,
                                                     () -> interceptor.proceed(explicitAuthorization,
                                                                               _ -> "secret",
                                                                               "environment")));
        assertThat(thrown.getMessage(), is("Security did not allow this request to proceed"));
        assertThat(context.get(SecurityContext.class).orElseThrow(), is(securityContext));
    }

    @Test
    void testGenericSecurityFailureDoesNotExposeProviderCause() throws Exception {
        Security security = Security.builder()
                .addAuthorizationProvider(_ -> AuthorizationResponse.builder()
                        .status(SecurityResponse.SecurityStatus.FAILURE)
                        .description("provider private description")
                        .throwable(new Exception("provider private cause"))
                        .build())
                .build();
        SecurityContext securityContext = security.contextBuilder("graphql")
                .env(SecurityEnvironment.builder(security.serverTime())
                             .method("POST")
                             .path("/graphql")
                             .targetUri(URI.create("http://localhost/graphql"))
                             .build())
                .build();
        Context context = Context.create();
        context.register(securityContext);
        HttpSecurityInterceptor interceptor = new HttpSecurityInterceptor(security,
                                                                         Config.empty(),
                                                                         List.of(),
                                                                         List.of());
        InterceptionContext interceptionContext = interceptionContext(SecurityEnvironmentPropagationTest.class,
                                                                      "securedResolver",
                                                                      Annotation.create(AUTHORIZED));

        SecurityException thrown = org.junit.jupiter.api.Assertions.assertThrows(
                SecurityException.class,
                () -> Contexts.runInContextWithThrow(context,
                                                     () -> interceptor.proceed(interceptionContext,
                                                                               _ -> "secret",
                                                                               "environment")));

        assertThat(thrown.getMessage(), is("Security did not allow this request to proceed"));
        assertThat(thrown.getCause(), is(nullValue()));
    }

    @Test
    void testGenericSecurityContextRestoredWhenAuditFails() {
        Security security = Security.builder()
                .addAuditProvider((AuditProvider) () -> event -> {
                    if ("request".equals(event.eventType())) {
                        throw new IllegalStateException("audit failed");
                    }
                })
                .build();
        SecurityContext securityContext = security.contextBuilder("graphql")
                .env(SecurityEnvironment.builder(security.serverTime())
                             .method("POST")
                             .path("/graphql")
                             .targetUri(URI.create("http://localhost/graphql"))
                             .build())
                .build();
        Context context = Context.create();
        context.register(securityContext);
        HttpSecurityInterceptor interceptor = new HttpSecurityInterceptor(security,
                                                                         Config.empty(),
                                                                         List.of(),
                                                                         List.of());
        InterceptionContext interceptionContext = interceptionContext(SecurityEnvironmentPropagationTest.class,
                                                                      "auditedResolver",
                                                                      Annotation.create(AUDITED));

        IllegalStateException thrown = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class,
                () -> Contexts.runInContextWithThrow(context,
                                                     () -> interceptor.proceed(interceptionContext,
                                                                               _ -> "actual",
                                                                               "environment")));

        assertThat(thrown.getMessage(), is("audit failed"));
        assertThat(securityContext.env().abacAttribute("entryPoint").isPresent(), is(false));
        assertThat(context.get(SecurityContext.class).orElseThrow(), is(securityContext));
    }

    @Test
    void testGenericAuditUsesSecurityResultWhenResolverFails() {
        AtomicReference<AuditEvent> auditEvent = new AtomicReference<>();
        Security security = Security.builder()
                .addAuditProvider((AuditProvider) () -> event -> {
                    if ("request".equals(event.eventType())) {
                        auditEvent.set(event);
                    }
                })
                .build();
        SecurityContext securityContext = security.contextBuilder("graphql")
                .env(SecurityEnvironment.builder(security.serverTime())
                             .method("POST")
                             .path("/graphql")
                             .targetUri(URI.create("http://localhost/graphql"))
                             .build())
                .build();
        Context context = Context.create();
        context.register(securityContext);
        HttpSecurityInterceptor interceptor = new HttpSecurityInterceptor(security,
                                                                         Config.empty(),
                                                                         List.of(),
                                                                         List.of());
        InterceptionContext interceptionContext = interceptionContext(SecurityEnvironmentPropagationTest.class,
                                                                      "auditedResolver",
                                                                      Annotation.create(AUDITED));

        IllegalStateException thrown = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class,
                () -> Contexts.runInContextWithThrow(context,
                                                     () -> interceptor.proceed(interceptionContext,
                                                                               _ -> {
                                                                                   throw new IllegalStateException("boom");
                                                                               },
                                                                               "environment")));

        assertThat(thrown.getMessage(), is("boom"));
        AuditEvent event = auditEvent.get();
        assertThat(auditParam(event, "status"), is("OK"));
        assertThat(auditParam(event, "path"), is("/graphql"));
    }

    private static void assertEnvironmentPropagation(boolean secure, String targetScheme, boolean requireHttps)
            throws Exception {
        AtomicReference<SecurityEnvironment> authorizedEnv = new AtomicReference<>();
        Security security = Security.builder()
                .addAuthorizationProvider(providerRequest -> {
                    authorizedEnv.set(providerRequest.env());
                    return !requireHttps || "https".equals(providerRequest.env().transport())
                            ? AuthorizationResponse.permit()
                            : AuthorizationResponse.deny();
                })
                .build();
        Context context = Context.create();
        HttpPrologue boundaryPrologue = prologue(Method.POST, RAW_BOUNDARY_PATH + "?");
        RoutingRequest boundaryRequest = request(context,
                                                 boundaryPrologue,
                                                 boundaryPrologue.query(),
                                                 DECODED_BOUNDARY_PATH);
        when(boundaryRequest.isSecure()).thenReturn(secure);
        SecurityContextFilter filter = new SecurityContextFilter(security, SecurityHandler.create());

        filter.filter(mock(FilterChain.class), boundaryRequest, mock(RoutingResponse.class));

        String transport = secure ? "https" : "http";
        assertThat(context.get(SecurityContext.class).orElseThrow().env().transport(), is(transport));

        HttpPrologue currentPrologue = prologue(Method.GET, "/rerouted?changed=true");
        RoutingRequest request = request(context, currentPrologue, UriQuery.create("changed=true"), "/rerouted");
        when(request.isSecure()).thenReturn(secure);
        when(request.requestedUri()).thenReturn(UriInfo.builder()
                                                       .scheme(targetScheme)
                                                       .host("example.org")
                                                       .port("https".equals(targetScheme) ? 443 : 80)
                                                       .path(UriPath.create("/rerouted"))
                                                       .query(UriQuery.create("changed=true"))
                                                       .build());
        ServerResponse response = mock(ServerResponse.class);
        AtomicReference<Object[]> chainArgs = new AtomicReference<>();
        Interception.Interceptor.Chain<Void> chain = args -> {
            chainArgs.set(args);
            return null;
        };
        HttpSecurityInterceptor interceptor = new HttpSecurityInterceptor(security,
                                                                         Config.empty(),
                                                                         List.of(),
                                                                         List.of());
        InterceptionContext interceptionContext = mock(InterceptionContext.class);
        ServiceInfo serviceInfo = mock(ServiceInfo.class);
        TypedElementInfo elementInfo = TypedElementInfo.builder()
                .kind(ElementKind.METHOD)
                .elementName("test")
                .typeName(TypeNames.STRING)
                .addAnnotation(Annotation.create(AUTHORIZED))
                .build();

        when(serviceInfo.serviceType()).thenReturn(TypeName.create(SecurityEnvironmentPropagationTest.class));
        when(interceptionContext.serviceInfo()).thenReturn(serviceInfo);
        when(interceptionContext.elementInfo()).thenReturn(elementInfo);
        when(interceptionContext.typeAnnotations()).thenReturn(List.of());

        if (requireHttps && !secure) {
            HttpException exception = assertThrows(HttpException.class,
                                                  () -> interceptor.proceed(interceptionContext, chain, request, response));
            assertThat(exception.status(), is(Status.FORBIDDEN_403));
            assertThat(chainArgs.get(), is(nullValue()));
        } else {
            interceptor.proceed(interceptionContext, chain, request, response);
            assertThat(chainArgs.get()[0], is(request));
            assertThat(chainArgs.get()[1], is(response));
        }

        SecurityEnvironment env = authorizedEnv.get();
        assertThat(env.transport(), is(transport));
        assertThat(env.targetUri().getScheme(), is(targetScheme));
        assertThat(env.method(), is("GET"));
        assertThat(env.path().orElseThrow(), is("/rerouted"));
        assertThat(env.queryParams().rawValue(), is("changed=true"));
        assertThat(env.requestedMethod(), is("POST"));
        assertThat(env.requestedPath().rawPath(), is(RAW_BOUNDARY_PATH));
        assertThat(env.requestedQuery().isPresent(), is(true));
        assertThat(env.requestedQuery().orElseThrow().rawValue(), is(""));
    }

    private static Object auditParam(AuditEvent event, String name) {
        Objects.requireNonNull(event, "Audit event was not captured");
        return event.params()
                .stream()
                .filter(param -> name.equals(param.name()))
                .findFirst()
                .orElseThrow()
                .value()
                .orElse(null);
    }

    private static RoutingRequest request(Context context,
                                          HttpPrologue prologue,
                                          UriQuery query,
                                          String routedPathValue) {
        RoutingRequest request = mock(RoutingRequest.class);
        RoutedPath routedPath = mock(RoutedPath.class);
        PeerInfo remotePeer = mock(PeerInfo.class);
        ListenerContext listener = mock(ListenerContext.class);
        when(listener.config()).thenReturn(ListenerConfig.builder().build());
        when(request.listenerContext()).thenReturn(listener);
        when(remotePeer.address()).thenReturn(new InetSocketAddress("127.0.0.1", 8080));
        when(request.localPeer()).thenReturn(remotePeer);
        WritableHeaders<?> headers = WritableHeaders.create();

        headers.set(HeaderNames.HOST, "example.org");
        when(routedPath.path()).thenReturn(routedPathValue);
        when(routedPath.absolute()).thenReturn(routedPath);
        when(remotePeer.host()).thenReturn("127.0.0.1");
        when(remotePeer.port()).thenReturn(8080);
        when(request.context()).thenReturn(context);
        when(request.prologue()).thenReturn(prologue);
        when(request.path()).thenReturn(routedPath);
        when(request.requestedUri()).thenReturn(UriInfo.builder()
                                                     .scheme("http")
                                                     .host("example.org")
                                                     .port(80)
                                                     .path(UriPath.create(routedPathValue))
                                                     .query(query)
                                                     .build());
        when(request.query()).thenReturn(query);
        when(request.headers()).thenReturn(ServerRequestHeaders.create(headers));
        when(request.remotePeer()).thenReturn(remotePeer);
        when(request.isSecure()).thenReturn(false);
        return request;
    }

    private static HttpPrologue prologue(Method method, String path) {
        return HttpPrologue.create("HTTP/1.1", "HTTP", "1.1", method, path, true);
    }

    private static InterceptionContext interceptionContext(Class<?> serviceType,
                                                           String methodName,
                                                           Annotation... annotations) {
        InterceptionContext interceptionContext = mock(InterceptionContext.class);
        ServiceInfo serviceInfo = mock(ServiceInfo.class);
        TypedElementInfo.Builder elementInfoBuilder = TypedElementInfo.builder()
                .kind(ElementKind.METHOD)
                .elementName(methodName)
                .typeName(TypeNames.STRING);
        for (Annotation annotation : annotations) {
            elementInfoBuilder.addAnnotation(annotation);
        }
        TypedElementInfo elementInfo = elementInfoBuilder.build();

        when(serviceInfo.serviceType()).thenReturn(TypeName.create(serviceType));
        when(interceptionContext.serviceInfo()).thenReturn(serviceInfo);
        when(interceptionContext.elementInfo()).thenReturn(elementInfo);
        when(interceptionContext.typeAnnotations()).thenReturn(List.of());
        return interceptionContext;
    }
}
