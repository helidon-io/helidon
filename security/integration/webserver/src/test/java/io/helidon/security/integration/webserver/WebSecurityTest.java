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

package io.helidon.security.integration.webserver;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.common.http.Http;
import io.helidon.security.AuthenticationResponse;
import io.helidon.security.Principal;
import io.helidon.security.ProviderRequest;
import io.helidon.security.Security;
import io.helidon.security.SecurityContext;
import io.helidon.security.SecurityEnvironment;
import io.helidon.security.spi.AuthenticationProvider;
import io.helidon.security.spi.SynchronousProvider;
import io.helidon.webserver.Routing;
import io.helidon.webserver.testsupport.TestClient;
import io.helidon.webserver.testsupport.TestResponse;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;

/**
 * Unit test for {@link WebSecurity}.
 */
public class WebSecurityTest {
    @Test
    void testOriginalUriComesFromRequest() throws Exception {
        String path = "/unit%20test?value=a%26b%3Dc&next=%2Fhome";
        AtomicReference<SecurityEnvironment> environment = new AtomicReference<>();
        Routing routing = Routing.builder()
                .register(WebSecurity.create(Security.builder().build()))
                .any((req, res) -> {
                    environment.set(req.context().get(SecurityContext.class).get().env());
                    res.send("done");
                })
                .build();

        for (String header : new String[] {Security.HEADER_ORIG_URI, "x_orig_uri_header", "X_Orig_Uri_Header"}) {
            TestResponse response = TestClient.create(routing)
                    .path("/unit%20test")
                    .queryParameter("value", "a&b=c")
                    .queryParameter("next", "/home")
                    .header(header, "//example.com/untrusted")
                    .header(header, "https://example.com/another")
                    .header("X-Custom", "preserved")
                    .get();
            assertThat(response.asString().get(10, TimeUnit.SECONDS), is("done"));
            assertAll(() -> assertThat(header, environment.get().headers().get(Security.HEADER_ORIG_URI), is(List.of(path))),
                      () -> assertThat(environment.get().headers().get("X-Custom").get(0), is("preserved")));
        }
    }

    @Test
    void testTrustedOriginalUriOverrideIsPreserved() throws Exception {
        String originalUri = "/trusted%20original?value=a%26b";
        Routing routing = Routing.builder()
                // Rule 1.5 compatibility exception: Java 17 requires a named unused response parameter.
                .any((req, res) -> {
                    req.context().register(WebSecurity.CONTEXT_ADD_HEADERS,
                                           Map.of(Security.HEADER_ORIG_URI, List.of(originalUri)));
                    req.next();
                })
                .register(WebSecurity.create(Security.builder().build()))
                .any((req, res) -> res.send(req.context().get(SecurityContext.class).get()
                                                   .env().headers().get(Security.HEADER_ORIG_URI).get(0)))
                .build();
        TestResponse response = TestClient.create(routing).path("/original")
                .header("x_orig_uri_header", "//example.com/untrusted")
                .get();
        assertThat(response.asString().get(10, TimeUnit.SECONDS), is(originalUri));
    }

    @Test
    public void testExecutorService() throws TimeoutException, InterruptedException {
        Security security = Security.builder().build();

        AtomicReference<Class> execClassHolder = new AtomicReference<>();

        Routing routing = Routing.builder()
                .register(WebSecurity.create(security))
                .get("/unit_test", (req, res) -> {
                    req.context()
                            .get(SecurityContext.class)
                            .ifPresent(context -> execClassHolder.set(context.executorService().getClass()));
                    req.next();
                })
                .build();

        TestClient.create(routing).path("/unit_test").get();

        Class execClass = execClassHolder.get();

        assertThat(execClass, notNullValue());
        assertThat(execClass, is(not(ForkJoinPool.class)));
    }

    @Test
    public void testSecurityEnvironmentRequestedTarget() throws TimeoutException, InterruptedException {
        Security security = Security.builder().build();
        AtomicReference<String> requestedTarget = new AtomicReference<>();

        Routing routing = Routing.builder()
                .register(WebSecurity.create(security))
                .get("/unit_test", (req, res) -> {
                    req.context()
                            .get(SecurityContext.class)
                            .ifPresent(context -> requestedTarget.set(context.env().requestedTarget()));
                    res.send();
                })
                .build();

        TestClient.create(routing)
                .path("/unit_test")
                .queryParameter("b", "2")
                .queryParameter("a", "1")
                .get();

        assertThat(requestedTarget.get(), is("/unit_test?b=2&a=1"));
    }

    @Test
    void registeredNameHostReachesPublicRouteWithSecurity() throws TimeoutException, InterruptedException {
        Routing routing = Routing.builder()
                .register(WebSecurity.create(Security.builder().build()))
                .get("/hello", (req, res) -> res.send("hello"))
                .build();

        TestResponse response = TestClient.create(routing).path("/hello").header("Host", "service_name").get();

        assertThat(response.status(), is(Http.Status.OK_200));
    }

    @Test
    void testSecurityEnvironmentKeepsRawRequestTarget() throws TimeoutException, InterruptedException {
        TrackingAuthenticator authenticator = new TrackingAuthenticator(false);
        Security security = Security.builder().addAuthenticationProvider(authenticator, "capture").build();
        Routing routing = Routing.builder()
                .register(WebSecurity.create(security))
                .any(WebSecurity.enforce().authenticator("capture"),
                     (req, res) -> res.send(req.context().get(SecurityContext.class).orElseThrow().userName()))
                .build();

        for (String target : List.of("//unit_test", "/unit%2Ftest", "/unit_test/")) {
            TestResponse response = TestClient.create(routing).path(target).get();
            assertThat(response.status(), is(Http.Status.OK_200));
            assertThat(authenticator.requestedTarget.get(), is(target));
        }
    }

    @Test
    public void testNamedAuthenticatorEnablesAuthentication() throws TimeoutException, InterruptedException {
        TrackingAuthenticator defaultAuthenticator = new TrackingAuthenticator(false);
        TrackingAuthenticator namedAuthenticator = new TrackingAuthenticator(true);

        Security security = Security.builder()
                .addAuthenticationProvider(defaultAuthenticator, "default")
                .addAuthenticationProvider(namedAuthenticator, "rejector")
                .build();

        Routing routing = Routing.builder()
                .register(WebSecurity.create(security))
                .get("/unit_test",
                     WebSecurity.enforce().authenticator("rejector"),
                     (req, res) -> res.send("unexpected"))
                .build();

        TestResponse response = TestClient.create(routing).path("/unit_test").get();

        assertThat(response.status(), is(Http.Status.UNAUTHORIZED_401));
        assertThat(defaultAuthenticator.calls.get(), is(0));
        assertThat(namedAuthenticator.calls.get(), is(1));
    }

    private static final class TrackingAuthenticator extends SynchronousProvider implements AuthenticationProvider {
        private final boolean reject;
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicReference<String> requestedTarget = new AtomicReference<>();

        private TrackingAuthenticator(boolean reject) {
            this.reject = reject;
        }

        @Override
        protected AuthenticationResponse syncAuthenticate(ProviderRequest providerRequest) {
            calls.incrementAndGet();
            requestedTarget.set(providerRequest.env().requestedTarget());
            if (reject) {
                return AuthenticationResponse.failed("rejector invoked");
            }
            return AuthenticationResponse.success(Principal.create("default invoked"));
        }
    }
}
