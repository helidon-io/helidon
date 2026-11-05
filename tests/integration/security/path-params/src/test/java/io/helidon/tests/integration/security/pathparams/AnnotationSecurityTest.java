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

package io.helidon.tests.integration.security.pathparams;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import io.helidon.common.http.Http;
import io.helidon.microprofile.server.Server;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

class AnnotationSecurityTest {
    private static Server server;
    private static Client client;
    private static String baseUri;

    @BeforeAll
    static void startServer() {
        server = Server.create().start();
        client = ClientBuilder.newClient();
        baseUri = "http://localhost:" + server.port();
    }

    @AfterAll
    static void stopServer() {
        if (server != null) {
            server.stop();
        }
        if (client != null) {
            client.close();
        }
    }

    @Test
    void honorsInterfaceAuthenticationAndImplementationOverride() {
        assertStatus("/interface-annotations/interface-authenticated", null, Http.Status.UNAUTHORIZED_401);
        assertStatus("/interface-annotations/interface-authenticated", "fail", Http.Status.OK_200);
        assertStatus("/interface-annotations/implementation-authenticated", null, Http.Status.UNAUTHORIZED_401);
        assertStatus("/interface-annotations/override-authentication", null, Http.Status.OK_200);
    }

    @Test
    void honorsImplementationRolesButNotInterfaceRoles() {
        assertStatus("/interface-annotations/implementation-roles", null, Http.Status.UNAUTHORIZED_401);
        assertStatus("/interface-annotations/implementation-roles", "fail", Http.Status.FORBIDDEN_403);
        assertStatus("/interface-annotations/implementation-roles", "success", Http.Status.OK_200);
        assertStatus("/interface-annotations/interface-roles", null, Http.Status.OK_200);
        assertStatus("/interface-annotations/empty-roles", "success", Http.Status.FORBIDDEN_403);
    }

    @Test
    void honorsInheritedButNotOverriddenSuperclassRoles() {
        assertStatus("/inherited-annotations/secured", null, Http.Status.UNAUTHORIZED_401);
        assertStatus("/inherited-annotations/secured", "fail", Http.Status.FORBIDDEN_403);
        assertStatus("/inherited-annotations/secured", "success", Http.Status.OK_200);
        assertStatus("/inherited-annotations/overridden", null, Http.Status.OK_200);
    }

    @Test
    void preservesInheritedPublicAccess() {
        assertStatus("/inherited-public-annotations/public", null, Http.Status.OK_200);
    }

    @Test
    void honorsAuthenticationInheritedByInterfaceHandler() {
        assertStatus("/inherited-handler-annotations/secured", null, Http.Status.UNAUTHORIZED_401);
        assertStatus("/inherited-handler-annotations/secured", "fail", Http.Status.OK_200);
    }

    @Test
    void cachesSubresourcesByLocatorAndHandlingClass() {
        assertStatus("/subresource-annotations/public", null, Http.Status.OK_200);
        assertStatus("/subresource-annotations/secured", null, Http.Status.UNAUTHORIZED_401);
        assertStatus("/subresource-annotations/secured", "fail", Http.Status.FORBIDDEN_403);
        assertStatus("/subresource-annotations/secured", "success", Http.Status.OK_200);
        assertStatus("/subresource-annotations/public", null, Http.Status.OK_200);
    }

    @Test
    void keepsMethodAuthenticationMandatoryOnPermitAllClass() {
        assertStatus("/permit-all-annotations/authenticated", null, Http.Status.UNAUTHORIZED_401);
        assertStatus("/permit-all-annotations/authenticated", "fail", Http.Status.OK_200);
    }

    @Test
    void inheritsPermitAllAndHonorsExplicitRoles() {
        assertStatus("/permit-all-annotations/public", null, Http.Status.OK_200);
        assertStatus("/permit-all-annotations/restricted", null, Http.Status.UNAUTHORIZED_401);
        assertStatus("/permit-all-annotations/restricted", "fail", Http.Status.FORBIDDEN_403);
        assertStatus("/permit-all-annotations/restricted", "success", Http.Status.OK_200);
    }

    @Test
    void methodSecurityOverridesClassAuthorizationOptOut() {
        assertStatus("/authorization-opt-out/public", null, Http.Status.OK_200);
        assertStatus("/authorization-opt-out/denied", null, Http.Status.UNAUTHORIZED_401);
        assertStatus("/authorization-opt-out/denied", "success", Http.Status.FORBIDDEN_403);
        assertStatus("/authorization-opt-out/restricted", "fail", Http.Status.FORBIDDEN_403);
        assertStatus("/authorization-opt-out/restricted", "success", Http.Status.OK_200);
    }

    @Test
    void preservesClassicAnalyzerCallbacksAndCachesSharedClass() {
        ClassicAnnotationAnalyzer.reset();
        ClassicAnnotationAnalyzer.ExpandedClassCacheAnalyzer.reset();
        assertStatus("/classic-annotations/first", null, Http.Status.UNAUTHORIZED_401);
        assertStatus("/classic-annotations/first", null, Http.Status.UNAUTHORIZED_401);
        assertStatus("/classic-annotations/second", null, Http.Status.UNAUTHORIZED_401);

        assertThat(ClassicAnnotationAnalyzer.events(),
                   is(List.of("class:ClassicSecurityContract",
                              "method:ClassicSecurityContract.first",
                              "method:ClassicSecurityContract.second")));
        assertThat(ClassicAnnotationAnalyzer.ExpandedClassCacheAnalyzer.events(),
                   is(List.of("class:ClassicSecurityContract",
                              "method:ClassicSecurityContract.first",
                              "method:ClassicSecurityContract.second")));

        assertStatus("/classic-annotations/second", null, Http.Status.UNAUTHORIZED_401);
        assertThat(ClassicAnnotationAnalyzer.ExpandedClassCacheAnalyzer.events(),
                   is(List.of("class:ClassicSecurityContract",
                              "method:ClassicSecurityContract.first",
                              "method:ClassicSecurityContract.second")));
    }

    private static void assertStatus(String path, String user, Http.Status expectedStatus) {
        Invocation.Builder request = client.target(baseUri + path).request();
        if (user != null) {
            String credentials = Base64.getEncoder().encodeToString((user + ":password").getBytes(StandardCharsets.UTF_8));
            request.header("Authorization", "basic " + credentials);
        }
        try (Response response = request.get()) {
            assertThat(response.getStatus(), is(expectedStatus.code()));
        }
    }
}
