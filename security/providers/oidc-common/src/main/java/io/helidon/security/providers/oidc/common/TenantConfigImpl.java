/*
 * Copyright (c) 2023, 2026 Oracle and/or its affiliates.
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

import java.lang.System.Logger.Level;
import java.net.URI;
import java.time.Duration;
import java.util.Optional;

import io.helidon.common.LazyValue;
import io.helidon.common.configurable.ResourceConfig;
import io.helidon.faulttolerance.CircuitBreaker;
import io.helidon.faulttolerance.Retry;
import io.helidon.faulttolerance.Timeout;
import io.helidon.json.JsonObject;
import io.helidon.security.jwt.jwk.JwkKeys;

/**
 * Tenant configuration.
 */
class TenantConfigImpl implements TenantConfig {

    private static final System.Logger LOGGER = System.getLogger(TenantConfigImpl.class.getName());

    private final URI authorizationEndpointUri;
    private final String clientId;
    private final URI identityUri;
    private final URI tokenEndpointUri;
    private final String baseScopes;
    private final boolean validateJwtWithJwk;
    private final String issuer;
    private final String audience;
    private final boolean checkAudience;
    private final String realm;
    private final OidcConfig.ClientAuthentication tokenEndpointAuthentication;
    private final Duration clientTimeout;
    private final Optional<Duration> jwtTimeSkew;
    private final JwkKeys signJwk;
    private final ResourceConfig signJwkResource;
    private final LazyValue<Retry> jwkRetry;
    private final LazyValue<CircuitBreaker> jwkCircuitBreaker;
    private final LazyValue<Timeout> jwkTimeout;
    private final JwkKeys contentKeyDecryptionKeys;
    private final String clientSecret;
    private final URI introspectUri;
    private final URI logoutEndpointUri;
    private final String scopeAudience;
    private final String serverType;
    private final JsonObject oidcMetadataJsonObject;
    private final ResourceConfig oidcMetadataResource;
    private final boolean useWellKnown;
    private final String name;

    TenantConfigImpl(BaseBuilder<?, ?> builder) {
        this.name = builder.name();
        this.clientId = builder.clientId();
        this.baseScopes = builder.baseScopes();
        this.validateJwtWithJwk = builder.validateJwtWithJwk();
        this.issuer = builder.issuer();
        this.audience = builder.audience();
        this.checkAudience = builder.checkAudience();
        this.identityUri = builder.identityUri();
        this.realm = builder.realm();
        this.tokenEndpointUri = builder.tokenEndpointUri();
        this.tokenEndpointAuthentication = builder.tokenEndpointAuthentication();
        this.clientTimeout = builder.clientTimeout();
        this.jwtTimeSkew = Optional.ofNullable(builder.jwtTimeSkew());
        this.authorizationEndpointUri = builder.authorizationEndpointUri();
        this.logoutEndpointUri = builder.logoutEndpointUri();
        this.serverType = builder.serverType();

        this.clientSecret = builder.clientSecret();
        this.signJwk = builder.signJwk();
        this.signJwkResource = builder.signJwkResource();
        this.jwkRetry = builder.jwkRetry();
        this.jwkCircuitBreaker = builder.jwkCircuitBreaker();
        this.jwkTimeout = builder.jwkTimeout();
        this.contentKeyDecryptionKeys = builder.contentKeyDecryptionKeys();
        this.oidcMetadataJsonObject = builder.oidcMetadataJsonObject();
        this.oidcMetadataResource = builder.oidcMetadataResource();
        this.useWellKnown = builder.useWellKnown();

        if (validateJwtWithJwk) {
            this.introspectUri = null;
        } else {
            this.introspectUri = builder.introspectUri();
        }

        if ((builder.scopeAudience() == null) || builder.scopeAudience().trim().isEmpty()) {
            this.scopeAudience = "";
        } else {
            String tmp = builder.scopeAudience().trim();
            if (tmp.endsWith("/")) {
                this.scopeAudience = tmp;
            } else {
                this.scopeAudience = tmp + "/";
            }
        }

        LOGGER.log(Level.TRACE, () -> "OIDC Scope audience: " + scopeAudience);
    }

    @Override
    public Optional<JwkKeys> tenantSignJwk() {
        return Optional.ofNullable(signJwk);
    }

    @Override
    public Optional<ResourceConfig> tenantSignJwkResource() {
        return Optional.ofNullable(signJwkResource);
    }

    @Override
    public Retry jwkRetry() {
        return jwkRetry.get();
    }

    @Override
    public Timeout jwkTimeout() {
        return jwkTimeout.get();
    }

    @Override
    public CircuitBreaker jwkCircuitBreaker() {
        return jwkCircuitBreaker.get();
    }

    @Override
    public Optional<URI> tenantLogoutEndpointUri() {
        return Optional.ofNullable(logoutEndpointUri);
    }

    @Override
    public Optional<URI> tenantTokenEndpointUri() {
        return Optional.ofNullable(tokenEndpointUri);
    }

    @Override
    public String clientId() {
        return clientId;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String baseScopes() {
        return baseScopes;
    }

    @Override
    public boolean validateJwtWithJwk() {
        return validateJwtWithJwk;
    }

    @Override
    public Optional<Duration> jwtTimeSkew() {
        return jwtTimeSkew;
    }

    @Override
    public Optional<URI> tenantIntrospectUri() {
        return Optional.ofNullable(introspectUri);
    }

    @Override
    public Optional<String> tenantIssuer() {
        return Optional.ofNullable(issuer);
    }

    @Override
    public String audience() {
        return audience;
    }

    @Override
    public boolean checkAudience() {
        return checkAudience;
    }

    @Override
    public String scopeAudience() {
        return scopeAudience;
    }

    @Override
    public URI identityUri() {
        return identityUri;
    }

    @Override
    public String realm() {
        return realm;
    }

    @Override
    public OidcConfig.ClientAuthentication tokenEndpointAuthentication() {
        return tokenEndpointAuthentication;
    }

    @Override
    public Duration clientTimeout() {
        return clientTimeout;
    }

    @Override
    public Optional<URI> authorizationEndpoint() {
        return Optional.ofNullable(authorizationEndpointUri);
    }

    @Override
    public String clientSecret() {
        return clientSecret;
    }

    @Override
    public String serverType() {
        return serverType;
    }

    @Override
    public JsonObject oidcMetadataJsonObject() {
        return oidcMetadataJsonObject;
    }

    @Override
    public Optional<ResourceConfig> oidcMetadataResource() {
        return Optional.ofNullable(oidcMetadataResource);
    }

    @Override
    public boolean useWellKnown() {
        return useWellKnown;
    }

    @Override
    public Optional<JwkKeys> contentKeyDecryptionKeys() {
        return Optional.ofNullable(contentKeyDecryptionKeys);
    }
}
