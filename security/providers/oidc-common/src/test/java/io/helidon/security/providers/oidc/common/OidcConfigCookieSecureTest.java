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

package io.helidon.security.providers.oidc.common;

import java.net.URI;
import java.util.Collections;

import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.security.jwt.jwk.JwkKeys;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

class OidcConfigCookieSecureTest {
    @Test
    void explicitBuilderOptOut() {
        assertCookieOptions(builder().cookieSecure(false).build(), "; Path=/; HttpOnly; SameSite=Lax");
    }

    @Test
    void explicitConfigOptOut() {
        Config config = Config.create(ConfigSources.create(Collections.singletonMap("cookie-secure", "false")));
        assertCookieOptions(builder().config(config).build(), "; Path=/; HttpOnly; SameSite=Lax");
    }

    private static OidcConfig.Builder builder() {
        return OidcConfig.builder()
                .clientId("test-client")
                .clientSecret("test-secret")
                .identityUri(URI.create("https://issuer.example"))
                .tokenEndpointUri(URI.create("https://issuer.example/token"))
                .authorizationEndpointUri(URI.create("https://issuer.example/authorize"))
                .signJwk(JwkKeys.builder().build())
                .oidcMetadataWellKnown(false)
                .cookieEncryptionPassword("test-password".toCharArray());
    }

    private static void assertCookieOptions(OidcConfig config, String expected) {
        try {
            assertThat(config.cookieOptions(), is(expected));
        } finally {
            config.appClient().close();
            config.generalClient().close();
        }
    }
}
