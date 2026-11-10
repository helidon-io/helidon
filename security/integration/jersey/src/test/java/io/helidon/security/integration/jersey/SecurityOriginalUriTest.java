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

package io.helidon.security.integration.jersey;

import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import io.helidon.security.AuthenticationResponse;
import io.helidon.security.Principal;
import io.helidon.security.Security;
import io.helidon.security.SecurityEnvironment;
import io.helidon.security.annotations.Authenticated;
import io.helidon.webserver.Routing;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.jersey.JerseySupport;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

class SecurityOriginalUriTest {
    private static final AtomicReference<SecurityEnvironment> ENVIRONMENT = new AtomicReference<>();

    private static WebServer server;

    @BeforeAll
    static void startServer() throws Exception {
        Security security = Security.builder()
                .addAuthenticationProvider(request -> {
                    ENVIRONMENT.set(request.env());
                    return CompletableFuture.completedFuture(AuthenticationResponse.success(Principal.create("test-user")));
                })
                .build();
        Routing routing = Routing.builder()
                .register(JerseySupport.builder()
                                  .register(SecurityFeature.builder(security).build())
                                  .register(OriginalUriResource.class)
                                  .build())
                .build();
        server = WebServer.builder(routing).port(0).bindAddress(InetAddress.getByName("127.0.0.1")).build();
        server.start().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @AfterAll
    static void stopServer() throws Exception {
        if (server != null) {
            server.shutdown().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    @TestFactory
    Stream<DynamicTest> originalUriPreservesEncodingAndOverridesClientHeaders() {
        return Stream.of(Security.HEADER_ORIG_URI, "x_orig_uri_header", "X_Orig_Uri_Header")
                .flatMap(header -> Stream.of("/protected%20resource?search=hello%20world&percent=%25",
                                            "/protected?value=a%26b%3Dc&next=%2Fhome",
                                            "/%2Fexample.com/path", "/%5Cexample.com/path", "/protected")
                        .map(path -> dynamicTest(header + ": " + path, () -> {
                            ENVIRONMENT.set(null);
                            HttpURLConnection connection = (HttpURLConnection)
                                    new URL("http://127.0.0.1:" + server.port() + path).openConnection();
                            connection.setInstanceFollowRedirects(false);
                            connection.setConnectTimeout((int) TimeUnit.SECONDS.toMillis(10));
                            connection.setReadTimeout((int) TimeUnit.SECONDS.toMillis(10));
                            connection.setRequestProperty(header, "//example.com/untrusted");
                            try {
                                assertThat(connection.getResponseCode(), is(200));
                                assertThat(ENVIRONMENT.get().headers().get(Security.HEADER_ORIG_URI), is(List.of(path)));
                            } finally {
                                connection.disconnect();
                            }
                        })));
    }

    @Path("/{path: .*}")
    public static class OriginalUriResource {
        @GET
        @Authenticated
        public String get() {
            return "protected";
        }
    }
}
