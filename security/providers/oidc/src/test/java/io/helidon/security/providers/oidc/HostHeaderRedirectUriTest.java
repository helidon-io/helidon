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

package io.helidon.security.providers.oidc;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

import io.helidon.common.http.Http;
import io.helidon.security.AuthenticationResponse;
import io.helidon.security.EndpointConfig;
import io.helidon.security.ProviderRequest;
import io.helidon.security.SecurityEnvironment;
import io.helidon.security.SecurityResponse;
import io.helidon.security.providers.oidc.common.OidcConfig;
import io.helidon.security.providers.oidc.common.Tenant;

import org.junit.jupiter.api.Test;

import static io.helidon.security.providers.oidc.common.spi.TenantConfigFinder.DEFAULT_TENANT_ID;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HostHeaderRedirectUriTest {
    @Test
    void rejectsUnconfiguredFrontendOrigin() {
        AuthenticationResponse response = authenticate(config().build());

        assertThat("An unconfigured frontend origin must be rejected; response headers: " + response.responseHeaders(),
                   response.statusCode().orElseThrow(), is(Http.Status.UNAUTHORIZED_401.code()));
        assertThat(response.status(), is(SecurityResponse.SecurityStatus.FAILURE_FINISH));
        assertThat(response.responseHeaders().containsKey("Location"), is(false));
        assertThat(response.responseHeaders().get(Http.Header.WWW_AUTHENTICATE),
                   is(List.of("Bearer realm=\"test-realm\"")));
    }

    @Test
    void explicitFrontendOverridesHostHeader() {
        AuthenticationResponse response = authenticate(config().frontendUri("http://service.example.test").build());
        String location = URLDecoder.decode(response.responseHeaders().get("Location").get(0), StandardCharsets.UTF_8);

        assertThat(response.statusCode().orElseThrow(), is(Http.Status.TEMPORARY_REDIRECT_307.code()));
        assertThat(location, containsString("redirect_uri=http://service.example.test/oidc/redirect"));
        assertThat(location, not(containsString("evil.example.test")));
    }

    private static OidcConfig.Builder config() {
        return OidcConfig.builder()
                .clientId("test-client")
                .clientSecret("test-secret")
                .realm("test-realm")
                .identityUri(URI.create("http://idp.example.test"))
                .authorizationEndpointUri(URI.create("http://idp.example.test/authorize"))
                .oidcMetadataWellKnown(false)
                .cookieEncryptionPassword("test-password".toCharArray());
    }

    private static AuthenticationResponse authenticate(OidcConfig config) {
        Tenant tenant = mock(Tenant.class);
        when(tenant.tenantConfig()).thenReturn(config);
        when(tenant.authorizationEndpointUri()).thenReturn("http://idp.example.test/authorize");
        TenantAuthenticationHandler handler = new TenantAuthenticationHandler(config, tenant, false, false);
        ProviderRequest request = mock(ProviderRequest.class);
        SecurityEnvironment environment = SecurityEnvironment.builder()
                .targetUri(URI.create("http://service.example.test/protected"))
                .path("/protected")
                .transport("http")
                .header("Host", "evil.example.test")
                .build();
        when(request.endpointConfig()).thenReturn(EndpointConfig.builder().build());
        when(request.env()).thenReturn(environment);

        return handler.authenticate(DEFAULT_TENANT_ID, request).toCompletableFuture().join();
    }
}
