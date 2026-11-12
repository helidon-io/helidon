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

package io.helidon.microprofile.security;

import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import io.helidon.config.Config;
import io.helidon.jersey.webserver.JaxRsService;
import io.helidon.security.AuthenticationResponse;
import io.helidon.security.Principal;
import io.helidon.security.Security;
import io.helidon.security.SecurityEnvironment;
import io.helidon.security.annotations.Authenticated;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.security.SecurityFeature;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import org.glassfish.jersey.server.ResourceConfig;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

@ServerTest
class SecurityOriginalUriTest {
    private static final AtomicReference<SecurityEnvironment> ENVIRONMENT = new AtomicReference<>();

    private static final Security SECURITY = Security.builder()
            .addAuthenticationProvider(request -> {
                ENVIRONMENT.set(request.env());
                return AuthenticationResponse.success(Principal.create("test-user"));
            })
            .build();

    private final WebServer server;

    SecurityOriginalUriTest(WebServer server) {
        this.server = server;
    }

    @SetUpServer
    static void server(WebServerConfig.Builder builder) {
        builder.host("127.0.0.1")
                .addFeature(SecurityFeature.builder().security(SECURITY).build());
    }

    @SetUpRoute
    static void routing(HttpRouting.Builder routing) {
        routing.register(JaxRsService.create(Config.empty(), new ResourceConfig()
                .register(JerseySecurityFeature.builder(SECURITY).build())
                .register(OriginalUriResource.class)));
    }

    static Stream<Arguments> originalUris() {
        return Stream.of(Security.HEADER_ORIG_URI, "x_orig_uri_header", "X_Orig_Uri_Header")
                .flatMap(header -> Stream.of("/protected%20resource?search=hello%20world&percent=%25",
                                            "/protected?value=a%26b%3Dc&next=%2Fhome",
                                            "/%2Fexample.com/path", "/%5Cexample.com/path", "/protected")
                        .map(path -> Arguments.of(header, path)));
    }

    @ParameterizedTest
    @MethodSource("originalUris")
    void originalUriPreservesEncodingAndOverridesClientHeaders(String header, String path) throws Exception {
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
