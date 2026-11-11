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
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

import io.helidon.config.Config;
import io.helidon.config.ConfigSources;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Tests for the inbound OIDC JWT clock-skew configuration.
 */
class OidcJwtTimeSkewTest {

    @Test
    void builderSupportsGlobalSettingAndProgrammaticTenantOverrides() {
        OidcConfig defaults = configBuilder().build();
        assertThat(defaults.jwtTimeSkew(), is(Optional.empty()));

        OidcConfig config = configBuilder()
                .jwtTimeSkew(Duration.ofSeconds(35))
                .addTenantConfig(tenantBuilder("inherited").build())
                .addTenantConfig(tenantBuilder("overridden").jwtTimeSkew(Duration.ofSeconds(45)).build())
                .build();

        assertThat(config.jwtTimeSkew(), is(Optional.of(Duration.ofSeconds(35))));
        assertThat(config.tenantConfig("inherited").jwtTimeSkew(), is(Optional.empty()));
        assertThat(config.tenantConfig("overridden").jwtTimeSkew(), is(Optional.of(Duration.ofSeconds(45))));
    }

    @Test
    void configInheritsGlobalSettingAndAllowsTenantOverride() {
        Config source = Config.create(ConfigSources.create(Map.of(
                "client-id", "test",
                "client-secret", "secret",
                "identity-uri", "http://localhost:1234",
                "oidc-metadata-well-known", "false",
                "cookie-use", "false",
                "jwt-time-skew", "PT35S",
                "tenants.0.name", "inherited",
                "tenants.1.name", "overridden",
                "tenants.1.jwt-time-skew", "PT45S")));

        OidcConfig config = OidcConfig.create(source);

        assertThat(config.jwtTimeSkew(), is(Optional.of(Duration.ofSeconds(35))));
        assertThat(config.tenantConfig("inherited").jwtTimeSkew(), is(Optional.empty()));
        assertThat(config.tenantConfig("overridden").jwtTimeSkew(), is(Optional.of(Duration.ofSeconds(45))));

        OidcConfig overridden = OidcConfig.builder().config(source).jwtTimeSkew(Duration.ZERO).build();
        assertThat(overridden.jwtTimeSkew(), is(Optional.of(Duration.ZERO)));
        assertThat(overridden.tenantConfig("inherited").jwtTimeSkew(), is(Optional.empty()));
        assertThat(overridden.tenantConfig("overridden").jwtTimeSkew(), is(Optional.of(Duration.ofSeconds(45))));
    }

    @Test
    void onlyNonNegativeSkewUpToFiveMinutesIsAccepted() {
        assertThat(configBuilder().jwtTimeSkew(Duration.ZERO).build().jwtTimeSkew(), is(Optional.of(Duration.ZERO)));
        assertThat(configBuilder().jwtTimeSkew(Duration.ofMinutes(5)).build().jwtTimeSkew(),
                   is(Optional.of(Duration.ofMinutes(5))));

        assertThrows(NullPointerException.class, () -> configBuilder().jwtTimeSkew(null));
        assertThrows(IllegalArgumentException.class, () -> configBuilder().jwtTimeSkew(Duration.ofNanos(-1)));
        assertThrows(IllegalArgumentException.class,
                     () -> configBuilder().jwtTimeSkew(Duration.ofMinutes(5).plusNanos(1)));
        assertThrows(IllegalArgumentException.class,
                     () -> configBuilder().config(Config.create(ConfigSources.create(Map.of("jwt-time-skew", "PT6M")))));
    }

    private static OidcConfig.Builder configBuilder() {
        return OidcConfig.builder()
                .clientId("test")
                .clientSecret("secret")
                .identityUri(URI.create("http://localhost:1234"))
                .oidcMetadataWellKnown(false)
                .useCookie(false);
    }

    private static TenantConfig.Builder tenantBuilder(String name) {
        return TenantConfig.tenantBuilder()
                .name(name)
                .clientId("test")
                .clientSecret("secret")
                .identityUri(URI.create("http://localhost:1234"))
                .oidcMetadataWellKnown(false);
    }
}
